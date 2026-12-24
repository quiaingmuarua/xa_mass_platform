"""Run the finite Batch Checks acceptance proof or the explicit Pool benchmark."""
from __future__ import annotations

import argparse
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import tempfile
import time
import uuid

SCENARIO = Path(__file__).resolve().parent
REPOSITORY = SCENARIO.parents[1]
SOURCE_PREVIEW = REPOSITORY / "distribution/server"
PHASE_MAIN = "com.xa.mass.batchchecks.proof.ConfiguredCheckProof"
RECONNECT_POLICY = {"maxUnstableAttempts": 600, "reconnectIntervalMillis": 500,
                    "stableConnectionDurationMillis": 10_000}


def load_module(path):
    spec = importlib.util.spec_from_file_location(path.stem, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def load_preview(root, build):
    preview = load_module(root / "run_preview.py")
    if build:
        preview.build()
    return preview


def create_preview(preview, root, attempt, port, redis_url):
    class RestartPreview(preview.Preview):
        def stage(self):
            # Preview.start has loaded this archive's Simulator template. Extend its retry
            # budget for the deliberate Server outage before LocalRun writes the private Host config.
            for group in self.settings["java_config"]["workerGroups"].values():
                group["reconnectPolicy"] = dict(RECONNECT_POLICY)
            super().stage()

    # In App A the shipped template yields GB/ios, GB/android and US/ios, with one decoy per dimension.
    return RestartPreview(1, port, root=root, app_count=3, seed=24, output=attempt / "runtime",
                          sandbox_root=attempt / "data/scenario-workers", redis_url=redis_url)


def worker_identities(preview, run):
    rows = preview.http(run.host, "/lab/v1/workers")["workers"]
    identities = {(row["workerGroupId"], row["labWorkerKey"]): row["workerId"] for row in rows
                  if row.get("runtimeState") == "RUNNING" and row.get("workerId")}
    if not rows or len(identities) != len(rows) or len(set(identities.values())) != len(rows):
        raise RuntimeError("Missing or duplicate live Worker identity")
    return identities


class PhaseFailed(RuntimeError):
    def __init__(self, message, report):
        super().__init__(message)
        self.report = report


def phase(preview, run, name, attempt, handoff, timeout):
    evidence = attempt / (name + ".json")
    lib = SCENARIO / "build/functional-proof/lib"
    env = preview.child_environment()
    env["XA_BATCH_PROOF_ADMIN_KEY"] = preview.local_runtime.DEVELOPMENT_ADMIN_KEY
    env["XA_BATCH_PROOF_OPERATOR_KEY"] = "xak_dev_1001"
    command = ["java", "-cp", str(lib / "*"), PHASE_MAIN, name, run.url, run.host, str(handoff), str(evidence)]
    deadline = time.monotonic() + timeout
    with (attempt / (name + ".log")).open("xb") as log:
        child = subprocess.Popen(command, env=env, stdout=log, stderr=subprocess.STDOUT)
        try:
            while child.poll() is None:
                run.check()
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise TimeoutError(f"{name} exceeded {timeout} seconds")
                try:
                    child.wait(timeout=min(1, remaining))
                except subprocess.TimeoutExpired:
                    continue
            if child.returncode and not evidence.is_file():
                raise RuntimeError(f"{name} failed; see {log.name}")
        finally:
            preview.local_runtime.stop_process(child)
    report = json.loads(evidence.read_text(encoding="utf-8"))
    if report.get("phase") != name or type(report.get("passed")) is not bool:
        raise RuntimeError(f"Invalid {name} proof verdict")
    run.check()
    if not report["passed"]:
        raise PhaseFailed(f"{name} failed; see {log.name}", report)
    if child.returncode:
        raise RuntimeError(f"{name} did not exit successfully; see {log.name}")
    return report


def restart_server(preview, run):
    first = run.processes["server"]
    host = run.processes["host"]
    identities = worker_identities(preview, run)
    args = first.args
    env = run.server_process_environment()
    if (f"--xa.mass.redis.scope={run.scope}" not in args or
            env.get("XA_MASS_DATABASE_DEPLOYMENT_ID") != run.proof_database.name):
        raise RuntimeError("Server arguments do not identify the proof scope and PostgreSQL deployment")
    run.check()
    preview.local_runtime.stop_process(first)
    # Keep it registered for cleanup until the owned process has actually stopped.
    del run.processes["server"]
    run.launch("server-restarted", args, run.server_process_environment())
    run.wait_for(lambda: preview.http(run.url, "/actuator/health/readiness").get("status") == "UP",
                 90, "restarted Server readiness")
    run.wait_for(run.connected, 90, "original Worker connections after restart")
    if (first.poll() is None or run.processes["server-restarted"].args != args
            or run.processes["host"] is not host or host.poll() is not None
            or worker_identities(preview, run) != identities):
        raise RuntimeError("Original Server did not stop or the Host, Worker identities or Server invocation changed")
    if preview.local_runtime.digest(run.server_jar) != run.artifacts["server"]["sha256"]:
        raise RuntimeError("Server artifact changed across restart")
    return len(identities)


def write_summary(output, report):
    temporary = output / ("summary-" + uuid.uuid4().hex + ".tmp")
    temporary.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    temporary.replace(output / "summary.json")


def configuration_proof(preview, run, attempt, handoff, timeout, summary):
    summary["stage"] = "messages-before"
    messages = load_module(REPOSITORY / "integrations/scenario-coexistence/run_proof.py")
    messages.use_preview(preview)
    original = messages.send_text(run, "before-configuration")
    initial_hash = run.proof_database.sql("SELECT fingerprint FROM batch_checks.configuration").strip()
    summary["stage"] = "configure"
    configured = phase(preview, run, "configure", attempt, handoff, timeout)
    configured_id = configured.get("checkId")
    if (not isinstance(configured_id, str) or not configured_id
            or json.loads(handoff.read_text(encoding="utf-8")).get("checkId") != configured_id):
        raise RuntimeError("Configure evidence and handoff do not identify the same check")
    saved_hash = run.proof_database.sql("SELECT fingerprint FROM batch_checks.configuration").strip()
    if saved_hash == initial_hash:
        raise RuntimeError("Configure phase left the persisted configuration unchanged")
    summary["phases"]["configure"] = configured
    summary["stage"] = "restart"
    retained = restart_server(preview, run)
    if run.proof_database.sql("SELECT fingerprint FROM batch_checks.configuration").strip() != saved_hash:
        raise RuntimeError("Persisted configuration changed during Server restart")
    summary.update(scope=run.scope, configurationSha256=saved_hash, retainedWorkerIdentities=retained,
                   sameHostProcess=True, artifacts=run.artifacts, hostReconnectPolicy=RECONNECT_POLICY)
    summary["stage"] = "messages-restart"
    receipt = messages.verify_text_restart(run, original)
    if not isinstance(receipt, dict) or receipt.get("passed") is not True:
        raise RuntimeError("Missing Messages restart verdict")
    summary["phases"]["messages"] = receipt
    summary["stage"] = "execute"
    executed = phase(preview, run, "execute", attempt, handoff, timeout)
    if executed.get("checkId") != configured_id:
        raise RuntimeError("Execute evidence does not identify the saved check")
    summary["phases"]["execute"] = executed


def failure_report(name, error):
    if isinstance(error, PhaseFailed):
        return error.report
    return {"phase": name, "passed": False, "failureType": type(error).__name__}


def preview_ready(preview, run):
    try:
        run.check()
        return preview.http(run.url, "/actuator/health/readiness").get("status") == "UP"
    except (OSError, ValueError, RuntimeError):
        return False


def main(arguments=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=SOURCE_PREVIEW, help="Source Preview or extracted Preview ZIP root")
    parser.add_argument("--build", action="store_true", help="Stage the source Preview and Java proof")
    parser.add_argument("--port", type=int, default=18620)
    parser.add_argument("--output", type=Path)
    parser.add_argument("--redis-url", default="redis://127.0.0.1:6379/15")
    parser.add_argument("--benchmark", action="store_true", help="Run three isolated 20-Worker/1360-number measurements")
    parser.add_argument("--baseline", action="store_true", help="Benchmark only: use the pinned pre-migration configuration")
    parser.add_argument("--phase-timeout", type=int, default=240, help="Maximum seconds for each Java phase")
    args = parser.parse_args(arguments)
    root = args.root.resolve()
    if args.baseline and not args.benchmark:
        parser.error("--baseline requires --benchmark")
    if args.build and root != SOURCE_PREVIEW.resolve():
        parser.error("--build applies to the source Preview only")
    if not 1 <= args.port <= 65531 or args.phase_timeout <= 0:
        parser.error("Expected --port in 1..65531 and a positive --phase-timeout")
    output = (args.output or SCENARIO / "build/acceptance" / time.strftime("%Y%m%d-%H%M%S")).resolve()
    if args.benchmark:
        from pool_benchmark import benchmark
        result = benchmark(load_preview(root, args.build), root, output, args.port, args.baseline, redis_url=args.redis_url)
        print(json.dumps(result, indent=2), flush=True)
        return
    private = output / "private"
    private.mkdir(parents=True, exist_ok=True)
    # Existing outputs keep their diagnostics; each run reads only its own phase files and inventory.
    attempt = Path(tempfile.mkdtemp(prefix="run-", dir=private))
    summary = {"passed": False, "stage": "prepare", "phases": {}}
    write_summary(output, summary)
    try:
        preview = load_preview(root, args.build)
        summary["launcherSha256"] = preview.local_runtime.digest(root / "run_preview.py")
        if args.build:
            wrapper = REPOSITORY / ("gradlew.bat" if os.name == "nt" else "gradlew")
            subprocess.run([str(wrapper), ":scenarios:batch-checks-jvm:stageFunctionalProof"],
                           cwd=REPOSITORY, env=preview.child_environment(), check=True)
        if not any((SCENARIO / "build/functional-proof/lib").glob("*-functional-proof.jar")):
            raise RuntimeError("Run :scenarios:batch-checks-jvm:stageFunctionalProof first")
        summary["stage"] = "start"
        run = create_preview(preview, root, attempt, args.port, args.redis_url)
        with run:
            handoff = attempt / "handoff.json"
            configuration_error = None
            try:
                configuration_proof(preview, run, attempt, handoff, args.phase_timeout, summary)
            except Exception as error:
                failed_stage = summary["stage"]
                if failed_stage not in ("messages-before", "configure", "messages-restart", "execute"):
                    raise
                summary["phases"][failed_stage] = failure_report(failed_stage, error)
                if not preview_ready(preview, run):
                    raise
                configuration_error = error
            summary["stage"] = "vectors"
            write_summary(output, summary)
            try:
                summary["phases"]["vectors"] = phase(preview, run, "vectors", attempt, handoff, args.phase_timeout)
            except Exception as error:
                summary["phases"]["vectors"] = failure_report("vectors", error)
                if configuration_error is None:
                    raise
            if configuration_error is not None:
                summary["stage"] = failed_stage
                raise configuration_error
            summary["stage"] = "cleanup"
        summary.update(passed=True, stage="complete")
    except BaseException as error:
        summary["failureType"] = type(error).__name__
        raise
    finally:
        write_summary(output, summary)
    print(json.dumps(summary, ensure_ascii=False, indent=2), flush=True)


if __name__ == "__main__":
    main()
