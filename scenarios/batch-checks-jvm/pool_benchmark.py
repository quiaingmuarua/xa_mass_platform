"""Opt-in, isolated A/B workload; observation fixture never enters a production artifact."""
from __future__ import annotations
from contextlib import contextmanager
import functools
import hashlib
import json
import os
import platform
from pathlib import Path
import statistics
import subprocess
import tempfile
import time
import urllib.request
import uuid
from decimal import Decimal
import zipfile


def require(condition, message):
    if not condition:
        raise AssertionError(message)


@contextmanager
def benchmark_configuration(baseline):
    """Pin window and Handler behavior for the A/B measurements."""
    if baseline:
        previous = os.environ.get("SPRING_APPLICATION_JSON")
        configuration = json.loads(previous) if previous else {}
        for group in ("app-a-sim", "app-b-sim"):
            prefix = f"xa.mass.worker-matching.groups.{group}.assignment-window"
            configuration[f"{prefix}.max-assignments"] = 1000
            configuration[f"{prefix}.window-millis"] = 60000
        os.environ["SPRING_APPLICATION_JSON"] = json.dumps(configuration)
        try:
            yield {}, None
        finally:
            if previous is None:
                os.environ.pop("SPRING_APPLICATION_JSON", None)
            else:
                os.environ["SPRING_APPLICATION_JSON"] = previous
        return

    window = "xa.mass.worker-assembly.target-pools.pools.batch-check-target.fixed-window"
    overrides = {f"{window}.max-count": 1000, f"{window}.window-millis": 60000}
    for group in ("app-a-sim", "app-b-sim"):
        projections = f"xa.mass.worker-assembly.feedback-projections.groups.{group}"
        aw = f"{projections}.assignment-windows[0]"
        fc = f"{projections}.failure-cooldowns[0]"
        overrides.update({
            f"{aw}.timestamp-property": "lastAssignedAt",
            f"{aw}.count-property": "windowAssignmentCount",
            f"{aw}.window-millis": 60000,
            f"{aw}.message-events[0]": "extension.worker.app.registration.check",
            f"{fc}.streak-property": "batchCheckConsecutiveFailures",
            f"{fc}.cooldown-until-property": "batchCheckCooldownUntil",
            f"{fc}.failure-threshold": 1000,
            f"{fc}.cooldown-millis": 30000,
            f"{fc}.message-events[0]": "extension.worker.app.registration.check",
        })
    source = Path(__file__).resolve().parent / "src/main/resources/batch-checks/preview-configuration.json"
    configuration = json.loads(source.read_text(encoding="utf-8"))
    configuration["checks"]["app-a-registration"]["parameters"] = {
        "ranges": {"registered": [0, 1000], "unregistered": [1000, 1000], "failed": [1000, 1000]}, "delayMs": [0, 0],
    }
    with tempfile.TemporaryDirectory(prefix="batch-checks-benchmark-") as directory:
        seed = Path(directory) / "seed.json"
        seed.write_text(json.dumps(configuration), encoding="utf-8")
        yield overrides, seed


def approval_input(run, api, task_id, item_count):
    quote = api(run.url, f"/api/v1/batch-checks/tasks/{task_id}/credits")
    require(quote["itemCount"] == item_count and Decimal(quote["amountPoints"]) == quote["seedCount"] * Decimal(quote["unitPricePoints"]),
            "Charge quote differs from persisted input")
    return {"expectedItemCount": item_count, "credits": {"requestId": str(uuid.uuid4()),
            "expectedSeedCount": quote["seedCount"], "expectedAmountPoints": quote["amountPoints"]}}


def prepare_input(run, api, headers):
    api(run.url, "/api/v1/credits/accounts/1000/adjustments", {
        "requestId": str(uuid.uuid4()), "kind": "grant", "amountPoints": "1", "reason": "Batch Checks acceptance fixture"})
    task_id = api(run.url, "/api/v1/batch-checks/tasks", {
        "requestId": "benchmark", "checkId": "app-a-registration", "country": "CN"})["taskId"]
    require(api(run.url, "/api/v1/projects/batch-checks/tasks:stats", [task_id])[task_id]["total"] == 0,
            "Creation imported work implicitly")
    numbers = [f"+8613800{index:06d}" for index in range(1360)]
    upload = urllib.request.Request(run.url + f"/api/v1/batch-checks/tasks/{task_id}/seeds:import",
        data="\n".join(numbers).encode("utf-8"),
        headers={"Content-Type": "text/plain;charset=UTF-8", **headers}, method="POST")
    with urllib.request.urlopen(upload, timeout=15) as response:
        receipt = json.load(response)
    item_count = len(numbers)  # This benchmark fixes registration at one seed per Item.
    require(receipt["uniqueCount"] == receipt["itemCount"] == receipt["addedCount"] == item_count,
            "Benchmark input counts")
    return task_id


def task_observations(run, api, task_id):
    """The workload composes independent descriptor/count/business-content observations."""
    entry = api(run.url, "/api/v1/projects/batch-checks/tasks/" + task_id)
    counts = api(run.url, "/api/v1/projects/batch-checks/tasks:stats", [task_id])[task_id]
    results = api(run.url, "/api/v1/batch-checks/tasks/" + task_id + "/results")
    require(set(results) == {"taskId", "results", "truncated"} and results["taskId"] == task_id, "Business view shape changed")
    metadata = entry["task"]["metadata"]
    task = {**metadata, "taskId": task_id, "workerGroupId": entry["task"]["workerGroupId"],
            "state": entry["scoreBand"], "totalCount": counts["total"], "activeCount": counts["countsByTag"]["1"],
            "failedCount": counts["countsByTag"]["5"],
            "succeededCount": sum(counts["countsByTag"][str(tag)] for tag in range(6, 10)),
            "simulation": json.loads(metadata["contractParameters"])}
    return {"task": task, "results": results["results"], "resultsTruncated": results["truncated"]}


def compile_observer(root, output):
    source_layout = (root / "build.gradle").is_file()
    jars = list((root / "build/preview/server" if source_layout else root / "lib").glob("xa-mass-server-jvm-*.jar"))
    if len(jars) != 1:
        raise RuntimeError("Benchmark requires exactly one staged Server JAR")
    extracted = (output / "private/observer-runtime").resolve()
    extracted.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(jars[0]) as archive:
        for entry in archive.infolist():
            if entry.is_dir() or not entry.filename.startswith(("BOOT-INF/classes/", "BOOT-INF/lib/")):
                continue
            target = (extracted / entry.filename).resolve()
            if not target.is_relative_to(extracted):
                raise ValueError("Invalid artifact path")
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(archive.read(entry))
    observer = extracted / "observer"
    observer.mkdir(exist_ok=True)
    dependencies = [extracted / "BOOT-INF/classes", *sorted((extracted / "BOOT-INF/lib").glob("*.jar"))]
    source = Path(__file__).parent / "benchmark/BenchmarkServer.java"
    subprocess.run(["javac", "-encoding", "UTF-8", "-cp", os.pathsep.join(map(str, dependencies)),
                    "-d", str(observer), str(source)], check=True)
    return os.pathsep.join(map(str, [observer, *dependencies])), hashlib.sha256(source.read_bytes()).hexdigest()


def benchmark(preview, root, output, port, baseline, *, redis_url="redis://127.0.0.1:6379/15"):
    classpath, observer_hash = compile_observer(root, output)

    class ObservedPreview(preview.Preview):
        def launch(self, name, args, env):
            if name == "server":
                jar = args.index("-jar")
                args = [*args[:jar], "-cp", classpath,
                        "com.xa.mass.scenario.batchchecks.benchmark.BenchmarkServer", *args[jar + 2:]]
            super().launch(name, args, env)

    cases = []
    result = {"passed": False, "mode": "benchmark", "path": "any-query" if baseline else "window-pool",
              "baselineRef": "217393902" if baseline else None, "observerSha256": observer_hash,
              "workers": 20, "items": 1360, "windowMillis": 60000, "maxAssignments": 1000,
              "simulatedDelayMillis": 0, "repetitions": cases}
    result["environment"] = {"platform": platform.platform(), "logicalProcessors": os.cpu_count(),
                             "java": subprocess.run(["java", "-version"], capture_output=True, text=True, check=True).stderr.strip(),
                             "serverActiveProcessors": 8, "serverHeap": "2g", "hostHeap": "1g"}
    output.mkdir(parents=True, exist_ok=True)
    try:
        for repetition in range(1, 4):
            folder = output / ("run-" + str(repetition))
            inventory = folder / "private" / ("inventory-" + uuid.uuid4().hex) / "data/scenario-workers"
            run = ObservedPreview(1, port, root=root, output=folder / "private", sandbox_root=inventory, app_count=20, redis_url=redis_url)
            with benchmark_configuration(baseline) as (overrides, seed):
                if seed is not None:
                    run.settings["batch_seed"] = seed
                    run.server_overrides.update(overrides)
                with run:
                    workers = preview.http(run.host, "/lab/v1/workers")["workers"]
                    ids = {worker["workerId"] for worker in workers if worker["workerGroupId"] == "app-a-sim"}
                    require(len(ids) == 20, "Benchmark requires 20 prepared App A Workers")

                    def ready():
                        sample = preview.http(run.url, "/api/v1/runtime-view/worker-groups/app-a-sim/workers:preview", 100)
                        return ids <= {row["workerId"] for row in sample["workers"] if row["workerProperties"].get("application") == "app-a"}
                    run.wait_for(ready, 15, "benchmark Facts publication")
                    headers = {"Authorization": "Bearer " + preview.local_runtime.DEVELOPMENT_ADMIN_KEY}
                    api = functools.partial(preview.http, headers=headers)
                    task_id = prepare_input(run, api, headers)
                    preview.http(run.url, "/__benchmark/batch-checks/start", {})
                    started = time.perf_counter()
                    api(run.url, f"/api/v1/tasks/{task_id}/approve", approval_input(run, api, task_id, 1360))
                    detail = {}

                    def completed():
                        nonlocal detail
                        detail = task_observations(run, api, task_id)
                        task = detail["task"]
                        return task["state"] == "terminal" and task["activeCount"] == 0
                    run.wait_for(completed, 180, "benchmark completion")
                    elapsed = time.perf_counter() - started
                    measurements = preview.http(run.url, "/__benchmark/batch-checks/stop", {})
                    task = detail["task"]
                    require(task["succeededCount"] == 1360 and task["failedCount"] == 0, "Benchmark outcomes differ")
                    require(measurements["outside"]["factsReads"] == 0, "Unattributed Facts reads")
                    expected = "take" if baseline else "refill"
                    other = "refill" if baseline else "take"
                    require(measurements[expected]["factsReads"] > 0 and measurements[other]["factsReads"] == 0,
                            "Facts reads did not occur exclusively in the expected phase")
                    require(all(value["failures"] == 0 for value in measurements.values()), "Matching call failed")
                    cases.append({"repetition": repetition, "completionSeconds": elapsed,
                                  "itemsPerSecond": 1360 / elapsed, "stages": measurements, "artifacts": run.artifacts})
                    print(f"Benchmark {result['path']} {repetition}/3: {elapsed:.3f}s, Facts reads={measurements[expected]['factsReads']}", flush=True)
        result["passed"] = True
        result["medianCompletionSeconds"] = statistics.median(case["completionSeconds"] for case in cases)
        result["nonclaims"] = ["strict window quota", "production throughput", "uninstrumented latency", "immediate window recovery"]
    finally:
        (output / "summary.json").write_text(json.dumps(result, indent=2), encoding="utf-8")
    return result
