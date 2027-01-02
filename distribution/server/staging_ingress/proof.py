"""Real Nginx + verified test-CA HTTPS/WSS proof; no Redis or deployment access.

Gateway is also usable by the existing Runtime Distribution/SDK proof with real
loopback Runtime/Adapter upstream ports. Only the fixture's own process is stopped.
"""

from __future__ import annotations

import argparse
import base64
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from contextlib import AbstractContextManager
from dataclasses import replace
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import http.client
import json
import os
from pathlib import Path
import re
import select
import shutil
import socket
import ssl
import subprocess
import tempfile
import threading
import time

from .gateway import Gateway, basic
from .renderer import render

# A format-valid administrator access key; the gateway forwards it and the Runtime authenticates it.
ADMIN_KEY = "xak_proof_gateway_admin"
PROVIDER_KEY = "xak_proof_gateway_provider"
WORKER = ("host-a", "fixture-worker-a-password")
OTHER_WORKER = ("host-b", "fixture-worker-b-password")
THIRD_WORKER = ("host-c", "fixture-worker-c-password")


def _read_exact(stream, count: int) -> bytes:
    result = b""
    while len(result) < count:
        chunk = stream.recv(count - len(result))
        if not chunk:
            raise EOFError("proof WebSocket closed before its complete frame")
        result += chunk
    return result


class _Backend(AbstractContextManager):
    def __init__(self):
        self.observations = []
        self.status = 200
        owner = self

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *_):
                pass

            def handle_one(self):
                length = int(self.headers.get("Content-Length", 0))
                if length:
                    self.rfile.read(length)
                owner.observations.append({"method": self.command, "path": self.path,
                    "authorization": self.headers.get("Authorization"),
                    "forwarded": {name: self.headers.get_all(name, []) for name in (
                        "Forwarded", "X-Forwarded-Ssl", "X-Forwarded-Prefix", "X-Forwarded-Proto",
                        "X-Forwarded-Host", "X-Forwarded-Port", "X-Forwarded-For")},
                    "proxyAuthorization": self.headers.get("Proxy-Authorization"),
                    "ingressUser": self.headers.get("X-XA-Ingress-User")})
                if self.path == "/api/v1/worker-provider/session":
                    allowed = self.headers.get("Authorization") == "Bearer " + PROVIDER_KEY
                    self.send_response(204 if allowed else 403)
                    if allowed:
                        self.send_header("X-XA-Provider-User", "1003")
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                if self.headers.get("Upgrade", "").lower() == "websocket":
                    owner.observations[-1]["providerUser"] = self.headers.get("X-XA-Provider-User")
                    key = self.headers["Sec-WebSocket-Key"] + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
                    self.send_response(101)
                    self.send_header("Upgrade", "websocket")
                    self.send_header("Connection", "Upgrade")
                    self.send_header("Sec-WebSocket-Accept", base64.b64encode(hashlib.sha1(key.encode()).digest()).decode())
                    self.end_headers()
                    self.wfile.flush()
                    self.close_connection = True
                    try:
                        while True:
                            first, second = _read_exact(self.connection, 2)
                            if first & 0x0f == 8:
                                break
                            if first != 0x81 or not second & 0x80 or second & 0x7f >= 126:
                                raise ValueError("unexpected proof WebSocket frame")
                            mask = _read_exact(self.connection, 4)
                            encoded = _read_exact(self.connection, second & 0x7f)
                            payload = bytes(value ^ mask[index % 4] for index, value in enumerate(encoded))
                            self.connection.sendall(bytes((0x81, len(payload))) + payload)
                    except (OSError, EOFError, ValueError):
                        pass
                    return
                payload = b'{"mockUpstream":true}'
                self.send_response(owner.status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Access-Control-Allow-Origin", "https://untrusted.invalid")
                self.send_header("Access-Control-Allow-Credentials", "true")
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)

            do_GET = do_HEAD = do_POST = do_PUT = do_PATCH = do_DELETE = do_OPTIONS = handle_one

        class Server(ThreadingHTTPServer):
            daemon_threads = True
            request_queue_size = 512

        self.server = Server(("127.0.0.1", 0), Handler)
        self.port = self.server.server_port
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)

    def __enter__(self):
        self.thread.start()
        return self

    def __exit__(self, *_):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=3)


class _Http2Backend(AbstractContextManager):
    """Finite held-body fixture; its direct loopback control never passes the gateway."""

    def __init__(self):
        self.received = Counter()
        self.held = 0
        self.held_peak = 0
        self.bad_authorization = 0
        self.lock = threading.Lock()
        self.release = threading.Event()
        owner = self

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *_):
                pass

            def answer(self, code, body):
                payload = body.encode("ascii")
                self.send_response(code)
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)

            def do_GET(self):
                if self.path == "/proof/held":
                    with owner.lock:
                        held = owner.held
                    self.answer(200, str(held))
                elif self.path == "/api/v1/me":
                    self.answer(200, "ready")
                else:
                    self.answer(404, "denied")

            def do_POST(self):
                body = self.rfile.read(int(self.headers.get("Content-Length", 0))).decode("ascii")
                if self.path == "/proof/release":
                    owner.release.set()
                    self.answer(200, "released")
                    return
                if self.path != "/api/v1/tasks/proof/items:call":
                    self.answer(404, "denied")
                    return
                with owner.lock:
                    owner.received[body] += 1
                    if self.headers.get("Authorization") != "Bearer " + ADMIN_KEY:
                        owner.bad_authorization += 1
                    if body.startswith("hold-"):
                        owner.held += 1
                        owner.held_peak = max(owner.held_peak, owner.held)
                if body.startswith("hold-"):
                    released = owner.release.wait(10)
                    with owner.lock:
                        owner.held -= 1
                    if not released:
                        self.answer(504, "fixture-hold-expired")
                        return
                self.answer(200, body)

        class Server(ThreadingHTTPServer):
            daemon_threads = True
            request_queue_size = 512

        self.server = Server(("127.0.0.1", 0), Handler)
        self.port = self.server.server_port
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)

    def __enter__(self):
        self.thread.start()
        return self

    def __exit__(self, *_):
        self.release.set()
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=3)


def _verify_http2(directory: Path, *, nginx="nginx", openssl="openssl") -> dict:
    """Exercise the real JDK stream-cap boundary, GOAWAY and native HTTP/1 fallback."""
    binary = shutil.which(nginx) or str(Path(nginx).resolve())
    version = subprocess.run([binary, "-v"], capture_output=True, text=True, timeout=10, check=False)
    match = re.search(r"nginx/(\d+)\.(\d+)\.(\d+)", version.stdout + version.stderr)
    if version.returncode or match is None or tuple(map(int, match.groups())) < (1, 19, 7):
        raise RuntimeError("HTTP/2 keepalive proof requires Nginx 1.19.7+; older HTTP/2 uses http2_max_requests")
    java = shutil.which("java")
    source = Path(__file__).resolve().parents[1] / "src/test/java/StagingHttp2Client.java"
    if java is None or not source.is_file():
        raise RuntimeError("HTTP/2 ingress proof requires JDK 21 and its source fixture")
    results = {}
    for mode, streams, keepalive in (("default-limit", 128, 1000), ("configured-limit", 8192, 1000),
                                     ("reused-connection", 8192, 100000), ("http1-fallback", 8192, 1000)):
        with _Http2Backend() as backend, _Backend() as adapter:
            gate = Gateway(directory / mode, backend.port, adapter.port, nginx=nginx, openssl=openssl)
            gate.config = replace(gate.config, http2_max_concurrent_streams=streams,
                                  admin_keepalive_requests=keepalive,
                                  admin_requests_per_second=3000, admin_request_burst=6000)
            text = render(gate.config)
            # The fallback control uses only a fixture edit, never a deployed protocol switch.
            if mode == "http1-fallback":
                if text.count(" ssl http2") != 3:
                    raise AssertionError("all TLS fixture listeners must have the same protocol options")
                text = text.replace(" ssl http2", " ssl")
            text = text.replace("    server_tokens off;", "    server_tokens off;\n"
                    "    log_format h2proof '$connection $connection_requests $server_protocol $request_method $status';\n"
                    f"    access_log {gate.directory}/http2.log h2proof;")
            gate.configuration.write_text(text, encoding="utf-8")
            with gate:
                completed = subprocess.run([java, "--source", "21", str(source), gate.admin_url,
                        f"http://127.0.0.1:{backend.port}", str(gate.ca_file), mode],
                        capture_output=True, text=True, timeout=90, check=False)
            if completed.returncode:
                raise AssertionError("JDK ingress transport fixture failed in " + mode)
            evidence = json.loads(completed.stdout)
            if evidence.get("status") != "passed":
                raise AssertionError("JDK ingress transport fixture was incomplete")
            count = 1 if mode == "http1-fallback" else 128 if mode == "default-limit" else 256
            expected = {"fallback"} if mode == "http1-fallback" else {f"hold-{index}" for index in range(count)}
            if mode in ("configured-limit", "reused-connection"):
                expected.update(f"serial-{index}" for index in range(1001))
            if set(backend.received) != expected or any(value != 1 for value in backend.received.values()):
                raise AssertionError("backend did not receive each original POST body exactly once")
            if backend.bad_authorization or evidence.get("successfulPosts") != len(expected):
                raise AssertionError("complete correlated responses and unchanged Bearer forwarding are required")
            rows = [line.split() for line in (gate.directory / "http2.log").read_text(encoding="ascii").splitlines()]
            protocol = "HTTP/1.1" if mode == "http1-fallback" else "HTTP/2.0"
            if not rows or any(len(row) != 5 or row[2] != protocol for row in rows):
                raise AssertionError("Nginx did not independently observe the expected application protocol")
            connections = {row[0] for row in rows}
            maximum_requests = max(int(row[1]) for row in rows)
            if mode == "configured-limit" and (len(connections) < 2 or maximum_requests != 1000):
                raise AssertionError("the same JDK client did not cross Nginx's real default GOAWAY boundary")
            if mode == "reused-connection" and (len(connections) != 1 or maximum_requests != len(expected) + 2):
                raise AssertionError("the declared administrator policy did not reuse one connection beyond1000requests")
            evidence.update({"declaredMaxConcurrentStreams": streams, "declaredAdminKeepaliveRequests": keepalive,
                "backendCompletePosts": len(backend.received), "backendDuplicatePosts": 0,
                "backendHeldPeak": backend.held_peak, "bearerForwardingConfirmed": True,
                "routeDenialConfirmed": True, "nginxConnections": len(connections),
                "nginxMaxRequestsPerConnection": maximum_requests})
            results[mode] = evidence
    return {"status": "passed", "nginxVersion": match.group(0), "cases": results,
            "claims": "JDK/Nginx transport and exact mock POST receipt; not Runtime capacity or Worker execution"}


def _verify_private(directory: Path, *, nginx="nginx", openssl="openssl") -> dict:
    """Run all routing, TLS, Basic separation, rate and actual 100/200 WSS checks."""
    checks = []

    def require(condition, name):
        if not condition:
            raise AssertionError(name)
        checks.append(name)

    with _Backend() as runtime, _Backend() as adapter, Gateway(
            directory, runtime.port, adapter.port, legacy_credentials=(WORKER, OTHER_WORKER, THIRD_WORKER),
            nginx=nginx, openssl=openssl) as gate:
        def status(host, method, path, credential=None, **kwargs):
            return gate.request(host, method, path, credential, **kwargs)[0]

        prepare = "/api/v1/worker-groups/staging-workers/workers:prepare"
        require(status("localhost", "GET", "/") == 200, "admin TLS serves the Console without gateway credentials")
        require(status("localhost", "GET", "/static/js/index-test.js") == 200, "Vite JavaScript route")
        require(status("localhost", "GET", "/static/css/index-test.css") == 200, "Vite stylesheet route")
        require(status("localhost", "POST", "/static/js/index-test.js", ADMIN_KEY) == 404, "static files are read-only")
        before = len(runtime.observations)
        require(status("localhost", "GET", "/api/v1/me", ADMIN_KEY, headers={
            "Forwarded": "proto=http", "X-Forwarded-Ssl": "off", "X-Forwarded-Prefix": "/foreign",
            "X-Forwarded-Host": "foreign.invalid", "X-Forwarded-Port": "80", "X-Forwarded-Proto": "http",
            "X-Forwarded-For": "192.0.2.1"}) == 200, "admin host reaches the Runtime front door")
        require(runtime.observations[before]["forwarded"] == {
            "Forwarded": [], "X-Forwarded-Ssl": [], "X-Forwarded-Prefix": [],
            "X-Forwarded-Proto": ["https"], "X-Forwarded-Host": ["localhost"],
            "X-Forwarded-Port": [str(gate.config.https_port)], "X-Forwarded-For": ["127.0.0.1"]},
            "only gateway-owned headers reach the Runtime")
        require(runtime.observations[before]["authorization"] == "Bearer " + ADMIN_KEY,
                "admin host forwards the access key unchanged")
        for forwarded in (basic(WORKER), "not a key", "Bearer xak_short", "Bearer xak_dev_1000 extra"):
            before = len(runtime.observations)
            require(status("localhost", "GET", "/api/v1/me", headers={"Authorization": forwarded}) == 200,
                    "malformed authorization still reaches the Runtime front door")
            require(runtime.observations[before]["authorization"] == "invalid",
                    "admin host replaces Worker Basic and malformed authorization with a non-credential")
        require(status("127.0.0.1", "POST", prepare, ADMIN_KEY) == 401, "admin access key cannot Prepare")
        require(status("127.0.0.1", "POST", prepare, WORKER) == 200, "Worker Prepare")
        require(status("127.0.0.1", "POST", prepare + "-batch", WORKER) == 200, "Worker batch Prepare")
        require(gate.websocket()[0] == 401, "anonymous WSS denied")
        require(gate.websocket(ADMIN_KEY)[0] == 401, "admin access key cannot open WSS")
        _, _, response_headers = gate.request("localhost", "GET", "/", ADMIN_KEY)
        require(not any(name.lower().startswith("access-control-") for name in response_headers), "upstream CORS headers suppressed")
        require(status("localhost", "POST", "/api/v1/tasks", ADMIN_KEY,
                       headers={"Origin": gate.admin_url, "Sec-Fetch-Site": "same-origin"}) == 200, "same-origin administration")
        require(status("localhost", "POST", "/api/v1/tasks", ADMIN_KEY,
                       headers={"Origin": "https://untrusted.invalid"}) == 403, "foreign Origin mutation denied")
        require(status("localhost", "POST", "/api/v1/tasks", ADMIN_KEY,
                       headers={"Sec-Fetch-Site": "cross-site"}) == 403, "cross-site mutation denied")
        require(status("localhost", "POST", "/api/v1/worker-delivery/endpoint-managers/runtime-websocket/direct-calls", ADMIN_KEY) == 200,
                "Direct Call remains administrative")
        forbidden = [
            "/api/v1/worker-delivery/endpoint-managers/runtime-websocket/commands:consume",
            "/api/v1/worker-delivery/endpoint-managers/runtime-websocket/results:append",
            "/api/v1/worker-delivery/endpoint-managers/runtime-websocket/workers/worker-1/commands:poll",
            "/api/v1/worker-delivery/endpoint-managers/runtime-websocket/workers/worker-1/results",
        ]
        before = len(runtime.observations)
        for host, key in (("localhost", ADMIN_KEY), ("127.0.0.1", WORKER)):
            for path in forbidden:
                require(status(host, "POST", path, key) == 404, f"internal route denied {host} {path.rsplit('/', 1)[-1]}")
        require(len(runtime.observations) == before, "internal denials never reach Runtime")
        require(status("localhost", "POST", prepare, ADMIN_KEY) == 404, "Prepare absent from admin host")
        require(status("localhost", "GET", "/api/v1/worker-delivery/websocket", ADMIN_KEY) == 404, "WSS absent from admin host")
        require(status("127.0.0.1", "POST", prepare.replace("staging-workers", "other-group"), WORKER) == 404,
                "undeclared Group denied")
        require(status("127.0.0.1", "POST", "/api/v1/tasks", WORKER) == 404, "Worker cannot create Tasks")
        require(status("127.0.0.1", "GET", "/@authenticated_websocket", WORKER) == 404, "named location is private")
        require(status("localhost", "DELETE", "/api/v1/users/1000", ADMIN_KEY) == 404, "unlisted methods denied")
        require(status("localhost", "OPTIONS", "/api/v1/tasks", ADMIN_KEY) == 404, "no CORS preflight")
        for path in ("/%61pi/v1/tasks", "/api//v1/tasks", "/api/v1/tasks;extra", "/x/../api/v1/tasks"):
            require(status("localhost", "POST", path, ADMIN_KEY) == 400, "ambiguous path denied " + path)
        require(status("localhost", "GET", "/", ADMIN_KEY, headers={"Host": "unknown.invalid"}) == 404, "unknown host denied")
        require(status("localhost", "POST", "/api/v1/tasks", ADMIN_KEY,
                       headers={"Content-Length": str(16 * 1024 * 1024 + 1)}) == 413, "16 MiB body ceiling")
        require(status("localhost", "GET", "/", ADMIN_KEY,
                       headers={"Proxy-Authorization": "secret", "X-XA-Ingress-User": "forged"}) == 200,
                "header filtering request")
        require(all(row["authorization"] in (None, "", "invalid", "Bearer " + ADMIN_KEY) and not row["proxyAuthorization"]
                    and not row["ingressUser"] for row in runtime.observations),
                "only administrator access keys are forwarded; forged gateway identity stripped")
        runtime.status = 503
        before = len(runtime.observations)
        require(status("localhost", "POST", "/api/v1/tasks", ADMIN_KEY) == 503, "upstream failure returned")
        require(len(runtime.observations) == before + 1, "no mutation retry")
        runtime.status = 200
        before = len(runtime.observations)
        for method, path in (("GET", "/"), ("GET", "/llm/login"), ("GET", "/api/v1/me"),
                             ("GET", "/api/v1/llm/keys"), ("POST", "/api/v1/llm/supply/instances"),
                             ("POST", "/api/v1/llm/v1/messages"), ("POST", "/api/v1/llm/v1/responses")):
            plain = http.client.HTTPConnection("127.0.0.1", gate.config.http_port, timeout=5)
            try:
                plain.request(method, path, headers={"Host": "localhost", "X-Forwarded-Proto": "https"})
                require(plain.getresponse().status == 404, "HTTP does not serve or redirect " + path)
            finally:
                plain.close()
        require(len(runtime.observations) == before, "cleartext application requests reached Runtime")
        require(status("127.0.0.1", "GET", "/api/v1/llm/keys", ADMIN_KEY) == 404,
                "Worker origin must not expose key management")
        challenge = Path(gate.config.acme_root) / ".well-known/acme-challenge/test-token"
        challenge.write_text("test-proof", encoding="ascii")
        plain = http.client.HTTPConnection("127.0.0.1", gate.config.http_port, timeout=5)
        plain.request("GET", "/.well-known/acme-challenge/test-token", headers={"Host": "localhost"})
        answer = plain.getresponse()
        require(answer.status == 200 and answer.read() == b"test-proof", "HTTP only serves ACME token")
        plain.close()
        plain = http.client.HTTPConnection("127.0.0.1", gate.config.http_port, timeout=5)
        plain.request("GET", "/.well-known/acme-challenge/test-token", headers={"Host": "unknown.invalid"})
        require(plain.getresponse().status == 404, "unknown HTTP host cannot read ACME")
        plain.close()
        untrusted = http.client.HTTPSConnection("localhost", gate.config.https_port, timeout=5)
        try:
            untrusted.request("GET", "/")
            untrusted.getresponse()
            raise AssertionError("untrusted test CA was accepted")
        except ssl.SSLCertVerificationError:
            checks.append("TLS certificate verification is active")
        finally:
            untrusted.close()
        raw = socket.create_connection(("127.0.0.1", gate.config.https_port), timeout=5)
        try:
            gate.context.wrap_socket(raw, server_hostname="wrong.invalid")
            raise AssertionError("certificate hostname mismatch was accepted")
        except ssl.SSLCertVerificationError:
            checks.append("TLS hostname verification is active")
        finally:
            raw.close()
        for host, key, method, path, count in (("localhost", ADMIN_KEY, "GET", "/", 130),
                                              ("127.0.0.1", WORKER, "POST", prepare, 70)):
            with ThreadPoolExecutor(max_workers=12) as executor:
                codes = list(executor.map(lambda _: status(host, method, path, key), range(count)))
            require(429 in codes, f"bounded HTTP rate {host}")
        time.sleep(4)
        opened = []
        try:
            for key in (WORKER, OTHER_WORKER):
                for _ in range(100):
                    code, stream = gate.websocket(key)
                    require(code == 101, "WSS admitted")
                    opened.append(stream)
                    time.sleep(0.11)
                if key == WORKER:
                    require(gate.websocket((WORKER[0], "wrong-password"))[0] == 401,
                            "Basic verification precedes credential connection limit")
                    require(gate.websocket(WORKER)[0] == 429, "100 WSS per verified credential")
            require(gate.websocket(THIRD_WORKER)[0] == 429, "200 WSS total")
            require(all(not row["authorization"] for row in adapter.observations), "WSS credentials stripped")
        finally:
            for stream in opened:
                stream.close()
        time.sleep(0.3)
        code, retained = gate.websocket(WORKER)
        require(code == 101, "closed WSS releases capacity")
        try:
            # Neither side sends heartbeats. Keep this exact raw socket; no client
            # reconnect implementation exists in this witness to hide a 60s timeout.
            connection_count = len(adapter.observations)
            quiet_started = time.monotonic()
            deadline = quiet_started + 65
            while time.monotonic() < deadline:
                time.sleep(min(5, deadline - time.monotonic()))
            idle_seconds = time.monotonic() - quiet_started
            payload = b"retained-socket-after-idle"
            mask = b"\x01\x02\x03\x04"
            encoded = bytes(value ^ mask[index % 4] for index, value in enumerate(payload))
            retained.settimeout(5)
            retained.sendall(bytes((0x81, 0x80 | len(payload))) + mask + encoded)
            require(_read_exact(retained, 2 + len(payload)) == bytes((0x81, len(payload))) + payload,
                    "original raw WSS echoes after 65 seconds without heartbeat")
            require(idle_seconds >= 65 and len(adapter.observations) == connection_count,
                    "quiet WSS witness never reconnects")
            gate.write_passwords(gate.worker_password_file, (OTHER_WORKER,))
            require(gate.websocket(WORKER)[0] == 401, "revocation rejects new handshake")
            require(not select.select([retained], [], [], 0.1)[0], "revocation alone leaves established WSS")
            gate.restart()
            retained.settimeout(5)
            require(retained.recv(1) == b"", "restart closes established WSS")
            require(gate.websocket(WORKER)[0] == 401, "revoked credential remains rejected after restart")
            code, available = gate.websocket(OTHER_WORKER)
            require(code == 101, "remaining credential works after restart")
            available.close()
        finally:
            retained.close()
        logs = (Path(gate.config.state_directory) / "access.log").read_text(encoding="utf-8")
        require(ADMIN_KEY not in logs and all(password not in logs and basic((user, password)) not in logs
                    for user, password in (WORKER, OTHER_WORKER, THIRD_WORKER)), "access log omits credentials")
        require(all(" " + key + " " in logs for key in (WORKER[0], OTHER_WORKER[0])),
                "access log records nonsecret Worker credential usernames")
    summary = {"status": "passed", "checks": sorted(set(checks)), "wssPerCredential": 100, "wssTotal": 200,
               "rawWssQuietSeconds": round(idle_seconds, 3),
               "claims": "TLS gateway routing and bounded admission with mock upstreams; not Worker execution"}
    return summary


def _verify_custom_capacity(directory: Path, *, nginx="nginx", openssl="openssl") -> dict:
    """Keep the default witness intact and exercise separate small configured limits."""
    checks = []

    def require(condition, name):
        if not condition:
            raise AssertionError(name)
        checks.append(name)

    with _Backend() as runtime, _Backend() as adapter:
        gate = Gateway(directory, runtime.port, adapter.port, provider_group="provider-workers",
                       legacy_credentials=(WORKER, OTHER_WORKER, THIRD_WORKER), nginx=nginx, openssl=openssl)
        gate.config = replace(gate.config, worker_connections=128,
                              worker_connection_limit=2, worker_total_connection_limit=3,
                              worker_requests_per_second=1, worker_request_burst=2,
                              admin_requests_per_second=1, admin_request_burst=2)
        gate.configuration.write_text(render(gate.config), encoding="utf-8")
        with gate:
            prepare = "/api/v1/worker-groups/staging-workers/workers:prepare"
            for host, key, method, path in (("localhost", ADMIN_KEY, "GET", "/"),
                                            ("127.0.0.1", WORKER, "POST", prepare)):
                with ThreadPoolExecutor(max_workers=12) as executor:
                    codes = list(executor.map(lambda _: gate.request(host, method, path, key)[0], range(12)))
                require(set(codes) == {200, 429}, f"custom rate/burst admits then refuses {host}")
            # Clear HTTP burst state before separately proving connection limits.
            gate.restart()
            opened = []

            def connect(key):
                # Keep handshakes below the configured one-request/second boundary.
                time.sleep(1.1)
                code, stream = gate.websocket(key)
                if stream is not None:
                    opened.append(stream)
                return code

            try:
                require(connect(WORKER) == 101 and connect(WORKER) == 101,
                        "custom per-credential capacity admits two WSS")
                require(connect((WORKER[0], "wrong-password")) == 401,
                        "custom capacity preserves authentication before connection limits")
                require(connect(WORKER) == 429, "custom per-credential capacity refuses third WSS")
                require(connect(ADMIN_KEY) == 403, "Runtime rejects a user without Provider admission")
                require(connect(PROVIDER_KEY) == 101, "Provider joins within shared WSS capacity")
                require(adapter.observations[-1]["providerUser"] == "1003",
                        "Adapter receives the authenticated Provider identity")
                require(connect(THIRD_WORKER) == 429, "custom total capacity refuses fourth WSS")
                opened[0].close()
                require(connect(THIRD_WORKER) == 101, "custom capacity releases a closed WSS slot")
                require(all(not row["authorization"] for row in adapter.observations),
                        "custom capacity preserves Worker credential stripping")
            finally:
                for stream in opened:
                    stream.close()
    return {"status": "passed", "checks": checks, "wssPerCredential": 2, "wssTotal": 3,
            "adminRequestsPerSecond": 1, "adminRequestBurst": 2,
            "workerRequestsPerSecond": 1, "workerRequestBurst": 2}


def verify(directory: Path, *, nginx="nginx", openssl="openssl") -> dict:
    """Retain only the safe summary; close processes and remove private CA/logs."""
    directory = directory.resolve()
    directory.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="xa-mass-ingress-proof-") as private:
        summary = _verify_private(Path(private), nginx=nginx, openssl=openssl)
        summary["customCapacity"] = _verify_custom_capacity(Path(private) / "custom-capacity",
                                                           nginx=nginx, openssl=openssl)
        summary["http2Transport"] = _verify_http2(Path(private) / "http2", nginx=nginx, openssl=openssl)
    summary["privateFixtureCleaned"] = True
    (directory / "summary.json").write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
    return summary


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--nginx", default="nginx")
    parser.add_argument("--openssl", default="openssl")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if os.name != "posix":
        parser.error("the real Nginx proof runs on Linux")
    print(json.dumps(verify(args.output.resolve(), nginx=args.nginx, openssl=args.openssl)))


if __name__ == "__main__":
    main()
