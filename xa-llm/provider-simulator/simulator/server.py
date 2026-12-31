"""Loopback-only server. Separate the 64 execution slots from the HTTP handler budget."""

from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from socketserver import ThreadingMixIn
from threading import BoundedSemaphore, Event, Lock
import json
import socket
import sys

from .accounts import MAX_ACTIVE, Call, Problem, Simulation, presets
from .messages import Deadline, Writer, encode, validate
from .video import DOUBAO, MODELS as VIDEO_MODELS, PATH as VIDEO


ASSETS = {
    "/": ("index.html", "text/html"),
    "/app.js": ("app.js", "text/javascript"),
    "/style.css": ("style.css", "text/css"),
}
WEB = Path(__file__).resolve().parents[1] / "web"
KEYS = {"sk-fake-" + name: name for name in presets()}


class Server(ThreadingMixIn, HTTPServer):
    request_queue_size = 96
    allow_reuse_address = False

    def __init__(self, port, state=None):
        self.sim = state or Simulation()
        self.stopping = Event()
        self.slots = BoundedSemaphore(MAX_ACTIVE + 12)
        self.clients = set()
        self.lock = Lock()
        super().__init__(("127.0.0.1", port), Handler)
        self.origin = f"http://127.0.0.1:{self.server_port}"

    def process_request(self, request, address):
        request.settimeout(5)
        if not self.slots.acquire(False):
            try:
                request.settimeout(0.1)
                request.sendall(b"HTTP/1.0 503 Service Unavailable\r\nConnection: close\r\n\r\n")
            except OSError:
                pass
            self.shutdown_request(request)
            return
        with self.lock:
            self.clients.add(request)
        try:
            super().process_request(request, address)
        except Exception:
            self._release(request)
            raise

    def _release(self, request):
        with self.lock:
            self.clients.discard(request)
        self.slots.release()

    def process_request_thread(self, request, address):
        try:
            super().process_request_thread(request, address)
        finally:
            self._release(request)

    def handle_error(self, request, client_address):
        # Never emit a raw URI, header, body or exception that could include input.
        print("Simulator HTTP handler failed", file=sys.stderr)

    def server_close(self):
        self.stopping.set()
        with self.lock:
            for sock in self.clients:
                try:
                    sock.shutdown(socket.SHUT_RDWR)
                except OSError:
                    pass
        super().server_close()


def unique(pairs):
    obj = dict(pairs)
    if len(pairs) != len(obj):
        raise ValueError()
    return obj


def invalid_number(_):
    raise ValueError()


class Handler(BaseHTTPRequestHandler):
    call = None
    body_read = False
    server_version = "ProviderSimulator"

    def log_message(self, *_):
        pass

    def start_response(self, status, content_type, length=None):
        self.send_response(status)
        self.send_header(
            "Content-Type", content_type if content_type == "video/mp4" else content_type + "; charset=utf-8"
        )
        self.send_header("Cache-Control", "no-store")
        self.send_header("Connection", "close")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header(
            "Content-Security-Policy",
            "default-src 'self'; img-src 'self' data:; frame-ancestors 'none'; base-uri 'none'",
        )
        if self.call:
            self.send_header("request-id", self.call.id)
        if length is not None:
            self.send_header("Content-Length", str(length))
        self.end_headers()

    def json(self, status, data):
        raw = encode(data)
        self.start_response(status, "application/json", len(raw))
        self.wfile.write(raw)
        self.wfile.flush()

    def read(self, limit):
        if self.headers.get_content_type() != "application/json":
            raise Problem(415, "json_required")
        lengths = self.headers.get_all("Content-Length", [])
        if len(lengths) != 1 or self.headers.get("Transfer-Encoding") or not lengths[0].isdecimal():
            raise Problem(400, "invalid_length")
        if len(lengths[0]) > 8 or int(lengths[0]) > limit:
            raise Problem(413, "too_large")
        size = int(lengths[0])
        raw = self.rfile.read(size)
        self.body_read = True
        try:
            obj = json.loads(raw.decode("utf-8"), object_pairs_hook=unique, parse_constant=invalid_number)
        except (ValueError, RecursionError):
            raise Problem(400, "invalid_json") from None
        if len(raw) != size or not isinstance(obj, dict):
            raise Problem(400, "invalid_json")
        return obj, size

    def identity(self):
        tokens = self.headers.get_all("x-api-key", [])
        for header in self.headers.get_all("Authorization", []):
            scheme, _, key = header.partition(" ")
            if scheme.lower() != "bearer":
                raise Problem(401, "unauthorized")
            tokens.append(key)
        if not tokens or len(set(tokens)) != 1 or tokens[0] not in KEYS:
            raise Problem(401, "unauthorized")
        account = KEYS[tokens[0]]
        if self.call:
            self.call.account = account
        if account == "invalid":
            raise Problem(401, "unauthorized")
        return account

    def dispatch(self):
        sim = self.server.sim
        origin = self.server.origin
        if self.headers.get_all("Host") != [origin[7:]]:
            raise Problem(403, "invalid_host")
        path = self.path
        if any(path.partition("?")[0] == base or path.startswith(base + "/") for base in (VIDEO, DOUBAO)):
            account = self.identity()
            if account in ("free", "exhausted"):
                raise Problem(403, "video_not_granted")
            body = self.read(8 * 1024 * 1024)[0] if self.command == "POST" else None
            return self.json(200, sim.videos.request(account, self.command, path, body, origin))
        if self.command == "DELETE":
            raise Problem(404, "not_found")
        if self.command == "GET":
            if path == "/demo.mp4":
                raw = (WEB / "demo.mp4").read_bytes()
                self.start_response(200, "video/mp4", len(raw))
                self.wfile.write(raw)
                return
            if path in ASSETS:
                filename, mime = ASSETS[path]
                raw = (WEB / filename).read_bytes()
                self.start_response(200, mime, len(raw))
                self.wfile.write(raw)
                return
            if path == "/health":
                return self.json(200, {"status": "ok"})
            if path == "/control/state":
                return self.json(200, sim.state())
            if path == "/v1/usage":
                return self.json(200, sim.usage(self.identity()))
            if path.partition("?")[0] == "/v1/models":
                account = self.identity()
                models = list(sim.accounts[account].models)
                # The /doubao mount uses Bearer discovery. The Anthropic SDK also sends its API version
                # with auth tokens and must never advertise a video model for Messages.
                messages = "anthropic-version" in self.headers or "x-api-key" in self.headers
                if not messages and account not in ("free", "exhausted"):
                    models.extend(VIDEO_MODELS)
                rows = [
                    dict(
                        id=m,
                        object="model",
                        type="model",
                        display_name=m.replace("-", " ").title(),
                        owned_by="xa-fake",
                        created_at="2026-01-01T00:00:00Z",
                    )
                    for m in models
                ]
                return self.json(
                    200,
                    dict(object="list", data=rows, has_more=False, first_id=models[0], last_id=models[-1]),
                )
        elif path.startswith("/control/"):
            if (
                self.headers.get_all("Origin") != [origin]
                or self.headers.get("Sec-Fetch-Site", "same-origin") != "same-origin"
            ):
                raise Problem(403, "invalid_origin")
            body, _ = self.read(8192)
            sim.control(path[9:], body)
            return self.json(200, {"ok": True})
        elif path in ("/v1/messages", "/v1/messages?beta=true"):
            self.call = Call()
            self.identity()
            turn = validate(self.call, *self.read(2 * 1024 * 1024))
            model = sim.admit(self.call)
            return Writer(self, self.call).reply(turn, model)
        raise Problem(404, "not_found")

    def do_GET(self):
        try:
            try:
                self.dispatch()
            except Problem as error:
                if self.call:
                    self.call.result = error.code
                kind = {
                    401: "authentication_error",
                    403: "permission_error",
                    404: "not_found_error",
                    429: "rate_limit_error",
                    503: "api_error",
                }.get(error.status, "invalid_request_error")
                # Consumers cannot distinguish pre- and post-charge 503s by the error body.
                message = "Service unavailable" if error.status == 503 else error.code
                if self.path.startswith((VIDEO, DOUBAO)):
                    self.json(error.status, dict(error=dict(code=error.code, message=message)))
                else:
                    self.json(error.status, dict(type="error", error=dict(type=kind, message=message)))
                if self.command == "POST" and not self.body_read:
                    # A close with unread input can reset a Windows client before it gets the error.
                    self.connection.shutdown(socket.SHUT_WR)
                    self.connection.settimeout(0.1)
                    self.rfile.read1(65536)
        except Deadline:
            self.call.result = "timeout"
        except (OSError, ValueError):
            if self.call and self.call.result == "interrupted":
                self.call.result = "cancelled"
        finally:
            if self.call:
                self.server.sim.finish(self.call)

    do_POST = do_GET
    do_DELETE = do_GET
