"""Controlled HTTP origin and a separate, unbuffered HTTP hop for the short SSE proof."""
import http.client
import os
import select
import socket
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlsplit

ROOT = Path(sys.argv[1])
RUNTIME_PORT = int(sys.argv[2])


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass  # Neither the synthetic business data nor credentials belong in proof logs.


class Upstream(Handler):
    def do_GET(self):
        path = urlsplit(self.path).path
        source = path.removeprefix("/events/")
        if not path.startswith("/events/") or not source.replace("-", "").replace("_", "").isalnum():
            self.send_error(404)
            return
        trace = ROOT / source
        def mark(suffix):
            return trace.with_suffix(suffix)
        with mark(".requests").open("a", encoding="utf8") as requests:
            requests.write(self.headers["X-Stream-Id"] + "\n")
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream; charset=utf-8")
        self.end_headers()
        try:
            first = f": keepalive\r\ndata: first-{source}\r\ndata: 标签\r\n\r\n".encode()
            split = first.index("标".encode()) + 1
            self.wfile.write(first[:split])
            self.wfile.flush()
            self.wfile.write(first[split:])
            self.wfile.flush()
            print("upstream.first", time.monotonic(), flush=True)
            deadline = time.monotonic() + 20
            while not mark(".release").exists():
                if time.monotonic() >= deadline:
                    raise TimeoutError("Worker left an upstream request open")
                if source == "writerlost" and mark(".nudge").exists():
                    # A servlet notices a departed client on a subsequent write.
                    self.wfile.write(b"data: probe\n\n")
                    self.wfile.flush()
                if select.select([self.connection], [], [], 0.02)[0]:
                    if not self.connection.recv(1, socket.MSG_PEEK):
                        return
            if source == "flood":
                for _ in range(32):
                    self.wfile.write(b"data: " + b"a" * 16_384 + b"\n\n")
            else:
                self.wfile.write(f"data: 尾-{source}\n\ndata: end-{source}\n\n".encode())
            self.wfile.flush()
            mark(".finished").touch()
        except (BrokenPipeError, ConnectionResetError):
            pass
        finally:
            mark(".closed").touch()


class Proxy(Handler):
    def do_POST(self):
        # Forward only the streaming endpoint of this private fixture.
        if not self.path.startswith("/api/v1/internal/short-sse/"):
            self.send_error(404)
            return
        connection = http.client.HTTPConnection("127.0.0.1", RUNTIME_PORT, timeout=18)
        try:
            body = self.rfile.read(int(self.headers["Content-Length"]))
            connection.request("POST", self.path, body, {
                "Authorization": self.headers["Authorization"], "Content-Type": "application/json",
                "Accept": "text/event-stream",
            })
            response = connection.getresponse()
            print("proxy.headers", time.monotonic(), response.status, response.getheader("Transfer-Encoding"), response.getheader("Content-Length"), flush=True)
            self.send_response(response.status)
            self.send_header("Content-Type", response.getheader("Content-Type", ""))
            if message_id := response.getheader("X-XA-Message-Id"):
                self.send_header("X-XA-Message-Id", message_id)
            self.send_header("Connection", "close")
            self.end_headers()
            while data := response.read1(8192):
                print("proxy.write", time.monotonic(), len(data), flush=True)
                self.wfile.write(data)
                self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError):
            pass
        finally:
            connection.close()


if __name__ == "__main__":
    origin = ThreadingHTTPServer(("127.0.0.1", 0), Upstream)
    proxy = ThreadingHTTPServer(("127.0.0.1", 0), Proxy)
    threading.Thread(target=origin.serve_forever, daemon=True).start()
    ports = ROOT / "ports.tmp"
    ports.write_text(f"{origin.server_port} {proxy.server_port}")
    os.replace(ports, ROOT / "ports")
    proxy.serve_forever()
