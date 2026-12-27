"""Local process composition. Resource semantics remain with Server and Worker Owners."""
from __future__ import annotations

import argparse
import copy
import hashlib
import http.client as http_client
import io
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import signal
import socket
import subprocess
import sys
import time
import threading
import urllib.request
import urllib.error
import urllib.parse
import uuid

import psutil
import redis
import yaml

PRODUCT = Path(__file__).resolve().parent
REPOSITORY = PRODUCT.parents[1]
PROFILES = {
    "preview": (18500, 18503, "products-websocket", "profile_preview"),
    "consumer": (18182, 18183, "runtime-websocket", "profile_consumer"),
    "default": (18082, None, None, "profile_default"),
}
REDIS_DEFAULT = "redis://127.0.0.1:6379/15"


def child_environment(source=None):
    """Business configuration never comes from the caller's shell."""
    source = os.environ if source is None else source
    permitted = {
        "PATH", "PATHEXT", "SYSTEMROOT", "WINDIR", "COMSPEC", "TEMP", "TMP", "TMPDIR",
        "HOME", "USERPROFILE", "HOMEDRIVE", "HOMEPATH", "APPDATA", "LOCALAPPDATA",
        "PROGRAMDATA", "PROGRAMFILES", "PROGRAMFILES(X86)", "COMMONPROGRAMFILES",
        "JAVA_HOME", "ANDROID_HOME", "ANDROID_SDK_ROOT", "GRADLE_USER_HOME",
        "LANG", "LC_ALL", "TERM", "NUMBER_OF_PROCESSORS", "PROCESSOR_ARCHITECTURE",
        "HTTP_PROXY", "HTTPS_PROXY", "NO_PROXY", "SSL_CERT_FILE", "SSL_CERT_DIR",
    }
    return {key: value for key, value in source.items() if key.upper() in permitted}


def file_object(path, kind="JSON"):
    path = Path(path).resolve()
    if not path.is_file():
        raise ValueError(f"{kind} file does not exist: {path}")
    def unique(pairs):
        result = {}
        for key, value in pairs:
            if key in result:
                raise ValueError(f"Duplicate configuration key: {key}")
            result[key] = value
        return result
    if kind == "YAML":
        class Loader(yaml.SafeLoader):
            pass
        def mapping(loader, node):
            loader.flatten_mapping(node)
            return unique((loader.construct_object(k), loader.construct_object(v)) for k, v in node.value)
        Loader.add_constructor(yaml.resolver.BaseResolver.DEFAULT_MAPPING_TAG, mapping)
        try:
            value = yaml.load(path.read_text(encoding="utf-8-sig"), Loader=Loader)
        except yaml.YAMLError as error:
            raise ValueError(f"Invalid YAML file: {path}") from error
    else:
        value = json.loads(path.read_text(encoding="utf-8-sig"), object_pairs_hook=unique)
    if not isinstance(value, dict):
        raise ValueError(f"{kind} root must be an object: {path}")
    return value


def at(document, *keys, default=None):
    for key in keys:
        if not isinstance(document, dict):
            raise ValueError(f"Expected configuration object before {key}")
        prefix = key + "."
        dotted = {name[len(prefix):]: value for name, value in document.items()
                  if isinstance(name, str) and name.startswith(prefix)}
        if key in document:
            if dotted:
                raise ValueError(f"Do not mix dotted and nested configuration under {key}")
            document = document[key]
        elif dotted:
            document = dotted
        else:
            return default
    return document


def literal(value, name):
    if not isinstance(value, str) or not value.strip() or "${" in value:
        raise ValueError(f"{name} requires an explicit non-empty literal")
    return value


def port(value, name):
    if type(value) is not int or not 1 <= value <= 65535:
        raise ValueError(f"{name} must be an integer in 1..65535")
    return value


CHAT_REFERENCE_MODELS = ("qwen3-0.6b", "qwen3-1.7b")


def read_chat_config(path, option):
    try:
        return file_object(path)
    except (OSError, ValueError):
        raise ValueError(f"{option} requires a readable JSON object with unique keys") from None


def validate_chat_upstream(config, option):
    if not isinstance(config, dict) or set(config) not in ({"endpoint", "model"}, {"endpoint", "model", "apiKey"}):
        raise ValueError(f"{option} requires endpoint and model, with optional apiKey")
    for field in config:
        literal(config[field], f"Chat upstream {field}")
    match = re.fullmatch(r"http://127\.0\.0\.1:([0-9]{1,5})/v1/messages", config["endpoint"])
    if match is None:
        raise ValueError("Chat upstream endpoint must be http://127.0.0.1:<port>/v1/messages")
    return port(int(match[1]), "Chat upstream port")


def load_chat_upstream(path):
    option = "--chat-upstream-config"
    config = read_chat_config(path, option)
    validate_chat_upstream(config, option)
    return config


def load_chat_reference(path):
    option = "--chat-reference-config"
    models = read_chat_config(path, option)
    if set(models) != set(CHAT_REFERENCE_MODELS):
        raise ValueError(f"{option} requires qwen3-0.6b and qwen3-1.7b")
    ports = set()
    for model, upstream in models.items():
        ports.add(validate_chat_upstream(upstream, option))
        if upstream["model"] != model:
            raise ValueError("Chat reference model must match its configuration key")
    if len(ports) != len(models):
        raise ValueError("Chat reference Providers require distinct loopback ports")
    return models


def parse_arguments(arguments=None, *, preview=False):
    parser = argparse.ArgumentParser(
        description="Start one local Server/Adapter with optional Java and Android Workers.",
        epilog="本地开发使用已初始化的 PostgreSQL 和已绑定的 Redis Scope。",
    )
    parser.add_argument("--profile", choices=tuple(PROFILES), default="preview")
    for name in ("runtime-config", "groups", "work-dir", "java-config"):
        parser.add_argument("--" + name, type=Path)
    chat = parser.add_mutually_exclusive_group()
    chat.add_argument("--chat-upstream-config", type=Path,
                      help="Use a separately started loopback Chat Provider for Preview Workers")
    chat.add_argument("--chat-reference-config", type=Path,
                      help="Run the two-model Chat reference workload with separate loopback Providers")
    for name in ("server-port", "adapter-port"):
        parser.add_argument("--" + name, type=int)
    parser.add_argument("--redis-url")
    parser.add_argument("--redis-scope", help="与 PostgreSQL 部署一致的固定 scope")
    parser.add_argument("--java-count", action="append", default=[], metavar="GROUP=COUNT")
    parser.add_argument("--no-java-workers", action="store_true")
    parser.add_argument("--android-count", type=int, default=0, choices=range(4))
    parser.add_argument("--android-device")
    if preview:
        parser.add_argument("--build", action="store_true", help="Build checkout artifacts; unavailable in an extracted ZIP")
    args = parser.parse_args(arguments)
    if preview and args.profile != "preview":
        parser.error("The packaged Preview entry supports only preview")
    if preview and args.android_count:
        parser.error("Preview does not support Android Workers; use the repository root run_local_runtime.py")
    if args.no_java_workers and (args.java_config or args.java_count):
        parser.error("--no-java-workers cannot be combined with Java configuration/counts")
    if args.android_device and not args.android_count:
        parser.error("--android-device requires --android-count")
    return args


def print_scope_warning(settings):
    if settings["temporary_scope"]:
        print(
            f"警告：当前为临时环境（scope={settings['scope']}）。\n"
            "正常退出会删除此 scope 的任务、结果、积分等 Redis 数据及本次私有任务归档；"
            "配置文件和 Worker inventory 保留。\n"
            "需要跨重启保留运行数据，请在启动时显式指定 --redis-scope <固定名称>，并复用同一 --work-dir。",
            file=sys.stderr, flush=True,
        )


def resolve(args, *, product=PRODUCT):
    """Resolve process coordinates only; pass the original business YAML to Spring."""
    product = Path(product).resolve()
    source = (product / "build.gradle").is_file()
    runtime = file_object(args.runtime_config, "YAML") if args.runtime_config else {}
    if at(runtime, "spring", "config") is not None or at(runtime, "spring", "profiles") is not None:
        raise ValueError("Local Runtime YAML must not import hidden coordinates or select another profile")
    http_default, adapter_default, adapter_id, scope_default = PROFILES[args.profile]
    mass = at(runtime, "xa", "mass", default={})
    if args.profile == "preview" and at(mass, "ingress", "portal-origin") is not None:
        raise ValueError("Preview owns the local HTTPS portal origin")
    if any(at(mass,*key.split(".")) is not None for key in
           ("control-plane.database-path","task-retention.database-path","users.seed","scenarios.batch-checks.configuration")):
        raise ValueError("Legacy database paths and seeds require offline import before launching the Runtime")
    server_port = port(args.server_port if args.server_port is not None else at(runtime, "server", "port", default=http_default), "server.port")
    adapter_id = at(mass, "worker-endpoints", "defaults", "WEBSOCKET", default=adapter_id)
    if adapter_id is not None:
        literal(adapter_id, "default WebSocket endpoint")
    configured_port = at(mass, "worker-delivery", "adapter", "instances", adapter_id, "listen-port", default=adapter_default) if adapter_id else None
    adapter_port = args.adapter_port if args.adapter_port is not None else configured_port
    if adapter_port is not None:
        port(adapter_port, "Adapter port")
        if not adapter_id:
            raise ValueError("Configure a default WebSocket Adapter before selecting its port")
    if adapter_port == server_port:
        raise ValueError("Server and Adapter ports must differ")
    for name, value in (("server.address", at(runtime, "server", "address")),
                        ("Adapter listen-host", at(mass, "worker-delivery", "adapter", "instances", adapter_id, "listen-host") if adapter_id else None)):
        if value not in (None, "127.0.0.1"):
            raise ValueError(f"{name}: local launch uses 127.0.0.1")
    redis_url = literal(args.redis_url if args.redis_url is not None else at(mass, "redis", "url", default=REDIS_DEFAULT), "Redis URL")
    scope = args.redis_scope if args.redis_scope is not None else at(mass, "redis", "scope", default=os.environ.get("XA_MASS_REDIS_SCOPE") or scope_default)
    if args.redis_scope is not None or "scope" in at(mass, "redis", default={}):
        literal(scope, "Redis scope")
    scope = scope or os.environ.get("XA_MASS_REDIS_SCOPE")
    if not scope:
        raise ValueError("Supply the stable Redis scope bound to your initialized PostgreSQL deployment")
    temporary_scope = False
    if not re.fullmatch(r"[A-Za-z0-9_-]+", literal(scope, "Redis scope")):
        raise ValueError("Redis scope must contain only letters, digits, underscore and hyphen")
    work = (args.work_dir or (product if args.profile == "preview" else REPOSITORY)).resolve()
    groups = file_object(args.groups) if args.groups else None
    java_config = None
    java_file = args.java_config
    if not args.no_java_workers and (java_file or args.profile == "preview"):
        java_file = (java_file or (REPOSITORY / "worker_simulator_jvm/config/products.json" if source
                                 else product / "worker-simulator/config/products.json")).resolve()
        java_config = file_object(java_file)
        group_configs = java_config.get("workerGroups")
        if not isinstance(group_configs, dict):
            raise ValueError("Java workerGroups must be an object")
        if any(not isinstance(config, dict) for config in group_configs.values()):
            raise ValueError("Each Java Group configuration must be an object")
        counts = {}
        for override in args.java_count:
            group, separator, amount = override.partition("=")
            if not separator or group not in group_configs or group in counts:
                raise ValueError("--java-count requires a unique configured GROUP=COUNT")
            try:
                counts[group] = int(amount)
            except ValueError as error:
                raise ValueError("--java-count requires integer counts") from error
        if "startupPlan" in java_config and counts:
            raise ValueError("Explicit counts cannot replace a file's startupPlan")
        if "startupPlan" in java_config:
            plan = java_config["startupPlan"]
            if not isinstance(plan, dict) or set(plan) != {"workerCounts"}:
                raise ValueError("Local CLI startupPlan supports only workerCounts; use the standalone Worker Simulator Host for other plans")
            selected = plan["workerCounts"]
            if not isinstance(selected, dict):
                raise ValueError("startupPlan.workerCounts must be an object")
            if any(group not in group_configs for group in selected):
                raise ValueError("startupPlan.workerCounts must name configured Java Groups")
        else:
            selected = {}
            for group, config in group_configs.items():
                if group not in counts and "count" not in config:
                    raise ValueError(f"Java Group {group} requires --java-count {group}=N or an explicit count")
                selected[group] = counts[group] if group in counts else config["count"]
            java_config["startupPlan"] = {"workerCounts": selected}
        for group, count in selected.items():
            if type(count) is not int or not 0 <= count <= 15000:
                raise ValueError(f"Java Group {group} count must be an integer in 0..15000")
        if any(config.get("newEnvironment") is True for config in group_configs.values()):
            raise ValueError("Quantity launch preserves inventory; perform an explicit inventory rebuild separately")
        if not any(selected.values()):
            java_config = None
        if java_config:
            java_config["runtimeApiBaseUrl"] = f"http://127.0.0.1:{server_port}"
            # An explicit environment directory owns inventory; otherwise honor file-relative paths.
            inventory = work / "data/scenario-workers"
            if args.java_config and not args.work_dir:
                inventory = Path(java_config.get("sandboxRoot", "./data/scenario-workers"))
                if not inventory.is_absolute():
                    inventory = java_file.parent / inventory
            inventory = inventory.resolve()
            if inventory.parts[-2:] != ("data", "scenario-workers"):
                raise ValueError("Java sandboxRoot must end with data/scenario-workers")
            java_config["sandboxRoot"] = str(inventory)
            java_config["controlPort"] = port(
                java_config.get("controlPort", 18086) if args.java_config else server_port + 4, "Java controlPort")
    elif args.java_count:
        raise ValueError("--java-count requires Java configuration")
    chat_workers = (args.profile == "preview" and not args.no_java_workers
                    and at(mass, "scenarios", "llm", "enabled", default=True) is True)
    chat_upstream, chat_reference = None, None
    if args.chat_upstream_config is not None:
        if not chat_workers:
            raise ValueError("--chat-upstream-config requires enabled Preview Chat Workers")
        chat_upstream = load_chat_upstream(args.chat_upstream_config)
    if args.chat_reference_config is not None:
        if not chat_workers:
            raise ValueError("--chat-reference-config requires enabled Preview Chat Workers")
        chat_reference = load_chat_reference(args.chat_reference_config)
    if (java_config or chat_workers or args.android_count) and adapter_port is None:
        raise ValueError("Workers require a configured default WebSocket Adapter")
    ports = [server_port] + ([adapter_port] if adapter_port else []) + ([java_config["controlPort"]] if java_config else [])
    if len(ports) != len(set(ports)):
        raise ValueError("Server, Adapter and Java Host ports must differ")
    return dict(profile=args.profile, runtime=runtime, runtime_config=args.runtime_config.resolve() if args.runtime_config else None,
                groups=groups, groups_file=args.groups.resolve() if args.groups else None, port=server_port,
                adapter_port=adapter_port, adapter=adapter_id, redis_url=redis_url, scope=scope,
                temporary_scope=temporary_scope, work=work, java_config=java_config, java_file=java_file,
                android_count=args.android_count, android_device=args.android_device, product=product, source=source,
                chat_workers=chat_workers, chat_upstream=chat_upstream, chat_reference=chat_reference,
                captured_runtime=True)


def check_ports(ports):
    for number in ports:
        with socket.socket() as probe:
            if os.name == "nt":
                probe.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
            try:
                probe.bind(("127.0.0.1", number))
            except OSError as error:
                raise RuntimeError(f"Local port {number} is occupied; no existing process was stopped") from error


_connections = threading.local()
# Public development key of administrator 1000 in the built-in users directory. Local launches use the
# built-in directory, so it is not a secret; never use this helper against a remote Runtime.
DEVELOPMENT_ADMIN_KEY = "xak_dev_1000"


def http(base, path, body=None, timeout=6, method=None, headers=None):
    # One connection per calling thread and local endpoint. Never retry mutations.
    if not hasattr(_connections, "items"):
        _connections.items = {}
    address = urllib.parse.urlsplit(base)
    cached = _connections.items.get(base)
    # A lifecycle proof may leave the Lab idle beyond its server keep-alive window.
    # Retire idle connections before the next request, without replaying any request.
    if cached is not None and time.monotonic() - cached[1] >= 5:
        cached[0].close()
        _connections.items.pop(base)
        cached = None
    connection = cached[0] if cached is not None else None
    if connection is None:
        connection = http_client.HTTPConnection(address.hostname, address.port, timeout=timeout)
    connection.timeout = timeout
    if connection.sock:
        connection.sock.settimeout(timeout)
    request_headers = {"Content-Type": "application/json", **(headers or {})}
    if path.startswith("/api/") and "Authorization" not in request_headers:
        request_headers["Authorization"] = f"Bearer {DEVELOPMENT_ADMIN_KEY}"
    try:
        connection.request(method or ("GET" if body is None else "POST"), path,
                           body=None if body is None else json.dumps(body).encode(),
                           headers=request_headers)
        response = connection.getresponse()
        raw = response.read()
        if response.status >= 400:
            raise urllib.error.HTTPError(base + path, response.status, response.reason, response.headers, io.BytesIO(raw))
        _connections.items[base] = (connection, time.monotonic())
        return json.loads(raw)
    except Exception:
        connection.close()
        _connections.items.pop(base, None)
        raise




def digest(path):
    with Path(path).open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def stop_process(process):
    if process.poll() is not None:
        return
    process.terminate()
    try:
        process.wait(timeout=10)
    except subprocess.TimeoutExpired:
        process.kill()
        process.wait(timeout=5)


class Processes:
    def __init__(self, output, cwd):
        self.output, self.cwd = Path(output), Path(cwd)
        self.processes, self.logs, self.peaks = {}, [], {}

    def launch(self, name, args, env):
        self.output.mkdir(parents=True, exist_ok=True)
        stream = (self.output / f"{name}.log").open("wb")
        self.logs.append(stream)
        self.processes[name] = subprocess.Popen(args, cwd=self.cwd, env=env, stdout=stream, stderr=subprocess.STDOUT,
                                                creationflags=subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0)

    def sample(self):
        for name, process in self.processes.items():
            try:
                observed = psutil.Process(process.pid)
                item = self.peaks.setdefault(name, {"rssBytes": 0, "threads": 0, "cpuSeconds": 0})
                item["rssBytes"] = max(item["rssBytes"], observed.memory_info().rss)
                item["threads"] = max(item["threads"], observed.num_threads())
                cpu = observed.cpu_times()
                item["cpuSeconds"] = cpu.user + cpu.system
            except psutil.NoSuchProcess:
                pass

    def check(self):
        for name, process in self.processes.items():
            if process.poll() is not None:
                raise RuntimeError(f"{name} exited ({process.returncode}); see {self.output / (name + '.log')}")
        self.sample()

    def wait_for(self, predicate, seconds, description):
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            self.check()
            try:
                if predicate():
                    return
            except (OSError, ValueError, KeyError):
                pass
            time.sleep(.2)
        raise RuntimeError("Timed out waiting for " + description)

    def close_processes(self):
        failures = []
        for name, process in reversed(list(self.processes.items())):
            try:
                stop_process(process)
            except (OSError, subprocess.TimeoutExpired) as error:
                failures.append(f"{name} PID {process.pid}: {error}")
        for stream in self.logs:
            stream.close()
        return failures


class LocalRun(Processes):
    def __init__(self, settings, *, output=None):
        self.settings = settings
        self.environment = child_environment()
        self.root = settings["product"]
        self.scope, self.redis_url = settings["scope"], settings["redis_url"]
        self.port, self.adapter = settings["port"], settings["adapter"]
        self.url = f"http://127.0.0.1:{self.port}"
        self.host = f"http://127.0.0.1:{settings['java_config']['controlPort']}" if settings["java_config"] else None
        self.sandbox_root = Path(settings["java_config"]["sandboxRoot"]) if settings["java_config"] else None
        super().__init__(output or settings["work"] / "build/runs" / uuid.uuid4().hex, settings["work"])
        self.redis, self.android, self.closed, self.artifacts = None, None, False, {}
        self.proof_database = None
        self.database_environment = {}
        self.chat_workers = {}
        self.chat_private = None
        self.supplier = None

    def preflight(self):
        s = self.settings
        check_ports([self.port] + ([s["adapter_port"]] if s["adapter_port"] else [])
                    + ([s["java_config"]["controlPort"]] if s["java_config"] else []))
        java = shutil.which("java")
        if not java:
            raise RuntimeError("Java 21 is required on PATH")
        result = subprocess.run([java, "-version"], capture_output=True, text=True, check=True, env=child_environment())
        if not re.search(r'version "21[."]', result.stderr + result.stdout):
            raise RuntimeError("Java 21 is required")
        client = redis.Redis.from_url(self.redis_url, socket_timeout=3, socket_connect_timeout=3)
        try:
            if int(client.info("server")["redis_version"].split(".")[0]) < 7:
                raise RuntimeError("Redis 7 or later is required")
        except redis.RedisError as error:
            raise RuntimeError(f"Configured Redis is unavailable ({type(error).__name__})") from error
        finally:
            client.close()
        if s["android_count"]:
            if not s["source"]:
                raise ValueError("Packaged Preview starts packaged Java Workers; Android builds use the source entry")
            import sys
            sys.path.insert(0, str(REPOSITORY / "xa-android"))
            from local_workers import AndroidApps
            self.android = AndroidApps(s["android_count"], s["android_device"], self.url,
                                       s["adapter_port"], self.output, child_environment())
            occupied = {self.port, s["adapter_port"]}
            if s["java_config"]:
                occupied.add(s["java_config"]["controlPort"])
            if any(host_port in occupied for _, _, host_port in self.android.apps):
                raise ValueError("Android Host ports must differ from Server, Adapter and Java Host ports")
            self.android.preflight()

    def stage(self):
        s = self.settings
        source_root = self.root / "build/preview" if s["source"] else self.root
        server_lib = source_root / "server" if s["source"] else source_root / "lib"
        frontend = source_root / "frontend/dist"
        if self.android:
            server_lib = self.android.runtime_root / "lib"
            frontend = self.android.runtime_root / "frontend/dist"
        jars = [p for p in server_lib.glob("xa-mass-server-jvm-*.jar") if not p.name.endswith("-plain.jar")]
        if len(jars) != 1:
            raise RuntimeError("Exactly one staged Server JAR is required")
        stage = self.output / "artifacts"
        stage.mkdir(parents=True, exist_ok=True)
        self.server_jar = stage / jars[0].name
        shutil.copy2(jars[0], self.server_jar)
        self.frontend = stage / "frontend"
        shutil.copytree(frontend, self.frontend)
        if s["java_config"]:
            host = source_root / ("host/lib" if s["source"] else "worker-simulator/lib")
            self.host_lib = stage / "host"
            shutil.copytree(host, self.host_lib)
        if s.get("chat_workers"):
            self.chat_jar = stage / "llm-worker.jar"
            shutil.copy2(source_root / "chat-worker/llm-worker.jar", self.chat_jar)
            if not s.get("chat_upstream") and not s.get("chat_reference"):
                self.chat_fake = stage / "chat_upstream.py"
                shutil.copy2(source_root / "chat_upstream.py", self.chat_fake)
        if s["runtime_config"] and s.get("captured_runtime"):
            self.frozen_runtime = self.output / "runtime.yaml"
            self.frozen_runtime.write_text(yaml.safe_dump(s["runtime"], allow_unicode=True, sort_keys=False), encoding="utf-8")
        self.artifacts = {"server": {"file": self.server_jar.name, "sha256": digest(self.server_jar)},
                          "hostClasspath": [{"file": p.name, "sha256": digest(p)} for p in sorted(self.host_lib.glob("*.jar"))] if s["java_config"] else []}
        if s.get("chat_workers"):
            self.artifacts["chatWorkerJar"] = {"file": self.chat_jar.name, "sha256": digest(self.chat_jar)}
            if not s.get("chat_upstream") and not s.get("chat_reference"):
                self.artifacts["chatUpstreamSha256"] = digest(self.chat_fake)
        frontend_hash = hashlib.sha256()
        for asset in sorted(p for p in self.frontend.rglob("*") if p.is_file()):
            frontend_hash.update(asset.relative_to(self.frontend).as_posix().encode() + b"\0")
            frontend_hash.update(bytes.fromhex(digest(asset)))
        self.artifacts["frontendSha256"] = frontend_hash.hexdigest()

    def server_arguments(self):
        s = self.settings
        command = [shutil.which("java"), "-XX:ActiveProcessorCount=8", "-XX:+ExitOnOutOfMemoryError", "-Xmx2g",
                   "-jar", str(self.server_jar), f"--spring.profiles.active={s['profile']}",
                   "--spring.config.location=classpath:/", "--server.address=127.0.0.1", f"--server.port={self.port}",
                   "--xa.mass.worker-delivery.adapter.remote-base-url=" + self.url,
                   "--spring.web.resources.static-locations=" + self.frontend.as_uri() + "/",
                   "--xa.mass.redis.url=${XA_MASS_LOCAL_REDIS_URL}", f"--xa.mass.redis.scope={self.scope}",
                   "--server.tomcat.accesslog.enabled=true", "--server.tomcat.accesslog.buffered=false",
                   "--server.tomcat.accesslog.rotate=false", "--server.tomcat.accesslog.directory=" + str(self.output),
                   "--server.tomcat.accesslog.prefix=runtime-http", "--server.tomcat.accesslog.suffix=.log",
                   "--server.tomcat.accesslog.pattern=%m %U %s"]
        additional = []
        if s["profile"] == "preview":
            command.append(f"--xa-local-preview-port={self.port}")
        if self.supplier:
            command.append(f"--xa.mass.ingress.portal-origin={self.supplier.gateway.admin_url}")
            command[command.index("--spring.profiles.active=preview")] = "--spring.profiles.active=default"
            additional.append(self.supplier.config.as_uri())
        if s["runtime_config"]:
            additional.append(getattr(self, "frozen_runtime", s["runtime_config"]).as_uri())
        if additional:
            command.append("--spring.config.additional-location=" + ",".join(additional))
        if s["groups"] is not None:
            command.append("--xa.mass.worker-assembly.group-config-json=" + json.dumps(s["groups"], separators=(",", ":")))
        mass = at(s["runtime"], "xa", "mass", default={})
        external = s["profile"] == "preview" and not (s["java_config"] or s["chat_workers"] or s["android_count"])
        if s["adapter_port"] is not None:
            public = f"ws://127.0.0.1:{s['adapter_port']}/api/v1/worker-delivery/websocket"
            if self.supplier:
                public = self.supplier.gateway.websocket_url
            elif external:
                public = at(mass, "worker-endpoints", "endpoints", self.adapter, "public-uri", default=public)
            command += [f"--xa.mass.worker-delivery.adapter.instances.{self.adapter}.listen-port={s['adapter_port']}",
                        f"--xa.mass.worker-delivery.adapter.instances.{self.adapter}.listen-host=127.0.0.1",
                        f"--xa.mass.worker-endpoints.endpoints.{self.adapter}.public-uri={public}"]
        if s["profile"] == "preview" and not self.supplier:
            models = (CHAT_REFERENCE_MODELS if s.get("chat_reference") else
                      [s["chat_upstream"]["model"]] if s.get("chat_upstream") else [])
            if models:
                for i, model in enumerate(models):
                    command.append(f"--xa.mass.scenarios.llm.preview-models[{i}].id={model}")
        return command

    def start(self):
        s = self.settings
        self.output.mkdir(parents=True, exist_ok=True)
        s["work"].mkdir(parents=True, exist_ok=True)
        self.redis = redis.Redis.from_url(self.redis_url, socket_timeout=3)
        if int(self.redis.info("server")["redis_version"].split(".")[0]) < 7:
            raise RuntimeError("Redis 7 or later is required")
        self.stage()
        # Only a proof takes ownership of temporary infrastructure. Local launch uses the configured deployment.
        if self.settings.get("temporary_scope"):
            self.initialize_proof_database()
        if s.get("chat_workers"):
            from preview_supplier import PreviewSupplier
            self.chat_private = self.output / "chat-private"
            self.chat_private.mkdir(mode=0o700)
            self.supplier = PreviewSupplier(self, DEVELOPMENT_ADMIN_KEY)
        self.launch("server", self.server_arguments(), self.server_process_environment())
        self.wait_for(lambda: http(self.url, "/actuator/health/readiness").get("status") == "UP", 90, "Server readiness")
        if self.supplier:
            self.supplier.gateway.start()
        if s["java_config"]:
            self.worker_config_path = self.output / "worker-simulator.json"
            self.worker_config_path.write_text(json.dumps(s["java_config"], indent=2) + "\n", encoding="utf-8")
            self.launch("host", [shutil.which("java"), *(self.supplier.java if self.supplier else []), "-XX:ActiveProcessorCount=8", "-XX:+ExitOnOutOfMemoryError", "-Xmx1g",
                                "-cp", str(self.host_lib / "*"), "com.xa.mass.workersimulator.WorkerSimulatorMain",
                                "--config", str(self.worker_config_path)], dict(self.environment))
            self.wait_for(self.host_ready, 90, "Java Worker identities")
            self.wait_for(self.connected, 60, "Java Worker connections")
        if s.get("chat_workers"):
            self.start_chat_workers()
        if self.android:
            self.android.start()
            self.wait_for(lambda: self.network_connected(self.android.worker_ids()), 90, "Android Worker connections")
        self.write_record()
        return self

    def start_chat_workers(self):
        private = self.chat_private
        def write_config(filename, values):
            path = private / filename
            with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w",
                           encoding="utf-8") as stream:
                json.dump(values, stream)
            return path

        aliases = ("alpha", "beta")
        def provider(values, names, health):
            return {"endpoint": values["endpoint"], "models": [values["model"]],
                    **({"apiKeys": values["apiKey"]} if "apiKey" in values else {}),
                    "maxParallel": len(names), "awaitHealth": health,
                    "clientWorkerKeys": ["preview-chat-" + alias for alias in names]}
        external = self.settings.get("chat_upstream")
        reference = self.settings.get("chat_reference")
        if reference is not None:
            small, large = (reference[model] for model in CHAT_REFERENCE_MODELS)
            providers = {"provider-a": provider(small, aliases, True),
                         "provider-b": provider(large, ("gamma",), True)}
            aliases = (*aliases, "gamma")
        elif external is not None:
            providers = {"preview-local": provider(external, aliases, False)}
        else:
            keys = {alias: "xa_chat_fixture_" + secrets.token_urlsafe(32) for alias in aliases}
            upstream = {"keys": keys}
            # Keep the loopback endpoint stable across restarts of this reviewed fixture.
            port_file = self.supplier.state / "upstream.port"
            if port_file.exists():
                upstream["port"] = port(int(port_file.read_text()), "Preview model port")
            if probe := self.settings.get("chat_proof_dir"):
                upstream["probe"] = str(Path(probe).resolve())
            address = private / "upstream-ready.json"
            self.launch("chat-upstream", [sys.executable, str(self.chat_fake),
                        str(write_config("upstream.json", upstream)), str(address)], dict(self.environment))
            self.wait_for(address.is_file, 15, "Chat upstream")
            model_port = file_object(address)["port"]
            if not port_file.exists():
                port_file.write_text(str(model_port))
            endpoint = f"http://127.0.0.1:{model_port}/v1/messages"
            providers = {"preview-fixture": provider({"endpoint": endpoint, "model": "preview-chat",
                         "apiKey": [keys[alias] for alias in aliases]}, aliases, True)}
        status = private / "worker-status.json"
        config = write_config("worker.json", self.supplier.configure(providers))
        self.launch("chat-host", self.supplier.approve(config), dict(self.environment))

        def connected():
            if not status.is_file():
                return False
            rows = {row["clientWorkerKey"]: row["workerId"] for row in file_object(status)["replicas"]
                    if row["state"] == "socket_open" and row["workerId"]}
            workers = {alias: rows["preview-chat-" + alias] for alias in aliases}
            if len(set(workers.values())) != len(workers) or not self.network_connected(list(workers.values())):
                return False
            self.chat_workers = workers
            return True
        self.wait_for(connected, 30, "Chat Worker identities and WebSocket routes")

    def initialize_proof_database(self):
        s = self.settings
        import importlib.util
        script = Path(__file__).with_name("test_postgres.py")
        spec = importlib.util.spec_from_file_location("xa_proof_pg", script)
        fixture = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(fixture)
        self.proof_database = fixture.TestPostgres().__enter__()
        batch = s.get("batch_seed", "preview") if s["profile"] == "preview" else None
        self.database_environment = self.proof_database.initialize(self.server_jar, self.scope, batch=batch)

    def server_process_environment(self):
        env = dict(self.environment)
        # Explicit parent-to-child secret transport, never read from the invoking shell.
        env["XA_MASS_LOCAL_REDIS_URL"] = self.redis_url
        for field in ("URL","USERNAME","PASSWORD_FILE","DEPLOYMENT_ID","ROOT_CERTIFICATE"):
            key = "XA_MASS_DATABASE_" + field
            if key in os.environ:
                env[key] = os.environ[key]
        env.update(self.database_environment)
        return env

    def host_ready(self):
        workers = http(self.host, "/lab/v1/workers")["workers"]
        plan = self.settings["java_config"].get("startupPlan", {})
        counts = plan.get("workerCounts")
        if counts is not None:
            return all(sum(w.get("runtimeState") == "RUNNING" and bool(w.get("workerId"))
                           for w in workers if w["workerGroupId"] == group) == count for group, count in counts.items())
        return all(w.get("workerId") and w.get("runtimeState") == "RUNNING" for w in workers)

    def network_connected(self, ids):
        if not ids:
            return False
        for offset in range(0, len(ids), 100):
            batch = ids[offset:offset + 100]
            states = http(self.url, f"/api/v1/runtime-view/endpoint-managers/{self.adapter}/workers:network-observe", batch).get("statesByWorkerId", {})
            if any(states.get(worker) != "connected" for worker in batch):
                return False
        return True

    def connected(self):
        workers = http(self.host, "/lab/v1/workers")["workers"]
        ids = [w["workerId"] for w in workers if w.get("runtimeState") == "RUNNING" and w.get("workerId")]
        return self.network_connected(ids)

    def write_record(self):
        s = self.settings
        record = dict(scope=self.scope, url=self.url, host=self.host, profile=s["profile"],
                      adapter=self.adapter, adapterPort=s["adapter_port"], artifacts=self.artifacts,
                      javaCounts=s["java_config"].get("startupPlan", {}).get("workerCounts") if s["java_config"] else {},
                      seed=s["java_config"].get("seed", 0) if s["java_config"] else None,
                      androidCount=s["android_count"], chatWorkers=self.chat_workers, pids={name: p.pid for name, p in self.processes.items()},
                      workDir=str(s["work"]), sandboxRoot=str(self.sandbox_root) if self.sandbox_root else None,
                      temporaryScope=s["temporary_scope"],
                      runtimeConfig=str(s["runtime_config"]) if s["runtime_config"] else None,
                      groupsFile=str(s["groups_file"]) if s["groups_file"] else None)
        if s["profile"] == "preview":
            print(f"Preview Console: {self.url}/", flush=True)
            if at(s["runtime"], "xa", "mass", "scenarios", "llm", "enabled", default=True):
                print(f"Preview XA LLM: {self.url}/llm/", flush=True)
        if self.supplier:
            record["consoleHttps"] = self.supplier.gateway.admin_url
            print("Preview HTTPS: " + record["consoleHttps"], flush=True)
        (self.output / "run.json").write_text(json.dumps(record, indent=2) + "\n", encoding="utf-8")

    def close(self):
        if self.closed:
            return
        self.closed = True
        failures = []
        if self.android:
            failures += self.android.close()
        failures += self.close_processes()
        if self.supplier:
            self.supplier.gateway.stop()
        if self.chat_private is not None:
            try:
                shutil.rmtree(self.chat_private)
            except OSError as error:
                failures.append("Preview Chat private files: " + type(error).__name__)
        if self.redis:
            try:
                if self.settings["temporary_scope"] and not failures:
                    if not re.fullmatch(r"test_products_[0-9a-f]{32}", self.scope):
                        raise RuntimeError("Refusing unsafe temporary scope cleanup")
                    prefix = f"xa_mass:{self.scope}:".encode()
                    batch = []
                    for key in self.redis.scan_iter(match=prefix + b"*", count=1000):
                        if not key.startswith(prefix):
                            raise RuntimeError("Unexpected cleanup key")
                        batch.append(key)
                        if len(batch) == 1000:
                            self.redis.unlink(*batch)
                            batch.clear()
                    if batch:
                        self.redis.unlink(*batch)
            except Exception as error:
                failures.append(f"Redis scope {self.scope}: {type(error).__name__}")
            finally:
                self.redis.close()
        if self.proof_database:
            self.proof_database.close()
        if failures:
            raise RuntimeError("Cleanup incomplete: " + "; ".join(failures))

    def __enter__(self):
        try:
            return self.start()
        except BaseException:
            self.close()
            raise

    def __exit__(self, *_):
        self.close()
