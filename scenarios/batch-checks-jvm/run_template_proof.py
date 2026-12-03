"""Environment lifecycle for the Java Batch Checks template proof; no business requests or assertions."""
from __future__ import annotations

import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import shutil
import subprocess
import threading
import time
import uuid

import psutil
import redis

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
PRODUCT = REPO / "distribution/server"
WORKERS = 1000
WINDOW = COOLDOWN = 30_000
LIMIT = 4
REGISTRATION = "extension.worker.app.registration.check"
MD5 = "extension.worker.string.md5.batch"


def module(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    result = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(result)
    return result


def require(value, message):
    if not value:
        raise AssertionError(message)


def sha(value):
    return hashlib.sha256(json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode()).hexdigest()


def write_json(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_suffix(path.suffix + ".tmp")
    temporary.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    temporary.replace(path)


def bootstrap(group, pool, function):
    return {"common": {"typeDefaults": {}}, "checks": {"bootstrap": {
        "label": "Bootstrap", "checkType": "md5-prefix-demo-batch-v1", "workerGroupId": group, "parameters": {}, "unitPrice": 1,
        "execution": {"eventCode": MD5, "seedsPerItem": 10, "refill": [{"poolName": pool, "target": {}, "count": 100}],
                      "workerSelector": {"executorName": function, "input": {}}}}}}


class Proof:
    def __init__(self, args):
        self.args = args
        self.preview = module("template_preview", args.root / "run_preview.py")
        self.local = self.preview.local_runtime
        self.output = args.output.resolve()
        self.private = self.output / "private"
        self.work = self.private / "work"
        self.control = self.private / "control"
        self.scope = "test_products_" + uuid.uuid4().hex
        self.group, self.pool, self.function = "template-workers", "template-target", "worker.template.target"
        self.run = self.harness = None
        self.report = {"passed": False, "status": "running", "scope": self.scope, "workers": WORKERS}
        self.stage = "environment"
        self.started = time.monotonic()
        self.stop_sampling = threading.Event()
        self.sampler = None

    def save(self):
        evidence = self.private / "java-evidence.json"
        if evidence.is_file():
            self.report.update(json.loads(evidence.read_text(encoding="utf-8")))
        self.report["elapsedSeconds"] = round(time.monotonic() - self.started, 3)
        write_json(self.output / "summary.json", self.report)
        lines = ["# Batch Checks template proof", "", f"Result: **{self.report['status']}**", "",
                 "| Phase | Status | Seconds |", "| --- | --- | ---: |"]
        lines += [f"| {name} | {p['status']} | {p.get('elapsedSeconds', '')} |" for name, p in self.report.get("phases", {}).items()]
        lines += ["", "Java Harness owns the complete 1,000-Worker business proof; Python owns environment lifecycle.",
                  "Production Node generator -> HTTP -> TargetPool -> feedback -> CSV -> Storage."]
        (self.output / "summary.md").write_text("\n".join(lines) + "\n", encoding="utf-8")

    def prepare(self):
        self.private.mkdir(parents=True, exist_ok=True)
        self.work.mkdir(parents=True, exist_ok=True)
        seed = self.private / "seed.json"
        write_json(seed, bootstrap(self.group, self.pool, self.function))
        users = self.private / "users-seed.json"
        shutil.copy2(REPO / "server_jvm/src/main/resources/users/development-directory.json", users)
        runtime = {"xa": {"mass": {
            "users": {"seed": users.as_uri()},
            "control-plane": {"database-path": str(self.work / "data/control-plane.sqlite")},
            "project-assembly": {"projects": [{"project-id": "default", "worker-group-ids": []}]},
            "scenarios": {"messages": {"enabled": False}, "batch-checks": {"enabled": True, "configuration": {
                "path": str(self.work / "data/batch-checks/configuration.json"), "seed": seed.as_uri()}}},
            "task-retention": {"grace": "2s", "interval": "1h", "database-path": str(self.work / "data/task-history.sqlite")},
            "worker-assembly": {
                "target-pools": {"pools": {self.pool: {"function-name": self.function,
                    "dimensions": [{"name": name, "source": "worker", "property-key": name, "required": True} for name in ("country", "device")],
                    "fixed-window": {"timestamp-property": "assignedAt", "count-property": "assignmentCount", "window-millis": WINDOW, "max-count": LIMIT},
                    "cooldown-until-property": "cooldownUntil"}}, "groups": {self.group: {"pools": {self.pool: {}}}}},
                "feedback-projections": {"groups": {self.group: {
                    "assignment-windows": [{"timestamp-property": "assignedAt", "count-property": "assignmentCount", "window-millis": WINDOW, "message-events": [REGISTRATION, MD5]}],
                    "failure-cooldowns": [{"streak-property": "failureStreak", "cooldown-until-property": "cooldownUntil", "failure-threshold": 2,
                                           "cooldown-millis": COOLDOWN, "message-events": [REGISTRATION]}]}}}
            }}}}
        runtime_path = self.private / "runtime.yaml"
        write_json(runtime_path, runtime)  # JSON is a YAML subset; loaded by Spring itself.
        config = {"runtimeApiBaseUrl": f"http://127.0.0.1:{self.args.port}", "sandboxRoot": str(self.work / "data/scenario-workers"),
                  "startupPlan": {"workerCounts": {self.group: WORKERS}},
                  "controlPort": self.args.port + 4, "workerGroups": {self.group: {"count": WORKERS, "events": [REGISTRATION, MD5],
                  "propertiesTemplate": {"phone": {"$index": [861730000001, 1]}, "country": "US", "device": "android", "simulated": "true"}, "newEnvironment": False}}}
        self.settings = dict(profile="consumer", product=self.args.root, source=(self.args.root / "build.gradle").is_file(), work=self.work,
            scope=self.scope, temporary_scope=True, redis_url=self.args.redis_url, port=self.args.port, adapter_port=self.args.port + 3,
            adapter="runtime-websocket", runtime=runtime, runtime_config=runtime_path,
            groups={self.group: {"attributes": {}, "eventCodes": [REGISTRATION, MD5]}}, groups_file=None,
            android_count=0, android_device=None, java_file=None, java_config=config)
        self.run = self.local.LocalRun(self.settings, output=self.private / "processes")
        self.harness = self.local.Processes(self.private / "harness", REPO)
        source_tools = self.args.root / "build/preview/proof-tools"
        require((source_tools / "batch-checks-config.mjs").is_file(), "Build the configuration generator first")
        require((source_tools / "template/lib").is_dir(), "Build stageTemplateProof first")
        self.run.preflight()
        self.run.start()
        tools = self.private / "proof-tools"
        shutil.copytree(source_tools, tools)
        self.generator = tools / "batch-checks-config.mjs"
        self.harness_lib = tools / "template/lib"
        self.report["artifacts"] = self.run.artifacts
        self.report["generatorSha256"] = hashlib.sha256(self.generator.read_bytes()).hexdigest()
        self.report["harnessArtifacts"] = {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in sorted(self.harness_lib.glob("*.jar"))}
        self.report["sourceCommit"] = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=REPO, text=True).strip()
        self.report["sourceDirty"] = bool(subprocess.check_output(["git", "status", "--porcelain"], cwd=REPO, text=True).strip())
        self.report["runnerSha256"] = hashlib.sha256(Path(__file__).read_bytes()).hexdigest()
        self.report["runtimeConfigurationSha256"] = sha(runtime)
        self.sampler = threading.Thread(target=self.sample, daemon=True)
        self.sampler.start()

    def sample(self):
        client = redis.Redis.from_url(self.args.redis_url, socket_timeout=3)
        try:
            with (self.output / "process-resources.jsonl").open("w", encoding="utf-8") as output:
                while not self.stop_sampling.wait(1):
                    row = {"elapsedSeconds": round(time.monotonic() - self.started, 3), "stage": self.stage}
                    for name, child in list(self.run.processes.items()) + list(self.harness.processes.items()):
                        try:
                            p = psutil.Process(child.pid)
                            cpu = p.cpu_times()
                            row[name] = {"pid": p.pid, "rssBytes": p.memory_info().rss, "cpuSeconds": cpu.user + cpu.system,
                                         "threads": p.num_threads(), "fdsOrHandles": (p.num_handles() if os.name == "nt" else p.num_fds())}
                        except psutil.Error:
                            row[name] = {"unavailable": True}
                    try:
                        before = time.monotonic()
                        client.ping()
                        row["redisPingMillis"] = round((time.monotonic() - before) * 1000, 3)
                    except redis.RedisError:
                        row["redisUnavailable"] = True
                    output.write(json.dumps(row) + "\n")
                    output.flush()
        finally:
            client.close()

    def restart(self):
        # Harness remains alive with the original requests and expected results. No scope cleanup here.
        failures = self.run.close_processes()
        require(not failures, "Owned process shutdown failed")
        self.run.processes.clear()
        self.run.launch("server", self.run.server_arguments(), self.run.server_process_environment())
        self.run.wait_for(lambda: self.local.http(self.run.url, "/actuator/health/readiness").get("status") == "UP", 90, "restarted Server")
        self.run.launch("host", [shutil.which("java"), "-XX:ActiveProcessorCount=8", "-Xmx1g", "-cp", str(self.run.host_lib / "*"),
                                  "com.xa.mass.workersimulator.WorkerSimulatorMain", "--config", str(self.run.worker_config_path)], self.run.environment)
        self.run.wait_for(self.run.host_ready, 90, "restarted Host")
        self.run.wait_for(self.run.connected, 90, "restarted connections")

    def execute_harness(self):
        self.control.mkdir(parents=True)
        options = self.private / "harness-options.json"
        write_json(options, {"runtime": self.run.url, "host": self.run.host, "group": self.group, "pool": self.pool,
                             "function": self.function, "redisUrl": self.args.redis_url, "scope": self.scope,
                             "accessKeys": {"admin": "xak_dev_1000", "operator": "xak_dev_1001"}})
        self.harness.launch("harness", [shutil.which("java"), "-XX:ActiveProcessorCount=4", "-Xmx512m", "-cp", str(self.harness_lib / "*"),
                             "com.xa.mass.batchchecks.proof.TemplateProofMain", str(options),
                             str(self.private / "java-evidence.json"), str(self.control)], self.run.environment)
        process = self.harness.processes["harness"]
        generated = restarted = False
        deadline = time.monotonic() + 20 * 60
        while process.poll() is None:
            require(time.monotonic() < deadline, "Java Harness exceeded process time budget")
            self.run.check()
            if not generated and (self.control / "generator-input.json").is_file():
                self.stage = "configuration-generator"
                subprocess.run([shutil.which("node"), str(self.generator), str(self.control / "generator-input.json"),
                                str(self.control / "generated-configuration.json")], timeout=60, check=True, env=self.local.child_environment())
                generated = True
                write_json(self.control / "generator-done.json", {"completed": True})
            if not restarted and (self.control / "restart-request.json").is_file():
                require(generated, "Out-of-order Harness restart request")
                self.stage = "restart"
                self.restart()
                restarted = True
                write_json(self.control / "restart-done.json", {"completed": True})
                self.stage = "java-business-proof"
            time.sleep(.2)
        self.save()
        require(process.returncode == 0 and self.report.get("passed") is True, "Java Harness failed; see summary and private/harness/harness.log")
        require(generated and restarted, "Harness omitted required environment handshakes")

    def execute(self):
        self.output.mkdir(parents=True, exist_ok=True)
        require(not (self.output / "summary.json").exists(), "Use a fresh output directory; failed evidence is never overwritten")
        failure = None
        try:
            self.prepare()
            self.execute_harness()
        except BaseException as error:
            failure = {"stage": self.stage, "type": type(error).__name__}
            raise
        finally:
            self.stop_sampling.set()
            if self.sampler:
                self.sampler.join(timeout=5)
            cleanup_errors = []
            try:
                if self.harness:
                    cleanup_errors += self.harness.close_processes()
            finally:
                try:
                    if self.run:
                        self.run.close()
                except BaseException as error:
                    cleanup_errors.append(type(error).__name__)
                self.save()
                if failure and self.report.get("status") not in ("failed", "unconfirmed"):
                    self.report.update(status="failed", passed=False, failure=failure)
                if cleanup_errors:
                    self.report.update(status="failed", passed=False, cleanup={"status": "unconfirmed", "errors": cleanup_errors})
                else:
                    self.report["cleanup"] = "completed"
                write_json(self.output / "summary.json", self.report)
                # The final summary must retain cleanup/environment failures, not overwrite them with Java's outcome.
                summary = self.output / "summary.md"
                summary.write_text(summary.read_text(encoding="utf-8").replace("Result: **passed**", f"Result: **{self.report['status']}**"), encoding="utf-8")
            require(not cleanup_errors, "Cleanup incomplete: " + "; ".join(cleanup_errors))
        return self.report


def parse_args(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=PRODUCT)
    parser.add_argument("--build", action="store_true")
    parser.add_argument("--port", type=int, default=18690)
    parser.add_argument("--redis-url", default="redis://127.0.0.1:6379/15")
    parser.add_argument("--output", type=Path, default=HERE / "build/template" / time.strftime("%Y%m%d-%H%M%S"))
    args = parser.parse_args(argv)
    args.root = args.root.resolve()
    require(1 <= args.port <= 65531, "Invalid port (uses +3 Adapter and +4 Host)")
    require(args.root == PRODUCT.resolve(), "Template proof consumes source staging; --root must be distribution/server")
    return args


def main(argv=None):
    args = parse_args(argv)
    if args.build:
        module("template_preview_build", args.root / "run_preview.py").build()
        subprocess.run([str(REPO / ("gradlew.bat" if os.name == "nt" else "gradlew")),
                        ":scenarios:batch-checks-jvm:stageTemplateProof", "--console=plain"], cwd=REPO, check=True)
        subprocess.run([shutil.which("pnpm.cmd" if os.name == "nt" else "pnpm"), "proof:batch-checks-config"], cwd=REPO / "frontend", check=True)
    Proof(args).execute()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
