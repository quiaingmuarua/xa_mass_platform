#!/usr/bin/env python3
"""Start external Java consumers on a local packaged Runtime or a pinned staging deployment."""

import argparse
import contextlib
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import signal
import socket
import stat
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
from urllib.parse import urlsplit
import uuid
import zipfile


class ProofFailure(Exception):
    """Messages in this exception are safe for the published report."""


CHANNEL_ID = re.compile(r"rpc-[0-9a-f]{32}")
WORKER_ID = re.compile(r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
MESSAGE_ID = re.compile(r"(?:invoice-[a-f0-9]{32}-[a-z]{1,16}|rejected-[a-f0-9]{32})")
OPERATIONS = {
    "bootstrap", "admin-identity", "group-register", "pool-create", "project-create", "operator-create",
    "provider-create", "key-issue", "unbound-pool-denial", "project-update", "channel-prepare",
    "operator-identity", "channel-read", "admin-denial", "worker-readiness",
    "selector-denial", "invoice-call", "invoice-verify", "delayed-call", "delayed-take", "consumption-check",
    "exclusive-executions",
}


def require(condition, message):
    if not condition:
        raise ProofFailure(message)


def file_hash(path):
    digest = hashlib.sha256()
    with path.open("rb") as src:
        for block in iter(lambda: src.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def unpack(path, dest, component, version, commit, checksum):
    require(file_hash(path) == checksum, f"{component} archive checksum mismatch")
    root = f"xa-mass-{component}-{version}"
    with zipfile.ZipFile(path) as archive:
        seen = set()
        for member in archive.infolist():
            parts = member.filename.removesuffix("/").split("/")
            kind = stat.S_IFMT(member.external_attr >> 16)
            require(parts[0] == root and not any(p in ("", ".", "..") for p in parts)
                    and "\\" not in member.filename and kind in (0, stat.S_IFREG, stat.S_IFDIR)
                    and tuple(parts) not in seen, f"Unsafe or duplicate {component} archive entry")
            seen.add(tuple(parts))
        manifest = json.loads(archive.read(f"{root}/manifest.json"))
        require(manifest.get("version") == version and manifest.get("gitCommit") == commit,
                f"{component} manifest identity mismatch")
        if component == "server-runtime":
            require(manifest.get("schemaVersion") == 6
                    and manifest.get("serverJar") == f"lib/xa-mass-server-jvm-{version}.jar"
                    and "consumer" in manifest.get("springProfiles", []), "Invalid Runtime manifest")
        else:
            require(manifest.get("schemaVersion") == 2 and manifest.get("repository") == "repository",
                    "Expected a schema-2 SDK containing the independent consumer example")
        archive.extractall(dest)
    return dest / root, manifest


def seeds(path, key, *, mixed=False):
    admin_permissions = ["platform.use", "platform.manage", "projects.manage", "projects.observe", "users.manage", "runtime.view"]
    operator_permissions = ["platform.use"]
    if mixed:
        admin_permissions.extend(["batch-checks.configuration", "batch-checks.tasks", "credits.manage", "credits.view"])
        operator_permissions.extend(["batch-checks.tasks", "credits.view"])
    roles = [
        {"id": "admin", "label": "Admin", "permissions": admin_permissions,
         "taskScope": "all", "projectScope": "all", "home": "/runtime/workers"},
        {"id": "operator", "label": "Operator", "permissions": operator_permissions,
         "taskScope": "own", "projectScope": "assigned", "home": "/runtime/tasks"},
    ]
    if mixed:
        roles.append({"id": "fleet-reader", "label": "Fleet observer", "permissions": ["runtime.view", "console.view"],
                      "taskScope": "own", "projectScope": "assigned", "home": "/runtime/workers"})
    admin = {"userId": "1000", "displayName": "Nightly administrator", "role": "admin", "allProjects": True,
             "projectIds": [], "accessKeySha256": hashlib.sha256(key.encode()).hexdigest()}
    path.write_text(json.dumps({"roles": roles, "users": [admin]}), encoding="utf-8")


def local_ports():
    with contextlib.ExitStack() as stack:
        sockets = [stack.enter_context(socket.socket()) for _ in range(4)]
        for listener in sockets:
            listener.bind(("127.0.0.1", 0))
        return [listener.getsockname()[1] for listener in sockets]


def start(name, command, cwd, env, logs, processes):
    cwd.mkdir(parents=True, exist_ok=True)
    with (logs / f"{name}.log").open("wb") as log:
        process = subprocess.Popen(command, cwd=cwd, env=env, stdin=subprocess.DEVNULL,
                                   stdout=log, stderr=subprocess.STDOUT, start_new_session=True)
    processes[name] = process
    return process


def stop(process):
    if process.poll() is not None:
        return "exited"
    with contextlib.suppress(ProcessLookupError):
        os.killpg(process.pid, signal.SIGTERM)
    try:
        process.wait(timeout=12)
        return "terminated"
    except subprocess.TimeoutExpired:
        with contextlib.suppress(ProcessLookupError):
            os.killpg(process.pid, signal.SIGKILL)
        process.wait(timeout=10)
        return "killed"


def wait_for(process, name, timeout, monitors=()):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        for label, monitored in monitors:
            require(monitored.poll() is None, f"{label} exited unexpectedly")
        code = process.poll()
        if code is not None:
            require(code == 0, f"{name} exited with status {code}")
            return
        time.sleep(0.2)
    raise ProofFailure(f"{name} timed out")


def ready(server, base):
    deadline = time.monotonic() + 90
    local = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    while time.monotonic() < deadline:
        require(server.poll() is None, "Runtime exited before readiness")
        try:
            with local.open(base + "/actuator/health/readiness", timeout=2) as response:
                if json.load(response).get("status") == "UP":
                    return
        except (OSError, urllib.error.URLError):
            pass
        time.sleep(0.25)
    raise ProofFailure("Runtime readiness timed out")


def worker_ids(value):
    require(isinstance(value, dict) and value.keys() == {"blue", "amber"}
            and all(isinstance(v, str) and WORKER_ID.fullmatch(v) for v in value.values()), "Malformed Host identities")
    return value


def caller_evidence(log, expected, channel=None, run_id=None):
    with log.open(encoding="utf-8", errors="replace") as src:
        last = next((line for line in reversed(src.readlines()) if line.strip()), "")
    try:
        evidence = json.loads(last)
    except ValueError:
        raise ProofFailure("Caller summary missing") from None
    for key, value in expected.items():
        require(isinstance(evidence, dict) and type(evidence.get(key)) is type(value)
                and evidence[key] == value, f"Caller evidence mismatch for {key}")
    task = evidence.get("channelTaskId")
    require(isinstance(task, str) and CHANNEL_ID.fullmatch(task), "Invalid channel identity in caller evidence")
    result = {key: evidence[key] for key in expected}
    result["channelTaskId"] = task
    if channel is None:
        result["hotWorkerIdsBeforeBinding"] = worker_ids(evidence.get("hotWorkerIdsBeforeBinding"))
        for key in ("prepareBeforeBindingStatus", "prepareBeforeBindingCode"):
            require(type(evidence.get(key)) is int and 0 <= evidence[key] <= 99999, "Malformed admission receipt")
            result[key] = evidence[key]
        return result
    require(channel == task, "Execution used a different channel")
    require(evidence.get("rejectedMessageId") == f"rejected-{run_id}", "Missing rejected selector evidence")
    result["rejectedMessageId"] = evidence["rejectedMessageId"]
    workers = worker_ids(evidence.get("workerIdsByCohort"))
    result["workerIdsByCohort"] = workers
    rows = evidence.get("routeChecks")
    count = evidence.get("resultsVerified")
    require(type(count) is int and count > 0 and isinstance(rows, list) and len(rows) == count,
            "Incomplete execution evidence")
    result["resultsVerified"] = count
    cohorts = evidence.get("cohortsVerified")
    require(isinstance(cohorts, list) and len(cohorts) == len(workers) and all(isinstance(c, str) for c in cohorts)
            and set(cohorts) == workers.keys(), "Malformed cohort evidence")
    result["cohortsVerified"] = cohorts
    result["routeChecks"] = []
    for row in rows:
        require(isinstance(row, dict) and isinstance(row.get("messageId"), str)
                and MESSAGE_ID.fullmatch(row["messageId"]) and f"-{run_id}-" in row["messageId"]
                and row.get("cohort") in ("blue", "amber"), "Malformed execution coordinates")
        require(all(isinstance(row.get(k), str) and WORKER_ID.fullmatch(row[k])
                    for k in ("expectedWorkerId", "actualWorkerId")), "Malformed execution Worker ID")
        require(all(type(row.get(k)) is int for k in ("expectedTotal", "actualTotal")), "Malformed invoice totals")
        result["routeChecks"].append({k: row[k] for k in
                                      ("messageId", "cohort", "expectedWorkerId", "actualWorkerId",
                                       "expectedTotal", "actualTotal")})
    return result


def dependency_hashes(example, version):
    result = {}
    for app in ("caller", "worker"):
        rows = (example / app / "build/release-dependencies.txt").read_text(encoding="utf-8").splitlines()
        require(rows and all(re.fullmatch(r"com\.xa\.mass:xa-mass-[a-z-]+:" + re.escape(version)
                                          + r" [0-9a-f]{64}", row) for row in rows),
                f"Missing or invalid verified dependencies for {app}")
        result[app] = dict(row.split() for row in rows)
    return result


def batch_evidence(name, log):
    # The packed Java Caller owns the verdict. Only its declared public coordinates enter artifacts.
    with log.open(encoding="utf-8") as stream:
        receipt = json.loads(next(line for line in reversed(stream.readlines()) if line.strip()))
    require(isinstance(receipt, dict) and receipt.get("passed") is True, "Missing Batch phase receipt")
    keys = {
        "configure-registration": ("group", "pool", "firstActivation", "operatorCatalogVerified", "activeFingerprint"),
        "fleet-ready": ("consumerUserId", "observerUserId", "consumerPreviewDenied", "verifiedProfiles",
                        "group", "poolName", "workerIds"),
        "batch-offline": ("offlineWorkerId", "otherHot"),
        "batch-submit": ("ordinary", "restricted"), "batch-progress": ("ordinary", "restrictedPending"),
        "batch-recovered": ("recoveredWorkerId",), "batch-verify": ("ordinary", "restricted", "workerIds"),
    }[name]
    safe = {"passed": True, "checkId": receipt["checkId"]}
    for key in keys:
        value = receipt[key]
        if key in ("ordinary", "restricted"):
            value = {k: value[k] for k in ("taskId", "createRequestId", "debitRequestId", "items", "executors",
                                           "creditsCharged", "ledgerSequence", "itemIdDigest") if k in value}
            if "exports" in receipt[key]:
                value["exports"] = {k: receipt[key]["exports"][k] for k in ("all", "matched", "unmatched")}
        elif key == "workerIds":
            require(isinstance(value, dict) and all(WORKER_ID.fullmatch(i) for i in value.values()),
                    "Invalid Worker IDs in Batch phase receipt")
            value = {k: value[k] for k in ("blue", "amber", "java3", "java4", "java5", "java6", "java7", "java8",
                                            "lab1", "lab2", "lab3")}
        safe[key] = value
    return safe


def confirm_wrong_receipt_rejected(caller, work, witnesses, caller_env, logs, processes, monitors):
    with tempfile.TemporaryDirectory(dir=work) as temporary:
        alternate = Path(temporary)
        registration = alternate / "registration"
        shutil.copytree(witnesses / "registration", registration)
        path = registration / "lab2-receipts.jsonl"
        rows = path.read_text(encoding="utf-8").splitlines()
        require(bool(rows), "No restricted receipt for negative reconciliation")
        wrong = json.loads((registration / "lab1-ready.json").read_text(encoding="utf-8"))["workerId"]
        original = json.loads(rows[0])
        require(WORKER_ID.fullmatch(wrong) and original["workerId"] != wrong, "Missing distinct witness for negative reconciliation")
        rows[0] = json.dumps({**original, "workerId": wrong})
        path.write_text("\n".join(rows) + "\n", encoding="utf-8")
        proc = start("wrong-receipt", [caller, "batch-verify"], work / "caller",
                     {**caller_env, "XA_NIGHTLY_WITNESS_DIR": str(alternate)}, logs, processes)
        try:
            wait_for(proc, "Negative reconciliation", 240, monitors)
        except ProofFailure:
            if proc.poll() not in (None, 0) and "Host execution identity or answer differs" in (
                    logs / "wrong-receipt.log").read_text(encoding="utf-8", errors="replace"):
                return
            raise
        raise ProofFailure("Mismatched Android Worker receipt was admitted")


def clear_scope(redis_url, scope, env):
    require(re.fullmatch(r"test_independent_[0-9a-f]{32}", scope), "Invalid owned Redis scope")
    pattern = f"xa_mass:{scope}:*"

    def command(*args):
        proc = subprocess.run(["redis-cli", "-u", redis_url, "--json", *args], env=env,
                              capture_output=True, text=True, timeout=10, check=False)
        require(proc.returncode == 0, "Redis cleanup command failed")
        return json.loads(proc.stdout)

    def scan():
        cursor = "0"
        while True:
            cursor, keys = command("SCAN", cursor, "MATCH", pattern, "COUNT", "100")
            require(isinstance(keys, list) and all(k.startswith(pattern[:-1]) for k in keys),
                    "Unexpected Redis cleanup key")
            yield keys
            if str(cursor) == "0":
                return

    removed = 0
    for keys in scan():
        if keys:
            removed += command("UNLINK", *keys)
    require(sum(len(keys) for keys in scan()) == 0, "Owned Redis scope still contains keys")
    return {"attempted": True, "passed": True, "keysRemoved": removed, "keysRemaining": 0}


def caller_diagnostic(tail, stage):
    for line in reversed(tail.splitlines()):
        if line.startswith("NIGHTLY_DIAGNOSTIC "):
            try:
                data = json.loads(line.removeprefix("NIGHTLY_DIAGNOSTIC "))
            except ValueError:
                return None
            if (not isinstance(data, dict) or data.get("stage") != stage
                    or not isinstance(data.get("operation"), str) or data["operation"] not in OPERATIONS):
                return None
            result = {"stage": stage, "operation": data["operation"]}
            for key, upper in (("completedChecks", 3), ("httpStatus", 599), ("code", 99999)):
                if type(data.get(key)) is int and 0 <= data[key] <= upper:
                    result[key] = data[key]
            task = data.get("channelTaskId")
            if isinstance(task, str) and CHANNEL_ID.fullmatch(task):
                result["channelTaskId"] = task
            if isinstance(data.get("messageId"), str) and MESSAGE_ID.fullmatch(data["messageId"]):
                result["messageId"] = data["messageId"]
            return result
    return None


def gradle_failure(tail):
    # Use Gradle's own failure section. Source lines and the last scheduled task do not identify a cause.
    task = r":(?:caller|worker):(?:compileJava|processResources|classes|jar|startScripts|installDist|verifyReleaseDependencies)"
    log = "\n" + tail.replace("\r\n", "\n")
    result = {"failureKind": "unknown"}
    _, heading, problem = ("\n" + log).rpartition("\n* What went wrong:\n")
    problem = problem.partition("\n* ")[0] if heading else ""
    failed = re.search(rf"^Execution failed for task '({task})'\.$", problem, re.MULTILINE)
    if not failed:
        failed = re.search(rf"^> Task ({task}) FAILED$", log, re.MULTILINE)
    if failed:
        result["failedTask"] = failed[1]

    if re.search(r"^[ \t]*> Could not resolve all (?:files|dependencies|artifacts|task dependencies) for configuration ",
                 problem, re.MULTILINE):
        result["failureKind"] = "dependency-resolution"
    elif failed and failed[1].endswith(":compileJava") and re.search(
            r"^> Compilation failed; see the compiler ", problem, re.MULTILINE):
        result["failureKind"] = "compilation"
    elif failed and failed[1].endswith(":verifyReleaseDependencies") and re.search(
            r"^> (?:Unexpected XA Mass modules in (?:caller|worker)|Resolved com\.xa\.mass:[\w.:-]+ differs from the SDK ZIP)$",
            problem, re.MULTILINE):
        result["failureKind"] = "sdk-dependency-verification"
    elif (not heading and re.search(r'^Exception in thread "main" ', log, re.MULTILINE)
          and re.search(r"^[ \t]+at org\.gradle\.wrapper\.(?:Download|Install)(?:\$1)?\.", log, re.MULTILINE)):
        result["failureKind"] = "wrapper-bootstrap"
    return result


def failure_diagnostics(logs, stage, gradle_exit):
    # JVM logs may contain credentials or payloads. Export only types and the caller's checked fields.
    result = {}
    for path in sorted(logs.glob("*.log")):
        with path.open("rb") as stream:
            stream.seek(max(0, path.stat().st_size - 32768))
            tail = stream.read().decode("utf-8", "replace")
        classes = set(re.findall(r"\b(?:[a-z]\w*\.)+[A-Z]\w*(?:Exception|Error)\b", tail))
        if path.stem == "gradle":
            classes &= {"java.io.IOException", "java.net.ConnectException", "java.net.SocketTimeoutException",
                        "java.net.UnknownHostException", "java.lang.RuntimeException", "org.gradle.api.GradleException"}
        result[path.stem] = {"bytes": path.stat().st_size, "exceptionClasses": sorted(classes)[:10]}
        if path.stem == "gradle" and stage == "build-consumers":
            # A launch failure or timeout can leave an incomplete log. Only attribute a confirmed nonzero exit.
            result[path.stem].update(gradle_failure(tail) if gradle_exit not in (None, 0) else {"failureKind": "unknown"})
        elif path.stem in ("provision", "bind", "execute"):
            diagnostic = caller_diagnostic(tail, path.stem)
            if diagnostic:
                result[path.stem]["caller"] = diagnostic
        elif path.stem in ("configure-registration", "fleet-ready", "fleet-restored", "batch-offline", "batch-submit",
                           "batch-progress", "batch-recovered", "batch-verify"):
            for line in reversed(tail.splitlines()):
                if line.startswith("REGISTRATION_DIAGNOSTIC "):
                    try:
                        detail = json.loads(line.removeprefix("REGISTRATION_DIAGNOSTIC "))
                    except ValueError:
                        break
                    if isinstance(detail, dict):
                        api = {k: detail[k] for k in ("httpStatus", "errorCode")
                               if type(detail.get(k)) is int and 0 <= detail[k] <= 99999}
                        if type(detail.get("outcomeUnconfirmed")) is bool:
                            api["outcomeUnconfirmed"] = detail["outcomeUnconfirmed"]
                        if isinstance(detail.get("requestId"), str) and re.fullmatch(r"[A-Za-z0-9_.-]{1,128}", detail["requestId"]):
                            api["requestId"] = detail["requestId"]
                        if api:
                            result[path.stem]["api"] = api
                    break
    return result


def known_ids(work):
    identities = {}
    channel = work / "channel"
    if channel.is_file():
        task = channel.read_text(encoding="utf-8", errors="replace").strip()
        if CHANNEL_ID.fullmatch(task):
            identities["channelTaskId"] = task
    workers = {}
    for cohort in ("blue", "amber"):
        try:
            entry = json.loads((work / "witnesses" / f"{cohort}-ready.json").read_text(encoding="utf-8"))
        except (OSError, ValueError):
            continue
        if isinstance(entry, dict) and entry.get("cohort") == cohort:
            worker = entry.get("workerId")
            if isinstance(worker, str) and WORKER_ID.fullmatch(worker):
                workers[cohort] = worker
    if workers:
        identities["readyWorkerIds"] = workers
    coordinates = work / "witnesses/registration/task-coordinates.json"
    if coordinates.is_file():
        try:
            tasks = json.loads(coordinates.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            tasks = {}
        identities["batchTasks"] = {}
        for cohort in ("ordinary", "restricted"):
            values = tasks.get(cohort) if isinstance(tasks, dict) else None
            if isinstance(values, dict):
                identities["batchTasks"][cohort] = {
                    name: value for name, value in values.items()
                    if name in ("createRequestId", "debitRequestId", "taskId") and isinstance(value, str)
                    and re.fullmatch(r"[A-Za-z0-9_-]{1,128}", value)}
    return identities


@contextlib.contextmanager
def private_workdir(cleanup):
    directory = tempfile.TemporaryDirectory(prefix="xa-independent-runtime-", dir="/tmp" if os.name == "posix" else None)
    path = Path(directory.name).resolve()
    try:
        yield path
    finally:
        directory.cleanup()
        cleanup["temporaryFilesRemoved"] = True


def deployed_coordinates(version, commit):
    coordinates = json.loads(os.environ["INDEPENDENT_DEPLOYMENT"])
    require(isinstance(coordinates, dict) and coordinates.get("version") == version
            and coordinates.get("gitCommit") == commit, "SDK and deployment Release identities differ")
    for field in ("runtimeUrl", "workerUrl"):
        address = urlsplit(coordinates[field])
        require(address.scheme == "https" and address.hostname and not address.username and not address.password
                and not address.query and not address.fragment and address.path in ("", "/"),
                "Expected a deployment HTTPS origin")
    for field in ("group", "project", "pool"):
        require(re.fullmatch(r"[a-z0-9][a-z0-9_-]{0,63}", coordinates[field]), "Invalid deployment resource ID")
    for field in ("providerUserId", "consumerUserId"):
        require(re.fullmatch(r"[1-9a-z][0-9a-z]{3,8}", coordinates[field]), "Invalid deployment user ID")
    require(coordinates["providerUserId"] != coordinates["consumerUserId"], "Deployment needs two distinct users")
    require(CHANNEL_ID.fullmatch(coordinates["rpcTaskId"]), "Invalid deployment channel")
    return coordinates


def save_key(path, environment_name):
    key = os.environ[environment_name]
    require(re.fullmatch(r"xak_[A-Za-z0-9_-]+", key), "Invalid deployment access key")
    with open(path, "x", encoding="utf-8", opener=lambda name, flags: os.open(name, flags, 0o600)) as stream:
        stream.write(key)


def local_runtime(args, example, runtime, manifest, work, coordinates, scope, app_env, processes, stack):
    # Consume the gateway shipped in this exact SDK even when launched from a checkout.
    sys.path.insert(0, str(example))
    try:
        from staging_ingress.gateway import Gateway
        from test_postgres import TestPostgres
    finally:
        sys.path.pop(0)
    http, adapter, public_http, public_https = local_ports()
    gate = stack.enter_context(Gateway(work / "gateway", http, adapter, provider_group=coordinates["group"],
                                       http_port=public_http, https_port=public_https))
    trust = work / "gateway.p12"
    keytool = str(Path(app_env["JAVA_HOME"]) / "bin/keytool") if app_env.get("JAVA_HOME") else "keytool"
    subprocess.run([keytool, "-importcert", "-noprompt", "-storetype", "PKCS12", "-keystore", str(trust),
                    "-storepass", "changeit", "-alias", "local-ingress", "-file", str(gate.ca_file)],
                   env=app_env, capture_output=True, check=True, timeout=30)
    admin_key = "xak_" + secrets.token_urlsafe(32)
    seed = work / "users.json"
    seeds(seed, admin_key, mixed=bool(getattr(args, "android_serial", None)))
    server_env = {**app_env, "SERVER_PORT": str(http), "XA_MASS_ADAPTER_PORT": str(adapter),
                  "XA_MASS_REDIS_URL": args.redis_url, "XA_MASS_REDIS_SCOPE": scope}
    pg = stack.enter_context(TestPostgres())
    java = str(Path(app_env["JAVA_HOME"]) / "bin/java") if app_env.get("JAVA_HOME") else "java"
    command = [java, "-jar", str(runtime / manifest["serverJar"]), "--server.address=127.0.0.1",
               "--spring.profiles.active=consumer",
               "--xa.mass.scenarios.messages.enabled=false", "--xa.mass.worker-provider.group-id=" + coordinates["group"],
               "--xa.mass.worker-endpoints.endpoints.runtime-websocket.public-uri=" + gate.websocket_url,
               "--spring.web.resources.static-locations=" + (runtime / "frontend/dist").as_uri() + "/"]
    if getattr(args, "android_serial", None):
        baseline = runtime / "examples/batch-checks"
        batch = baseline / "batch-checks-configuration.json"
        command.extend(["--spring.config.additional-location=" + (baseline / "batch-checks-runtime.yaml").as_uri(),
                        "--xa.mass.worker-assembly.group-config-json=" + (baseline / "worker-groups.json").read_text()])
    else:
        command.append("--xa.mass.scenarios.batch-checks.enabled=false")
        batch = None
    server_env.update(pg.initialize(runtime / manifest["serverJar"], scope, seed=seed,batch=batch,java=java))
    server = start("runtime", command, work / "runtime", server_env, work / "logs", processes)
    ready(server, f"http://127.0.0.1:{http}")
    coordinates.update(runtimeUrl=gate.admin_url, workerUrl=gate.worker_url)
    app_env["JAVA_TOOL_OPTIONS"] += f" -Djavax.net.ssl.trustStore={trust} -Djavax.net.ssl.trustStorePassword=changeit"
    return admin_key, f"http://127.0.0.1:{http}"


def run(args, report):
    require(re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", args.version), "Invalid archive version")
    require(re.fullmatch(r"[0-9a-f]{40}", args.commit), "Invalid archive commit")
    require(re.fullmatch(r"[0-9a-f]{64}", args.sdk_sha256), "Invalid SDK checksum")
    token = uuid.uuid4().hex
    report["runId"] = token
    mixed = bool(getattr(args, "android_serial", None))
    if mixed:
        require(args.android_source is not None and 1 <= args.regular_seeds <= 900 and 1 <= args.restricted_seeds <= 100,
                "Mixed supply requires pinned Android sources and bounded positive seed counts")
        report["mode"] = "nightly"
    local = args.target == "local"
    if local:
        require(args.runtime_zip is not None and args.runtime_sha256 and args.redis_url
                and re.fullmatch(r"[0-9a-f]{64}", args.runtime_sha256), "Local target needs Runtime ZIP, SHA256 and Redis")
        scope = "test_independent_" + token
        report["scope"] = scope
        coords = {"consumerUserId": "1001", "providerUserId": "1002", "group": "provider-" + token[:12],
                  "project": "nightly-project-" + token[:12], "pool": "nightly-pool-" + token[:12]}
    else:
        require(not args.redis_url and not args.runtime_zip and not args.runtime_sha256,
                "GCP target takes a deployed Runtime and SDK ZIP")
        coords = deployed_coordinates(args.version, args.commit)
    report["runtime"] = {"source": "local-archive" if local else "deployment-record",
                         "version": args.version, "commit": args.commit}
    report["resources"] = {k: coords[k] for k in ("consumerUserId", "providerUserId", "group", "project", "pool")}
    report["lastCompletedStage"] = "inputs"
    base_env = {k: os.environ[k] for k in ("PATH", "JAVA_HOME", "LANG", "LC_ALL", "HOME")
                if k in os.environ}
    processes = {}
    java_hosts = ("blue", "amber")
    android = None
    cleanup = report["cleanup"]
    with private_workdir(cleanup) as work, contextlib.ExitStack() as stack:
        logs = work / "logs"
        logs.mkdir()
        try:
            report["stage"] = "validate-archives"
            if local:
                runtime, manifest = unpack(args.runtime_zip, work, "server-runtime", args.version,
                                           args.commit, args.runtime_sha256)
            sdk, _ = unpack(args.sdk_zip, work, "worker-sdk", args.version, args.commit, args.sdk_sha256)
            report["archivesVerified"] = True
            example = sdk / "examples/independent-runtime"
            require((example / "gradlew").is_file() and (example / "settings.gradle").is_file(),
                    "Independent consumer project missing from SDK ZIP")
            report["lastCompletedStage"] = "validate-archives"
            report["stage"] = "build-consumers"
            # Install only the extracted external applications, without loading a platform build.
            gradle = ["sh", "gradlew", "--no-daemon", "--console=plain",
                      f"-PxaMassSdkRepo={sdk / 'repository'}", f"-PxaMassVersion={args.version}",
                      ":caller:installDist", ":worker:installDist"]
            build_env = dict(base_env)
            for name in ("GRADLE_USER_HOME", "MAVEN_CENTRAL_MIRROR_URL"):
                if name in os.environ:
                    build_env[name] = os.environ[name]
            build = start("gradle", gradle, example, build_env, logs, processes)
            wait_for(build, "Consumer build", 540)
            report["verifiedDependencies"] = dependency_hashes(example, args.version)
            report["lastCompletedStage"] = "build-consumers"
            caller = str(example / "caller/build/install/caller/bin/caller")
            worker = str(example / "worker/build/install/worker/bin/worker")

            app_env = {**base_env, "HOME": str(work), "TMPDIR": str(work),
                       "JAVA_TOOL_OPTIONS": f"-Duser.home={work} -Djava.io.tmpdir={work}"}
            operator_key = work / "consumer-key"
            provider_key = work / "provider-key"
            channel_file = work / "channel"
            if local:
                report["stage"] = "runtime-readiness"
                admin_key, setup_url = local_runtime(args, example, runtime, manifest, work, coords, scope, app_env, processes, stack)
                report["lastCompletedStage"] = "runtime-readiness"
            else:
                save_key(operator_key, "INDEPENDENT_CONSUMER_KEY")
                save_key(provider_key, "INDEPENDENT_PROVIDER_KEY")
                channel_file.write_text(coords["rpcTaskId"], encoding="utf-8")
            witnesses = work / "witnesses"
            witnesses.mkdir()
            shared = {**app_env, "XA_NIGHTLY_URL": coords["runtimeUrl"], "XA_NIGHTLY_GROUP": coords["group"],
                      "XA_NIGHTLY_PROVIDER": coords["providerUserId"], "XA_NIGHTLY_WITNESS_DIR": str(witnesses)}
            caller_env = {**shared, "XA_NIGHTLY_PROJECT": coords["project"], "XA_NIGHTLY_POOL": coords["pool"],
                          "XA_NIGHTLY_CONSUMER": coords["consumerUserId"], "XA_NIGHTLY_RUN_ID": token,
                          "XA_NIGHTLY_CHANNEL_FILE": str(channel_file), "XA_NIGHTLY_OPERATOR_KEY_FILE": str(operator_key)}
            if mixed:
                batch_key = work / "batch-key"
                if not local:
                    save_key(batch_key, "STAGING_CANARY_ACCESS_KEY")
                registration = witnesses / "registration"
                registration.mkdir()
                caller_env.update(XA_NIGHTLY_CROSS_PLATFORM="true", XA_NIGHTLY_BATCH_KEY_FILE=str(batch_key),
                                  XA_NIGHTLY_BATCH_OWNER="1003" if local else "canary",
                                  XA_NIGHTLY_FLEET_KEY_FILE=str(work / "fleet-key" if local else batch_key),
                                  XA_NIGHTLY_ORDINARY_COUNT=str(args.regular_seeds),
                                  XA_NIGHTLY_RESTRICTED_COUNT=str(args.restricted_seeds),
                                  XA_NIGHTLY_ADAPTER=coords.get("adapterId", "runtime-websocket"))
                java_hosts += tuple(f"java{i}" for i in range(3, 9))
                shared.update(XA_NIGHTLY_CROSS_PLATFORM="true", XA_NIGHTLY_RUN_ID=token)
                report["stage"] = "build-android"
                spec = importlib.util.spec_from_file_location("android_supply", example / "android_supply.py")
                device = importlib.util.module_from_spec(spec)
                spec.loader.exec_module(device)
                android = device.AndroidSupply(args, work, coords["workerUrl"],
                                              work / "gateway/test-ca.pem" if local else None, registration, build_env)
                report["android"] = android.build(args, sdk)
                report["lastCompletedStage"] = report["stage"]
            monitors = []
            def batch_phase(name, *, stage=None, admin=False):
                stage = stage or name
                report["stage"] = stage
                # Activation is a host administration operation. Consumers always use the TLS gateway.
                phase_env = {**caller_env, "XA_NIGHTLY_URL": setup_url, "XA_NIGHTLY_ADMIN_KEY": admin_key} if admin else caller_env
                if local and name == "fleet-ready":
                    # Private properties are checked only at initial registration and recovery.
                    phase_env = {**caller_env, "XA_NIGHTLY_ADMIN_KEY": admin_key}
                child = start(stage, [caller, name], work / "caller", phase_env, logs, processes)
                wait_for(child, name, 540, monitors)
                report.setdefault("batchChecks", {})[stage] = batch_evidence(name, logs / f"{stage}.log")
                report["lastCompletedStage"] = stage
            if local:
                report["stage"] = "provision"
                monitors.append(("Runtime", processes["runtime"]))
                provision = start("provision", [caller, "provision"], work / "caller",
                                  {**caller_env, "XA_NIGHTLY_ADMIN_KEY": admin_key,
                                   "XA_NIGHTLY_PROVIDER_KEY_FILE": str(provider_key)}, logs, processes)
                wait_for(provision, "Provision", 90, monitors)
                report["lastCompletedStage"] = "provision"
                if mixed:
                    batch_phase("configure-registration", admin=True)

            report["stage"] = "start-workers"
            for cohort in java_hosts:
                process = start(cohort, [worker], work / cohort, {**shared, "XA_NIGHTLY_COHORT": cohort,
                                "XA_NIGHTLY_WORKER_URL": coords["workerUrl"], "XA_NIGHTLY_PROVIDER_KEY_FILE": str(provider_key)},
                                logs, processes)
                monitors.append((cohort, process))
            report["lastCompletedStage"] = "start-workers"
            if local:
                report["stage"] = "bind"
                binding = start("bind", [caller, "bind"], work / "caller", {**caller_env, "XA_NIGHTLY_ADMIN_KEY": admin_key},
                                logs, processes)
                wait_for(binding, "Online Project binding", 180, monitors)
                extension = caller_evidence(logs / "bind.log", {
                    "passed": True, "projectId": coords["project"], "poolName": coords["pool"]})
                extension["hostPidsByCohort"] = {c: processes[c].pid for c in ("blue", "amber")}
                report["onlineExtension"] = extension
                coords["rpcTaskId"] = extension["channelTaskId"]
                caller_env["XA_NIGHTLY_WORKERS_BEFORE_BINDING"] = json.dumps(extension["hotWorkerIdsBeforeBinding"])
                report["lastCompletedStage"] = "bind"
            if mixed:
                report["stage"] = "start-android"
                android.open(provider_key, coords["providerUserId"], coords["group"])
                report["lastCompletedStage"] = report["stage"]
                batch_phase("fleet-ready")
                report["stage"] = "stop-restricted"
                android.stop_restricted()
                report["lastCompletedStage"] = report["stage"]
                batch_phase("batch-offline")
                batch_phase("batch-submit")
            report["stage"] = "execute"
            execute = start("execute", [caller, "execute"], work / "caller", caller_env, logs, processes)
            wait_for(execute, "RPC acceptance", 240, monitors)
            report["execute"] = caller_evidence(logs / "execute.log", {
                "passed": True, "pendingWhileHandlerHeld": True, "delayedTakeVerified": True,
                "adminDenied": True, "workerIdDenied": True},
                channel=coords["rpcTaskId"], run_id=token)
            report["lastCompletedStage"] = "execute"
            if mixed:
                android.collect_receipts()
                batch_phase("batch-progress")
                report["stage"] = "restart-restricted"
                android.start("lab2")
                android.read_ready("lab2")
                report["lastCompletedStage"] = report["stage"]
                batch_phase("fleet-ready", stage="fleet-restored")
                batch_phase("batch-recovered")
                android.collect_receipts()
                if local:
                    report["stage"] = "negative-reconciliation"
                    confirm_wrong_receipt_rejected(caller, work, witnesses, caller_env, logs, processes, monitors)
                    report["wrongWorkerReceiptRejected"] = True
                    report["lastCompletedStage"] = report["stage"]
                batch_phase("batch-verify")
            report["stage"] = "cleanup"
        finally:
            if android is not None:
                try:
                    android.close()
                except Exception:
                    cleanup["errors"].append("Could not clean up the selected Emulator")
            gradle_exit = processes["gradle"].poll() if "gradle" in processes else None
            cleanup["processStops"] = {}
            for name, proc in reversed(processes.items()):
                try:
                    outcome = stop(proc)
                    cleanup["processStops"][name] = outcome
                    if outcome == "killed":
                        cleanup["errors"].append(f"{name} required forced termination")
                    elif name in ("runtime", *java_hosts) and report["stage"] == "cleanup":
                        if outcome == "exited" or proc.returncode not in (0, -signal.SIGTERM, 128 + signal.SIGTERM):
                            cleanup["errors"].append(f"Unexpected {name} shutdown")
                except (OSError, subprocess.TimeoutExpired):
                    cleanup["errors"].append(f"Could not stop {name}")
            cleanup["processExitCodes"] = {name: proc.poll() for name, proc in processes.items()}
            if "runtime" in processes:
                cleanup["redis"] = {"attempted": True, "passed": False}
                try:
                    cleanup["redis"] = clear_scope(args.redis_url, scope, base_env)
                except Exception as error:
                    cleanup["errors"].append(f"Redis cleanup failed ({type(error).__name__})")
            if report["stage"] != "cleanup" or cleanup["errors"]:
                report["diagnostics"] = failure_diagnostics(logs, report["stage"], gradle_exit)
                report["knownIds"] = known_ids(work)
    require(not cleanup["errors"], "Cleanup incomplete")
    report["lastCompletedStage"] = "cleanup"
    report["stage"] = "complete"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--target", choices=("local", "gcp"), default="local")
    parser.add_argument("--runtime-zip", type=Path)
    parser.add_argument("--runtime-sha256")
    parser.add_argument("--redis-url")
    parser.add_argument("--android-serial", help="Run the mixed supply workload on this API 33 Emulator")
    parser.add_argument("--android-source", type=Path, help="xa-android directory of the pinned source checkout")
    parser.add_argument("--regular-seeds", type=int, default=900)
    parser.add_argument("--restricted-seeds", type=int, default=100)
    for name in ("sdk-zip", "output"):
        parser.add_argument("--" + name, required=True, type=Path)
    for name in ("version", "commit", "sdk-sha256"):
        parser.add_argument("--" + name, required=True)
    args = parser.parse_args()
    report = {"passed": False, "stage": "inputs", "lastCompletedStage": None, "target": args.target,
              "release": {"version": args.version, "commit": args.commit, "runtimeSha256": args.runtime_sha256,
                          "sdkSha256": args.sdk_sha256}, "cleanup": {"errors": [], "redis": {"attempted": False}}}
    started = time.monotonic()

    def interrupted(_signum, _frame):
        raise KeyboardInterrupt

    signal.signal(signal.SIGTERM, interrupted)
    try:
        run(args, report)
        report["passed"] = True
    except ProofFailure as error:
        report["failure"] = str(error)
    except KeyboardInterrupt:
        report["failure"] = "Interrupted"
    except Exception as error:
        report["failure"] = type(error).__name__
    report["elapsedSeconds"] = round(time.monotonic() - started, 2)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print(f"Independent Runtime proof: {'PASS' if report['passed'] else 'FAIL'} (stage={report['stage']})")
    return 0 if report["passed"] else 1


if __name__ == "__main__":
    sys.exit(main())
