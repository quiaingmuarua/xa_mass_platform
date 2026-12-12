"""Private loopback Nginx fixture for Runtime distribution and external SDK acceptance."""

from __future__ import annotations

import base64
from contextlib import AbstractContextManager
import http.client
from pathlib import Path
import shutil
import socket
import ssl
import subprocess
import time

from .renderer import Deployment, render


def free_port() -> int:
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        return listener.getsockname()[1]


def basic(credential: tuple[str, str]) -> str:
    return "Basic " + base64.b64encode(":".join(credential).encode("ascii")).decode("ascii")


def authorization(credential) -> str:
    """A (user, password) Worker credential uses Basic; an administrator access key uses Bearer."""
    return "Bearer " + credential if isinstance(credential, str) else basic(credential)


class Gateway(AbstractContextManager):
    """A real Nginx fixture, accepting existing Runtime/Adapter upstream ports.

    Public properties: config, ca_file, certificate, admin_url, worker_url,
    websocket_url, worker_password_file. The caller may use
    the supplied CA in a Java truststore. Never disable TLS verification.
    """

    def __init__(self, directory: Path, runtime_port: int, adapter_port: int, *,
                 nginx: str = "nginx", openssl: str = "openssl",
                 worker_groups: tuple[str, ...] = ("staging-workers",),
                 provider_group: str | None = None,
                 legacy_credentials: tuple[tuple[str, str], ...] = (),
                 http_port: int | None = None, https_port: int | None = None):
        self.directory = directory.resolve()
        self.directory.mkdir(parents=True, exist_ok=True)
        if any(self.directory.iterdir()):
            raise ValueError("Gateway fixture requires a fresh empty directory")
        self.nginx = shutil.which(nginx) or str(Path(nginx).resolve())
        self.openssl = shutil.which(openssl) or str(Path(openssl).resolve())
        if not Path(self.nginx).is_file() or not Path(self.openssl).is_file():
            raise RuntimeError("Real ingress proof requires nginx and openssl executables")
        self.ca_file = self.directory / "test-ca.pem"
        self.certificate = self.directory / "server.pem"
        self.worker_password_file = self.directory / "workers.htpasswd"
        self._certificates()
        self.write_passwords(self.worker_password_file, legacy_credentials)
        state = self.directory / "state"
        for name in ("client_temp", "proxy_temp", "fastcgi_temp", "uwsgi_temp", "scgi_temp"):
            (state / name).mkdir(parents=True, exist_ok=True)
        (self.directory / "acme" / ".well-known" / "acme-challenge").mkdir(parents=True, exist_ok=True)
        self.config = Deployment(
            str(self.certificate), str(self.directory / "server.key"),
            str(self.worker_password_file),
            str(self.directory / "acme"), str(state), worker_groups,
            admin_host="localhost", worker_host="127.0.0.1", listen_host="127.0.0.1",
            http_port=http_port or free_port(), https_port=https_port or free_port(),
            runtime_port=runtime_port, adapter_port=adapter_port, provider_group=provider_group,
        )
        self.configuration = self.directory / "nginx.conf"
        self.configuration.write_text(render(self.config), encoding="utf-8")
        self.context = ssl.create_default_context(cafile=str(self.ca_file))
        self.process: subprocess.Popen | None = None
        self._log = None

    @property
    def admin_url(self) -> str:
        return f"https://localhost:{self.config.https_port}"

    @property
    def worker_url(self) -> str:
        return f"https://127.0.0.1:{self.config.https_port}"

    @property
    def websocket_url(self) -> str:
        return self.worker_url.replace("https:", "wss:") + "/api/v1/worker-delivery/websocket"

    def _openssl(self, *args: str, input: bytes | None = None) -> bytes:
        completed = subprocess.run([self.openssl, *args], input=input, stdout=subprocess.PIPE,
                                   stderr=subprocess.PIPE, timeout=30, check=False)
        if completed.returncode:
            raise RuntimeError("OpenSSL fixture operation failed: " + completed.stderr.decode(errors="replace"))
        return completed.stdout

    def _certificates(self) -> None:
        self._openssl("req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "2",
                      "-subj", "/CN=XA Mass ingress proof CA", "-keyout", str(self.directory / "ca.key"),
                      "-out", str(self.ca_file), "-addext", "basicConstraints=critical,CA:TRUE",
                      "-addext", "keyUsage=critical,keyCertSign,cRLSign")
        self._openssl("req", "-new", "-newkey", "rsa:2048", "-nodes", "-subj", "/CN=localhost",
                      "-keyout", str(self.directory / "server.key"), "-out", str(self.directory / "server.csr"))
        extensions = self.directory / "server.ext"
        extensions.write_text("subjectAltName=DNS:localhost,IP:127.0.0.1\nextendedKeyUsage=serverAuth\n", encoding="ascii")
        self._openssl("x509", "-req", "-in", str(self.directory / "server.csr"), "-CA", str(self.ca_file),
                      "-CAkey", str(self.directory / "ca.key"), "-CAcreateserial", "-days", "2",
                      "-extfile", str(extensions), "-out", str(self.certificate))
        for path in (self.directory / "ca.key", self.directory / "server.key"):
            path.chmod(0o600)

    def write_passwords(self, path: Path, credentials: tuple[tuple[str, str], ...]) -> None:
        lines = []
        for username, password in credentials:
            # Fixture passwords are sent over stdin, never in process arguments.
            encoded = self._openssl("passwd", "-apr1", "-stdin", input=(password + "\n").encode()).decode().strip()
            lines.append(username + ":" + encoded)
        path.write_text("\n".join(lines) + "\n", encoding="ascii")
        path.chmod(0o600)

    def start(self) -> Gateway:
        if self.process is not None:
            raise RuntimeError("Gateway is already running")
        command = [self.nginx, "-p", str(self.directory) + "/", "-c", str(self.configuration)]
        checked = subprocess.run(command + ["-t"], capture_output=True, timeout=15)
        if checked.returncode:
            raise RuntimeError("nginx -t failed: " + checked.stderr.decode(errors="replace"))
        self._log = (self.directory / "process.log").open("ab")
        self.process = subprocess.Popen(command + ["-g", "daemon off; master_process off;"],
                                        stdout=self._log, stderr=subprocess.STDOUT)
        deadline = time.monotonic() + 10
        while time.monotonic() < deadline:
            if self.process.poll() is not None:
                raise RuntimeError("Nginx exited; inspect private fixture process.log")
            try:
                with socket.create_connection(("127.0.0.1", self.config.https_port), timeout=0.25):
                    return self
            except OSError:
                time.sleep(0.05)
        raise RuntimeError("Nginx fixture did not listen")

    def stop(self) -> None:
        if self.process is not None:
            self.process.terminate()
            try:
                self.process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                self.process.kill()
                self.process.wait(timeout=5)
            self.process = None
        if self._log is not None:
            self._log.close()
            self._log = None

    def restart(self) -> None:
        self.stop()
        self.start()

    def __enter__(self) -> Gateway:
        try:
            return self.start()
        except BaseException:
            self.stop()
            raise

    def __exit__(self, *_):
        self.stop()

    def request(self, host: str, method: str, path: str, credential=None, *, headers=None, body=None):
        connection = http.client.HTTPSConnection(host, self.config.https_port, context=self.context, timeout=10)
        supplied = dict(headers or {})
        if credential is not None:
            supplied["Authorization"] = authorization(credential)
        try:
            connection.request(method, path, body=body, headers=supplied)
            response = connection.getresponse()
            return response.status, response.read(), dict(response.getheaders())
        finally:
            connection.close()

    def websocket(self, credential=None, *, path="/api/v1/worker-delivery/websocket"):
        raw = socket.create_connection(("127.0.0.1", self.config.https_port), timeout=10)
        stream = self.context.wrap_socket(raw, server_hostname="127.0.0.1")
        headers = [f"GET {path} HTTP/1.1", f"Host: 127.0.0.1:{self.config.https_port}",
                   "Upgrade: websocket", "Connection: Upgrade", "Sec-WebSocket-Version: 13",
                   "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ=="]
        if credential is not None:
            headers.append("Authorization: " + authorization(credential))
        stream.sendall(("\r\n".join(headers) + "\r\n\r\n").encode("ascii"))
        received = b""
        while b"\r\n\r\n" not in received:
            chunk = stream.recv(1)
            if not chunk:
                raise RuntimeError("Gateway closed before its response headers")
            received += chunk
        status = int(received.split(b" ", 2)[1])
        if status != 101:
            stream.close()
            return status, None
        return status, stream
