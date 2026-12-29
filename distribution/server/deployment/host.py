"""OS boundary for a single local Runtime and its dedicated ingress."""

import http.client
import ipaddress
import json
import os
import re
from pathlib import Path
import socket
import ssl

from staging_ingress import Deployment, render
from .common import (
    ENV,
    Problem,
    absolute,
    atomic,
    canonical,
    checksum,
    digest,
    execute,
    need,
    private,
    wait_for,
)


def check_tls(server, context, host):
    """Check trust, hostnames, expiry and key pairing before the old service is drained."""
    client_in, server_in = ssl.MemoryBIO(), ssl.MemoryBIO()
    client_out, server_out = ssl.MemoryBIO(), ssl.MemoryBIO()
    client = context.wrap_bio(client_in, client_out, server_hostname=host)
    peer = server.wrap_bio(server_in, server_out, server_side=True)
    for _ in range(10):
        for side, source, target in ((client, client_out, server_in), (peer, server_out, client_in)):
            try:
                side.do_handshake()
            except ssl.SSLWantReadError:
                pass
            else:
                if side is client:
                    return
            target.write(source.read())
    raise Problem("TLS_CHECK", "Check the certificate, key and trusted certificate chain.")


def service_state(name):
    result = execute(
        [
            "systemctl",
            "show",
            name,
            "--property=ActiveState,MainPID,FragmentPath,NeedDaemonReload,InvocationID",
        ],
        check=False,
        timeout=10,
    )
    values = dict(line.split("=", 1) for line in result.stdout.decode().splitlines() if "=" in line)
    need(
        values.get("ActiveState") in ("active", "inactive", "failed"),
        "SERVICE_UNCERTAIN",
        "Check the unit state before retrying.",
        actual=values.get("ActiveState"),
    )
    return values


def ctl(verb, name):
    execute(["systemctl", verb, name], timeout=155, code="SYSTEMD_" + verb.upper())


def directory(path, mode=0o755):
    if not path.exists():
        path.mkdir(parents=True, mode=mode)
        path.chmod(mode)
    need(
        path.resolve() == path and path.stat().st_uid == 0 and not path.stat().st_mode & 0o022,
        "DIRECTORY_OWNER",
        "Use a root-owned non-writable deployment directory.",
    )


def publish(path, data, mode=0o644):
    if not path.exists() or path.read_bytes() != data:
        atomic(path, data, mode)
        return True
    return False


def ready(port):
    connection = http.client.HTTPConnection("127.0.0.1", port, timeout=2)
    try:
        connection.request("GET", "/actuator/health/readiness")
        reply = connection.getresponse()
        return reply.status == 200 and json.loads(reply.read())["status"] == "UP"
    except (OSError, ValueError, KeyError, http.client.HTTPException):
        return False
    finally:
        connection.close()


class LocalHTTPS(http.client.HTTPSConnection):
    """Keep certificate and hostname checks while targeting only this host."""

    def __init__(self, host, port, context, source):
        super().__init__(host, port, timeout=5, context=context, source_address=(source, 0))

    def connect(self):
        sock = socket.create_connection(("127.0.0.1", self.port), self.timeout, self.source_address)
        self.sock = self._context.wrap_socket(sock, server_hostname=self.host)


class Services:
    def __init__(self, cfg):
        self.cfg = cfg
        self.name = cfg.service + ".service"
        self.web = cfg.service + "-ingress.service"
        self.gate = cfg.etc / "traffic.open"
        self.nginx = cfg.etc / "ingress.conf"
        self.public = ""
        self.context = None
        self.nginx_id = self.listener = None
        self.port = cfg.port
        self.units = {}
        self.unit = Path("/etc/systemd/system") / self.name
        self.webunit = self.unit.with_name(self.web)
        credential_lines = "\n".join(f"LoadCredential={key}:{path}" for key, path in cfg.credentials.items())
        # On systemd 255 LoadCredential may use a named ACL (mode 0440).
        # InstanceRows requires owner-only access. Keep the original credential
        # read-only and give only this service a private view for its lifetime.
        if "master" in cfg.credentials:
            credential_lines += f"\nRuntimeDirectory={cfg.service}-llm-key\nRuntimeDirectoryMode=0700"
        parameters = {
            "port": cfg.port,
            "adapter": cfg.adapter,
            "scope": cfg.scope,
            "id": cfg.id,
            "login": cfg.pg["runtime"]["XA_MASS_DATABASE_USERNAME"],
            "database": cfg.db["url"],
            "jar": cfg.identity["jar"],
            "loginProviders": cfg.login_providers,
            "master": "master" in cfg.credentials,
            "ca": "root-ca" in cfg.credentials,
            "config": str(cfg.runtime),
            "initialHeap": cfg.initial_heap,
            "maxHeap": cfg.max_heap,
        }
        self.launch = cfg.etc / "launcher.json"
        self.units[self.launch] = canonical(parameters)
        self.units[cfg.runtime] = cfg.settings
        self.units[self.unit] = (
            f"""[Unit]
Description=XA Mass Runtime {cfg.id}
After=network.target

[Service]
User={cfg.user}
LimitNOFILE={cfg.nofile}
{("MemoryMax="+str(cfg.memory)+"M") if cfg.memory else ""}
SuccessExitStatus=143
WorkingDirectory={cfg.release}
{credential_lines}
ExecStart=/usr/bin/python3 -IB {cfg.release}/xa-mass serve {self.launch}
Restart=on-failure
RestartSec=5
TimeoutStopSec=120
KillMode=control-group
UMask=0077
NoNewPrivileges=yes
PrivateTmp=yes

[Install]
WantedBy=multi-user.target
""".encode()
        )
        if cfg.tls:
            self.setup_ingress()
        else:
            self.public = f"http://127.0.0.1:{cfg.port}"

    def setup_ingress(self):
        c = self.cfg
        i = c.ingress
        self.port = i.get("https-port", 443)
        self.public = "https://" + c.endpoint + ("" if self.port == 443 else f":{self.port}")
        cert = absolute(i["certificate-file"])
        key = private(absolute(i["private-key-file"]).resolve(strict=True))
        trust = absolute(i["trust-file"]) if i.get("trust-file") else None
        need(
            not any(path.is_relative_to(tmp) for path in (cert, key) for tmp in ("/tmp", "/var/tmp")),
            "TLS_LOCATION",
            "Keep persistent Nginx credentials outside the private temporary directory.",
        )
        try:
            server = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            server.load_cert_chain(cert, key, password="")
            self.context = ssl.create_default_context(cafile=str(trust) if trust else None)
            for hostname in (c.endpoint, i["worker-host"]):
                check_tls(server, self.context, hostname)
        except ssl.SSLError:
            raise Problem("TLS_CHECK", "Check both DNS names, expiry, issuer and private key.") from None
        basic = i.get("basic-groups", [])
        need(
            isinstance(basic, list) and not set(basic) & set(c.providers),
            "BASIC_GROUPS",
            "Check declared Worker Groups.",
        )
        password = private(absolute(i["basic-password-file"])) if basic else Path("/dev/null")
        run = Path("/run") / (c.service + "-ingress")
        worker_auth = run / "workers.htpasswd" if basic else password
        copy_password = f"/usr/bin/install -m 0400 -o www-data {password} {worker_auth}"
        self.web_config = Deployment(
            certificate=str(cert),
            certificate_key=str(absolute(i["private-key-file"])),
            worker_password_file=str(worker_auth),
            acme_root=str(absolute(i.get("acme-root", str(run)))),
            state_directory=str(run),
            worker_groups=basic,
            provider_groups=c.providers,
            disable_basic=not basic,
            admin_host=c.endpoint,
            worker_host=i["worker-host"],
            http_port=i.get("http-port", 80),
            https_port=self.port,
            runtime_port=c.port,
            adapter_port=c.adapter,
            **c.limits,
        )
        for field, capacity in (
            ("required-worker-connections", self.web_config.worker_total_connection_limit),
            ("required-per-credential", self.web_config.worker_connection_limit),
        ):
            minimum = i.get(field, 0)
            need(
                type(minimum) is int and 0 <= minimum <= capacity,
                "INSUFFICIENT_INGRESS",
                "Check " + field + " against reviewed capacity before draining.",
                expected=minimum,
                actual=capacity,
            )
        need(
            2 * i.get("required-worker-connections", 0)
            < self.web_config.worker_processes * self.web_config.worker_connections,
            "INSUFFICIENT_INGRESS",
            "Allow for both client and proxy connections.",
        )

        trusted = sorted(set(i.get("trusted-sources", [])))
        need(
            not any(ipaddress.ip_address("127.0.0.2") in ipaddress.ip_network(n) for n in trusted),
            "PROBE_ADDRESS",
            "Reserve 127.0.0.2 for public admission checks.",
        )
        rendered = render(self.web_config, admission=self.gate, trusted=trusted)
        if basic:
            import pwd

            pwd.getpwnam("www-data")
            rendered = "user www-data;\n" + rendered
        self.revision = digest(canonical([rendered, checksum(password) if basic else None]))[:24]
        marker = f"server_name {c.endpoint};"
        self.units[self.nginx] = rendered.replace(
            marker, marker + f"\n        add_header X-XA-Ingress-Revision {self.revision} always;", 1
        ).encode()
        self.units[self.webunit] = (
            f"""[Unit]
Description=XA Mass ingress {c.id}
After=network.target

[Service]
Type=simple
RuntimeDirectory={run.name}
LimitNOFILE={self.web_config.worker_rlimit_nofile or max(65536,self.web_config.worker_connections)}
{("ExecStartPre="+copy_password) if basic else ""}
ExecStartPre=/usr/sbin/nginx -t -c {self.nginx}
ExecStart=/usr/sbin/nginx -c {self.nginx} -g 'daemon off;'
ExecReload=/usr/sbin/nginx -t -c {self.nginx}
{("ExecReload="+copy_password) if basic else ""}
ExecReload=/bin/kill -HUP $MAINPID
KillSignal=SIGQUIT
TimeoutStopSec=30
Restart=on-failure
PrivateTmp=yes

[Install]
WantedBy=multi-user.target
""".encode()
        )
        self.nginx_id = digest(
            canonical(
                [
                    digest(self.units[self.nginx]),
                    digest(self.units[self.webunit]),
                    checksum(cert),
                    checksum(key),
                    checksum(password) if basic else None,
                    checksum(trust) if trust else None,
                ]
            )
        )
        self.cert_der = ssl.PEM_cert_to_DER_cert(
            cert.read_text().split("-----END CERTIFICATE-----")[0] + "-----END CERTIFICATE-----"
        )
        self.listener = dict(
            host=c.endpoint, port=self.port, revision=self.revision, certificate=digest(self.cert_der)
        )

    def fingerprints(self):
        return {str(p): digest(v) for p, v in self.units.items()}

    def request(self, url, *, headers=None, response_headers=None, source="127.0.0.1", observation=None, method=None, timeout=5):
        path = url.removeprefix(self.public)
        need(
            path.startswith("/") and not path.startswith("//"), "REQUEST_PATH", "Use local verification routes."
        )
        conn = (
            LocalHTTPS(self.cfg.endpoint, self.port, self.context, source)
            if self.context
            else http.client.HTTPConnection("127.0.0.1", self.port, timeout=5)
        )
        try:
            conn.timeout = timeout
            conn.connect()
            if self.context:
                need(
                    conn.sock.getpeercert(binary_form=True) == self.cert_der,
                    "CERTIFICATE_DRIFT",
                    "Check the live TLS leaf.",
                )
            if observation is None:
                conn.request("GET", path, headers=headers or {})
            else:
                conn.request(
                    method or "POST",
                    path,
                    body=canonical(observation),
                    headers={**headers, "Content-Type": "application/json"},
                )
            response = conn.getresponse()
            if response_headers is not None:
                mid = response.getheader("X-XA-Message-Id", "")
                if re.fullmatch("[a-zA-Z0-9_.:-]{1,128}", mid):
                    response_headers["message"] = mid
                response_headers["cache-control"] = response.getheader("Cache-Control", "")
                response_headers["revision"] = response.getheader("X-XA-Ingress-Revision", "")
            return response.status, response.read(16 * 1024 * 1024).decode()
        finally:
            conn.close()

    def admission(self, open_):
        if not self.cfg.tls:
            return
        if open_:
            atomic(self.gate, b"accepted\n", 0o644)
        else:
            self.gate.unlink(missing_ok=True)
        try:
            need(self.public_status() == (200 if open_ else 503), "INGRESS_STATE", "Check admission locally.")
        except Exception:
            self.gate.unlink(missing_ok=True)
            raise

    def public_status(self):
        headers = {}
        status, _ = self.request("/", source="127.0.0.2", response_headers=headers)
        if headers["revision"] != self.revision:
            return None
        return status

    def restrict(self, prior):
        self.gate.unlink(missing_ok=True)
        if service_state(self.web)["ActiveState"] != "active":
            return
        # A certificate rotation may have replaced the old files. Pin the previously
        # accepted leaf on this local unauthenticated probe of the old listener.
        if prior and prior != self.listener:
            context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
            context.check_hostname = False
            context.verify_mode = ssl.CERT_NONE
            conn = LocalHTTPS(prior["host"], prior["port"], context, "127.0.0.2")
            try:
                conn.connect()
                if digest(conn.sock.getpeercert(binary_form=True)) == prior["certificate"]:
                    conn.request("GET", "/")
                    response = conn.getresponse()
                    if (
                        response.status == 503
                        and response.getheader("X-XA-Ingress-Revision") == prior["revision"]
                    ):
                        return
            except OSError:
                pass
            finally:
                conn.close()
        self.admission(False)

    def stop(self):
        ctl("stop", self.name)
        need(
            not int(service_state(self.name)["MainPID"]),
            "DRAIN_TIMEOUT",
            "Check the previous process and its shutdown logs.",
        )

    def configure(self):
        for path, data in self.units.items():
            publish(path, data)
        execute(["systemctl", "daemon-reload"], code="SYSTEMD_CONFIGURATION")
        for unit in [self.name, self.web] if self.cfg.tls else [self.name]:
            ctl("enable", unit)

    def check_ports(self, previous, active, web):
        # Reading the live namespace avoids temporarily binding ports on a dry run.
        local = {self.cfg.port, self.cfg.adapter}
        public = {self.port, self.web_config.http_port} if self.cfg.tls else set()
        need(local.isdisjoint(public), "PORT_CONFLICT", "Use separate ingress and loopback ports.")
        expected = set()
        if active:
            expected.update(previous.get("loopback", []))
        if web:
            expected.update(previous.get("public", []))
        check = (local | public) - expected
        if not check:
            return
        for table in (Path("/proc/net/tcp"), Path("/proc/net/tcp6")):
            if not table.exists():
                continue
            with table.open() as listing:
                for line in listing:
                    row = line.split()
                    if len(row) > 3 and row[3] == "0A":
                        port = int(row[1].split(":")[-1], 16)
                        need(
                            port not in check,
                            "PORT_IN_USE",
                            "Resolve the conflicting listener before deployment.",
                            actual=port,
                        )

    def ports(self):
        return dict(
            loopback=[self.cfg.port, self.cfg.adapter],
            public=[self.port, self.web_config.http_port] if self.cfg.tls else [],
        )

    def validate_ingress(self):
        import tempfile

        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "nginx.conf"
            path.write_bytes(
                self.units[self.nginx].replace(self.web_config.state_directory.encode(), tmp.encode())
            )
            execute(["/usr/sbin/nginx", "-t", "-q", "-c", path], code="NGINX_CONFIG")

    def activate_ingress(self, reload):
        if not self.cfg.tls:
            return
        if service_state(self.web)["ActiveState"] != "active":
            ctl("start", self.web)
        elif reload:
            try:
                live = self.public_status() == 503
            except (OSError, Problem, http.client.HTTPException):
                live = False
            if not live:
                ctl("reload", self.web)

        def restricted():
            try:
                return self.public_status() == 503 and self.request("/api/v1/me")[0] == 401
            except (OSError, Problem, http.client.HTTPException):
                return False

        need(
            wait_for(restricted, 15),
            "INGRESS_NOT_RESTRICTED",
            "Review Nginx configuration and the active certificate.",
        )


def private_master(credentials):
    source = credentials / "master"
    if source.is_symlink() or not source.is_file():
        raise PermissionError("Expected a regular systemd credential")
    mode = source.stat().st_mode & 0o777
    if mode == 0o400:
        return source
    if mode != 0o440:
        raise PermissionError("Unexpected systemd master credential permissions")
    # Some systemd versions only populate credentials during ExecStart.
    # Never fall back to changing the permissions of the supplied key.
    directory = Path(os.environ["RUNTIME_DIRECTORY"])
    info = directory.stat()
    if (
        not directory.is_absolute()
        or directory.is_symlink()
        or info.st_uid != os.geteuid()
        or info.st_mode & 0o077
    ):
        raise PermissionError("Expected a private systemd RuntimeDirectory")
    target = directory / "master"
    with os.fdopen(os.open(target, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o400), "wb") as output:
        output.write(source.read_bytes())
    return target


def serve(path):
    """Called as the non-root Runtime user by the generated unit."""
    p = json.loads(path.read_bytes())
    credentials = Path(os.environ["CREDENTIALS_DIRECTORY"])
    env = {
        **ENV,
        "XA_MASS_DATABASE_URL": p["database"],
        "XA_MASS_DATABASE_USERNAME": p["login"],
        "XA_MASS_DATABASE_PASSWORD_FILE": str(credentials / "postgres"),
        "XA_MASS_DATABASE_DEPLOYMENT_ID": p["id"],
        "XA_MASS_REDIS_SCOPE": p["scope"],
        "XA_MASS_REDIS_URL": (credentials / "redis").read_text().strip(),
        "XA_MASS_ADAPTER_PORT": str(p["adapter"]),
    }
    if p["ca"]:
        env["XA_MASS_DATABASE_ROOT_CERTIFICATE"] = str(credentials / "root-ca")
    command = [
        "/usr/bin/java",
        *([f"-Xms{p['initialHeap']}m"] if p["initialHeap"] else []),
        *([f"-Xmx{p['maxHeap']}m", "-XX:+ExitOnOutOfMemoryError"] if p["maxHeap"] else []),
        "-jar",
        str(Path.cwd() / p["jar"]),
        "--spring.profiles.active=consumer",
        "--server.address=127.0.0.1",
        f"--server.port={p['port']}",
        "--spring.config.location=classpath:/,file:" + p["config"],
        "--spring.web.resources.static-locations=" + (Path.cwd() / "frontend/dist").as_uri() + "/",
    ]
    for provider in p["loginProviders"]:
        command.append(f"--xa.mass.authentication.{provider}.client-secret-file=" + str(credentials / ("login-" + provider)))
    if p["master"]:
        command.append("--xa.mass.scenarios.llm.encryption.key-file=" + str(private_master(credentials)))
    os.execve(command[0], command, env)
