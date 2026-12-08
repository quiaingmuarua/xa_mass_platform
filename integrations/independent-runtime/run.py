#!/usr/bin/env python3
"""Run the independent consumer proof using a Runtime ZIP, SDK ZIP and private Redis."""

import argparse
import contextlib
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import signal
import socket
import stat
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
import uuid
import zipfile


class ProofFailure(Exception):
    """Messages in this exception are safe for the published report."""


CHANNEL_ID = re.compile(r"rpc-[0-9a-f]{32}")
WORKER_ID = re.compile(r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
INVOICES = (
    ("invoice-blue-invoice", "blue", 1475), ("invoice-amber-invoice", "amber", 1810),
    ("invoice-delayed", "blue", 200),
)
OPERATIONS = {
    "bootstrap", "admin-identity", "group-register", "pool-create", "project-create", "operator-create",
    "key-issue", "channel-prepare", "operator-identity", "channel-read", "admin-denial", "worker-readiness",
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


def seeds(path, key):
    roles = [
        {"id": "admin", "label": "Admin", "permissions": ["users.manage", "runtime.view"],
         "taskScope": "all", "projectScope": "all", "home": "/runtime/workers"},
        {"id": "operator", "label": "Operator", "permissions": [],
         "taskScope": "own", "projectScope": "assigned", "home": "/runtime/tasks"},
    ]
    admin = {"userId": "1000", "displayName": "Nightly administrator", "role": "admin",
             "projectIds": [], "accessKeySha256": hashlib.sha256(key.encode()).hexdigest()}
    path.write_text(json.dumps({"roles": roles, "users": [admin]}), encoding="utf-8")


def local_ports():
    with socket.socket() as http, socket.socket() as adapter:
        http.bind(("127.0.0.1", 0))
        adapter.bind(("127.0.0.1", 0))
        return http.getsockname()[1], adapter.getsockname()[1]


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


def caller_evidence(log, expected, channel=None):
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
        return result
    require(channel == task, "Execution used a different channel")
    require(evidence.get("rejectedMessageId") == "rejected-item", "Missing rejected selector evidence")
    result["rejectedMessageId"] = evidence["rejectedMessageId"]
    rows = evidence.get("routeChecks")
    require(isinstance(rows, list) and len(rows) == len(INVOICES), "Incomplete execution routing evidence")
    workers = {}
    result["routeChecks"] = []
    for row, (message_id, cohort, total) in zip(rows, INVOICES):
        require(isinstance(row, dict) and row.get("messageId") == message_id and row.get("cohort") == cohort,
                "Unexpected message or cohort in execution evidence")
        worker = row.get("expectedWorkerId")
        require(isinstance(worker, str) and WORKER_ID.fullmatch(worker) and row.get("actualWorkerId") == worker
                and workers.setdefault(cohort, worker) == worker, "Execution Worker identity mismatch")
        require(all(type(row.get(k)) is int and row[k] == total for k in ("expectedTotal", "actualTotal")),
                "Execution invoice total mismatch")
        result["routeChecks"].append({k: row[k] for k in
                                      ("messageId", "cohort", "expectedWorkerId", "actualWorkerId",
                                       "expectedTotal", "actualTotal")})
    require(workers["blue"] != workers["amber"], "The two cohorts reported the same Worker")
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
            if data.get("messageId") in ("rejected-item", *(v[0] for v in INVOICES)):
                result["messageId"] = data["messageId"]
            return result
    return None


def failure_diagnostics(logs):
    # JVM logs may contain credentials or payloads. Export only types and the caller's checked fields.
    result = {}
    for path in sorted(logs.glob("*.log")):
        with path.open("rb") as stream:
            stream.seek(max(0, path.stat().st_size - 32768))
            tail = stream.read().decode("utf-8", "replace")
        classes = set(re.findall(r"\b(?:[a-z]\w*\.)+[A-Z]\w*(?:Exception|Error)\b", tail))
        result[path.stem] = {"bytes": path.stat().st_size, "exceptionClasses": sorted(classes)[:10]}
        if path.stem in ("provision", "execute"):
            diagnostic = caller_diagnostic(tail, path.stem)
            if diagnostic:
                result[path.stem]["caller"] = diagnostic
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
    return identities


@contextlib.contextmanager
def private_workdir(cleanup):
    directory = tempfile.TemporaryDirectory(prefix="xa-independent-runtime-", dir="/tmp")
    path = Path(directory.name).resolve()
    try:
        yield path
    finally:
        directory.cleanup()
        cleanup["temporaryFilesRemoved"] = True


def run(args, report):
    require(re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", args.version), "Invalid archive version")
    require(re.fullmatch(r"[0-9a-f]{40}", args.commit), "Invalid archive commit")
    require(all(re.fullmatch(r"[0-9a-f]{64}", v) for v in [args.runtime_sha256, args.sdk_sha256]),
            "Invalid archive checksum")
    token = uuid.uuid4().hex
    scope = "test_independent_" + token
    report["scope"] = scope
    base_env = {k: os.environ[k] for k in ("PATH", "JAVA_HOME", "LANG", "LC_ALL", "HOME")
                if k in os.environ}
    processes = {}
    cleanup = report["cleanup"]
    with private_workdir(cleanup) as work:
        logs = work / "logs"
        logs.mkdir()
        server_started = False
        try:
            report["stage"] = "validate-archives"
            runtime, manifest = unpack(args.runtime_zip, work, "server-runtime", args.version,
                                       args.commit, args.runtime_sha256)
            sdk, _ = unpack(args.sdk_zip, work, "worker-sdk", args.version, args.commit, args.sdk_sha256)
            report["archivesVerified"] = True
            example = sdk / "examples/independent-runtime"
            require((example / "gradlew").is_file() and (example / "settings.gradle").is_file(),
                    "Independent consumer project missing from SDK ZIP")
            report["stage"] = "build-consumers"
            # Install only the extracted external applications, without loading a platform build.
            gradle = ["sh", "gradlew", "--no-daemon", "--console=plain",
                      f"-PxaMassSdkRepo={sdk / 'repository'}", f"-PxaMassVersion={args.version}",
                      ":caller:installDist", ":worker:installDist"]
            build_env = dict(base_env)
            if "GRADLE_USER_HOME" in os.environ:
                build_env["GRADLE_USER_HOME"] = os.environ["GRADLE_USER_HOME"]
            build = start("gradle", gradle, example, build_env, logs, processes)
            wait_for(build, "Consumer build", 540)
            report["verifiedDependencies"] = dependency_hashes(example, args.version)
            caller = str(example / "caller/build/install/caller/bin/caller")
            worker = str(example / "worker/build/install/worker/bin/worker")

            report["stage"] = "runtime-readiness"
            http, adapter = local_ports()
            url = f"http://127.0.0.1:{http}"
            admin_key = "xak_" + secrets.token_urlsafe(32)
            seed = work / "users.json"
            seeds(seed, admin_key)
            app_env = {**base_env, "HOME": str(work), "TMPDIR": str(work),
                       "JAVA_TOOL_OPTIONS": f"-Duser.home={work} -Djava.io.tmpdir={work}"}
            server_env = {**app_env, "SERVER_PORT": str(http), "XA_MASS_ADAPTER_PORT": str(adapter),
                          "XA_MASS_REDIS_URL": args.redis_url, "XA_MASS_REDIS_SCOPE": scope,
                          "XA_MASS_USERS_SEED": seed.as_uri(),
                          "XA_MASS_CONTROL_PLANE_DATABASE": str(work / "control-plane.sqlite"),
                          "XA_MASS_TASK_HISTORY_DATABASE": str(work / "task-history.sqlite")}
            java = str(Path(app_env["JAVA_HOME"]) / "bin/java") if app_env.get("JAVA_HOME") else "java"
            command = [java, "-jar", str(runtime / manifest["serverJar"]),
                       "--spring.profiles.active=consumer", "--xa.mass.scenarios.batch-checks.enabled=false",
                       "--xa.mass.scenarios.messages.enabled=false",
                       "--spring.web.resources.static-locations=" + (runtime / "frontend/dist").as_uri() + "/"]
            server = start("runtime", command, work / "runtime", server_env, logs, processes)
            server_started = True
            ready(server, url)

            report["stage"] = "provision"
            shared = {**app_env, "XA_NIGHTLY_URL": url, "XA_NIGHTLY_GROUP": "nightly-" + token[:12]}
            witnesses = work / "witnesses"
            witnesses.mkdir()
            shared["XA_NIGHTLY_WITNESS_DIR"] = str(witnesses)
            caller_env = {**shared, "XA_NIGHTLY_POOL": "nightly-pool-" + token[:12],
                          "XA_NIGHTLY_PROJECT": "nightly-project-" + token[:12],
                          "XA_NIGHTLY_CHANNEL_FILE": str(work / "channel"),
                          "XA_NIGHTLY_OPERATOR_KEY_FILE": str(work / "operator-key")}
            provision = start("provision", [caller, "provision"], work / "caller",
                              {**caller_env, "XA_NIGHTLY_ADMIN_KEY": admin_key}, logs, processes)
            wait_for(provision, "Provision", 90, [("Runtime", server)])
            report["provision"] = caller_evidence(logs / "provision.log", {"passed": True, "provisioned": True})

            report["stage"] = "start-workers"
            monitors = [("Runtime", server)]
            for cohort in ("blue", "amber"):
                process = start(cohort, [worker], work / cohort, {**shared, "XA_NIGHTLY_COHORT": cohort},
                                logs, processes)
                monitors.append((cohort, process))
            report["stage"] = "execute"
            execute = start("execute", [caller, "execute"], work / "caller", caller_env, logs, processes)
            wait_for(execute, "RPC acceptance", 240, monitors)
            report["execute"] = caller_evidence(logs / "execute.log", {
                "passed": True, "cohortsVerified": ["blue", "amber"], "resultsVerified": 3,
                "delayedTakeVerified": True, "adminDenied": True, "workerIdDenied": True},
                channel=report["provision"]["channelTaskId"])
            report["stage"] = "cleanup"
        finally:
            cleanup["processStops"] = {}
            for name, proc in reversed(processes.items()):
                try:
                    outcome = stop(proc)
                    cleanup["processStops"][name] = outcome
                    if outcome == "killed":
                        cleanup["errors"].append(f"{name} required forced termination")
                    elif name in ("runtime", "blue", "amber") and report["stage"] == "cleanup":
                        if outcome == "exited" or proc.returncode not in (0, -signal.SIGTERM, 128 + signal.SIGTERM):
                            cleanup["errors"].append(f"Unexpected {name} shutdown")
                except (OSError, subprocess.TimeoutExpired):
                    cleanup["errors"].append(f"Could not stop {name}")
            cleanup["processExitCodes"] = {name: proc.poll() for name, proc in processes.items()}
            if server_started:
                cleanup["redis"] = {"attempted": True, "passed": False}
                try:
                    cleanup["redis"] = clear_scope(args.redis_url, scope, base_env)
                except Exception as error:
                    cleanup["errors"].append(f"Redis cleanup failed ({type(error).__name__})")
            if report["stage"] != "cleanup" or cleanup["errors"]:
                report["diagnostics"] = failure_diagnostics(logs)
                report["knownIds"] = known_ids(work)
    require(not cleanup["errors"], "Cleanup incomplete")
    report["stage"] = "complete"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("runtime-zip", "sdk-zip", "output"):
        parser.add_argument("--" + name, required=True, type=Path)
    for name in ("version", "commit", "runtime-sha256", "sdk-sha256", "redis-url"):
        parser.add_argument("--" + name, required=True)
    args = parser.parse_args()
    report = {"passed": False, "stage": "inputs",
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
