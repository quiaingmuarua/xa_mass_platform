"""Configuration-driven Batch Checks proof; owns only its local processes and exact test scope."""
from __future__ import annotations

import argparse
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime
import csv
import hashlib
import importlib.util
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

import psutil
import redis

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
PRODUCT = REPO / "distribution/server"
WORKERS = 1000
TIMEOUT = 180
WINDOW = 30_000
LIMIT = 4
COOLDOWN = 30_000
REGISTRATION = "extension.worker.app.registration.check"
MD5 = "extension.worker.string.md5.batch"
ADMIN = {"Authorization": "Bearer xak_dev_1000"}
OPERATOR = {"Authorization": "Bearer xak_dev_1001"}


def module(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    result = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(result)
    return result


nightly = module("template_nightly", HERE / "run_nightly.py")
acceptance = module("template_acceptance", HERE / "run_acceptance.py")
require = nightly.require


def sha(value):
    return hashlib.sha256(json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode()).hexdigest()


def write_json(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def simulation(mode):
    a, b = {"mixed": (500, 1000), "failed": (0, 0), "negative": (0, 1000)}[mode]
    return {"ranges": {"registered": [0, a], "unregistered": [a, b], "failed": [b, 1000]},
            "delayMs": [10, 50] if mode == "mixed" else [1000, 1000]}


def cohort(index):
    require(0 <= index < WORKERS, "Worker index outside fixed fixture")
    return ("US", "android") if index < 400 else ("US", "ios") if index < 700 else ("CN", "android") if index < 999 else ("GB", "android")


def deferred_probe(samples, worker_id, until):
    """Require identity-specific stock evidence, not an unrelated aggregate counter delta."""
    return any(s["workerId"] == worker_id and not s["ready"] and not s["expiredPending"]
               and s["availableAt"] is not None
               and round(datetime.fromisoformat(s["availableAt"]).timestamp() * 1000) >= until for s in samples)


def intents(pool):
    return [
        {"checkId": "template-md5", "label": "Template batch MD5", "checkType": "md5-prefix-demo-batch-v1",
         "eventCode": MD5, "poolName": pool, "seedsPerItem": 10, "parameters": {}, "pinned": {"device": ["android"]}},
        {"checkId": "template-registration", "label": "Template registration", "checkType": "simulated-registration-v1",
         "eventCode": REGISTRATION, "poolName": pool, "seedsPerItem": 1, "parameters": simulation("mixed"), "pinned": {"country": ["US"]}},
        *[{"checkId": "template-" + mode, "label": "Template " + mode, "checkType": "simulated-registration-v1",
           "eventCode": REGISTRATION, "poolName": pool, "seedsPerItem": 1, "parameters": simulation(mode),
           "pinned": {"country": ["GB"], "device": ["android"]}} for mode in ("failed", "negative")],
    ]


def bootstrap(group, pool, function):
    return {"common": {"typeDefaults": {}}, "checks": {"bootstrap": {
        "label": "Bootstrap", "checkType": "md5-prefix-demo-batch-v1", "workerGroupId": group, "parameters": {}, "unitPrice": 1,
        "execution": {"eventCode": MD5, "seedsPerItem": 10, "refill": [{"poolName": pool, "target": {}, "count": 100}],
                      "workerSelector": {"executorName": function, "input": {}}}}}}


class Unconfirmed(RuntimeError):
    pass


class Proof:
    def __init__(self, args):
        self.args = args
        self.preview = module("template_preview", args.root / "run_preview.py")
        self.local = self.preview.local_runtime
        self.output = args.output.resolve()
        self.private = self.output / "private"
        self.work = self.private / "work"
        self.scope = "test_products_" + uuid.uuid4().hex
        self.group, self.pool, self.function = "template-workers", "template-target", "worker.template.target"
        self.run = None
        self.report = {"passed": False, "status": "running", "scope": self.scope, "workers": WORKERS,
                       "phases": {}, "operations": [], "nonclaims": ["strict admission quota", "exactly-once execution", "throughput SLA"]}
        self.stage = "configuration"
        self.started = time.monotonic()
        self.stop_sampling = threading.Event()
        self.sampler = None
        self.expected_facts = {}
        self.spent = 0
        self.inputs = intents(self.pool)
        self.checks = {case["checkId"]: case for case in self.inputs}

    def phase(self, name):
        self.stage = name
        self.phase_deadline = time.monotonic() + TIMEOUT
        self.report["phases"][name] = {"status": "running", "startedSeconds": round(time.monotonic() - self.started, 3)}
        self.save()
        print(name, flush=True)

    def complete(self, **evidence):
        phase = self.report["phases"][self.stage]
        phase.update(status="passed", elapsedSeconds=round(time.monotonic() - self.started - phase["startedSeconds"], 3), **evidence)
        self.save()

    def save(self):
        self.report["elapsedSeconds"] = round(time.monotonic() - self.started, 3)
        write_json(self.output / "summary.json", self.report)
        lines = ["# Batch Checks template proof", "", f"Result: **{self.report['status']}**", "",
                 "| Phase | Status | Seconds |", "| --- | --- | ---: |"]
        lines += [f"| {name} | {p['status']} | {p.get('elapsedSeconds', '')} |" for name, p in self.report["phases"].items()]
        lines += ["", "1,000 Workers; configuration generator -> HTTP -> TargetPool -> execution feedback -> CSV -> Storage.",
                  "No browser, GCP, direct Worker targeting, scheduling mutation or automatic workload replay."]
        (self.output / "summary.md").write_text("\n".join(lines) + "\n", encoding="utf-8")

    def call(self, path, body=None, *, admin=False, method=None):
        method = method or ("GET" if body is None else "POST")
        write = method in ("PUT", "PATCH", "POST", "DELETE") and not path.endswith((":stats", ":load", ":states", ":preview", ":observe"))
        operation = {"stage": self.stage, "method": method, "path": path}
        if write:
            if isinstance(body, dict):
                request_id = body.get("requestId", body.get("credits", {}).get("requestId"))
                if request_id is not None:
                    operation["requestId"] = request_id
            self.report["operations"].append(operation)
        try:
            result = self.local.http(self.run.url, path, body, timeout=30, method=method, headers=ADMIN if admin else OPERATOR)
        except urllib.error.HTTPError as error:
            operation["status"] = error.code
            if write and error.code >= 500:
                raise Unconfirmed(f"{method} {path}: HTTP {error.code}") from error
            raise
        except (OSError, ValueError) as error:
            operation["status"] = "unconfirmed"
            if write:
                raise Unconfirmed(f"{method} {path}: {type(error).__name__}") from error
            raise
        operation["status"] = "confirmed"
        if write and isinstance(result, dict) and isinstance(result.get("taskId"), str):
            operation["taskId"] = result["taskId"]
        return result

    def wait(self, predicate, label, seconds=TIMEOUT):
        deadline = min(time.monotonic() + seconds, self.phase_deadline)
        while time.monotonic() < deadline:
            self.run.check()
            result = predicate()
            if result:
                return result
            time.sleep(.5)
        raise AssertionError("Timed out: " + label)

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
        self.run.preflight()
        self.run.start()
        self.report["artifacts"] = self.run.artifacts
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
                    for name, child in list(self.run.processes.items()):
                        try:
                            p = psutil.Process(child.pid)
                            cpu = p.cpu_times()
                            row[name] = {"pid": p.pid, "rssBytes": p.memory_info().rss, "cpuSeconds": cpu.user + cpu.system,
                                         "threads": p.num_threads(), "fdsOrHandles": nightly.process_fd_count(p)}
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

    def facts(self):
        response = self.call(f"/api/v1/runtime-view/worker-groups/{self.group}/workers:preview", WORKERS, admin=True)
        require(response.get("unreadableCount", 0) == 0, "Unreadable Worker facts")
        return {row["workerId"]: row for row in response["workers"]}

    def provision_facts(self):
        rows = self.local.http(self.run.host, "/lab/v1/workers")["workers"]
        require(len(rows) == WORKERS and len({row["workerId"] for row in rows}) == WORKERS, "Exact 1k Worker identities required")
        rows.sort(key=lambda row: row["labWorkerKey"])
        def update(pair):
            index, row = pair
            country, device = cohort(index)
            path = f"/lab/v1/workers/{self.group}/{urllib.parse.quote(row['labWorkerKey'], safe='')}:inputs"
            self.local.http(self.run.host, path, {"eventName": "properties.update", "payload": {"country": country, "device": device}}, timeout=30)
            return row["workerId"], (country, device)
        with ThreadPoolExecutor(max_workers=8) as executor:
            self.expected_facts = dict(executor.map(update, enumerate(rows)))
        def accepted():
            facts = self.facts()
            return len(facts) == WORKERS and all((facts[w]["workerProperties"].get("country"), facts[w]["workerProperties"].get("device")) == expected
                                                for w, expected in self.expected_facts.items())
        self.wait(accepted, "all deterministic Worker facts accepted")
        self.probe = next(w for w, props in self.expected_facts.items() if props == ("GB", "android"))
        return sha(self.expected_facts)

    def configure(self):
        self.phase("configuration")
        self.prepare()
        for route in ("/api/v1/messages/catalog", "/api/v1/sms/catalog"):
            try:
                self.call(route, admin=True)
                raise AssertionError("Unexpected Scenario API")
            except urllib.error.HTTPError as error:
                require(error.code == 404, "Disabled Scenario must return 404")
        facts_hash = self.provision_facts()
        configuration = self.call("/api/v1/batch-checks/configuration", admin=True)
        catalog = self.call("/api/v1/batch-checks/catalog")
        bindings = self.call(f"/api/v1/runtime-view/worker-groups/{self.group}/bindings", admin=True)
        require([p["poolName"] for p in bindings["targetPools"]] == [self.pool], "TargetPool binding missing")
        self.old_request = {"requestId": "template-bootstrap", "checkId": "bootstrap"}
        self.old_task = self.call("/api/v1/batch-checks/tasks", self.old_request)["taskId"]
        self.old_descriptor = self.detail(self.old_task)["task"]
        generator = self.args.root / ("build/preview/proof-tools" if self.settings["source"] else "proof-tools") / "batch-checks-config.mjs"
        require(generator.is_file(), "Build the production configuration generator before running proof")
        self.report["generatorSha256"] = hashlib.sha256(generator.read_bytes()).hexdigest()
        source = self.private / "generator-input.json"
        destination = self.private / "generated-configuration.json"
        write_json(source, {"configuration": configuration, "catalog": catalog, "bindings": bindings, "checks": self.inputs})
        subprocess.run([shutil.which("node"), str(generator), str(source), str(destination)], check=True, env=self.local.child_environment())
        document = json.loads(destination.read_text(encoding="utf-8"))
        for case in self.inputs:
            actual = document["checks"][case["checkId"]]
            require(actual["execution"] == self.execution(case, {}), "Generator changed intended execution protocol")
            require(actual["workerGroupId"] == self.group and actual["parameters"] == case["parameters"] and actual["unitPrice"] == 1,
                    "Generator changed Group, parameters or price")
        saved = self.call("/api/v1/batch-checks/configuration", {"expectedFingerprint": configuration["saved"]["fingerprint"], "configuration": document}, admin=True, method="PUT")
        require(saved["restartRequired"] is True, "Save must require restart")
        require(self.call("/api/v1/batch-checks/catalog") == catalog, "Save changed live Catalog")
        try:
            self.call("/api/v1/batch-checks/tasks", {"requestId": "not-live", "checkId": "template-md5"})
            raise AssertionError("New check became available before restart")
        except urllib.error.HTTPError as error:
            require(error.code == 400, "New check rejection differs")
        self.complete(factsSha256=facts_hash, oldFingerprint=configuration["saved"]["fingerprint"], savedFingerprint=saved["saved"]["fingerprint"],
                      generatedConfigurationSha256=sha(document), priorTask=self.old_task)
        self.phase("restart")
        # Stop only owned processes; neither LocalRun.close nor scope cleanup runs here.
        failures = self.run.close_processes()
        require(not failures, "Owned process shutdown failed")
        self.run.processes.clear()
        self.run.launch("server", self.run.server_arguments(), self.run.server_process_environment())
        self.run.wait_for(lambda: self.local.http(self.run.url, "/actuator/health/readiness").get("status") == "UP", 90, "restarted Server")
        self.run.launch("host", [shutil.which("java"), "-XX:ActiveProcessorCount=8", "-Xmx1g", "-cp", str(self.run.host_lib / "*"),
                                  "com.xa.mass.workersimulator.WorkerSimulatorMain", "--config", str(self.run.worker_config_path)], self.run.environment)
        self.run.wait_for(self.run.host_ready, 90, "restarted Host")
        self.run.wait_for(self.run.connected, 90, "restarted connections")
        self.wait(lambda: set(self.facts()) == set(self.expected_facts), "retained Worker identities")
        require(self.call("/api/v1/batch-checks/tasks", self.old_request)["taskId"] == self.old_task, "Creation association changed")
        require(self.detail(self.old_task)["task"] == self.old_descriptor, "Saved Task snapshot changed")
        current = self.call("/api/v1/batch-checks/configuration", admin=True)
        require(current["restartRequired"] is False and current["effective"]["fingerprint"] == saved["saved"]["fingerprint"], "Saved configuration not active")
        require(set(c["checkId"] for c in self.call("/api/v1/batch-checks/catalog")["checks"]) == {"bootstrap", *self.checks}, "New Catalog differs")
        self.call("/api/v1/users/1001/credits/adjustments", {"requestId": str(uuid.uuid4()), "delta": 10000, "reason": "Local template proof"}, admin=True)
        self.complete(fingerprint=current["effective"]["fingerprint"], identitiesSha256=sha(sorted(self.expected_facts)))

    def execution(self, case, target):
        merged = {**case["pinned"], **target}
        return {"eventCode": case["eventCode"], "seedsPerItem": case["seedsPerItem"],
                "refill": [{"poolName": self.pool, "target": merged, "count": 100}],
                "workerSelector": {"executorName": self.function, "input": merged}}

    def detail(self, task_id):
        return self.call(f"/api/v1/projects/batch-checks/tasks/{task_id}")

    def create(self, check_id, seeds, target=None, duplicate=False):
        case = self.checks[check_id]
        target = target or {}
        request = {"requestId": uuid.uuid4().hex, "checkId": check_id}
        if case["eventCode"] == REGISTRATION:
            request["country"] = "CN"
        if target:
            request["workerTarget"] = target
        task_id = self.call("/api/v1/batch-checks/tasks", request)["taskId"]
        record = {"taskId": task_id, "requestId": request["requestId"], "checkId": check_id, "seeds": seeds, "target": target,
                  "groups": acceptance.group_identities("text" if case["eventCode"] == MD5 else "phonenumber", seeds, case["seedsPerItem"])}
        self.report.setdefault("tasks", []).append({"taskId": task_id, "requestId": request["requestId"], "checkId": check_id,
            "seeds": len(seeds), "items": len(record["groups"]), "seedSetSha256": sha(seeds)})
        descriptor = self.detail(task_id)["task"]
        expected = self.execution(case, target)
        meta = descriptor["metadata"]
        require(descriptor["workerGroupId"] == self.group and descriptor["refill"] == expected["refill"], "Saved Group/refill differs")
        require(meta["userId"] == "1001" and meta["eventCode"] == case["eventCode"] and int(meta["seedsPerItem"]) == case["seedsPerItem"], "Saved ownership/protocol differs")
        require(json.loads(meta["workerSelector"]) == expected["workerSelector"], "Saved query differs")
        record["metadata"] = meta
        started = time.monotonic()
        receipt = self.import_seeds(task_id, seeds)
        require(receipt["uniqueCount"] == len(seeds) and receipt["itemCount"] == receipt["addedCount"] == len(record["groups"]), "Import counts differ")
        if duplicate:
            repeated = self.import_seeds(task_id, seeds)
            require(repeated["addedCount"] == 0 and repeated["existingCount"] == len(record["groups"]), "Repeated import added work")
        record["importSeconds"] = round(time.monotonic() - started, 3)
        quote = self.call(f"/api/v1/batch-checks/tasks/{task_id}/credits")
        require(quote["seedCount"] == quote["amount"] == len(seeds) and quote["unitPrice"] == 1, "Quote differs from independent input count")
        record["approval"] = {"expectedItemCount": len(record["groups"]), "credits": {
            "requestId": str(uuid.uuid4()), "expectedSeedCount": len(seeds), "expectedAmount": len(seeds)}}
        return record

    def import_seeds(self, task_id, seeds):
        path = f"/api/v1/batch-checks/tasks/{task_id}/seeds:import"
        req = urllib.request.Request(self.run.url + path, "\n".join(seeds).encode(), {**OPERATOR, "Content-Type": "text/plain;charset=UTF-8"}, method="POST")
        try:
            with urllib.request.urlopen(req, timeout=120) as response:
                return json.load(response)
        except (OSError, ValueError) as error:
            raise Unconfirmed(f"POST {path}: import not confirmed") from error

    def approve(self, record, repeat=False):
        record["approvedAt"] = time.monotonic()
        self.call(f"/api/v1/tasks/{record['taskId']}/approve", record["approval"])
        self.spent += len(record["seeds"])
        if repeat:
            self.call(f"/api/v1/tasks/{record['taskId']}/approve", record["approval"])
        require(self.call("/api/v1/users/1001/credits")["balance"] == 10000 - self.spent, "Unexpected credit debit")

    def settle(self, *records):
        ids = [r["taskId"] for r in records]
        def done():
            stats = self.call("/api/v1/projects/batch-checks/tasks:stats", ids)
            terminal = all(self.detail(t)["scoreBand"] == "terminal" for t in ids)
            self.report["phases"][self.stage].setdefault("progress", []).append({"elapsedSeconds": round(time.monotonic() - self.started, 3),
                "tasks": {t: stats[t] for t in ids}})
            return stats if terminal else None
        stats = self.wait(done, "Task terminal state")
        for record in records:
            record["executionSeconds"] = round(time.monotonic() - record["approvedAt"], 3)
            counts = stats[record["taskId"]]
            require(counts["total"] == len(record["groups"]) and counts["countsByTag"]["1"] == 0, "Terminal Item counts differ")
        return stats

    def export(self, record, selection="all", history=None, raw=False):
        if history:
            path = f"/api/v1/storage/{'' if raw else 'batch-checks/'}tasks/{history}/results:export"
        else:
            path = f"/api/v1/{'' if raw else 'batch-checks/'}tasks/{record['taskId']}/results:export"
        if not raw:
            path += "?filter=" + selection
        req = urllib.request.Request(self.run.url + path, headers=OPERATOR, method="POST")
        with urllib.request.urlopen(req, timeout=120) as response:
            text = response.read().decode("utf-8-sig")
            rows = [json.loads(line) for line in text.splitlines() if line] if raw else list(csv.reader(io.StringIO(text)))
            if not raw:
                require(int(response.headers["X-Export-Count"]) == len(rows) - 1, "CSV export count mismatch")
            return rows

    def verify(self, record, failed=False, expected_worker=None):
        ids = list(record["groups"])
        case = self.checks[record["checkId"]]
        expected = {}
        raw_hashes = {}
        executors = Counter()
        for offset in range(0, len(ids), 100):
            batch = ids[offset:offset + 100]
            raw = self.call(f"/api/v1/tasks/{record['taskId']}/results:load", batch)
            states = self.call(f"/api/v1/tasks/{record['taskId']}/items:states", batch)
            # Independent bounded point reads of the documented Item HASH, no discovery or mutation.
            values = self.run.redis.hmget(f"xa_mass:{self.scope}:task:{record['taskId']}:items", batch)
            items = {key: json.loads(value) for key, value in zip(batch, values) if value is not None}
            require(set(raw) == set(states) == set(items) == set(batch), "Missing raw Item/Result/state")
            for identity in batch:
                item = items[identity]
                require(item["eventCode"] == case["eventCode"] and item["workerSelector"] == self.execution(case, record["target"])["workerSelector"], "Item dispatch contract differs")
                require(states[identity]["band"] == "terminal", "Item not terminal")
                require(states[identity]["tag"] == 5 if failed else 6 <= states[identity]["tag"] <= 9,
                        "Item final outcome disagrees with expected execution status")
                result = raw[identity]
                raw_hashes[identity] = sha(result)
                require(result["status"] == ("failed" if failed else "succeeded"), "Unexpected raw result status")
                if failed:
                    continue
                content = json.loads(result["opaqueResultPayload"])
                seeds = record["groups"][identity]
                if case["eventCode"] == MD5:
                    require(item["payload"] == {"values": seeds}, "MD5 Item payload differs")
                    answers = content["results"]
                    require([a["input"] for a in answers] == seeds, "MD5 group association differs")
                    for seed, answer in zip(seeds, answers):
                        digest = hashlib.md5(seed.encode()).hexdigest()
                        require(answer["valid"] is True and answer["md5"] == digest, "Independent UTF-8 digest differs")
                        expected[seed] = (digest.startswith("0"), digest)
                else:
                    seed = seeds[0]
                    worker = content["workerId"]
                    executors[worker] += 1
                    require(content["number"] == seed and content["workerGroupId"] == self.group, "Registration association differs")
                    require(worker in self.expected_facts, "Unregistered execution identity")
                    country, device = self.expected_facts[worker]
                    target = self.execution(case, record["target"])["workerSelector"]["input"]
                    require(country in target["country"] and device in target["device"], "Wrong Worker cohort executed")
                    if expected_worker:
                        require(worker == expected_worker, "Probe ran on another Worker")
                    params = case["parameters"]
                    bucket = nightly.hash_value("outcome", worker, record["metadata"]["salt"], seed) % 1000
                    registered = params["ranges"]["registered"][0] <= bucket < params["ranges"]["registered"][1]
                    nightly.verify_simulation_row(worker_id=worker, salt=record["metadata"]["salt"], seed=seed,
                        ranges=params["ranges"], delay_ms=params["delayMs"], matched=registered, registered=content["registered"],
                        simulated_delay_millis=content["simulatedDelayMillis"])
                    expected[seed] = (registered, "已注册" if registered else "未注册")
        preview = self.call(f"/api/v1/batch-checks/tasks/{record['taskId']}/results")
        require(len(preview["results"]) <= 100, "Preview limit exceeded")
        if len(record["seeds"]) > 100:
            require(preview["truncated"] is True, "Missing truncation flag")
        for row in preview["results"]:
            if failed:
                require("matched" not in row and row["resultStatus"] == "failed", "Failure fabricated a business answer")
            else:
                require(row["matched"] == expected[row["seed"]][0], "Scenario verdict differs from raw oracle")
        csv_hashes = {}
        for selection in ("all", "matched", "unmatched"):
            rows = self.export(record, selection)
            selected = {s: v for s, v in expected.items() if selection == "all" or v[0] == (selection == "matched")}
            require(len(rows) - 1 == len(selected), "Full CSV row count differs")
            seen = set()
            for row in rows[1:]:
                seed = row[0].removeprefix("'")
                require(seed in selected and seed not in seen, "CSV lost or duplicated seeds")
                seen.add(seed)
                answer = selected[seed]
                require(row[1] == ("满足" if answer[0] else "不满足") and row[-1] == answer[1], "CSV business answer differs")
            csv_hashes[selection] = sha([rows[0], *sorted(rows[1:])])
        record["csvHashes"] = csv_hashes
        record["rawHashes"] = raw_hashes
        record["jsonlHash"] = sha(sorted(self.export(record, raw=True), key=lambda x: json.dumps(x, sort_keys=True)))
        return {"taskId": record["taskId"], "items": len(ids), "seeds": len(record["seeds"]), "validAnswers": len(expected),
                "importSeconds": record["importSeconds"], "executionSeconds": record["executionSeconds"], "csvHashes": csv_hashes,
                "rawResultsSha256": sha(raw_hashes), "itemIdentitiesSha256": sha(ids),
                "registrationExecutors": {w: {"results": count, "country": self.expected_facts[w][0], "device": self.expected_facts[w][1]}
                                          for w, count in sorted(executors.items())}}

    def routing(self):
        self.phase("routing")
        before = self.call("/api/v1/projects/batch-checks/tasks")
        balance = self.call("/api/v1/users/1001/credits")["balance"]
        try:
            self.call("/api/v1/batch-checks/tasks", {"requestId": "override-fixed-dimension", "checkId": "template-md5", "workerTarget": {"device": ["ios"]}})
            raise AssertionError("Pinned dimension override accepted")
        except urllib.error.HTTPError as error:
            require(error.code == 400, "Wrong pinned-dimension rejection")
        after = self.call("/api/v1/projects/batch-checks/tasks")
        # List read timestamps may differ; compare retained identities only.
        require(self.list_ids(before) == self.list_ids(after), "Rejected request created a Task")
        require(self.call("/api/v1/users/1001/credits")["balance"] == balance, "Rejected request charged credits")
        md5 = self.create("template-md5", nightly.md5_seeds(1000), {"country": ["US"]}, duplicate=True)
        registration = self.create("template-registration", nightly.phone_seeds(13800000000, 1000), {"device": ["ios"]}, duplicate=True)
        self.main_tasks = [md5, registration]
        self.approve(md5, repeat=True)
        self.approve(registration, repeat=True)
        self.settle(*self.main_tasks)
        started = time.monotonic()
        evidence = [self.verify(r) for r in self.main_tasks]
        self.complete(tasks=evidence, validationSeconds=round(time.monotonic() - started, 3), totalDebit=self.spent)

    @staticmethod
    def list_ids(view):
        require(isinstance(view.get("tasks"), list) and not view["truncated"], "Task list shape or bounds changed")
        entries = view["tasks"]
        return sorted(row["taskId"] for row in entries)

    def platform(self):
        return self.facts()[self.probe]["platformProperties"]

    def pool_metrics(self):
        response = self.call("/api/v1/runtime-view/worker-pools/summary", admin=True)
        row = next(p for p in response["pools"] if p["workerGroupId"] == self.group and p["poolName"] == self.pool)
        return row["qualification"]

    def probe_stock(self):
        path = f"/api/v1/runtime-view/worker-groups/{self.group}/pools:observe"
        view = self.call(path, {"poolName": self.pool, "bucketLimit": 50, "sampleLimit": 1}, admin=True)
        bucket = next((b for b in view["buckets"] if b.get("dimensions") == {"country": "GB", "device": "android"}), None)
        if bucket is None:
            return {"samples": [], "qualification": view["qualification"]}
        view = self.call(path, {"poolName": self.pool, "bucketKey": bucket["bucketKey"], "bucketLimit": 1, "sampleLimit": 50}, admin=True)
        return {"samples": view["samples"], "qualification": view["qualification"]}

    def probe_task(self, count=1):
        return self.create("template-negative", nightly.phone_seeds(13910000000, count))

    def pending(self, record):
        task_id = record["taskId"]
        stats = self.call("/api/v1/projects/batch-checks/tasks:stats", [task_id])[task_id]
        preview = self.call(f"/api/v1/batch-checks/tasks/{task_id}/results")
        require(self.detail(task_id)["scoreBand"] != "terminal" and stats["countsByTag"]["1"] == 1 and not preview["results"],
                "Blocked Task unexpectedly produced a result")

    def window(self):
        self.phase("window")
        batch = self.create("template-md5", [f"window-{i}" for i in range(10)], {"country": ["GB"]})
        singles = self.probe_task(3)
        blocked = self.probe_task()
        # Main Tasks have ended, but their process-local stock survives them.
        # Establish a quiescent starting point by NATURAL expiry, never a clear/patch.
        def aged_stock():
            view = self.call(f"/api/v1/runtime-view/worker-groups/{self.group}/pools:observe",
                             {"poolName": self.pool, "bucketLimit": 50, "sampleLimit": 1}, admin=True)
            stock = view["summary"]
            return stock if stock["readyEntries"] == stock["deferredEntries"] == 0 else None
        aged = self.wait(aged_stock, "prior workload stock ages naturally", 70)
        self.report["phases"][self.stage]["priorStockAfterNaturalExpiry"] = aged
        # Align the START only. Never rerun a wrong outcome to find a passing window.
        self.wait(lambda: int(time.time() * 1000) % WINDOW < 1500, "full window start", 35)
        # Refill can observe saturation before the last Item's Task closes. Capture
        # the baseline BEFORE causing saturation, not after that observation.
        before = self.pool_metrics()
        self.report["phases"][self.stage]["qualificationBeforeSaturation"] = before
        self.approve(batch)
        self.settle(batch)
        first = self.wait(lambda: (p if (p := self.platform()).get("assignmentCount") == 1 else None), "one grouped Item assignment")
        window_id = int(first["assignedAt"]) // WINDOW
        self.approve(singles)
        self.settle(singles)
        full = self.wait(lambda: (p if (p := self.platform()).get("assignmentCount") == LIMIT else None), "four observed Item assignments")
        self.report["phases"][self.stage]["fullWindow"] = full
        require(int(full["assignedAt"]) // WINDOW == window_id, "Window setup crossed boundary")
        require(int(time.time() * 1000) < (window_id + 1) * WINDOW - 3000, "Insufficient window left for rejection evidence")
        self.approve(blocked)
        def rejected():
            now = int(time.time() * 1000)
            require(now < (window_id + 1) * WINDOW, "No window refusal observed before boundary")
            metrics = self.pool_metrics()
            if metrics["skippedWindowLimit"] <= before["skippedWindowLimit"]:
                return None
            self.pending(blocked)
            return {"atMillis": now, "metrics": metrics, "probeProperties": self.platform()}
        rejection = self.wait(rejected, "actual window refusal", 30)
        self.settle(blocked)
        resumed = self.platform()
        require(int(resumed["assignedAt"]) // WINDOW > window_id, "Pending Task did not recover in a later window")
        self.verify(batch)
        self.verify(singles, expected_worker=self.probe)
        self.verify(blocked, expected_worker=self.probe)
        self.complete(groupedSeeds=10, groupedItems=1, fullWindow=full, refusal=rejection, resumedProperties=resumed,
                      taskId=blocked["taskId"], probeWorker=self.probe)

    def cooldown(self):
        self.phase("cooldown")
        failing = self.create("template-failed", ["+8613911111111"])
        self.approve(failing)
        self.settle(failing)
        cooled = self.wait(lambda: (p if (p := self.platform()).get("failureStreak", 0) >= 2
                                  and p.get("cooldownUntil", 0) > int(time.time() * 1000) + 3000 else None), "execution-driven cooldown")
        until = int(cooled["cooldownUntil"])
        self.report["phases"][self.stage]["cooledProperties"] = cooled
        recovery = self.probe_task()
        self.approve(recovery)
        def deferred():
            now = int(time.time() * 1000)
            require(now < until, "Cooldown elapsed before blocking was observed")
            stock = self.probe_stock()
            self.report["phases"][self.stage].setdefault("cooldownObservations", []).append({"atMillis": now, **stock})
            if not deferred_probe(stock["samples"], self.probe, until):
                return None
            self.pending(recovery)
            return {"atMillis": now, **stock}
        blocked = self.wait(deferred, "deferred admission during cooldown", 30)
        self.settle(recovery)
        restored = self.wait(lambda: (p if (p := self.platform()).get("failureStreak") == 0 else None), "success resets failure streak")
        require(int(restored["assignedAt"]) >= until, "Recovery assigned before saved cooldown expired")
        failed_evidence = self.verify(failing, failed=True)
        recovered_evidence = self.verify(recovery, expected_worker=self.probe)
        require(recovered_evidence["validAnswers"] == 1, "Negative business answer missing")
        self.complete(failure=failed_evidence, cooledProperties=cooled, blocked=blocked, recovered=recovered_evidence, restoredProperties=restored)

    def archive(self):
        self.phase("archive")
        evidence = []
        for record in self.main_tasks:
            task_id = record["taskId"]
            outcome = self.call(f"/api/v1/tasks/{task_id}/retention:run", {}, admin=True)
            require(outcome["retention"]["phase"] == "RELEASED", "Archive not published/released")
            history = outcome["retention"]["historyId"]
            require(not self.run.redis.exists(f"xa_mass:{self.scope}:task:{task_id}:items", f"xa_mass:{self.scope}:task:{task_id}:results"),
                    "Runtime payloads were not released")
            stored = self.call(f"/api/v1/storage/tasks/{history}")
            require(stored["itemRows"] == stored["resultRows"] == len(record["groups"]), "Archive input/result counts differ")
            for selection, expected in record["csvHashes"].items():
                rows = self.export(record, selection, history=history)
                require(sha([rows[0], *sorted(rows[1:])]) == expected, "Archived CSV changed")
            raw = self.export(record, history=history, raw=True)
            require(sha(sorted(raw, key=lambda x: json.dumps(x, sort_keys=True))) == record["jsonlHash"], "Archived raw JSONL changed")
            view = self.call(f"/api/v1/storage/batch-checks/tasks/{history}/results")
            require(len(view["results"]) <= 100 and view["truncated"], "Archived preview boundary changed")
            evidence.append({"taskId": task_id, "historyId": history, "itemRows": stored["itemRows"], "resultRows": stored["resultRows"],
                             "csvHashes": record["csvHashes"], "jsonlHash": record["jsonlHash"]})
        self.complete(tasks=evidence, totalDebit=self.spent)

    def execute(self):
        self.output.mkdir(parents=True, exist_ok=True)
        require(not (self.output / "summary.json").exists(), "Use a fresh output directory; failed evidence is never overwritten")
        try:
            self.configure()
            self.routing()
            self.window()
            self.cooldown()
            self.archive()
            self.report.update(status="passed", passed=True)
        except BaseException as error:
            status = "unconfirmed" if isinstance(error, Unconfirmed) else "failed"
            reason = str(error) if isinstance(error, (AssertionError, Unconfirmed)) else type(error).__name__
            self.report.update(status=status, passed=False, failure={"stage": self.stage, "type": type(error).__name__, "reason": reason})
            if self.stage in self.report["phases"]:
                self.report["phases"][self.stage]["status"] = status
            # Detailed local logs stay private; never upload arbitrary HTTP error bodies.
            detail = str(error)
            if isinstance(error, urllib.error.HTTPError):
                detail += "\n" + error.read(4096).decode("utf-8", errors="replace")
            (self.private / "failure.txt").write_text(detail, encoding="utf-8")
            raise
        finally:
            self.stop_sampling.set()
            if self.sampler:
                self.sampler.join(timeout=5)
            try:
                if self.run:
                    self.run.close()
                self.report["cleanup"] = "completed"
            except BaseException as error:
                remaining = {name: p.pid for name, p in self.run.processes.items() if p.poll() is None} if self.run else {}
                self.report.update(passed=False, status="failed", cleanup={"status": "unconfirmed", "type": type(error).__name__, "remainingProcesses": remaining})
                raise
            finally:
                self.save()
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
    if args.build:
        require(args.root == PRODUCT.resolve(), "--build requires source root")
    return args


def main(argv=None):
    args = parse_args(argv)
    if args.build:
        module("template_preview_build", args.root / "run_preview.py").build()
        subprocess.run([shutil.which("pnpm.cmd" if os.name == "nt" else "pnpm"), "proof:batch-checks-config"], cwd=REPO / "frontend", check=True)
    Proof(args).execute()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
