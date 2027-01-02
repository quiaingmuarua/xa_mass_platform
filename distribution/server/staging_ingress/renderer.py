"""Render a complete Nginx configuration; never launch or modify a deployment."""

from __future__ import annotations

from dataclasses import dataclass, fields
import json
from pathlib import Path
import re


# Current Server/Scenario operations. These are method/path allowlists, not prefix grants.
ADMIN_OPERATIONS = (
    ("GET", "/api/v1/auth/providers"), ("GET", "/api/v1/auth/session"),
    ("POST", "/api/v1/auth/{provider}/start"), ("GET", "/api/v1/auth/{provider}/callback"),
    ("POST", "/api/v1/auth/logout"), ("POST", "/api/v1/auth/logout-all"),
    ("GET", "/api/v1/me/identities"), ("POST", "/api/v1/me/identities/{provider}/confirm"),
    ("DELETE", "/api/v1/me/identities/{provider}"), ("POST", "/api/v1/users/{userId}/enabled"),
    ("GET", "/api/v1/llm/invitations"), ("POST", "/api/v1/llm/invitations"),
    ("POST", "/api/v1/llm/invitations/enabled"), ("POST", "/api/v1/llm/invitations/rotate"),
    ("POST", "/api/v1/projects/chat/invitations/preview"),
    ("POST", "/api/v1/projects/chat/invitations/activate"),
    ("POST", "/api/v1/projects/chat/invitations/status"),
    ("POST", "/api/v1/projects/{projectId}/enrollments/request"),
    ("GET", "/api/v1/projects/{projectId}/enrollments/availability"),
    ("POST", "/api/v1/projects/{projectId}/enrollments/status"),
    ("POST", "/api/v1/projects/{projectId}/enrollments/claim"),
    ("GET", "/api/v1/projects/{projectId}/enrollments/offers"),
    ("POST", "/api/v1/projects/{projectId}/enrollments/confirm"),
    ("GET", "/api/v1/me/worker-groups/{workerGroupId}"),
    ("GET", "/api/v1/llm/agents/{id}/offers"), ("POST", "/api/v1/llm/agents/{id}/offers"),
    ("GET", "/api/v1/projects"), ("POST", "/api/v1/projects"),
    ("GET", "/api/v1/projects/{projectId}"), ("PUT", "/api/v1/projects/{projectId}"),
    ("DELETE", "/api/v1/projects/{projectId}"),
    ("GET", "/api/v1/projects/{projectId}/worker-groups"),
    ("GET", "/api/v1/projects/{projectId}/tasks"),
    ("GET", "/api/v1/projects/{projectId}/tasks/{taskId}"),
    ("POST", "/api/v1/projects/{projectId}/tasks:stats"),
    ("GET", "/api/v1/pools"), ("POST", "/api/v1/pools"),
    ("DELETE", "/api/v1/pools/{poolName}"),
    ("GET", "/api/v1/pools/{poolName}/worker-groups/{workerGroupId}/refill-policy"),
    ("PUT", "/api/v1/pools/{poolName}/worker-groups/{workerGroupId}/refill-policy"),
    ("GET", "/api/v1/me"),
    ("GET", "/api/v1/users"), ("POST", "/api/v1/users"),
    ("GET", "/api/v1/worker-provider-groups"), ("PUT", "/api/v1/users/{userId}/worker-groups"),
    ("PUT", "/api/v1/users/{userId}"), ("GET", "/api/v1/roles"), ("POST", "/api/v1/roles"),
    ("POST", "/api/v1/users/{userId}/access-key"), ("DELETE", "/api/v1/users/{userId}/access-key"),
    ("GET", "/api/v1/credits/reconciliation"),
    ("GET", "/api/v1/credits/reconciliation/{userId}"),
    ("GET", "/api/v1/credits/reconciliation/{userId}/receipts"),
    ("GET", "/api/v1/credits/accounts/{userId}"),
    ("GET", "/api/v1/credits/accounts/{userId}/adjustments"),
    ("POST", "/api/v1/credits/accounts/{userId}/adjustments"),
    ("GET", "/api/v1/credits/accounts/{userId}/adjustments/{requestId}"),
    ("GET", "/api/v1/llm/credits"),
    ("POST", "/api/v1/tasks"),
    ("POST", "/api/v1/tasks/rpc"),
    *(("POST", "/api/v1/tasks/{taskId}/" + operation) for operation in (
        "approve", "close", "directory:ensure", "items", "items:call",
        "items:states", "results:load", "results:take", "results:export", "retention:run")),
    ("GET", "/api/v1/tasks/{taskId}/results:preview"),
    ("GET", "/api/v1/storage/tasks"),
    ("GET", "/api/v1/storage/tasks/{historyId}"),
    ("GET", "/api/v1/storage/tasks/{historyId}/items"),
    ("GET", "/api/v1/storage/tasks/{historyId}/results"),
    ("POST", "/api/v1/storage/tasks/{historyId}/results:export"),
    ("GET", "/api/v1/storage/batch-checks/tasks/{historyId}/results"),
    ("POST", "/api/v1/storage/batch-checks/tasks/{historyId}/results:export"),
    ("GET", "/api/v1/storage/messages/tasks/{historyId}/results"),
    ("POST", "/api/v1/runtime-view/tasks:preview"),
    ("POST", "/api/v1/runtime-view/worker-groups:batch-get"),
    ("POST", "/api/v1/runtime-view/worker-groups:preview"),
    ("GET", "/api/v1/runtime-view/worker-groups/bindings"),
    ("GET", "/api/v1/runtime-view/worker-groups/{workerGroupId}/bindings"),
    ("GET", "/api/v1/runtime-view/worker-pools/summary"),
    ("POST", "/api/v1/runtime-view/worker-groups/{workerGroupId}/pools:observe"),
    ("POST", "/api/v1/runtime-view/worker-groups/{workerGroupId}/workers:preview"),
    ("POST", "/api/v1/runtime-view/worker-groups/{workerGroupId}/workers:scheduling-observe"),
    ("POST", "/api/v1/runtime-view/endpoint-managers/{endpointManagerId}/workers:network-observe"),
    ("GET", "/api/v1/worker-groups"),
    ("POST", "/api/v1/worker-groups/{workerGroupId}:register"),
    ("PUT", "/api/v1/worker-groups/{workerGroupId}"),
    ("DELETE", "/api/v1/worker-groups/{workerGroupId}"),
    ("DELETE", "/api/v1/worker-groups/{workerGroupId}/workers/{workerId}"),
    ("PATCH", "/api/v1/worker-groups/{workerGroupId}/workers/{workerId}/platform-properties"),
    ("POST", "/api/v1/worker-groups/{workerGroupId}/workers/{workerId}:pause-scheduling"),
    ("POST", "/api/v1/worker-groups/{workerGroupId}/workers/{workerId}:resume-scheduling"),
    ("GET", "/api/v1/worker-groups/{workerGroupId}/workers/{workerId}/connection-control"),
    ("PUT", "/api/v1/worker-groups/{workerGroupId}/workers/{workerId}/connection-control"),
    ("POST", "/api/v1/worker-delivery/endpoint-managers/{endpointManagerId}/direct-calls"),
    ("GET", "/api/v1/messages/catalog"), ("POST", "/api/v1/messages/tasks"),
    ("POST", "/api/v1/messages/tasks/{taskId}/recipients:import"),
    ("GET", "/api/v1/messages/tasks/{taskId}/results"),
    ("GET", "/api/v1/llm/ark/v3/contents/generations/tasks"),
    ("POST", "/api/v1/llm/ark/v3/contents/generations/tasks"),
    ("GET", "/api/v1/llm/ark/v3/contents/generations/tasks/{id}"),
    ("DELETE", "/api/v1/llm/ark/v3/contents/generations/tasks/{id}"),
    ("GET", "/api/v1/llm/usage/videos"),
    ("GET", "/api/v1/llm/usage/videos/prices"),
    ("POST", "/api/v1/llm/usage/videos/quote"),
    ("GET", "/api/v1/llm/usage/videos/{id}"),
    ("POST", "/api/v1/llm/usage/videos/{id}/recheck"),
    ("POST", "/api/v1/llm/usage/videos/{id}/waive"),
    ("GET", "/api/v1/llm/usage/videos/{id}/media"),
    ("POST", "/api/v1/llm/v1/messages"),
    ("POST", "/api/v1/llm/v1/responses"),
    ("POST", "/api/v1/llm/desktop/{modelProvider}/v1/messages"),
    ("GET", "/api/v1/llm/desktop/{modelProvider}/v1/models"),
    ("POST", "/api/v1/llm/keys/{keyId}/revoke"),
    ("POST", "/api/v1/llm/keys/{keyId}/reset"),
    ("POST", "/api/v1/llm/keys/{keyId}/enabled"),
    ("POST", "/api/v1/llm/supply/definitions/desktop/{modelProvider}"),
    ("POST", "/api/v1/llm/members"),
    ("GET", "/api/v1/llm/members/groups"),
    ("GET", "/api/v1/llm/agents"),
    ("GET", "/api/v1/llm/agents/statistics"),
    ("GET", "/api/v1/llm/customers"),
    ("GET", "/api/v1/llm/customers/statistics"),
    ("GET", "/api/v1/llm/customers/history"),
    ("GET", "/api/v1/llm/customers/export"),
    ("GET", "/api/v1/llm/keys"), ("POST", "/api/v1/llm/keys"),
    ("POST", "/api/v1/llm/keys/{keyId}/configure"),
    ("GET", "/api/v1/llm/consumption"),
    ("GET", "/api/v1/llm/consumption/groups"),
    ("GET", "/api/v1/llm/consumption/groups/options"),
    ("POST", "/api/v1/llm/consumption/groups/review"),
    ("POST", "/api/v1/llm/consumption/groups"),
    ("GET", "/api/v1/llm/supply/approvals"),
    ("POST", "/api/v1/llm/supply/approvals"),
    ("POST", "/api/v1/llm/supply/approvals/remove"),
    ("POST", "/api/v1/llm/playground/messages"),
    ("POST", "/api/v1/llm/supply/cooldowns/observe"),
    ("POST", "/api/v1/llm/supply/cooldowns"),
    ("GET", "/api/v1/llm/supply/hosts"),
    ("POST", "/api/v1/llm/supply/hosts/observe"),
    ("POST", "/api/v1/llm/supply/hosts/instances"),
    ("GET", "/api/v1/llm/supply"),
    ("GET", "/api/v1/llm/supply/definitions"),
    ("GET", "/api/v1/llm/supply/definitions/model-library"),
    ("GET", "/api/v1/llm/supply/definitions/model-library/schema"),
    ("POST", "/api/v1/llm/supply/definitions/model-library/review"),
    ("POST", "/api/v1/llm/supply/definitions/model-library/apply"),
    ("POST", "/api/v1/llm/supply/definitions/model-providers"),
    ("POST", "/api/v1/llm/supply/definitions/models"),
    ("POST", "/api/v1/llm/supply/definitions/channels"),
    ("POST", "/api/v1/llm/supply/definitions/channels/review"),
    ("POST", "/api/v1/llm/supply/magpie/discover"),
    ("POST", "/api/v1/llm/supply/channels/reference"),
    ("POST", "/api/v1/llm/supply/channels/{id}/link"),
    ("POST", "/api/v1/llm/supply/channels/{id}/adopt"),
    ("POST", "/api/v1/llm/supply/channels/{id}/remove"),
    ("POST", "/api/v1/llm/supply/channels"),
    ("POST", "/api/v1/llm/supply/instances"),
    ("POST", "/api/v1/llm/supply/instances/{id}/verify"),
    ("POST", "/api/v1/llm/supply/instances/{id}/enable"),
    ("POST", "/api/v1/llm/supply/instances/{id}/disable"),
    ("POST", "/api/v1/llm/supply/instances/{id}/configure"),
    ("POST", "/api/v1/llm/supply/instances/{id}/retire"),
    ("GET", "/api/v1/llm/usage"),
    ("GET", "/api/v1/llm/usage/history"),
    ("GET", "/api/v1/llm/usage/reconciliation"),
    ("GET", "/api/v1/llm/usage/statistics"),
    ("GET", "/api/v1/llm/usage/storage"),
    ("GET", "/api/v1/llm/supply/model-reference"),
    ("GET", "/api/v1/llm/v1/models"),
    ("GET", "/api/v1/llm/catalog"), ("GET", "/api/v1/llm/configuration"),
    ("GET", "/api/v1/batch-checks/catalog"), ("GET", "/api/v1/batch-checks/configuration"),
    ("PUT", "/api/v1/batch-checks/configuration"), ("POST", "/api/v1/batch-checks/configuration:activate"),
    ("POST", "/api/v1/batch-checks/tasks"),
    ("GET", "/api/v1/batch-checks/tasks/{taskId}/credits"),
    ("GET", "/api/v1/batch-checks/tasks/{taskId}/results"),
    ("POST", "/api/v1/batch-checks/tasks/{taskId}/seeds:import"),
    ("POST", "/api/v1/batch-checks/tasks/{taskId}/results:export"),
)

_MAKER = "[a-zA-Z0-9_-]{1,64}"
_SEGMENT = "[A-Za-z0-9_.:-]+"
ADMIN_PAGE_PATTERNS = (
    r"^(GET|HEAD):/(?:index\.html)?$",
    r"^(GET|HEAD):/(?:runtime/(?:projects|workers|tasks)|storage/tasks|api-reference|reference/error-codes)/?$",
    rf"^(GET|HEAD):/(?:llm|chat|messages(?:/tasks/{_SEGMENT})?|batch-checks(?:/tasks/{_SEGMENT})?)/?$",
    r"^(GET|HEAD):/llm/(?:login|invite|playground|usage|guide|keys|members|agents|customers|providers|scheduling|configuration)$",
    # Vite emits static/js, static/css and static/<extension>; VitePress owns docs/assets.
    r"^(GET|HEAD):/(?:static|assets|docs|reference)/[A-Za-z0-9_./-]*$",
    r"^(GET|HEAD):/(?:favicon\.ico|favicon\.svg|logo\.svg|robots\.txt)$",
    r"^(GET|HEAD):/(?:docs|scalar)/?$",
)
_HOST = re.compile(r"(?=.{1,253}\Z)[a-z0-9](?:[a-z0-9.-]*[a-z0-9])?\Z")
_GROUP = re.compile(r"[A-Za-z0-9_-][A-Za-z0-9_.-]{0,127}\Z")
_PATH = re.compile(r"/[A-Za-z0-9_./-]+\Z")


def operation_pattern(method: str, path: str) -> str:
    parts = re.split(r"(\{[^}]+\})", path)
    return "^" + method + ":" + "".join(
        "(?:github|google)" if part == "{provider}" else _MAKER if part == "{modelProvider}" else _SEGMENT if part.startswith("{") else re.escape(part)
        for part in parts
    ) + "$"


def _map_regex(pattern: str, *, ignore_case: bool = False) -> str:
    # Quote the whole map key (including ~); semicolons inside regexes must not
    # become config delimiters. Nginx unescapes double backslashes once.
    key = ("~*" if ignore_case else "~") + pattern
    return '        "' + key.replace("\\", "\\\\").replace('"', '\\"') + '" 1;'


@dataclass(frozen=True)
class Deployment:
    certificate: str
    certificate_key: str
    worker_password_file: str
    acme_root: str
    state_directory: str
    worker_groups: tuple[str, ...]
    admin_host: str = "staging.xamass.net"
    worker_host: str = "workers-staging.xamass.net"
    listen_host: str = "0.0.0.0"
    http_port: int = 80
    https_port: int = 443
    runtime_port: int = 18182
    adapter_port: int = 18183
    worker_processes: int = 1
    worker_connections: int = 2048
    worker_rlimit_nofile: int | None = None
    worker_connection_limit: int = 100
    worker_total_connection_limit: int = 200
    worker_requests_per_second: int = 10
    worker_request_burst: int = 30
    admin_requests_per_second: int = 30
    admin_request_burst: int = 60
    admin_keepalive_requests: int = 1000
    http2_max_concurrent_streams: int = 128
    provider_group: str | None = None
    provider_groups: tuple[str, ...] = ()
    disable_basic: bool = False

    def __post_init__(self) -> None:
        for name in ("admin_host", "worker_host"):
            value = getattr(self, name)
            if not isinstance(value, str) or not _HOST.fullmatch(value) or ".." in value:
                raise ValueError(f"{name} must be a lowercase ASCII hostname or IPv4 address")
        if self.admin_host == self.worker_host:
            raise ValueError("admin_host and worker_host must differ")
        if self.listen_host not in ("0.0.0.0", "127.0.0.1"):
            raise ValueError("listen_host must be 0.0.0.0 or 127.0.0.1")
        ports = [getattr(self, name) for name in ("http_port", "https_port", "runtime_port", "adapter_port")]
        if any(type(port) is not int or not 1 <= port <= 65535 for port in ports) or len(set(ports)) != 4:
            raise ValueError("the four ports must be distinct integers in 1..65535")
        for name in ("worker_processes", "worker_connections", "worker_connection_limit",
                     "worker_total_connection_limit", "worker_requests_per_second", "worker_request_burst",
                     "admin_requests_per_second", "admin_request_burst", "admin_keepalive_requests",
                     "http2_max_concurrent_streams"):
            value = getattr(self, name)
            if type(value) is not int or value <= 0:
                raise ValueError(f"{name} must be a positive integer")
        if self.worker_rlimit_nofile is not None:
            if type(self.worker_rlimit_nofile) is not int or self.worker_rlimit_nofile <= 0:
                raise ValueError("worker_rlimit_nofile must be a positive integer")
            if self.worker_rlimit_nofile < self.worker_connections:
                raise ValueError("worker_rlimit_nofile must not be less than worker_connections")
        if self.worker_connection_limit > self.worker_total_connection_limit:
            raise ValueError("worker_connection_limit must not exceed worker_total_connection_limit")
        for name in ("certificate", "certificate_key", "worker_password_file", "acme_root", "state_directory"):
            value = getattr(self, name)
            if not isinstance(value, str) or not _PATH.fullmatch(value) or ".." in value.split("/"):
                raise ValueError(f"{name} must be an absolute POSIX path using letters, digits, _, -, . and /")
        if type(self.disable_basic) is not bool or self.disable_basic and self.worker_groups:
            raise ValueError("Disabling Basic requires an empty Basic Group list")
        if not isinstance(self.worker_groups, (list, tuple)) or not self.worker_groups and not self.disable_basic:
            raise ValueError("worker_groups must explicitly name at least one Group")
        if any(not isinstance(group, str) or not _GROUP.fullmatch(group) for group in self.worker_groups):
            raise ValueError("worker_groups must contain safe ASCII Group IDs")
        if len(set(self.worker_groups)) != len(self.worker_groups) or len(self.worker_groups) > 100:
            raise ValueError("worker_groups must contain 1..100 distinct Group IDs")
        object.__setattr__(self, "worker_groups", tuple(sorted(self.worker_groups)))
        names = self.provider_groups
        if (not isinstance(names, (list, tuple)) or len(names) > 100
                or any(not isinstance(g, str) or not _GROUP.fullmatch(g) or g in self.worker_groups for g in names)
                or len(set(names)) != len(names)
                or self.provider_group is not None and names and list(names) != [self.provider_group]):
            raise ValueError("Invalid or conflicting provider_groups")
        object.__setattr__(self, "provider_groups", tuple(sorted(names)))
        if self.provider_group is not None and (
                not isinstance(self.provider_group, str) or not _GROUP.fullmatch(self.provider_group)
                or self.provider_group in self.worker_groups):
            raise ValueError("provider_group must name a Group distinct from trusted Basic Worker Groups")

    @classmethod
    def load(cls, path: Path) -> Deployment:
        def unique(pairs):
            result = {}
            for key, value in pairs:
                if key in result:
                    raise ValueError(f"duplicate deployment field: {key}")
                result[key] = value
            return result
        data = json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=unique)
        if not isinstance(data, dict) or set(data) - {field.name for field in fields(cls)}:
            raise ValueError("deployment must be an object containing only documented fields")
        try:
            return cls(**data)
        except TypeError as failure:
            raise ValueError("deployment is missing required fields") from failure


def _proxy(port: int, websocket: bool = False, authorization: str = '""', provider_user: str = '""') -> str:
    # The Worker realm's Basic credential is consumed here and never forwarded. The administrator
    # host forwards only a well-formed access key, which the Runtime itself authenticates.
    return f"""proxy_pass http://127.0.0.1:{port};
            proxy_http_version 1.1;
            proxy_set_header Host $host;
            proxy_set_header Authorization {authorization};
            proxy_set_header Proxy-Authorization "";
            proxy_set_header Forwarded "";
            proxy_set_header X-Forwarded-Ssl "";
            proxy_set_header X-Forwarded-Prefix "";
            proxy_set_header X-Forwarded-For $remote_addr;
            proxy_set_header X-Forwarded-Proto https;
            proxy_set_header X-Forwarded-Host $host;
            proxy_set_header X-Forwarded-Port $server_port;
            proxy_set_header X-XA-Ingress-User "";
            proxy_set_header X-XA-Provider-User {provider_user};
            proxy_hide_header Access-Control-Allow-Origin;
            proxy_hide_header Access-Control-Allow-Credentials;
            proxy_hide_header Access-Control-Allow-Methods;
            proxy_hide_header Access-Control-Allow-Headers;
            proxy_hide_header Access-Control-Expose-Headers;
            proxy_hide_header Access-Control-Max-Age;
            proxy_set_header Upgrade {('$http_upgrade' if websocket else '""')};
            proxy_set_header Connection {('upgrade' if websocket else '""')};
            proxy_next_upstream off;
            proxy_read_timeout {('1h' if websocket else '120s')};
            proxy_send_timeout {('1h' if websocket else '120s')};
            proxy_buffering off;"""


def _provider_locations(config: Deployment) -> str:
    if not config.provider_group and not config.provider_groups:
        return ""
    prepares = []
    for group, operation in ((g, op) for g in (config.provider_groups or (config.provider_group,))
                             for op in ("prepare", "prepare-batch")):
        prepares.append(f"""
        location = /api/v1/worker-groups/{group}/workers:{operation} {{
            auth_basic off;
            if ($request_method != POST) {{ return 405; }}
            limit_req zone=worker_rate burst={config.worker_request_burst} nodelay;
            {_proxy(config.runtime_port, authorization="$admin_access_key")}
        }}""")
    return "".join(prepares) + f"""
        location = /_xa_provider_session {{
            internal;
            auth_basic off;
            proxy_method GET;
            proxy_pass_request_body off;
            proxy_pass_request_headers off;
            proxy_set_header Content-Length "";
            proxy_set_header Authorization $admin_access_key;
            proxy_next_upstream off;
            proxy_pass http://127.0.0.1:{config.runtime_port}/api/v1/worker-provider/session;
        }}
        location @provider_websocket {{
            auth_basic off;
            limit_req zone=worker_rate burst={config.worker_request_burst} nodelay;
            auth_request /_xa_provider_session;
            auth_request_set $xa_provider_user $upstream_http_x_xa_provider_user;
            root {config.state_directory};
            try_files "" @verified_provider_websocket;
        }}
        location @verified_provider_websocket {{
            auth_basic off;
            if ($xa_provider_user = "") {{ return 403; }}
            limit_conn provider_credential {config.worker_connection_limit};
            limit_conn worker_total {config.worker_total_connection_limit};
            {_proxy(config.adapter_port, websocket=True, provider_user="$xa_provider_user")}
        }}"""


def render(config: Deployment, *, admission: Path | None = None, trusted=()) -> str:
    gate = address_map = ""
    if admission is not None:
        import ipaddress
        if not _PATH.fullmatch(str(admission)) or ".." in admission.parts:
            raise ValueError("Invalid local admission file")
        networks = [ipaddress.ip_network(c) for c in trusted]
        if any(not c.prefixlen for c in networks):
            raise ValueError("Maintenance access cannot be public")
        address_map = "geo $xa_restricted { default 1; 127.0.0.1/32 0; " + "".join(
            f"{network} 0; " for network in networks) + "}"
        gate = f"""set $xa_closed $xa_restricted;
        if (-f {admission}) {{ set $xa_closed 0; }}
        if ($xa_closed) {{ return 503; }}"""
    operations = "\n".join(_map_regex(operation_pattern(method, path)) for method, path in ADMIN_OPERATIONS)
    pages = "\n".join(_map_regex(pattern) for pattern in ADMIN_PAGE_PATTERNS)
    unsafe = _map_regex(r"^[^?]*(?:%|;|//|\\|/\.\.?(/|[?]|$))")
    bad_origin = _map_regex(r"^(POST|PUT|PATCH|DELETE):1:")
    cross_site = _map_regex(r"^(POST|PUT|PATCH|DELETE):[01]:cross-site$", ignore_case=True)
    websocket = _map_regex(r"^websocket:.*upgrade", ignore_case=True)
    worker_operations = "\n".join(
        f'        "POST:/api/v1/worker-groups/{group}/workers:{operation}" 1;'
        for group in config.worker_groups for operation in ("prepare", "prepare-batch")
    )
    origin = f"https://{config.admin_host}" + ("" if config.https_port == 443 else f":{config.https_port}")
    tls = f"""ssl_certificate {config.certificate};
        ssl_certificate_key {config.certificate_key};
        ssl_protocols TLSv1.2 TLSv1.3;"""
    rlimit_line = (
        f"worker_rlimit_nofile {config.worker_rlimit_nofile};\n"
        if config.worker_rlimit_nofile is not None
        else ""
    )
    provider_quota = ("\n    limit_conn_zone $xa_provider_user zone=provider_credential:1m;"
                      if config.provider_group or config.provider_groups else "")
    provider_branch = ("""
            error_page 418 = @provider_websocket;
            if ($admin_access_key ~ "^Bearer ") { return 418; }""" if config.provider_group or config.provider_groups else "")
    if config.disable_basic:
        provider_branch += "\n            return 403;"
    return f"""# Generated by XA Mass staging_ingress. The Runtime authenticates administrator access keys;
# this gateway owns TLS, route allowlists, limits and the shared Worker Host realm.
worker_processes {config.worker_processes};
{rlimit_line}pid {config.state_directory}/nginx.pid;
error_log {config.state_directory}/error.log warn;
events {{ worker_connections {config.worker_connections}; }}
http {{
    http2_max_concurrent_streams {config.http2_max_concurrent_streams};
    server_tokens off;
    {address_map}
    map_hash_bucket_size 512;
    server_names_hash_bucket_size 512;
    client_max_body_size 16m;
    client_header_timeout 15s;
    client_body_timeout 30s;
    keepalive_timeout 30s;
    client_body_temp_path {config.state_directory}/client_temp;
    proxy_temp_path {config.state_directory}/proxy_temp;
    fastcgi_temp_path {config.state_directory}/fastcgi_temp;
    uwsgi_temp_path {config.state_directory}/uwsgi_temp;
    scgi_temp_path {config.state_directory}/scgi_temp;
    log_format staging '$time_iso8601 $host $remote_user $request_method $uri $status';
    access_log {config.state_directory}/access.log staging;
    limit_req_zone $binary_remote_addr zone=admin_rate:1m rate={config.admin_requests_per_second}r/s;
    limit_req_zone $binary_remote_addr zone=worker_rate:1m rate={config.worker_requests_per_second}r/s;
    limit_conn_zone "$server_name:$remote_user" zone=worker_credential:1m;
    limit_conn_zone $server_name zone=worker_total:1m;{provider_quota}
    limit_req_status 429;
    limit_conn_status 429;
    map "$request_method:$uri" $admin_route {{
        default 0;
{operations}
{pages}
        "GET:/v3/api-docs" 1;
        "GET:/v3/api-docs/swagger-config" 1;
        "GET:/actuator/health/readiness" 1;
    }}
    map "$request_method:$uri" $worker_prepare {{
        default 0;
{worker_operations}
    }}
    # Refuse encoded/ambiguous path forms before route selection; query data is unaffected.
    map $request_uri $unsafe_path {{
        default 0;
{unsafe}
    }}
    map $http_origin $bad_admin_origin {{
        default 1;
        "" 0;
        "{origin}" 0;
    }}
    map "$request_method:$bad_admin_origin:$http_sec_fetch_site" $bad_admin_mutation {{
        default 0;
{bad_origin}
{cross_site}
    }}
    map $http_authorization $admin_access_key {{
        "" "";
        default "invalid";
        "~^Bearer xak_[A-Za-z0-9_-]{{8,128}}$" $http_authorization;
    }}
    map $http_authorization $messages_access_key {{
        default $admin_access_key;
        "~^Bearer xllm_[A-Za-z0-9_-]{{43}}$" $http_authorization;
    }}
    map "$http_upgrade:$http_connection" $websocket_upgrade {{
        default 0;
{websocket}
    }}
    server {{ listen {config.listen_host}:{config.http_port} default_server; server_name _; return 404; }}
    server {{
        listen {config.listen_host}:{config.http_port};
        server_name {config.admin_host} {config.worker_host};
        location ~ "^/\\.well-known/acme-challenge/[A-Za-z0-9_-]+$" {{
            if ($request_method !~ ^(GET|HEAD)$) {{ return 405; }}
            root {config.acme_root};
            try_files $uri =404;
        }}
        location / {{ return 404; }}
    }}
    server {{
        listen {config.listen_host}:{config.https_port} ssl http2 default_server;
        server_name _;
        {tls}
        return 404;
    }}
    server {{
        listen {config.listen_host}:{config.https_port} ssl http2;
        server_name {config.admin_host};
        {gate}
        keepalive_requests {config.admin_keepalive_requests};
        {tls}
        if ($unsafe_path) {{ return 400; }}
        if ($admin_route = 0) {{ return 404; }}
        if ($bad_admin_mutation) {{ return 403; }}
        location ~ "^/api/v1/llm/(?:desktop/{_MAKER}/)?v1/models$" {{
            limit_req zone=admin_rate burst={config.admin_request_burst} nodelay;
            {_proxy(config.runtime_port, authorization="$messages_access_key")}
        }}
        location ~ "^/api/v1/llm/(?:desktop/{_MAKER}/)?v1/messages$" {{
            limit_req zone=admin_rate burst={config.admin_request_burst} nodelay;
            client_max_body_size 32m;
            error_page 413 = @messages_too_large;
            {_proxy(config.runtime_port, authorization="$messages_access_key")}
        }}
        location = /api/v1/llm/v1/responses {{
            limit_req zone=admin_rate burst={config.admin_request_burst} nodelay;
            client_max_body_size 32m;
            proxy_request_buffering off;
            error_page 413 = @responses_too_large;
            {_proxy(config.runtime_port, authorization="$messages_access_key")}
        }}
        location @responses_too_large {{
            default_type application/json;
            add_header Cache-Control no-store always;
            add_header x-should-retry false always;
            return 413 '{{"error":{{"type":"invalid_request_error","code":"input_limit","message":"Responses input exceeds 32 MiB at ingress."}}}}';
        }}
        location ~ "^/api/v1/llm/ark/v3/contents/generations/tasks(?:/{_SEGMENT})?$" {{
            limit_req zone=admin_rate burst={config.admin_request_burst} nodelay;
            client_max_body_size 8m;
            proxy_request_buffering off;
            error_page 413 = @video_too_large;
            {_proxy(config.runtime_port, authorization="$messages_access_key")}
        }}
        location @video_too_large {{
            default_type application/json;
            add_header Cache-Control no-store always;
            add_header x-should-retry false always;
            return 413 '{{"error":{{"code":"input_limit","message":"Video input exceeds 8388608 bytes at ingress."}}}}';
        }}
        location = /api/v1/llm/playground/messages {{
            limit_req zone=admin_rate burst={config.admin_request_burst} nodelay;
            client_max_body_size 32m;
            error_page 413 = @messages_too_large;
            {_proxy(config.runtime_port, authorization="$admin_access_key")}
        }}
        location @messages_too_large {{
            default_type application/json;
            add_header Cache-Control no-store always;
            return 413 '{{"type":"error","error":{{"type":"request_too_large","message":"Messages input exceeds 33554432 bytes at ingress."}}}}';
        }}
        location ^~ /api/v1/llm/keys {{
            limit_req zone=admin_rate burst={config.admin_request_burst} nodelay;
            client_max_body_size 128k;
            client_body_buffer_size 128k;
            proxy_request_buffering off;
            {_proxy(config.runtime_port, authorization="$admin_access_key")}
        }}
        location ^~ /api/v1/llm/supply {{
            limit_req zone=admin_rate burst={config.admin_request_burst} nodelay;
            client_max_body_size 128k;
            client_body_buffer_size 128k;
            proxy_request_buffering off;
            {_proxy(config.runtime_port, authorization="$admin_access_key")}
        }}
        location / {{
            limit_req zone=admin_rate burst={config.admin_request_burst} nodelay;
            {_proxy(config.runtime_port, authorization="$admin_access_key")}
        }}
    }}
    server {{
        listen {config.listen_host}:{config.https_port} ssl http2;
        server_name {config.worker_host};
        {tls}
        auth_basic "XA Mass staging Worker Hosts";
        auth_basic_user_file {config.worker_password_file};
        if ($unsafe_path) {{ return 400; }}
        location = /api/v1/worker-delivery/websocket {{
            if ($request_method != GET) {{ return 405; }}
            if ($websocket_upgrade = 0) {{ return 400; }}{provider_branch}
            limit_req zone=worker_rate burst={config.worker_request_burst} nodelay;
            # try_files runs after the access phase. An empty filename tests the directory
            # as a file, cannot serve it, and enters the internal named location.
            root {config.state_directory};
            try_files "" @authenticated_websocket;
        }}
        location @authenticated_websocket {{
            # Only the successful Basic-authenticated public location can enter here.
            # Do not move these limits to PREACCESS before auth_basic has verified the user.
            auth_basic off;
            limit_conn worker_credential {config.worker_connection_limit};
            limit_conn worker_total {config.worker_total_connection_limit};
            {_proxy(config.adapter_port, websocket=True)}
        }}
        {_provider_locations(config)}
        location / {{
            if ($worker_prepare = 0) {{ return 404; }}
            limit_req zone=worker_rate burst={config.worker_request_burst} nodelay;
            {_proxy(config.runtime_port)}
        }}
    }}
}}
"""
