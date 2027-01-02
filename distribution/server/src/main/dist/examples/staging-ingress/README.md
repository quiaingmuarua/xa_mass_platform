# Trusted staging ingress

Status: opt-in gateway configuration for a trusted Release Preview deployment.

This example owns gateway setup and admission behavior. GCP's role, release-based
deployment cadence and environment handoff belong to the
[Release Preview guide](https://github.com/quiaingmuarua/xa_mass_platform/blob/main/doc/guide/operations/deploy.md#release-preview).
Using this gateway does not select a profile, deploy a Release or establish a
completed environment acceptance.

Gateway and authentication development use local fixtures and the existing CI
Nginx/TLS proof. The examples do not require access to GCP, its credentials or its
DNS for ordinary changes. Apply them to a public host only within an explicitly
requested deployment or environment acceptance task.

This gateway owns TLS, route allowlists, limits and the trusted Worker Host Basic realm.
The Console host forwards platform Bearer credentials or a marked browser
session to the Runtime [front door](https://github.com/quiaingmuarua/xa_mass_platform/blob/main/server_jvm/README.md#access-key-front-door).
It replaces malformed authorization with an invalid marker so the request
cannot silently fall back to a cookie or anonymous enrollment. Only the exact
GET callbacks for GitHub and Google accept cross-site navigation under the
API. They require an outstanding authorization flow and browser cookie. Trusted Basic Hosts share
a realm. Access through the optional Provider branch requires an explicit user
grant; the Runtime separately checks the Consumer's Project and Task access.

The management allowlist includes administrator Worker connection-control GET/PUT.
The management origin permits only GET and PUT for
/api/v1/pools/{poolName}/worker-groups/{workerGroupId}/refill-policy.
The exact management path `/api/v1/roles` allows GET and POST.
Server requires user management for reads and a platform administrator for creation.
The management gateway allows GET for the wallet reconciliation overview, user
statement and receipts. The Runtime checks platform management and both wallet
permissions on every page.
The management origin admits only GET for `/api/v1/llm/usage` and its exact
`history`, `statistics`, `reconciliation` and `storage` routes. The Runtime checks
chat management on every business report and every drill-down.
Only the management origin admits the exact XA LLM supply and definition
reads, definition edits, model library export and schema GETs, review and
apply POSTs, channel creation, reference, link and adopt operations,
instance creation, configure, enable, disable and verify POST paths,
and POST `/api/v1/llm/supply/magpie/discover` for one directory preview.
The Runtime independently checks [definition and managed supply](../xa-llm/README.md#configure-supply)
authorization. Keep its listener on trusted loopback behind TLS. Management
requests have a 128 KiB body limit, no proxy request buffering and no retries.
Do not log request bodies or authorization headers.
The management origin also serves the exact XA LLM pages and POST on
`/api/v1/llm/members`. This route does not enable account creation by itself.
On that same origin, `/llm/agents` and `/llm/customers` use the existing
workspace. Allow only the registered agent operations and GET on
`/api/v1/llm/customers` and its `statistics`, `history` and `export` paths.
Only the platform administrator can associate a member at enrollment.
The Runtime checks the authenticated agent's customer scope for every read.
The application checks caller, Project, global scope and Provider visibility.
Runtime still checks the authenticated administrator and the locally managed
WebSocket binding. The Worker host exposes neither operation; shared gateway
access remains separate from individual Worker identity and scheduling pause.

## Deployment inputs

Copy `deployment.example.json` outside the immutable Runtime extraction and supply
absolute Linux certificate, key, Worker password-file, ACME and writable state paths.
The certificate must cover both hostnames. The renderer rejects unknown fields,
unsafe paths, duplicate Groups and non-loopback upstream configuration. No secret
value is accepted in the deployment JSON. The example Group must be registered and
its intended Pool/query enabled separately by the host; this gateway provisions none.

The published Runtime contains this directory and its `staging_ingress/` renderer
package. From `examples/staging-ingress` inside the extraction:

```sh
python3 -m staging_ingress render --config /etc/xa-mass/ingress/deployment.json --output /etc/xa-mass/ingress/nginx.conf
nginx -t -c /etc/xa-mass/ingress/nginx.conf
```

From a source checkout use `python -m distribution.server.staging_ingress` instead.
Rendering writes only the requested configuration. It does not create credentials,
request a certificate, start Nginx, change DNS or open firewall ports. The generated
file is a complete standalone Nginx configuration, not a `conf.d` fragment.
Python is used only for one-shot preparation; it is not a Runtime Server or Nginx
process dependency. The file can be rendered on another machine and reviewed before
installation. The archive carries only the renderer, not its proof runner or test keys.
Create the state directory with `client_temp`, `proxy_temp`, `fastcgi_temp`,
`uwsgi_temp` and `scgi_temp` children (the latter three only satisfy standard Nginx
module initialization; no such upstream is enabled), writable
by the Nginx service. Keep password files/key readable only by the service/administrator.
The renderer intentionally does not choose an OS account. The deployment must run
Nginx workers as an explicit unprivileged service account; a privileged master may
use `-g 'user www-data;'`, with the state/password-file permissions assigned accordingly.
Alternatively run the whole service unprivileged with explicitly granted low-port
binding rights. Do not use root workers as the deployed configuration. The local proof
uses its invoking account and high loopback ports; it is not the production service unit.
Use distinct nonempty Worker usernames per Host and independently generated passwords;
provision their htpasswd file outside the artifact. Never pass real passwords on
command lines or include them in proof summaries, payloads, Worker Properties or URLs.

The Runtime HTTP and Adapter listeners stay on `127.0.0.1`; Redis remains private.
The deployment tool passes the external Console origin to the Runtime. For a
manually assembled portal set `xa.mass.ingress.portal-origin` to
`https://<console-host>` with the port only when nonstandard. Omit paths and
keep `server.forward-headers-strategy=none`. Nginx clears `Forwarded` and
replaces the protocol, host, port and client address before proxying. Keep
the backend private and the host trusted. Never forward the local Preview listener.
Nginx must include `--with-http_v2_module` and TLS ALPN support; check the installed
build with `nginx -V`. The renderer uses `listen ... ssl http2`, which works on
Nginx 1.24; the newer `http2 on` syntax requires 1.25.1 or later. Every TLS virtual
host on the shared address uses the same listener options, so both administrator
and Worker hostnames can negotiate HTTP/2 for ordinary HTTP requests. HTTP/1.1
remains available. WebSockets retain the HTTP/1.1 Upgrade path; HTTP/2 extended
CONNECT is not enabled. Nginx still proxies to Runtime and Adapter using HTTP/1.1;
enabling the public protocol requires no upstream protocol or Worker event change.
Set the WebSocket public endpoint to
`wss://workers-staging.xamass.net/api/v1/worker-delivery/websocket`.
Adapter-to-Runtime HTTP continues to use its internal loopback address.
Each trusted external Host supplies its own Basic credential. Android
application provisioning is a separate Host concern; this example installs no Worker.

## Admission and limits

Personal Bearer tokens (`xllm_`) pass only to model discovery, external Messages,
POST `/api/v1/llm/v1/responses` and the exact video routes. Under `/api/v1/llm/ark/v3/contents/generations/tasks`
the collection allows POST and GET. A single task allows GET and DELETE. The
video body limit at ingress is 8 MiB with a separate Runtime budget. The
workspace reads `/api/v1/llm/usage/videos` and its owner-only `/{id}/media`
operation using platform authentication. See [video service](../xa-llm/README.md#video-service).
Key management, grants and remote approvals use platform login. Playground
sends a personal Bearer to the same public inference routes as other clients.
The Runtime enforces [personal mode](../xa-llm/README.md#verify-member-access).
Personal mode also accepts GET `/api/v1/llm/desktop/{modelProvider}/v1/models`
and POST `/api/v1/llm/desktop/{modelProvider}/v1/messages`. The maker is a
single case-sensitive ID, 1–64 ASCII letters, digits, underscores or hyphens.
The Desktop Messages, native Messages and Responses
POST routes accept bodies up to 32 MiB. Larger bodies receive HTTP 413
with `request_too_large` for Messages and `input_limit` for Responses.
The Runtime enforces its own input budget
(default 4 MiB). The general ingress limit remains 16 MiB. The managed supply
route stays at 128 KiB.

The administrator hostname admits only listed current API operations and Console,
documentation and static-asset GET/HEAD paths. The Console and documentation load
without credentials; every listed API operation still requires a Runtime access key. Direct Call remains administrative.
Internal Adapter consume/append and Polling delivery, Worker Prepare and WebSocket
paths are never exposed on that hostname. The Worker hostname permits only POST
Prepare/Prepare batch for explicitly listed Groups and the exact WebSocket GET
Upgrade path. Everything else is denied, including unknown hosts and CORS preflight.
Encoded, semicolon, repeated-slash and dot-segment paths are refused. This bounded
staging surface supports ASCII resource IDs; it is not a general URL compatibility layer.

Administrator mutation requests reject foreign Origin and `Sec-Fetch-Site: cross-site`.
CLI calls without those browser headers still require a Runtime access key. Port 80
serves only GET/HEAD ACME challenge files for the two known hosts; application HTTP
is denied without redirecting credentials. TLS is required. Certificate provisioning
must be completed separately before starting the final TLS configuration.

### Provider admission

For multiple Provider groups, use `provider_groups` in the deployment JSON
with the same exact list as `xa.mass.worker-provider.group-ids`. Render again after
a change. Provider and trusted Basic groups must be disjoint.
For a single group, set the optional `provider_group` to the same Group as
the Server's `xa.mass.worker-provider.group-id`. Keep this Group distinct from
the Basic Host `worker_groups`. Leaving the field absent disables this branch.
An administrator assigns each Supplier its allowed subset under **用户管理 → Worker 授权**.
Removing a grant blocks subsequent Prepare. Registered Workers retain their identity.
The external Java Host uses its Provider user's access key for HTTPS Prepare
and same-origin WSS; the Consumer uses its own key at the management hostname.

The gateway forwards the Bearer only to the Runtime. On WSS Upgrade its
internal Nginx `auth_request` calls the Runtime session check and passes the
verified user ID to the loopback Adapter. Incoming identity headers are
overwritten. The Server route check ties the identified Worker to that user,
its Endpoint Binding and connection control before the Adapter admits work.
Per-Provider and shared Host connection limits apply after authentication.
Each reconnect checks the valid account key and registered owner. Group grants
are checked only on Prepare, including a Host restart that repeats Prepare.

The deployment JSON accepts these optional capacity fields. Omitting them preserves
the existing defaults; each supplied value must be a positive JSON integer (not a
boolean, string, fraction or null).

| Field | Default | Meaning |
| --- | ---: | --- |
| `worker_processes` | 1 | Nginx worker processes, not XA Mass Worker instances |
| `worker_connections` | 2048 | Connections per Nginx process, including both client and upstream sockets |
| `worker_rlimit_nofile` | omitted | Optional per-worker open-file limit (`>= worker_connections`); avoids `nginx -t` / non-systemd RLIMIT_NOFILE warnings when `worker_connections` exceeds the shell default |
| `worker_connection_limit` | 100 | WSS connections per verified Basic username or Provider user ID, across its groups |
| `worker_total_connection_limit` | 200 | WSS connections across the Worker hostname |
| `worker_requests_per_second` | 10 | Prepare/handshake requests per source IP per second |
| `worker_request_burst` | 30 | Excess Worker requests admitted immediately by the rate limiter |
| `admin_requests_per_second` | 30 | Administrator HTTP requests per source IP per second |
| `admin_request_burst` | 60 | Excess administrator requests admitted immediately by the rate limiter |
| `http2_max_concurrent_streams` | 128 | Concurrent HTTP/2 request streams per client connection, shared by the TLS virtual hosts |
| `admin_keepalive_requests` | 1000 | Requests before retiring an administrator TLS connection; requires Nginx 1.19.7+ for HTTP/2 |

A managed XA LLM Host with 100 inference replicas needs 101 WSS connections.
The default per-user limit of 100 cannot accommodate that Host. Count all Hosts
sharing the same supply user and add one management connection per managed
process. Review the optional `examples/xa-llm/high-concurrency.ingress.json`
sizing inputs before rendering. Allow room for overlapping connections during
recovery. Prepare and WebSocket handshakes share the same source IP rate limit.

`worker_connection_limit` must not exceed `worker_total_connection_limit`. Connection
and rate-limit zones remain shared across Nginx processes; starting more processes
does not multiply the configured admission limits. Choose process/file-descriptor
limits for the actual deployment, accounting for proxied connections using client
and upstream sockets. The renderer does not change systemd limits or assert that the
Runtime, host or network can sustain the selected capacity. These are deployment
controls, not Kernel scheduling or XA Mass Worker limits.

The HTTP/2 stream ceiling is independent of request-rate and WSS admission limits.
The administrator connection's request-reuse budget is independent of those limits
and idle timeout. Frequent GOAWAY can produce concurrent cold TLS connections while
a JDK client's replacement HTTP/2 connection is being negotiated. A deployment can
explicitly raise `admin_keepalive_requests` to reduce that churn. Longer reuse also
delays reclamation of connection allocations; observe memory and FD usage when
choosing this budget. It applies to the administrator TLS server selected by SNI;
the Worker server retains its existing request-reuse policy. This does not change
request rates, authentication, WSS admission or workload oracles.
Keep its explicit budget large enough for a caller's in-flight HTTP requests and
concurrent observation requests: for example, 4,096 offered calls plus eight
observation pages fit an explicit value of 8,192. A JDK HTTP client can reject a
request when its peer's stream ceiling is reached; preferring HTTP/2 alone does not
remove that bound. Multiplexing reduces public TCP/TLS connections, while concurrent
proxied requests still consume upstream sockets and request memory. Neither a
larger stream budget nor successful protocol negotiation establishes application
throughput. HTTP/1.1 fallback remains a client transport behavior, not an alternative
authentication path. Nginx's existing keepalive request limit and GOAWAY lifecycle
continue to apply.

Bodies remain limited to 16 MiB. WSS retains a 1-hour idle read/send timeout.
The public WebSocket location authenticates first, then `try_files`
enters an internal named proxy location where `limit_conn` runs. Thus its key is
already verified; it does not rely on an empty/unverified pre-auth `$remote_user`.
The real Nginx proof retains the actual default 100/200 boundaries and checks that a wrong
password still receives 401 when that username is at its limit. A separate small custom
configuration proves overridden rate/burst and 2/3 connection limits without changing
the default assertions. HTTP request-rate
limits do not limit the subsequent WebSocket frame rate.

Worker Basic, malformed administrator authorization and proxy credential headers are
stripped before forwarding. Upstream retries are disabled, including for mutation
requests. Access logs contain the nonsecret Worker Basic username (credential key ID),
method, normalized URI and status, never query strings, Authorization or
request/response bodies; administrator requests log no username.
Application logs retain their existing owners and limits.

Changing the Worker htpasswd file rejects new requests/upgrades. Existing WSS connections
remain active; a deliberate gateway stop/start closes them all. Administrator access is
revoked by disabling the account. Clearing only a platform key leaves external sessions valid. A graceful reload is
not claimed to revoke existing connections. Basic Hosts remain in the shared
trusted realm. Provider connections use the individual Runtime user and Worker
ownership checks described above.

## Proof

The deterministic tests run from source with:

```sh
python -m unittest discover -s distribution/server/src/test/python -p test_staging_ingress.py
```

The Linux proof requires HTTP/2-enabled Nginx 1.19.7+, `openssl`, JDK 21 and Python 3.10+.
It creates a private CA
and a localhost/IP SAN certificate, verifies TLS normally, and runs only its own
Nginx and loopback mock upstream processes. It requires neither Redis nor an external
DNS/server. From source:

```sh
python -m distribution.server.staging_ingress.proof --output /tmp/xa-mass-ingress-proof
```

Use a fresh output directory. The CLI retains only the safe `summary.json`; private
fixture keys/configuration/logs live in an owned temporary directory that is removed
after stopping its processes, including on failure. The proof checks routing,
Worker credentials, administrator key forwarding and stripping, request filtering,
body/rate/connection limits (default and small configured values), no retry, revocation
and restart. Its JDK client verifies negotiated HTTP/2 with the test CA, witnesses
the default 128-stream boundary, exceeds 128 simultaneous streams under an explicit
custom stream budget, and crosses Nginx's default 1,000-request keepalive boundary
with POST requests checked for missing or duplicate upstream delivery. A separate administrator reuse budget
retains one SNI-selected connection beyond 1,000 requests; the original default
GOAWAY control remains. An HTTP/1.1-only
TLS control checks native client fallback. The proof retains Bearer forwarding,
Worker Basic separation and route refusals. One unchanged raw HTTP/1.1 WSS connection
also stays silent for 65 seconds and then
echoes a frame; no heartbeat or SDK reconnect can mask the default 60-second proxy
timeout. This bounded witness does not measure the full configured one-hour idle limit.
It is not evidence of Worker execution. The Runtime Distribution caller may
use `staging_ingress.proof.Gateway` around real loopback Runtime/Adapter ports, import
its test CA into the actual SDK JVM truststore, and retain the separate finite-task
execution witness. Callers of that lower-level fixture own their private directory's
cleanup and must upload only safe evidence. Neither successful gateway tests nor a published Release proves
that a particular external cloud environment permits network access to this host.
