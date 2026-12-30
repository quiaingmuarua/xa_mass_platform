"""Run the standard ZIP, shared business inputs and packaged ingress in an isolated scope."""
from contextlib import contextmanager, ExitStack
from dataclasses import asdict, replace
import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import socket
import subprocess
import sys
import time

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "distribution/server"))
from test_postgres import TestPostgres
from archives import require
from candidate_host import stop_process, worker_gateway
from preview_runtime import independent_ports
from redis_witness import isolated_redis, RedisWitness

FIXTURE_MODEL = "google/models/gemini-flash-lite-latest"


def create_user(module, run, witness, user, *, supply=False, projects=()):
    # Only the pinned pre-upgrade study starts a V8 process with its old directory.
    role = "operator" if getattr(run, "v8", False) else ("supplier" if supply else "member")
    module.http(run.url, "/api/v1/users", {"userId": user, "displayName": "llm-" + user, "role": role,
                "projectIds": list(projects)})
    if supply:
        available = module.http(run.url, "/api/v1/worker-provider-groups")
        groups = [g for g in ("chat-workers", "llm-host-managers") if g in available]
        require("chat-workers" in groups, "Missing inference Provider group")
        module.http(run.url, f"/api/v1/users/{user}/worker-groups", {"workerGroupIds": groups}, method="PUT")
    key = module.http(run.url, f"/api/v1/users/{user}/access-key", method="POST")["accessKey"]
    witness.add_credentials({user: key})
    return key


def merge_groups(*paths):
    def unique(pairs):
        result = {}
        for key, value in pairs:
            require(key not in result, "Duplicate group configuration key")
            result[key] = value
        return result

    groups = {}
    for path in paths:
        extra = json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=unique)
        require(isinstance(extra, dict) and not groups.keys() & extra.keys(), "Conflicting Worker Groups")
        groups.update(extra)
    return groups


def configure(root, work, admin_key, remote_management=False, high_concurrency=False):
    base = root / "examples/consumer-business"
    llm = root / "examples/xa-llm"
    groups = merge_groups(base / "worker-groups.json", llm / "worker-groups.json")
    require(set(groups) == {"example-workers", "chat-workers"}, "Missing shared business Group")
    if remote_management:
        groups["llm-host-managers"] = {"attributes": {}, "eventCodes": ["extension.worker.llm.host.manage"]}
    inputs = work / "inputs"
    inputs.mkdir()
    (work / "data/batch-checks").mkdir(parents=True)
    shutil.copyfile(base / "batch-checks-configuration.json", inputs / "batch-checks-configuration.json")
    runtime = inputs / "runtime.yaml"
    runtime.write_text((base / "runtime.yaml").read_text(encoding="utf-8").replace(
        "/replace/with/absolute", str(work)), encoding="utf-8")
    overlay = inputs / "llm.yaml"
    shutil.copyfile(llm / "runtime.yaml", overlay)
    # The test directory has one private bootstrap administrator and no development keys.
    roles = [
        dict(id="admin", label="Admin", taskScope="all", projectScope="all", home="/runtime/workers",
             permissions=["platform.use","platform.manage","projects.manage","projects.observe","console.view", "runtime.view", "users.manage", "messages.use",
                          "batch-checks.tasks", "batch-checks.configuration", "chat.use"]),
        dict(id="member", label="Member", taskScope="own", projectScope="assigned", home="/?view=home",
             permissions=["platform.use", "console.view", "messages.use", "chat.use"]),
    ]
    admin = dict(userId="root1", displayName="Fixture administrator", role="admin", allProjects=True, projectIds=[],
                 accessKeySha256=hashlib.sha256(admin_key.encode()).hexdigest())
    users = work / "users.json"
    users.write_text(json.dumps(dict(roles=roles, users=[admin])), encoding="utf-8")
    users.chmod(0o600)
    locations = [runtime, overlay]
    if high_concurrency:
        locations.append(llm / "high-concurrency.yaml")
    return ["--spring.config.additional-location=" + ",".join(p.as_uri() for p in locations),
            "--xa.mass.worker-assembly.group-config-json=" + json.dumps(groups)]


def render_ingress(gate, root, environment, *, pre_pg=False):
    package = root / "examples/staging-ingress"
    deployment = gate.directory / "deployment.json"
    inputs = asdict(gate.config)
    if pre_pg:
        require(inputs.pop("disable_basic") is False, "Legacy renderer requires explicit Basic groups")
    deployment.write_text(json.dumps(inputs), encoding="utf-8")
    gate.configuration.unlink()  # Never fall back to the SDK fixture's initial rendering.
    subprocess.run([sys.executable, "-B", "-m", "staging_ingress", "render", "--config", str(deployment),
                    "--output", str(gate.configuration)], cwd=package, env=environment,
                   capture_output=True, check=True, timeout=20)


class Management:
    def __init__(self, gate, key):
        self.gate = gate
        self.key = key

    def http(self, base, path, body=None, *, method=None, key=None, expected=200):
        require(base == self.gate.admin_url, "Unexpected management origin")
        status, data, _ = self.gate.request("localhost", method or ("GET" if body is None else "POST"), path,
                                            self.key if key is None else key, headers={"Content-Type": "application/json"},
                                            body=None if body is None else json.dumps(body))
        require(status == expected, f"Management request {path} returned HTTP {status}")
        return json.loads(data) if data else None


@contextmanager
def reserve_runtime_ports(config):
    # Keep PG and Redis from selecting a port already written into the rendered ingress.
    with ExitStack() as reserved:
        for port in (config.runtime_port, config.adapter_port):
            sock = reserved.enter_context(socket.socket())
            sock.bind(("127.0.0.1", port))
        yield reserved


def runtime_exit(log_path, code, description):
    # Never copy log messages, command lines or configuration into CI diagnostics.
    with log_path.open("rb") as log:
        log.seek(max(0, log.seek(0, os.SEEK_END) - 65536))
        tail = log.read(65536)
    causes = re.findall(rb"^Caused by: ((?:java|javax|org|com\.xa\.mass|io\.netty)\.[\w.$]{1,180}(?:Exception|Error))(?=[:\s])",
                        tail, re.MULTILINE)
    cause = causes[-1].decode("ascii") if causes else "unknown"
    return ValueError(f"Packaged Runtime exited before {description} (exit={code}, cause={cause})")


class StandardRuntime:
    def __init__(self, process, management, environment, log_path):
        self.process, self.management, self.environment = process, management, environment
        self.log_path = log_path
        self.url = management.gate.admin_url
        self.chat_workers = {}

    def wait_for(self, predicate, seconds, description):
        end = time.monotonic() + seconds
        while time.monotonic() < end:
            code = self.process.poll()
            if code is not None:
                raise runtime_exit(self.log_path, code, description)
            try:
                if predicate():
                    return
            except (FileNotFoundError, ConnectionError):
                pass
            time.sleep(.2)
        raise TimeoutError("Timeout waiting for " + description)

    def ready(self):
        conn = http.client.HTTPConnection("127.0.0.1", self.management.gate.config.runtime_port, timeout=3)
        try:
            conn.request("GET", "/actuator/health/readiness")
            response = conn.getresponse()
            return response.status == 200 and json.loads(response.read())["status"] == "UP"
        finally:
            conn.close()

    def network_connected(self, ids):
        rows = self.observe("/endpoint-managers/runtime-websocket/workers:network-observe", ids)
        return bool(ids) and all(rows.get(i) == "connected" for i in ids)

    def observe(self, path, ids):
        states = {}
        for offset in range(0, len(ids), 100):
            batch = ids[offset:offset + 100]
            rows = self.management.http(self.url, "/api/v1/runtime-view" + path, batch)["statesByWorkerId"]
            require(set(rows) <= set(batch), "Unexpected Worker observation")
            states.update(rows)
        return states

    def workers(self, group, limit=16):
        return self.management.http(self.url, f"/api/v1/runtime-view/worker-groups/{group}/workers:preview", limit)["workers"]

    def check_batch_activation(self):
        # Exercise the exact online activation route through the packaged gateway.
        path = "/api/v1/batch-checks/configuration"
        current = self.management.http(self.url, path)
        fingerprint = current["saved"]["fingerprint"]
        require(current["effective"]["fingerprint"] == fingerprint, "Unexpected pending Batch Checks configuration")
        activated = self.management.http(self.url, path + ":activate", {"expectedFingerprint": fingerprint})
        require(activated["effective"]["fingerprint"] == fingerprint, "Batch Checks activation readback differs")

    def check_businesses(self):
        for project, identity in (("messages", "example-messages"), ("batch-checks", "example-md5-prefix")):
            catalog = self.management.http(self.url, f"/api/v1/{project}/catalog")
            require(identity in json.dumps(catalog), "Missing shared business configuration for " + project)
        for group, projects, pools in (("example-workers", {"messages", "batch-checks"}, {"any", "messaging"}),
                                       ("chat-workers", {"chat"}, {"chat-model-target"})):
            binding = self.management.http(self.url, f"/api/v1/runtime-view/worker-groups/{group}/bindings")
            require({p["projectId"] for p in binding["projects"]} == projects and
                    set(binding["matching"]["pools"]) == pools, "Unexpected shared Group binding for " + group)

    def check_access(self, key, proof):
        gate = self.management.gate
        me = self.management.http(self.url, "/api/v1/me", key=key)
        require(me["userId"] == "consumer" and "chat.use" in me["role"]["permissions"] and "projects.manage" not in me["role"]["permissions"] and
                me["projectIds"] == ["chat"] and not me["workerProvider"], "Unexpected consumer identity")
        self.management.http(self.url, "/api/v1/worker-groups", key=key, expected=403)
        path = "/api/v1/llm/configuration"
        self.management.http(self.url, path, key=key, expected=403)
        require(gate.request("localhost", "GET", path)[0] == 401
                and gate.request("127.0.0.1", "GET", path, key)[0] == 404
                and gate.request("localhost", "POST", path, key, body="{}")[0] == 404,
                "Configuration read escaped its permission or ingress boundary")
        declaration = self.management.http(self.url, path)
        models = self.models
        expected = dict(projectId="chat", workerGroupId="chat-workers", eventCode="extension.worker.chat.turn",
                        defaultModel=models[0][0], poolName="chat-model-target",
                        models=[dict(modelId=model, queryFunction="worker.chat.model", target={"model": [model]},
                                     **(dict(refillCount=count) if self.release422 else
                                        dict(restricted=False, codingOnly=False, allowed=True))) for model, count in models])
        if not self.release422:
            expected.update(candidateCount=self.candidate_count, executionLeaseMillis=self.lease)
            if self.session_limit is not None:
                expected["maxActiveSessions"] = self.session_limit
            if not self.legacy:
                expected.update(maxRequestBytes=self.input_limit, maxInflightInputBytes=self.input_total,
                                providerAffinity=self.provider_affinity)
            for model in expected["models"]:
                name = model["modelId"]
                model["codingOnly"] = name in self.coding
                if name in self.model_providers:
                    model["modelProvider"] = self.model_providers[name]
                if name in self.aliases:
                    model["aliases"] = self.aliases[name]
        if getattr(self, "dynamic", False):
            expected["models"].sort(key=lambda m: m["modelId"])
        require(declaration == expected, "Unexpected XA LLM application declaration")
        catalog = self.management.http(self.url, "/api/v1/llm/catalog", key=key)
        require(catalog["enabled"] and catalog["models"] == [m["modelId"] for m in expected["models"]]
                and catalog["defaultModel"] == models[0][0], "Missing configured model catalog")
        require(gate.request("localhost", "GET", "/api/v1/llm/catalog")[0] == 401 and
                gate.request("127.0.0.1", "GET", "/api/v1/llm/catalog", key)[0] == 404 and
                gate.request("localhost", "POST", "/api/v1/worker-groups/chat-workers/workers:prepare",
                             key, body="{}")[0] == 404, "Ingress did not separate machine and application routes")
        tasks = self.management.http(self.url, "/api/v1/projects/chat/tasks")
        require(not tasks["tasks"] and not tasks["truncated"], "Observing XA LLM created a Task")
        proof.update(sharedIdentity=True, configurationReadOnly=True)


@contextmanager
def standard_runtime(args, work, markers, proof, runtime, *, built_in=None, catalog=None,
                     collect_redis_only=False, qualified=False, usage_baseline=None):
    root, jar, identity = runtime
    proof.update(runtime=identity, serverSha256=identity["serverJarSha256"], stage="configure-runtime")
    admin_key = "xak_" + secrets.token_urlsafe(32)
    basic = ("example", secrets.token_hex(24))
    remote_management = getattr(args, "remote_management", False)
    high_concurrency = getattr(args, "high_concurrency", False)
    settings = configure(root, work, admin_key, remote_management, high_concurrency)
    if getattr(args, "verify_credits", False):
        seed = work / "users.json"
        users = json.loads(seed.read_text(encoding="utf-8"))
        users["roles"][0]["permissions"].extend(["credits.view", "credits.manage"])
        seed.write_text(json.dumps(users), encoding="utf-8")
    if usage_baseline or getattr(args, "import_from", None):
        # The historical binary strictly rejects fields introduced after its release.
        path = work / "users.json"
        seed = json.loads(path.read_text())
        seed["users"][0].pop("allProjects")
        for role in seed["roles"]:
            if role["id"] == "member":
                role["id"] = "operator"
            role["permissions"] = [p for p in role["permissions"] if not p.startswith(("platform.", "projects."))]
        path.write_text(json.dumps(seed))
    if getattr(args, "quota_file", None):
        prefix = "--xa.mass.scenarios.llm.supply-policy."
        settings.extend([prefix + "enabled=true", prefix + "check-interval=1s",
                         prefix + "instances[0].host-key=quota-a", prefix + "instances[0].provider-id=seat",
                         prefix + "instances[0].provider-user-id=provider",
                         prefix + "instances[0].quota-file=" + str(args.quota_file)])
    if getattr(args, "rotate_service", False):
        settings.extend(["--xa.mass.scenarios.llm.task-rotation.enabled=true",
                         "--xa.mass.scenarios.llm.task-rotation.interval=1m",
                         "--xa.mass.task-retention.grace=0s"])
    affinity = getattr(args, "provider_affinity", False)
    coding = getattr(args, "coding", ())
    aliases = getattr(args, "model_aliases", {})
    makers = getattr(args, "model_providers", {})
    extended = getattr(args, "long_context", False)
    qualified = qualified or catalog is not None or bool(getattr(args, "quota_file", None))
    if affinity or remote_management or qualified:
        import yaml
        path = work / "inputs/llm.yaml"
        overlay = yaml.safe_load(path.read_text())
        if qualified:
            mass = overlay["xa"]["mass"]
            if catalog is not None:
                mass["scenarios"]["llm"] = catalog
                settings.append("--xa.mass.kernel-pacer.execution-lease-by-group.chat-workers=60s")
            pool = mass["worker-assembly"]["target-pools"]["pools"]["chat-model-target"]
            if not any(d.get("name") == "apiProvider" for d in pool["dimensions"]):
                pool["dimensions"].append({"name": "apiProvider", "source": "worker",
                                           "property-key": "llm.qualifiedApiProvider", "required": True})
            for feature in ("definitions", "consumption"):
                if getattr(args, "channel_cutover", False) and feature == "consumption":
                    settings.append(f"--xa.mass.scenarios.llm.consumption.directory={work / feature}")
                    continue
                settings.append(f"--xa.mass.scenarios.llm.{feature}.enabled=true")
        if affinity:
            pools = overlay["xa"]["mass"]["worker-assembly"]["target-pools"]["pools"]
            for name, key in (("host", "llm.hostKey"), ("provider", "llm.providerId")):
                pools["chat-model-target"]["dimensions"].append(
                    {"name": name, "source": "worker", "property-key": key, "required": True})
        if remote_management:
            mass = overlay["xa"]["mass"]
            mass["worker-provider"] = {"group-ids": ["chat-workers", "llm-host-managers"]}
            mass["scenarios"]["llm"]["remote-management-enabled"] = True
        if getattr(args, "channel_cutover", False):
            catalog["channel-id"] = "project-rpc-llm-qualified"
            strict_overlay = yaml.safe_dump(overlay)
            catalog.update({"default-model": "a", "models": [dict(id=m) for m in "abcd"]})
            catalog.pop("channel-id")
            mass.pop("worker-provider")
            pool["dimensions"] = [d for d in pool["dimensions"] if d["name"] != "apiProvider"]
            catalog.pop("remote-management-enabled")

        path.write_text(yaml.safe_dump(overlay))
    # The historical coding control uses a 2 MiB request budget.
    input_limit = getattr(args, "input_limit", 2097152 if extended else None)
    if input_limit is not None:
        settings.extend([f"--xa.mass.scenarios.llm.max-request-bytes={input_limit}",
                         "--xa.mass.scenarios.llm.max-inflight-input-bytes=33554432"])
    release422 = identity.get("version") == "4.22.0"
    models = getattr(args, "model_targets", None)
    reference = [("qwen3-0.6b", 2), ("qwen3-1.7b", 1)]
    lease = 5000 if models is None else 60000
    if models is None:
        models = reference
    elif qualified:
        settings.append("--xa.mass.kernel-pacer.execution-lease-by-group.chat-workers=60s")
    else:
        settings.extend(["--xa.mass.scenarios.llm.default-model=" + models[0][0],
                         "--xa.mass.kernel-pacer.execution-lease-by-group.chat-workers=60s"])
        for i, (model, count) in enumerate(models):
            settings.append(f"--xa.mass.scenarios.llm.models[{i}].id={model}")
            for j, alias in enumerate(aliases.get(model, ())):
                settings.append(f"--xa.mass.scenarios.llm.models[{i}].aliases[{j}]={alias}")
            if model in makers:
                settings.append(f"--xa.mass.scenarios.llm.models[{i}].model-provider={makers[model]}")
            if model in coding:
                settings.append(f"--xa.mass.scenarios.llm.models[{i}].coding-only=true")
            if release422:  # Pinned, historical coding workload only.
                settings.append(f"--xa.mass.scenarios.llm.models[{i}].refill-count={count}")
    env = {k: os.environ[k] for k in ("PATH", "JAVA_HOME", "LANG", "HOME") if k in os.environ}
    gate = worker_gateway(work, independent_ports(), args.gateway_fixture, trusted_group="example-workers",
                          trusted_credentials=(basic,))
    if high_concurrency:
        limits = json.loads((root / "examples/xa-llm/high-concurrency.ingress.json").read_text())
        gate.config = replace(gate.config, **limits)
    experiment = getattr(args, "capacity_experiment", None)
    budget = getattr(experiment, "budget", None)
    scale = getattr(experiment, "scale", None)
    if scale:
        settings.extend([f"--xa.mass.scenarios.llm.max-active-sessions={scale['sessions']}",
                         f"--server.tomcat.threads.max={scale['tomcat']}",
                         f"--spring.threads.virtual.enabled={str(scale.get('virtualThreads', False)).lower()}",
                         f"--xa.mass.kernel-pacer.assignment-batch-limit={scale['batch']}"])
    if budget:
        settings.extend([f"--xa.mass.scenarios.llm.max-queued-output-bytes={scale['outputBytes']}",
                         "--xa.mass.scenarios.llm.usage-enabled=true"])
    if experiment:
        gate.config = replace(gate.config, **experiment.ingress)
        if getattr(args, "managed", False):
            # Only this disposable capacity fixture calls synthetic HTTP origins on loopback.
            settings.append("--xa.mass.scenarios.llm.managed-supply.upstream-access=private")
    if remote_management:
        gate.config = replace(gate.config, provider_group=None,
                              provider_groups=("chat-workers", "llm-host-managers"))
    if getattr(args, "channel_cutover", False):
        strict_gateway = gate.config
        gate.config = replace(gate.config, provider_groups=(), worker_groups=("chat-workers", "example-workers"))
    previous_package = getattr(args,"previous_package",None)
    if previous_package and getattr(args, "import_from", None):
        # The pre-PostgreSQL source parses its own Batch Checks seed before it can
        # produce any historical Usage. Newer USD settings are unknown to that binary.
        shutil.copyfile(previous_package / "examples/consumer-business/batch-checks-configuration.json",
                        work / "inputs/batch-checks-configuration.json")
    render_ingress(gate, args.prior_runtime[0] if getattr(args, "channel_cutover", False) else previous_package or root,
                   env, pre_pg=bool(previous_package))
    candidates = getattr(experiment, "candidates", None)
    if candidates is not None:
        settings.append(f"--xa.mass.scenarios.llm.candidate-count={candidates}")
        # Append observations only to this private, already rendered ingress.
        config = gate.configuration.read_text()
        anchor = "log_format staging "
        require(config.count(anchor) == 1, "Unrecognized experiment logging configuration")
        experiment.access = work / "probe.log"
        correlation = " $upstream_http_x_xa_message_id $upstream_http_x_xa_worker_id" if getattr(experiment, "budget", None) else ""
        extra = (f"log_format probe '$http_x_xa_probe $status $upstream_status $limit_req_status{correlation}';\n"
                 f"    access_log {experiment.access} probe;\n    ")
        gate.configuration.write_text(config.replace(anchor, extra + anchor))
    scope = "test_llm_" + secrets.token_hex(10)
    with (gate, reserve_runtime_ports(gate.config) as reserved,
          isolated_redis(work, getattr(args, "redis_image", "redis:7.4.10"), budget=budget) as (redis, url),
          TestPostgres() as pg):
        with RedisWitness(redis, dict(markers, administrator=admin_key, trusted=basic[1]), proof["redis"],
                          collect_only=collect_redis_only) as witness:
            if experiment:
                experiment.witness = witness
            flags = experiment.runtime_flags if experiment else ["-XX:ActiveProcessorCount=2", "-Xmx768m"]
            official = getattr(args, "official_quota", False)
            magpie = getattr(args, "magpie", False)
            managed = official or magpie or getattr(args, "managed", False)
            public_video = getattr(args, "public_video", False)
            if (built_in or managed) and not public_video:
                trust = work / "origins.p12"
                subprocess.run(["keytool", "-importcert", "-noprompt", "-alias", "fixture", "-file", gate.ca_file,
                                "-keystore", trust, "-storepass", "changeit"], check=True, capture_output=True)
                flags = [*flags, f"-Djavax.net.ssl.trustStore={trust}", "-Djavax.net.ssl.trustStorePassword=changeit"]
            if getattr(args, "identity_fixture", None):
                args.identity_fixture.configure(flags, settings, trust, gate.admin_url)
            if built_in:
                settings.append("--xa.mass.scenarios.llm.built-in-host-file=" + str(built_in(gate)))
            if official:
                settings.extend(["--xa.mass.scenarios.llm.supply-policy.enabled=true",
                                 "--xa.mass.scenarios.llm.supply-policy.official-enabled=true"])
            if getattr(args, "magpie_origin", None):
                settings.extend(["--xa.mass.scenarios.llm.supply-policy.enabled=true",
                                 "--xa.mass.scenarios.llm.supply-policy.magpie-origins[0]=" + args.magpie_origin])
            if managed:
                flags = [*flags, f"-Djdk.net.hosts.file={work / 'hosts'}"]
                if not built_in:
                    settings.extend(["--xa.mass.scenarios.llm.managed-supply.enabled=true",
                                     "--xa.mass.scenarios.llm.managed-supply.host-key=" + getattr(args, "managed_host_key", "quota-local"),
                                     f"--xa.mass.scenarios.llm.encryption.key-file={work / 'master.key'}"])
            frontend_dist = getattr(args, "frontend_dist", None)
            static_dir = Path(frontend_dist).resolve() if frontend_dist else (root / "frontend/dist")
            if frontend_dist:
                require((static_dir / "llm/index.html").is_file(),
                        f"Missing built XA LLM entry under {static_dir}; run pnpm run build:lab first")
            command = ["java", *flags, "-jar", str(usage_baseline or jar),
                       "--spring.profiles.active=consumer", *settings, "--server.address=127.0.0.1",
                       f"--xa.mass.ingress.portal-origin={gate.admin_url}",
                       f"--server.port={gate.config.runtime_port}",
                       "--spring.web.resources.static-locations=" + static_dir.as_uri() + "/"]
            if frontend_dist:
                command.append("--spring.web.resources.cache.period=0")
            if budget:
                command = budget.runtime_command(command)
                budget.verify("nginx", gate.process.pid)
            server_env = dict(env, XA_MASS_REDIS_URL=url, XA_MASS_REDIS_SCOPE=scope,
                              XA_MASS_ADAPTER_PORT=str(gate.config.adapter_port), XA_LLM_WORKER_WSS=gate.websocket_url)
            key_file = work / "master.key"
            key_file.write_bytes(secrets.token_bytes(32))
            key_file.chmod(0o600)
            cutover = None
            if getattr(args, "import_from", None):
                from postgres_cutover import Cutover
                cutover = Cutover(args.import_from, args.importer, work, getattr(args,"managed_host_key","quota-local"),
                                  scope, pg, {**env, "XA_MASS_REDIS_URL": url}, getattr(args,"v429",False))
            else:
                subprocess.run(["java", "-jar", str(usage_baseline or jar), "db", "init", str(work / "users.json"),
                                str(work / "inputs/batch-checks-configuration.json")], check=True, cwd=work,
                               timeout=60, env={**env, **pg.environment(scope, "migrator")})
            server_env.update(pg.environment(scope))
            proof["stage"] = "consumer-start"
            with (work / "server.log").open("wb") as log:
                def start_runtime():
                    launch = cutover.before(command,jar) if cutover and not cutover.complete else command
                    if getattr(args, "channel_cutover", False) and gate.config != strict_gateway:
                        prior_root, prior_jar, _ = args.prior_runtime
                        launch = [str(prior_jar) if part == str(jar) else part.replace(root.as_uri(), prior_root.as_uri())
                                  for part in command]
                    return subprocess.Popen(launch, cwd=work, env=server_env, stdout=log, stderr=subprocess.STDOUT)
                managed_units = ExitStack()
                reserved.close()
                process = start_runtime()
                prior_ca = os.environ.get("SSL_CERT_FILE")
                try:
                    os.environ["SSL_CERT_FILE"] = str(gate.ca_file)
                    api = Management(gate, admin_key)
                    run = StandardRuntime(process, api, env, work / "server.log")
                    run.postgres = pg
                    run.v8 = bool(usage_baseline)
                    if managed:
                        def restart(*, upgrade_usage=False):
                            nonlocal process
                            stop_process(process)
                            if upgrade_usage:
                                require(usage_baseline and str(usage_baseline) in command, "Missing V8 baseline")
                                subprocess.run(["java", "-jar", str(jar), "db", "migrate"], cwd=work,
                                               env={**env, **pg.environment(scope, "migrator"), "XA_MASS_REDIS_URL": url}, check=True, timeout=90)
                                run.v8 = False
                                command[command.index(str(usage_baseline))] = str(jar)
                            if cutover and not cutover.complete:
                                if getattr(args,"deploy_import",False):
                                    from deployment_proof import takeover
                                    def activate(manifest,confirmation):
                                        nonlocal process
                                        process = run.process = takeover(managed_units,root,pg,scope,url,gate,
                                            admin_key,key_file,cutover.host,manifest,confirmation)
                                    cutover.migrate(activate)
                                    return
                                cutover.migrate()
                                if previous_package:
                                    gate.stop()
                                    render_ingress(gate, root, env)
                                    gate.start()
                            run.process = process = start_runtime()
                            run.wait_for(run.ready, 90, "restored supply")
                            if previous_package and cutover and cutover.complete:
                                status, page, _ = gate.request("localhost","GET","/llm/invite")
                                require(status == 200 and page == llm, "Missing target invitation page")
                        run.restart = restart
                    if getattr(args, "channel_cutover", False):
                        # Reuse the same ports, identities, Redis scope and files on cutover and rollback.
                        old_gateway, old_overlay, overlay_file = gate.config, path.read_text(), path
                        def switch_mode(strict):
                            stop_process(run.process)
                            gate.stop()
                            if not strict:
                                for name in ("managed", "consumption", "definitions"):
                                    current = work / name
                                    if current.exists():
                                        current.rename(work / (name + ".strict"))
                                    if (work / (name + ".original")).exists():
                                        (work / (name + ".original")).rename(current)
                            elif gate.config == old_gateway:
                                import shutil
                                for name in ("managed", "consumption", "definitions"):
                                    if (work / name).exists():
                                        shutil.copytree(work / name, work / (name + ".original"))
                            gate.config = strict_gateway if strict else old_gateway
                            render_ingress(gate, root if strict else args.prior_runtime[0], env)
                            tree = yaml.safe_load(strict_overlay if strict else old_overlay)
                            tree["xa"]["mass"]["scenarios"]["llm"]["consumption"] = {"enabled": strict}
                            overlay_file.write_text(yaml.safe_dump(tree))
                            gate.start()
                            restart()
                        run.switch_mode = switch_mode
                    run.candidate_count = candidates if candidates is not None else 32
                    # The pinned 4.23 release used by the original capacity and coding studies predates this field.
                    legacy = identity["gitCommit"] == "e0f09222af8ee998baaaf34373a915bb8558ce5a"
                    run.session_limit = scale["sessions"] if scale else (2048 if high_concurrency else None if legacy else 64)
                    run.legacy, run.provider_affinity, run.coding = legacy, affinity, coding
                    run.input_limit, run.input_total = input_limit or 4194304, 33554432
                    run.dynamic = qualified
                    run.models = models
                    run.aliases, run.model_providers = aliases, makers
                    run.release422, run.lease = release422, lease
                    run.wait_for(run.ready, 90, "consumer readiness")
                    if budget:
                        budget.verify("runtime", process.pid)
                    proof["stage"] = "initial-supply"
                    active_root = args.prior_runtime[0] if getattr(args, "channel_cutover", False) else root
                    active_dist = static_dir if frontend_dist else (active_root / "frontend/dist")
                    index = (active_dist / "index.html").read_bytes()
                    site = active_dist / "llm/index.html"
                    llm = site.read_bytes() if site.exists() else index
                    if site.exists():
                        require(llm != index and b"XA LLM" in llm, "Missing independent entry")
                    deep = ("/llm/login", "/llm/invite", "/llm/playground", "/llm/guide", "/llm/members", "/llm/providers",
                            "/llm/usage", "/llm/configuration", "/llm/scheduling") if site.exists() else ()
                    if previous_package and cutover is not None and site.exists():
                        # This source predates invitations. The target rechecks the new entry after switching.
                        require(gate.request("localhost","GET","/llm/invite")[0] == 404, "Old ingress admitted invitations")
                        deep = tuple(p for p in deep if p != "/llm/invite")
                    for path in ("/llm", "/llm/", "/llm?view=configuration", "/llm?view=scheduling",
                                 "/llm?view=chat", "/chat", "/chat/", *deep):
                        status, page, _ = gate.request("localhost", "GET", path)
                        require(status == 200 and page == llm, "Missing packaged XA LLM page")
                    require(gate.request("localhost", "GET", "/llm/unknown")[0] == 404
                            and gate.request("127.0.0.1", "GET", "/llm")[0] == 404,
                            "Unexpected XA LLM page exposure")
                    run.check_businesses()
                    # An old gateway or migration source may predate online activation.
                    if active_root == root and cutover is None and not run.v8 and not legacy:
                        run.check_batch_activation()
                    if not built_in:
                        require(not run.workers("chat-workers"), "Unexpected managed model Worker")
                        proof["zeroWorkers"] = True
                    proof["frontendSha256"] = hashlib.sha256(index).hexdigest()
                    yield api, run, witness, gate, basic
                    require(process.poll() is None, "Runtime exited before cleanup")
                finally:
                    if prior_ca is None:
                        os.environ.pop("SSL_CERT_FILE", None)
                    else:
                        os.environ["SSL_CERT_FILE"] = prior_ca
                    managed_units.close()
                    stop_process(process)
                    cursor = 0
                    while True:
                        cursor, keys = redis.scan(cursor, match=f"xa_mass:{scope}:*", count=500)
                        if keys:
                            redis.unlink(*keys)
                        if cursor == 0:
                            break
                if budget:
                    experiment.check_shutdown(pg)
        require(redis.dbsize() == 0, "Private Runtime Redis retained data")
