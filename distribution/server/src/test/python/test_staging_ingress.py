import dataclasses
import json
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[5]
sys.path.insert(0, str(ROOT))
from distribution.server.staging_ingress import Deployment, render
from distribution.server.staging_ingress.renderer import ADMIN_OPERATIONS, ADMIN_PAGE_PATTERNS, operation_pattern


def configuration(**changes):
    original = Deployment(
        "/etc/xa-mass/tls/fullchain.pem", "/etc/xa-mass/tls/privkey.pem",
        "/etc/xa-mass/workers.htpasswd",
        "/var/lib/xa-mass/acme", "/var/lib/xa-mass/nginx", ("group-b", "group-a"))
    return dataclasses.replace(original, **changes)


class StagingIngressTest(unittest.TestCase):
    def test_login_routes_are_exact_and_callbacks_do_not_log_args(self):
        def admitted(method, path):
            return any(re.fullmatch(operation_pattern(m, p), method + ":" + path)
                       for m, p in ADMIN_OPERATIONS)
        for name in ("github", "google"):
            self.assertTrue(admitted("GET", f"/api/v1/auth/{name}/callback"))
            self.assertTrue(admitted("POST", f"/api/v1/auth/{name}/start"))
            self.assertFalse(admitted("POST", f"/api/v1/auth/{name}/callback"))
            self.assertTrue(admitted("DELETE", f"/api/v1/me/identities/{name}"))
        for operation in ("preview", "activate", "status"):
            path = "/api/v1/projects/chat/invitations/" + operation
            self.assertTrue(admitted("POST", path))
            self.assertFalse(admitted("GET", path))
            self.assertFalse(admitted("POST", path.replace("/chat/", "/messages/")))
            self.assertFalse(admitted("POST", path + "/extra"))
        self.assertFalse(admitted("GET", "/api/v1/auth/other/callback"))
        self.assertFalse(admitted("DELETE", "/api/v1/me/identities/other"))
        log = next(line for line in render(configuration()).splitlines() if "log_format staging" in line)
        self.assertIn("$uri ", log)
        self.assertNotIn("$args", log)
        self.assertNotIn("$request_uri", log)

    def test_management_provider_groups_are_explicit_and_disjoint(self):
        groups = ("chat-workers", "llm-host-managers")
        text = render(configuration(provider_groups=groups))
        for group in groups:
            for op in ("prepare", "prepare-batch"):
                self.assertIn(f"location = /api/v1/worker-groups/{group}/workers:{op} ", text)
        self.assertEqual(1, text.count("location = /_xa_provider_session "))
        with self.assertRaises(ValueError):
            configuration(provider_groups=("group-a",))
        with self.assertRaises(ValueError):
            configuration(provider_group="chat-workers", provider_groups=groups)

    def test_llm_capacity_fragment_allows_five_users_with_100_slots_and_one_manager_each(self):
        fragment = ROOT / "xa-llm/deployment/high-concurrency.ingress.json"
        settings = json.loads(fragment.read_text(encoding="utf-8"))
        self.assertEqual(set(settings), {"worker_connections", "worker_rlimit_nofile", "worker_connection_limit",
                                         "worker_total_connection_limit", "worker_requests_per_second",
                                         "worker_request_burst", "admin_requests_per_second", "admin_request_burst"})
        config = configuration(provider_groups=("chat-workers", "llm-host-managers"), **settings)
        self.assertGreater(config.worker_connection_limit, 101)
        self.assertGreater(config.worker_total_connection_limit, 5 * 101)
        self.assertGreaterEqual(config.worker_request_burst, 5 * (101 + 6))
        text = render(config)
        self.assertIn("limit_conn_zone $xa_provider_user zone=provider_credential:1m;", text)
        self.assertIn(f"limit_conn provider_credential {config.worker_connection_limit};", text)
        self.assertIn(f"limit_conn worker_total {config.worker_total_connection_limit};", text)
        self.assertEqual(100, configuration().worker_connection_limit)

    def test_magpie_discovery_is_one_admin_post(self):
        def allows(method, path):
            return any(re.fullmatch(operation_pattern(m, p), method + ":/api/v1/llm/supply/" + path)
                       for m, p in ADMIN_OPERATIONS)
        self.assertTrue(allows("POST", "magpie/discover"))
        self.assertFalse(allows("GET", "magpie/discover"))
        for path in ("magpie", "magpie/discover/", "magpie/accounts", "magpie/quotas", "magpie/discover/models"):
            self.assertFalse(allows("POST", path))

    def test_only_inference_posts_allow_32m_and_keep_auth_and_no_retry(self):
        text = render(configuration())
        self.assertIn("client_max_body_size 16m;", text)
        routes = (
            ('~ "^/api/v1/llm/(?:desktop/[a-zA-Z0-9_-]{1,64}/)?v1/messages$"', "$messages_access_key", "messages"),
            ("= /api/v1/llm/playground/messages", "$admin_access_key", "messages"),
            ("= /api/v1/llm/v1/responses", "$messages_access_key", "responses"),
        )
        self.assertEqual(text.count("client_max_body_size 32m;"), len(routes))
        for location, key, protocol in routes:
            route = text.split(f"location {location} {{", 1)[1].split("\n        }", 1)[0]
            for directive in ("client_max_body_size 32m;", "proxy_next_upstream off;", "proxy_buffering off;",
                              f"proxy_set_header Authorization {key};", "limit_req zone=admin_rate",
                              f"error_page 413 = @{protocol}_too_large;"):
                self.assertIn(directive, route)
            if protocol == "responses":
                self.assertIn("proxy_request_buffering off;", route)
        path = "/api/v1/llm/v1/responses"
        self.assertEqual({m for m, p in ADMIN_OPERATIONS if re.fullmatch(operation_pattern(m, p), m + ":" + path)}, {"POST"})
        error = text.split("location @messages_too_large {", 1)[1].split("return 413 '", 1)[1].split("';", 1)[0]
        self.assertEqual(json.loads(error)["error"]["type"], "request_too_large")
        error = text.split("location @responses_too_large {", 1)[1].split("\n        }", 1)[0]
        self.assertIn("x-should-retry false always", error)
        self.assertEqual(json.loads(error.split("return 413 '", 1)[1].split("';", 1)[0])["error"]["code"], "input_limit")

    def test_ark_ingress_scopes_personal_credentials_and_rejects_replay(self):
        base = "/api/v1/llm/ark/v3/contents/generations/tasks"
        ticket = base + "/cgt-" + "1" * 32
        for path, expected in ((base, {"POST", "GET"}), (ticket, {"GET", "DELETE"}),
                               (ticket + "/media", set()), (base + "/", set()),
                               (base.replace("v3", "v2"), set())):
            actual = {m for m, p in ADMIN_OPERATIONS if re.fullmatch(operation_pattern(m, p), m + ":" + path)}
            self.assertEqual(actual, expected, path)
        text = render(configuration())
        # Account for all personal Bearer destinations, including the exact Responses location.
        locations = re.findall(r'^        location (?:~ "([^"]+)"|= (\S+)) \{\n(.*?)^        \}', text, re.M | re.S)
        header = "proxy_set_header Authorization $messages_access_key;"
        matches = [(pattern or re.escape(exact), body) for pattern, exact, body in locations if header in body]
        examples = ["/api/v1/llm/v1/messages", "/api/v1/llm/v1/models", "/api/v1/llm/v1/responses", base]
        self.assertEqual(text.count(header), len(examples))
        self.assertCountEqual([[path for path in examples if re.fullmatch(pattern, path)]
                               for pattern, _ in matches], [[path] for path in examples])
        for pattern, body in matches:
            self.assertFalse(re.fullmatch(pattern, "/api/v1/llm/usage/videos"))
            self.assertFalse(re.fullmatch(pattern, "/api/v1/llm/keys"))
            if re.fullmatch(pattern, base):
                self.assertRegex(ticket, pattern)
                for directive in ("client_max_body_size 8m;", "proxy_next_upstream off;",
                                  "proxy_request_buffering off;", "limit_req zone=admin_rate",
                                  "error_page 413 = @video_too_large;"):
                    self.assertIn(directive, body)
        error = text.split("location @video_too_large {", 1)[1].split("\n        }", 1)[0]
        self.assertIn("x-should-retry false always", error)
        self.assertEqual(json.loads(error.split("return 413 '", 1)[1].split("';", 1)[0])["error"]["code"],
                         "input_limit")

    def test_desktop_paths_admit_only_one_exact_maker_and_two_methods(self):
        def admitted(method, path):
            return any(re.fullmatch(operation_pattern(m, p), method + ":/api/v1/llm/desktop/" + path)
                       for m, p in ADMIN_OPERATIONS)
        for method, tail in [("GET", "models"), ("POST", "messages")]:
            self.assertTrue(admitted(method, "a_1-B/v1/" + tail))
            self.assertFalse(admitted("POST" if method == "GET" else "GET", "a/v1/" + tail))
            for maker in ("", "a.b", "a%2Fb", "a/b", "a;b", "a" * 65, ".."):
                self.assertFalse(admitted(method, maker + "/v1/" + tail))
            self.assertFalse(admitted(method, "a/v1/" + tail + "/"))
        self.assertIn("location ^~ /api/v1/llm/keys {", render(configuration()))
        for action in ("enabled", "reset", "configure", "revoke"):
            self.assertIn(("POST", "/api/v1/llm/keys/{keyId}/" + action), ADMIN_OPERATIONS)
        for method, path in (("GET", "groups"), ("POST", "groups/review"), ("POST", "groups")):
            self.assertIn((method, "/api/v1/llm/consumption/" + path), ADMIN_OPERATIONS)
        self.assertNotIn(("POST", "/api/v1/llm/consumption/grants/{userId}"), ADMIN_OPERATIONS)
        self.assertIn(("POST", "/api/v1/llm/supply/definitions/desktop/{modelProvider}"), ADMIN_OPERATIONS)

    def test_only_explicit_batch_activation_is_routed(self):
        path = "/api/v1/batch-checks/configuration:activate"
        rules = [re.compile(operation_pattern(*op)) for op in ADMIN_OPERATIONS]
        def allowed(method, uri):
            return any(rule.fullmatch(method + ":" + uri) for rule in rules)
        self.assertTrue(allowed("POST", path))
        for method in ("GET", "PUT", "DELETE"):
            self.assertFalse(allowed(method, path))
        for suffix in ("/", "/now", "All"):
            self.assertFalse(allowed("POST", path + suffix))

    def test_history_and_price_routes_are_explicit(self):
        for tail in ("usage/statistics", "usage/history", "usage/reconciliation", "usage/storage", "supply/model-reference"):
            path = "/api/v1/llm/" + tail
            self.assertIn(("GET", path), ADMIN_OPERATIONS)
            self.assertEqual(("POST", path) in ADMIN_OPERATIONS, False)
            self.assertNotIn(("DELETE", path), ADMIN_OPERATIONS)

    def test_supply_operations_are_bounded_admin_only_without_replay_or_disk_buffering(self):
        text = render(configuration())
        self.assertIn(("GET", "/api/v1/llm/supply"), ADMIN_OPERATIONS)
        for suffix in ("", "/observe"):
            path = "/api/v1/llm/supply/cooldowns" + suffix
            self.assertIn(("POST", path), ADMIN_OPERATIONS)
            self.assertNotIn(("GET", path), ADMIN_OPERATIONS)
        self.assertIn(("GET", "/api/v1/llm/supply/definitions"), ADMIN_OPERATIONS)
        self.assertIn(("GET", "/api/v1/llm/members/groups"), ADMIN_OPERATIONS)
        self.assertNotIn(("POST", "/api/v1/llm/members/groups"), ADMIN_OPERATIONS)
        for suffix in ("", "/statistics", "/history", "/export"):
            path = "/api/v1/llm/customers" + suffix
            self.assertIn(("GET", path), ADMIN_OPERATIONS)
            self.assertNotIn(("POST", path), ADMIN_OPERATIONS)
        for action in ("name", "access-key", "disable"):
            path = "/api/v1/llm/agents/{id}/" + action
            self.assertNotIn(("POST", path), ADMIN_OPERATIONS)
        self.assertNotIn(("POST", "/api/v1/llm/agents"), ADMIN_OPERATIONS)
        for method in ("GET", "POST"):
            self.assertIn((method, "/api/v1/llm/agents/{id}/offers"), ADMIN_OPERATIONS)
        self.assertIn(("POST", "/api/v1/llm/supply/definitions/channels/review"), ADMIN_OPERATIONS)
        for path in ("definitions/model-providers", "definitions/models", "definitions/channels",
                     "channels/reference", "channels/{id}/link", "channels/{id}/adopt", "channels/{id}/remove"):
            self.assertIn(("POST", "/api/v1/llm/supply/" + path), ADMIN_OPERATIONS)
        for action in ("enable", "disable", "configure", "verify", "retire"):
            self.assertIn(("POST", "/api/v1/llm/supply/instances/{id}/" + action), ADMIN_OPERATIONS)
        location = text.split("location ^~ /api/v1/llm/supply {", 1)[1].split("\n        }", 1)[0]
        for directive in ("client_max_body_size 128k", "client_body_buffer_size 128k",
                          "proxy_request_buffering off", "proxy_next_upstream off", "proxy_buffering off",
                          "proxy_set_header Authorization $admin_access_key"):
            self.assertIn(directive, location)
        self.assertNotIn("$request_body", text)
        self.assertEqual(text.count("location ^~ /api/v1/llm/supply"), 1)

    def test_storage_page_is_an_explicit_admin_page_without_widening_routes(self):
        def admitted(method, path):
            return any(re.fullmatch(pattern, method + ":" + path) for pattern in ADMIN_PAGE_PATTERNS)
        for path in ("/storage/tasks", "/storage/tasks/", "/runtime/projects", "/runtime/projects/"):
            self.assertTrue(admitted("GET", path))
            self.assertTrue(admitted("HEAD", path))
            self.assertFalse(admitted("POST", path))
        for path in ("/storage", "/storage/users", "/storage/tasks/unknown", "/storage/tasks-extra", "/runtime/projects/extra"):
            self.assertFalse(admitted("GET", path))

    CAPACITY_DEFAULTS = {
        "worker_processes": 1,
        "worker_connections": 2048,
        "worker_connection_limit": 100,
        "worker_total_connection_limit": 200,
        "worker_requests_per_second": 10,
        "worker_request_burst": 30,
        "admin_requests_per_second": 30,
        "admin_request_burst": 60,
        "admin_keepalive_requests": 1000,
        "http2_max_concurrent_streams": 128,
    }

    def test_omitted_capacity_fields_keep_existing_defaults(self):
        document = dataclasses.asdict(configuration())
        for name in self.CAPACITY_DEFAULTS:
            del document[name]
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "deployment.json"
            path.write_text(json.dumps(document), encoding="utf-8")
            loaded = Deployment.load(path)
        self.assertEqual(self.CAPACITY_DEFAULTS,
                         {name: getattr(loaded, name) for name in self.CAPACITY_DEFAULTS})
        self.assertEqual(render(configuration()), render(loaded))
        for directive in ("worker_processes 1;", "worker_connections 2048;",
                          "limit_conn worker_credential 100;", "limit_conn worker_total 200;",
                          "zone=worker_rate:1m rate=10r/s;", "zone=admin_rate:1m rate=30r/s;",
                          "zone=worker_rate burst=30 nodelay;", "zone=admin_rate burst=60 nodelay;",
                          "http2_max_concurrent_streams 128;", "keepalive_requests 1000;"):
            self.assertIn(directive, render(loaded))

    def test_custom_capacity_changes_only_the_declared_nginx_capacity_directives(self):
        custom = configuration(worker_processes=8, worker_connections=32768,
                               worker_connection_limit=20000, worker_total_connection_limit=30000,
                               worker_requests_per_second=200, worker_request_burst=1000,
                               admin_requests_per_second=300, admin_request_burst=600,
                               admin_keepalive_requests=100000,
                               http2_max_concurrent_streams=8192)
        expected = render(configuration())
        for original, replacement in (
            ("worker_processes 1;", "worker_processes 8;"),
            ("worker_connections 2048;", "worker_connections 32768;"),
            ("limit_conn worker_credential 100;", "limit_conn worker_credential 20000;"),
            ("limit_conn worker_total 200;", "limit_conn worker_total 30000;"),
            ("zone=worker_rate:1m rate=10r/s;", "zone=worker_rate:1m rate=200r/s;"),
            ("zone=worker_rate burst=30 nodelay;", "zone=worker_rate burst=1000 nodelay;"),
            ("zone=admin_rate:1m rate=30r/s;", "zone=admin_rate:1m rate=300r/s;"),
            ("zone=admin_rate burst=60 nodelay;", "zone=admin_rate burst=600 nodelay;"),
            ("keepalive_requests 1000;", "keepalive_requests 100000;"),
            ("http2_max_concurrent_streams 128;", "http2_max_concurrent_streams 8192;"),
        ):
            expected = expected.replace(original, replacement)
        self.assertEqual(expected, render(custom))

    def test_keepalive_request_policy_is_only_in_the_administrator_tls_server(self):
        text = render(configuration(admin_keepalive_requests=100000))
        admin_start = text.index("server_name staging.xamass.net;")
        admin_end = text.index("server {", admin_start)
        self.assertEqual(1, text.count("keepalive_requests 100000;"))
        self.assertIn("keepalive_requests 100000;", text[admin_start:admin_end])
        self.assertNotIn("keepalive_requests", text[:admin_start])
        self.assertNotIn("keepalive_requests", text[admin_end:])

    def test_http2_uses_shared_tls_listener_options_and_preserves_http1_websocket_upgrades(self):
        text = render(configuration())
        tls_listeners = re.findall(r"^\s*listen [^;]+ ssl[^;]*;", text, re.MULTILINE)
        self.assertEqual(3, len(tls_listeners))
        self.assertTrue(all(" ssl http2" in listener for listener in tls_listeners))
        self.assertNotIn("http2 on;", text)  # Keep the rendered syntax usable by Nginx 1.24.
        self.assertEqual(1, text.count("http2_max_concurrent_streams 128;"))
        self.assertLess(text.index("http2_max_concurrent_streams 128;"), text.index("server {"))
        self.assertIn("proxy_http_version 1.1;", text)
        self.assertIn("proxy_set_header Upgrade $http_upgrade;", text)
        self.assertIn("proxy_set_header Connection upgrade;", text)

    def test_capacity_is_strictly_positive_integer_and_per_credential_fits_total(self):
        for name in self.CAPACITY_DEFAULTS:
            for value in (0, -1, True, False, 1.0, "1", None):
                with self.subTest(name=name, value=value), self.assertRaisesRegex(ValueError, name):
                    configuration(**{name: value})
        with self.assertRaisesRegex(ValueError, "worker_connection_limit.*worker_total_connection_limit"):
            configuration(worker_connection_limit=201)
        self.assertEqual(1, configuration(worker_connection_limit=1,
                                         worker_total_connection_limit=1).worker_connection_limit)

    def test_worker_rlimit_nofile_is_optional_validated_and_rendered_in_main_context(self):
        default_text = render(configuration())
        self.assertNotIn("worker_rlimit_nofile", default_text)
        explicit = render(configuration(worker_connections=32768, worker_rlimit_nofile=65536))
        self.assertIn("worker_processes 1;\nworker_rlimit_nofile 65536;\npid ", explicit)
        for bad in (0, -1, True, False, 1.0, "65536"):
            with self.subTest(bad=bad), self.assertRaisesRegex(ValueError, "worker_rlimit_nofile"):
                configuration(worker_rlimit_nofile=bad)
        with self.assertRaisesRegex(ValueError, "worker_rlimit_nofile.*worker_connections"):
            configuration(worker_connections=4096, worker_rlimit_nofile=2048)

    def test_vite_output_and_current_public_files_are_readable_but_not_writable(self):
        vite = (ROOT / "frontend/vite.config.ts").read_text(encoding="utf-8")
        outputs = re.findall(r'(?:chunkFileNames|entryFileNames|assetFileNames): "([^\"]+)"', vite)
        self.assertEqual(3, len(outputs))
        paths = ["/" + output.replace("[name]", "index").replace("[hash]", "abc123")
                 .replace("[extname]", ".css").replace("[ext]", "css") for output in outputs]
        paths.extend("/" + path.relative_to(ROOT / "frontend/public").as_posix()
                     for path in (ROOT / "frontend/public").rglob("*") if path.is_file())
        for path in paths:
            with self.subTest(path=path):
                self.assertTrue(any(re.fullmatch(pattern, "GET:" + path) for pattern in ADMIN_PAGE_PATTERNS))
                self.assertTrue(any(re.fullmatch(pattern, "HEAD:" + path) for pattern in ADMIN_PAGE_PATTERNS))
                self.assertFalse(any(re.fullmatch(pattern, "POST:" + path) for pattern in ADMIN_PAGE_PATTERNS))

    def test_existing_openapi_is_explicitly_partitioned(self):
        snapshot = json.loads((ROOT / "frontend/public/reference/openapi.json").read_text(encoding="utf-8"))
        actual = {(method.upper(), path) for path, spec in snapshot["paths"].items()
                  for method in spec if method in {"get", "post", "put", "patch", "delete"}}
        excluded = {
            ("POST", "/api/v1/worker-groups/{workerGroupId}/workers:prepare"),
            ("POST", "/api/v1/worker-groups/{workerGroupId}/workers:prepare-batch"),
            ("POST", "/api/v1/worker-delivery/endpoint-managers/{endpointManagerId}/commands:consume"),
            ("POST", "/api/v1/worker-delivery/endpoint-managers/{endpointManagerId}/results:append"),
            ("POST", "/api/v1/worker-delivery/endpoint-managers/{endpointManagerId}/workers/{workerId}/commands:poll"),
            ("POST", "/api/v1/worker-delivery/endpoint-managers/{endpointManagerId}/workers/{workerId}/results"),
        }
        self.assertEqual(actual - excluded, actual & set(ADMIN_OPERATIONS))
        self.assertTrue(excluded.isdisjoint(ADMIN_OPERATIONS))

    def test_admin_grants_do_not_cover_worker_or_internal_lookalikes(self):
        def allowed(method, path):
            return any(re.fullmatch(operation_pattern(m, p), method + ":" + path)
                       for m, p in ADMIN_OPERATIONS)
        self.assertTrue(allowed("POST", "/api/v1/worker-delivery/endpoint-managers/a/direct-calls"))
        library = "/api/v1/llm/supply/definitions/model-library"
        for method, suffix in (("POST", ""), ("POST", "/schema"), ("GET", "/review"),
                               ("GET", "/apply"), ("POST", "/apply/extra")):
            self.assertFalse(allowed(method, library + suffix))
        self.assertTrue(allowed("POST", "/api/v1/tasks/a/items"))
        self.assertFalse(allowed("GET", "/api/v1/tasks/a/items"))
        self.assertFalse(allowed("POST", "/api/v1/tasks/a/items/extra"))
        self.assertFalse(allowed("POST", "/api/v1/worker-groups/a/workers:prepare"))
        self.assertFalse(allowed("POST", "/api/v1/worker-delivery/endpoint-managers/a/results:append"))
        self.assertTrue(allowed("GET", "/api/v1/worker-groups"))
        self.assertTrue(allowed("PUT", "/api/v1/worker-groups/g1"))
        self.assertTrue(allowed("DELETE", "/api/v1/worker-groups/g1"))
        self.assertTrue(allowed("DELETE", "/api/v1/worker-groups/g1/workers/w1"))
        self.assertFalse(allowed("POST", "/api/v1/worker-groups/g1"))
        self.assertTrue(allowed("POST", "/api/v1/projects"))
        self.assertTrue(allowed("PUT", "/api/v1/projects/p1"))
        self.assertTrue(allowed("DELETE", "/api/v1/projects/p1"))
        self.assertFalse(allowed("DELETE", "/api/v1/projects"))
        self.assertFalse(allowed("DELETE", "/api/v1/projects/p1/tasks"))
        self.assertFalse(allowed("PATCH", "/api/v1/projects/p1"))
        self.assertTrue(allowed("GET", "/api/v1/pools"))
        self.assertTrue(allowed("POST", "/api/v1/pools"))
        self.assertTrue(allowed("DELETE", "/api/v1/pools/p1"))
        self.assertFalse(allowed("DELETE", "/api/v1/pools"))
        self.assertFalse(allowed("PUT", "/api/v1/pools/p1"))
        refill = "/api/v1/pools/p1/worker-groups/g1/refill-policy"
        self.assertTrue(allowed("GET", refill))
        self.assertTrue(allowed("PUT", refill))
        self.assertFalse(allowed("POST", refill))
        self.assertFalse(allowed("PUT", refill + "/other"))

    def test_config_refuses_ambiguous_or_injected_values(self):
        bad = (
            {"admin_host": "localhost;return 200"}, {"worker_host": "staging.xamass.net"},
            {"listen_host": "8.8.8.8"}, {"runtime_port": 443}, {"https_port": True},
            {"certificate": "/tmp/x\ninclude evil;"}, {"state_directory": "/tmp/../etc"},
            {"worker_password_file": "relative/workers.htpasswd"},
            {"worker_groups": ()}, {"worker_groups": ("same", "same")},
            {"worker_groups": ("a/.+",)}, {"worker_groups": ("a$host",)},
            {"provider_group": "group-a"}, {"provider_group": "outside/path"},
        )
        for replacement in bad:
            with self.subTest(replacement=replacement), self.assertRaises(ValueError):
                configuration(**replacement)

    def test_render_is_deterministic_and_only_contains_configured_group_prepare_routes(self):
        text = render(configuration())
        self.assertEqual(text, render(configuration(worker_groups=("group-a", "group-b"))))
        self.assertIn('"POST:/api/v1/worker-groups/group-a/workers:prepare" 1;', text)
        self.assertNotIn("worker-groups/.*", text)
        self.assertIn('proxy_set_header Authorization "";', text)
        # The administrator host has no Basic realm; it forwards only a well-formed access key.
        self.assertEqual(1, text.count('auth_basic "'))
        self.assertIn('"~^Bearer xak_[A-Za-z0-9_-]{8,128}$" $http_authorization;', text)
        self.assertIn("proxy_set_header Authorization $admin_access_key;", text)
        admin = text[text.index("server_name localhost;") if "server_name localhost;" in text
                     else text.index("server_name staging.xamass.net;"):]
        admin = admin[:admin.index("server {")]
        self.assertNotIn("auth_basic", admin)
        self.assertIn("proxy_next_upstream off;", text)
        self.assertIn("log_format staging '$time_iso8601 $host $remote_user $request_method $uri $status';", text)

    def test_provider_group_enables_only_its_prepare_and_verified_upgrade(self):
        self.assertNotIn("auth_request /_xa_provider_session", render(configuration()))
        text = render(configuration(provider_group="external-java"))
        for operation in ("prepare", "prepare-batch"):
            self.assertIn(f"location = /api/v1/worker-groups/external-java/workers:{operation} ", text)
        self.assertIn("auth_request /_xa_provider_session;", text)
        self.assertIn("auth_request_set $xa_provider_user $upstream_http_x_xa_provider_user;", text)
        self.assertEqual(1, text.count("proxy_set_header X-XA-Provider-User $xa_provider_user;"))
        self.assertNotIn(("GET", "/api/v1/worker-provider/session"), ADMIN_OPERATIONS)

    def test_cli_rejects_unknown_duplicate_and_missing_fields(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "config.json"
            for document in ('{"x":1}', '{"admin_host":"a","admin_host":"b"}', '{}'):
                path.write_text(document, encoding="utf-8")
                with self.assertRaises(ValueError):
                    Deployment.load(path)

    def test_cli_writes_only_requested_config(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            config = root / "deployment.json"
            config.write_text(json.dumps(dataclasses.asdict(configuration())), encoding="utf-8")
            output = root / "nginx.conf"
            completed = subprocess.run([sys.executable, "-m", "distribution.server.staging_ingress", "render",
                "--config", str(config), "--output", str(output)], cwd=ROOT, capture_output=True, text=True)
            self.assertEqual(0, completed.returncode, completed.stderr)
            self.assertEqual(render(configuration()), output.read_text(encoding="utf-8"))
            self.assertEqual({"deployment.json", "nginx.conf"}, {path.name for path in root.iterdir()})


if __name__ == "__main__":
    unittest.main()
