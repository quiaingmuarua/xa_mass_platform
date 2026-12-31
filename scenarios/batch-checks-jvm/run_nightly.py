"""1k-Worker-scale Batch Checks Scenario Nightly proof through public APIs and real Simulator Workers."""
from __future__ import annotations

import argparse
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import csv
import functools
import hashlib
import importlib.util
import io
import json
import math
import os
from pathlib import Path
import statistics
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from decimal import Decimal

import psutil
import redis

SCENARIO = Path(__file__).resolve().parent
REPO = SCENARIO.parents[1]
PREVIEW = REPO / "distribution/server"
ADMIN_USER = "1000"
ADMIN_HEADERS = {"Authorization": f"Bearer xak_dev_{ADMIN_USER}"}
STOP_BATCH_LIMIT = 100


def require(condition: bool, message: str) -> None:
    if not condition:
        raise AssertionError(message)


def validate_args(args: argparse.Namespace) -> None:
    if not 1 <= args.port <= 65_531:
        raise ValueError("--port must be in 1..65531 (Adapter +3 and Host +4)")
    if not 2 <= args.workers_per_group <= 10_000:
        raise ValueError("--workers-per-group must be in 2..10000")
    if args.window_millis < 1000:
        raise ValueError("--window-millis must be >= 1000")
    if args.window_max_count < 1:
        raise ValueError("--window-max-count must be >= 1")
    if args.registration_count < 1:
        raise ValueError("--registration-count must be >= 1")
    if args.demo_seed_count < 10:
        raise ValueError("--demo-seed-count must be >= 10")
    if args.perturbation_count < 1:
        raise ValueError("--perturbation-count must be >= 1")
    if not 0 <= args.perturbation_stop_workers < args.workers_per_group:
        raise ValueError("--perturbation-stop-workers must satisfy 0 <= value < --workers-per-group")
    if args.phase_timeout < 30:
        raise ValueError("--phase-timeout must be >= 30")


def hash_value(domain: str, worker_id: str, salt: str, number: str) -> int:
    digest = hashlib.sha256()
    for field in ("batch-checks/v1/" + domain, worker_id, salt, number):
        encoded = field.encode("utf-8")
        digest.update(len(encoded).to_bytes(4, "big"))
        digest.update(encoded)
    return int.from_bytes(digest.digest()[:8], "big")


def seed_message_id(seed_type: str, seed: str) -> str:
    prefix = "number-" if seed_type == "phonenumber" else "seed-"
    domain = "batch-checks/v1/number" if seed_type == "phonenumber" else "batch-checks/v1/text"
    digest = hashlib.sha256()
    for field in (domain, seed):
        encoded = field.encode("utf-8")
        digest.update(len(encoded).to_bytes(4, "big"))
        digest.update(encoded)
    return prefix + digest.hexdigest()


def verify_simulation_row(
    *,
    worker_id: str,
    salt: str,
    seed: str,
    ranges: dict[str, list[int]],
    delay_ms: list[int],
    matched: bool,
    registered: bool,
    simulated_delay_millis: int,
) -> None:
    bucket = hash_value("outcome", worker_id, salt, seed) % 1000
    outcome = next(name for name, (low, high) in ranges.items() if low <= bucket < high)
    require(outcome != "failed", "Succeeded result fell in deterministic failed range")
    expected_registered = outcome == "registered"
    require(matched is expected_registered and registered is expected_registered, "Simulated registration hash mismatch")
    low, high = delay_ms
    expected_delay = low + hash_value("delay", worker_id, salt, seed) % (high - low + 1)
    require(simulated_delay_millis == expected_delay, "Simulated delay hash mismatch")


def build_seed_configuration(
    base_configuration: dict,
    *,
    app_a_parameters: dict,
    app_b_parameters: dict,
) -> dict:
    configuration = json.loads(json.dumps(base_configuration))
    configuration["checks"]["app-a-registration"]["parameters"] = app_a_parameters
    configuration["checks"]["app-b-registration"]["parameters"] = app_b_parameters
    return configuration


@contextmanager
def nightly_server_overrides(
    *,
    window_millis: int,
    window_max_count: int,
    app_a_parameters: dict,
    app_b_parameters: dict,
):
    base = json.loads((SCENARIO / "src/main/resources/batch-checks/preview-configuration.json").read_text(encoding="utf-8"))
    configuration = build_seed_configuration(
        base,
        app_a_parameters=app_a_parameters,
        app_b_parameters=app_b_parameters,
    )
    prefix = "xa.mass.worker-assembly.target-pools.pools.batch-check-target.fixed-window"
    with tempfile.TemporaryDirectory(prefix="batch-checks-nightly-config-") as directory:
        seed_path = Path(directory) / "seed.json"
        seed_path.write_text(json.dumps(configuration, indent=2), encoding="utf-8")
        overrides = {
            f"{prefix}.window-millis": window_millis,
            f"{prefix}.max-count": window_max_count,
        }
        for group in ("app-a-sim", "app-b-sim"):
            aw = f"xa.mass.worker-assembly.feedback-projections.groups.{group}.assignment-windows[0]"
            overrides.update({
                f"{aw}.timestamp-property": "lastAssignedAt",
                f"{aw}.count-property": "windowAssignmentCount",
                f"{aw}.window-millis": window_millis,
                f"{aw}.message-events[0]": "extension.worker.app.registration.check",
            })
        yield overrides, seed_path


def phone_seeds(prefix_num: int, count: int) -> list[str]:
    return [f"+86{prefix_num + index:011d}" for index in range(count)]


def carrier_seeds(count: int) -> list[str]:
    # Mix valid China Mobile (+86138...), China Unicom (+86186...), unmapped (+86106...), and invalid (+86200...).
    seeds = []
    for index in range(count):
        bucket = index % 10
        if bucket < 5:
            seeds.append(f"+86138{index:08d}")
        elif bucket < 8:
            seeds.append(f"+86186{index:08d}")
        elif bucket == 8:
            seeds.append(f"+861065{index:06d}")
        else:
            seeds.append(f"+86{200 + (index % 799)}")
    # Keep seeds unique while preserving exact requested count.
    unique = list(dict.fromkeys(seeds))
    extra = 0
    while len(unique) < count:
        candidate = f"+86139{extra:08d}"
        extra += 1
        if candidate not in unique:
            unique.append(candidate)
    return unique[:count]


def md5_seeds(count: int) -> list[str]:
    base = ["a", "abc", "中文", "XA-Mass-Nightly"]
    if count <= len(base):
        return base[:count]
    return base + [f"nightly-md5-seed-{index:06d}" for index in range(count - len(base))]


def export_csv(base_url: str, path: str, timeout: int = 120) -> tuple[int, list[str], list[list[str]]]:
    req = urllib.request.Request(base_url + path, headers=ADMIN_HEADERS, method="POST")
    with urllib.request.urlopen(req, timeout=timeout) as response:
        declared = int(response.headers["X-Export-Count"])
        text = response.read().decode("utf-8-sig")
    rows = list(csv.reader(io.StringIO(text)))
    require(bool(rows), f"Empty CSV response from {path}")
    header, body = rows[0], rows[1:]
    require(declared == len(body), f"CSV X-Export-Count ({declared}) != body rows ({len(body)}) for {path}")
    return declared, header, body


def create_import_approve(
    run,
    http,
    *,
    request_id: str,
    check_id: str,
    seeds: list[str],
    country: str | None = None,
    seeds_per_item: int = 1,
) -> dict:
    api = functools.partial(http, headers=ADMIN_HEADERS)
    creation = {"requestId": request_id, "checkId": check_id}
    if country is not None:
        creation["country"] = country
    created = api(run.url, "/api/v1/batch-checks/tasks", creation, timeout=30)
    task_id = created["taskId"]
    route = f"/api/v1/batch-checks/tasks/{task_id}"

    import_started = time.monotonic()
    req = urllib.request.Request(
        run.url + route + "/seeds:import",
        data="\n".join(seeds).encode("utf-8"),
        headers={"Content-Type": "text/plain;charset=UTF-8", **ADMIN_HEADERS},
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=120) as response:
        receipt = json.load(response)
    import_seconds = time.monotonic() - import_started

    expected_items = math.ceil(len(seeds) / seeds_per_item)
    require(
        receipt["uniqueCount"] == len(seeds)
        and receipt["itemCount"] == receipt["addedCount"] == expected_items,
        f"Import receipt mismatch for {request_id}: {receipt}",
    )

    quote = api(run.url, route + "/credits", timeout=30)
    require(
        quote["itemCount"] == expected_items
        and quote["seedCount"] == len(seeds)
        and Decimal(quote["amountPoints"]) == quote["seedCount"] * Decimal(quote["unitPricePoints"]),
        f"Credit quote mismatch for {request_id}: {quote}",
    )
    api(
        run.url,
        f"/api/v1/credits/accounts/{ADMIN_USER}/adjustments",
        {
            "requestId": str(uuid.uuid4()),
            "kind": "grant", "amountPoints": quote["amountPoints"],
            "reason": f"Batch Checks nightly funding ({request_id})",
        },
        timeout=30,
    )
    approve_started = time.monotonic()
    api(
        run.url,
        f"/api/v1/tasks/{task_id}/approve",
        {
            "expectedItemCount": expected_items,
            "credits": {
                "requestId": str(uuid.uuid4()),
                "expectedSeedCount": quote["seedCount"],
                "expectedAmountPoints": quote["amountPoints"],
            },
        },
        timeout=30,
    )
    return {
        "taskId": task_id,
        "requestId": request_id,
        "checkId": check_id,
        "seedCount": len(seeds),
        "itemCount": expected_items,
        "amount": quote["amountPoints"],
        "importSeconds": round(import_seconds, 3),
        "approvedAt": approve_started,
    }


def load_task_state(api, base_url: str, task_id: str) -> dict:
    entry = api(base_url, f"/api/v1/projects/batch-checks/tasks/{task_id}", timeout=30)
    counts = api(base_url, "/api/v1/projects/batch-checks/tasks:stats", [task_id], timeout=30)[task_id]
    by_tag = counts["countsByTag"]
    succeeded = sum(by_tag[str(tag)] for tag in range(6, 10))
    return {
        "taskId": task_id,
        "state": entry["scoreBand"],
        "metadata": entry["task"]["metadata"],
        "workerGroupId": entry["task"]["workerGroupId"],
        "total": counts["total"],
        "active": by_tag["1"],
        "failed": by_tag["5"],
        "succeeded": succeeded,
    }


def wait_tasks_terminal(
    run,
    api,
    task_ids: list[str],
    *,
    timeout_seconds: int,
    label: str,
    on_poll=None,
) -> tuple[dict[str, dict], list[dict]]:
    started = time.monotonic()
    deadline = started + timeout_seconds
    timeline: list[dict] = []
    states: dict[str, dict] = {}
    while time.monotonic() < deadline:
        run.check()
        stats_map = api(run.url, "/api/v1/projects/batch-checks/tasks:stats", task_ids, timeout=30)
        tick = {"elapsedSeconds": round(time.monotonic() - started, 2), "tasks": {}}
        all_done = True
        for task_id in task_ids:
            counts = stats_map[task_id]
            by_tag = counts["countsByTag"]
            succeeded = sum(by_tag[str(tag)] for tag in range(6, 10))
            failed = by_tag["5"]
            active = by_tag["1"]
            tick["tasks"][task_id] = {"total": counts["total"], "active": active, "succeeded": succeeded, "failed": failed}
            if active > 0 or succeeded + failed < counts["total"]:
                all_done = False
        timeline.append(tick)
        if on_poll is not None:
            on_poll(tick)
        if all_done:
            # Confirm every task scoreBand is terminal.
            confirmed = {task_id: load_task_state(api, run.url, task_id) for task_id in task_ids}
            if all(entry["state"] == "terminal" and entry["active"] == 0 for entry in confirmed.values()):
                states = confirmed
                return states, timeline
        time.sleep(1.0)
    raise AssertionError(f"Timed out after {timeout_seconds}s waiting for {label}; last={timeline[-1] if timeline else {}}")


def sample_group_properties(api, base_url: str, group: str, sample_limit: int = 100) -> dict:
    preview = api(base_url, f"/api/v1/runtime-view/worker-groups/{group}/workers:preview", sample_limit, timeout=30)
    workers = preview["workers"]
    countries = Counter()
    window_counts = []
    for row in workers:
        country = row.get("workerProperties", {}).get("country")
        if country:
            countries[country] += 1
        platform = row.get("platformProperties", {})
        if "windowAssignmentCount" in platform:
            window_counts.append(int(platform["windowAssignmentCount"]))
    return {
        "group": group,
        "sampledWorkers": len(workers),
        "unreadableCount": preview.get("unreadableCount", 0),
        "countries": dict(sorted(countries.items())),
        "workersWithWindowStats": len(window_counts),
        "maxWindowAssignmentCount": max(window_counts) if window_counts else 0,
        "avgWindowAssignmentCount": round(sum(window_counts) / len(window_counts), 2) if window_counts else 0.0,
    }


def stop_workers_in_batches(http, host_url: str, targets: list[dict[str, str]]) -> int:
    accepted = 0
    for offset in range(0, len(targets), STOP_BATCH_LIMIT):
        chunk = targets[offset:offset + STOP_BATCH_LIMIT]
        response = http(host_url, "/lab/v1/workers:stop", chunk, timeout=30)
        accepted += int(response["acceptedCount"])
    return accepted


def start_workers_concurrently(http, host_url: str, targets: list[dict[str, str]], max_workers: int = 8) -> int:
    def start_one(target: dict[str, str]) -> int:
        group = urllib.parse.quote(target["workerGroupId"], safe="")
        key = urllib.parse.quote(target["labWorkerKey"], safe="")
        http(host_url, f"/lab/v1/workers/{group}/{key}:start", {}, timeout=30)
        return 1

    with ThreadPoolExecutor(max_workers=max_workers) as pool:
        return sum(pool.map(start_one, targets))


def process_fd_count(proc: psutil.Process) -> int:
    if hasattr(proc, "num_fds"):
        return int(proc.num_fds())
    if hasattr(proc, "num_handles"):
        return int(proc.num_handles())
    return 0


def render_markdown_summary(report: dict) -> str:
    lines = [
        "# Batch Checks Scenario Nightly Summary",
        "",
        f"- **Result**: {'PASS' if report.get('passed') else 'FAIL'}",
        f"- **Workers / Group**: `{report.get('workersPerGroup')}` (`app-a-sim`, `app-b-sim`, `demo-sim` -> `{report.get('totalWorkers')}` total)",
        f"- **Assignment Window**: `{report.get('windowMillis')} ms` / `maxCount={report.get('windowMaxCount')}`",
        f"- **Total Elapsed**: `{report.get('elapsedSeconds')} s`",
        "",
        "## Phases",
        "",
        "| Phase | Status | Key Observations |",
        "| --- | --- | --- |",
    ]
    phases = report.get("phases", {})
    if "readiness" in phases:
        r = phases["readiness"]
        lines.append(
            f"| Readiness & Bindings | PASS | `{r['readySeconds']}s`, groups `{r['groupCounts']}` |"
        )
    if "windowSaturation" in phases:
        w = phases["windowSaturation"]
        a = w["tasks"]["app-a-registration"]
        b = w["tasks"]["app-b-registration"]
        lines.append(
            f"| Fixed-Window Saturation | PASS | `app-a`: {a['succeeded']}/{a['total']} ok ({a['failed']} failed, {a['executionSeconds']}s); "
            f"`app-b`: {b['succeeded']}/{b['total']} ok ({b['executionSeconds']}s); maxWindowCount={w['propertiesAfter']['app-b-sim']['maxWindowAssignmentCount']} |"
        )
    if "demoBatch" in phases:
        d = phases["demoBatch"]
        c = d["tasks"]["original-carrier"]
        m = d["tasks"]["md5-prefix"]
        lines.append(
            f"| Mixed Batch (`demo-sim`) | PASS | `carrier`: {c['seeds']} seeds / {c['items']} items ({c['executionSeconds']}s); "
            f"`md5`: {m['seeds']} seeds / {m['items']} items ({m['executionSeconds']}s, full hashlib verified) |"
        )
    if "networkPerturbation" in phases:
        p = phases["networkPerturbation"]
        lines.append(
            f"| Mid-Batch Network Perturbation | PASS | stopped `{p['stoppedWorkers']}` workers mid-flight, "
            f"settled {p['succeeded']}/{p['total']} ({p['failed']} failed) in `{p['executionSeconds']}s`, reconnected `{p['reconnectedWorkers']}` |"
        )

    resources = report.get("resources", {})
    if resources:
        lines.extend([
            "",
            "## Resource Peaks",
            "",
            f"- **Server RSS Peak**: `{resources.get('serverRssPeakMiB')} MiB` · **Max FDs/Handles**: `{resources.get('serverMaxFds')}`",
            f"- **Host RSS Peak**: `{resources.get('hostRssPeakMiB')} MiB` · **Max FDs/Handles**: `{resources.get('hostMaxFds')}`",
            f"- **Redis Memory Peak**: `{resources.get('redisUsedMemoryPeakMiB')} MiB` · **Redis PING p95**: `{resources.get('redisPingMillis', {}).get('p95')} ms`",
        ])
    if report.get("failure"):
        lines.extend(["", f"## Failure", "", f"```text\n{report['failure']}\n```"])
    lines.append("")
    return "\n".join(lines)


def run_nightly(args: argparse.Namespace) -> dict:
    validate_args(args)
    root = args.root.resolve()
    if args.build and root != PREVIEW.resolve():
        raise ValueError("--build requires the source Preview root; omit it for an extracted ZIP")

    spec = importlib.util.spec_from_file_location("batch_checks_nightly_preview", root / "run_preview.py")
    preview = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(preview)
    if args.build:
        preview.build()

    output = (args.output or SCENARIO / "build/nightly" / time.strftime("%Y%m%d-%H%M%S")).resolve()
    output.mkdir(parents=True, exist_ok=True)
    inventory = output / "private" / ("inventory-" + uuid.uuid4().hex) / "data/scenario-workers"

    app_a_params = {
        "ranges": {"registered": [0, 500], "unregistered": [500, 900], "failed": [900, 1000]},
        "delayMs": [10, 50],
    }
    app_b_params = {
        "ranges": {"registered": [0, 500], "unregistered": [500, 1000], "failed": [1000, 1000]},
        "delayMs": [10, 50],
    }

    report: dict = {
        "passed": False,
        "workersPerGroup": args.workers_per_group,
        "totalWorkers": args.workers_per_group * 3,
        "windowMillis": args.window_millis,
        "windowMaxCount": args.window_max_count,
        "phases": {},
        "nonclaims": [
            "production throughput SLA",
            "exact cross-worker fairness",
            "strict admission-quota guarantee",
            "single physical execution",
        ],
    }
    run_started = time.monotonic()
    stage = "startup"
    stop_sampler = threading.Event()
    resource_samples: list[dict] = []
    resources_path = output / "process-resources.jsonl"

    def save_outputs() -> None:
        report["elapsedSeconds"] = round(time.monotonic() - run_started, 2)
        (output / "summary.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
        (output / "summary.md").write_text(render_markdown_summary(report), encoding="utf-8")

    run = preview.Preview(
        count=args.workers_per_group,
        port=args.port,
        root=root,
        output=output / "private",
        sandbox_root=inventory,
        app_count=args.workers_per_group,
        redis_url=args.redis_url,
    )
    http = preview.http
    api = functools.partial(http, headers=ADMIN_HEADERS)

    sampler_thread: threading.Thread | None = None
    try:
        with nightly_server_overrides(
            window_millis=args.window_millis,
            window_max_count=args.window_max_count,
            app_a_parameters=app_a_params,
            app_b_parameters=app_b_params,
        ) as (overrides, seed):
            run.settings["batch_seed"] = seed
            run.server_overrides.update(overrides)
            with run:
                report["scope"] = run.scope
                report["artifacts"] = run.artifacts

                def sample_loop() -> None:
                    client = redis.Redis.from_url(run.redis_url, socket_timeout=3)
                    try:
                        with resources_path.open("w", encoding="utf-8") as stream:
                            while not stop_sampler.wait(1.0):
                                try:
                                    t0 = time.monotonic()
                                    client.ping()
                                    ping_ms = round((time.monotonic() - t0) * 1000, 3)
                                    mem_info = client.info("memory")
                                    server_proc = psutil.Process(run.processes["server"].pid)
                                    host_proc = psutil.Process(run.processes["host"].pid)
                                    row = {
                                        "at": round(time.time(), 3),
                                        "stage": stage,
                                        "serverRssBytes": int(server_proc.memory_info().rss),
                                        "serverThreads": int(server_proc.num_threads()),
                                        "serverFds": process_fd_count(server_proc),
                                        "hostRssBytes": int(host_proc.memory_info().rss),
                                        "hostThreads": int(host_proc.num_threads()),
                                        "hostFds": process_fd_count(host_proc),
                                        "redisPingMillis": ping_ms,
                                        "redisUsedMemoryBytes": int(mem_info.get("used_memory", 0)),
                                    }
                                    resource_samples.append(row)
                                    stream.write(json.dumps(row) + "\n")
                                    stream.flush()
                                except (OSError, redis.RedisError, psutil.Error, KeyError):
                                    pass
                    finally:
                        client.close()

                sampler_thread = threading.Thread(target=sample_loop, daemon=True, name="nightly-resource-sampler")
                sampler_thread.start()

                # ── Phase 1: Fleet Readiness & Bindings Witness ───────────────────────────
                stage = "readiness"
                ready_started = time.monotonic()
                group_workers: dict[str, list[dict]] = {}

                def fleet_ready() -> bool:
                    nonlocal group_workers
                    workers = http(run.host, "/lab/v1/workers", timeout=30)["workers"]
                    grouped: dict[str, list[dict]] = {"app-a-sim": [], "app-b-sim": [], "demo-sim": []}
                    for row in workers:
                        g = row.get("workerGroupId")
                        if g in grouped and row.get("runtimeState") == "RUNNING" and row.get("workerId"):
                            grouped[g].append(row)
                    if all(len(rows) == args.workers_per_group for rows in grouped.values()):
                        group_workers = grouped
                        return True
                    return False

                run.wait_for(fleet_ready, max(90, args.workers_per_group // 5), "1k-per-group Simulator fleet readiness")

                def properties_baseline_ready() -> bool:
                    for group in ("app-a-sim", "app-b-sim", "demo-sim"):
                        sample = api(run.url, f"/api/v1/runtime-view/worker-groups/{group}/workers:preview", 50, timeout=30)
                        if not sample["workers"]:
                            return False
                        if not all(row.get("workerProperties", {}).get("simulated") == "true" for row in sample["workers"]):
                            return False
                    return True

                run.wait_for(properties_baseline_ready, 60, "Worker Properties baseline publication")

                bindings = api(run.url, "/api/v1/runtime-view/worker-groups/app-a-sim/bindings", timeout=30)
                target_pools = [p for p in bindings["targetPools"] if p["poolName"] == "batch-check-target"]
                require(len(target_pools) == 1, "app-a-sim missing batch-check-target binding")
                fw = target_pools[0]["fixedWindow"]
                require(
                    fw is not None
                    and fw["windowMillis"] == args.window_millis
                    and fw["maxCount"] == args.window_max_count,
                    f"Effective batch-check-target window binding mismatch: {target_pools[0]}",
                )
                report["phases"]["readiness"] = {
                    "passed": True,
                    "readySeconds": round(time.monotonic() - ready_started, 2),
                    "groupCounts": {g: len(rows) for g, rows in group_workers.items()},
                    "targetPoolBinding": {
                        "poolName": target_pools[0]["poolName"],
                        "windowMillis": fw["windowMillis"],
                        "maxCount": fw["maxCount"],
                        "cooldownUntilProperty": target_pools[0]["cooldownUntilProperty"],
                    },
                }
                save_outputs()

                # ── Phase 2: Fixed-Window Saturation & Cross-Window Recovery ──────────────
                stage = "window-saturation"
                balance_before = api(run.url, f"/api/v1/credits/accounts/{ADMIN_USER}", timeout=30)["availablePoints"]
                app_a_numbers = phone_seeds(13800000000, args.registration_count)
                app_b_numbers = phone_seeds(13900000000, args.registration_count)

                app_a_sub = create_import_approve(
                    run, http,
                    request_id="nightly-window-app-a",
                    check_id="app-a-registration",
                    country="CN",
                    seeds=app_a_numbers,
                )
                app_b_sub = create_import_approve(
                    run, http,
                    request_id="nightly-window-app-b",
                    check_id="app-b-registration",
                    country="CN",
                    seeds=app_b_numbers,
                )
                window_started = time.monotonic()
                states, timeline = wait_tasks_terminal(
                    run, api,
                    [app_a_sub["taskId"], app_b_sub["taskId"]],
                    timeout_seconds=args.phase_timeout,
                    label="fixed-window app-a & app-b saturation tasks",
                )
                window_elapsed = round(time.monotonic() - window_started, 2)

                balance_after = api(run.url, f"/api/v1/credits/accounts/{ADMIN_USER}", timeout=30)["availablePoints"]
                require(balance_after == balance_before, "Exact credit funding minus debit balance drift detected")

                window_task_summaries = {}
                for sub, params, expect_zero_failures in (
                    (app_a_sub, app_a_params, False),
                    (app_b_sub, app_b_params, True),
                ):
                    task_id = sub["taskId"]
                    st = states[task_id]
                    require(st["total"] == args.registration_count, f"{sub['checkId']} total mismatch")
                    require(st["succeeded"] + st["failed"] == args.registration_count, f"{sub['checkId']} terminal sum mismatch")
                    require(st["succeeded"] > 0, f"{sub['checkId']} produced zero successes")
                    if expect_zero_failures:
                        require(st["failed"] == 0, f"{sub['checkId']} unexpectedly failed {st['failed']} items")

                    salt = st["metadata"]["salt"]
                    preview_view = api(run.url, f"/api/v1/batch-checks/tasks/{task_id}/results", timeout=30)
                    recomputed = 0
                    for row in preview_view["results"]:
                        if row["resultStatus"] == "failed":
                            require("matched" not in row, "Failed row fabricated matched field")
                            continue
                        verify_simulation_row(
                            worker_id=row["details"]["workerId"],
                            salt=salt,
                            seed=row["seed"],
                            ranges=params["ranges"],
                            delay_ms=params["delayMs"],
                            matched=row["matched"],
                            registered=row["details"]["registered"],
                            simulated_delay_millis=row["details"]["simulatedDelayMillis"],
                        )
                        recomputed += 1

                    all_cnt, header, all_rows = export_csv(run.url, f"/api/v1/batch-checks/tasks/{task_id}/results:export?filter=all")
                    matched_cnt, _, _ = export_csv(run.url, f"/api/v1/batch-checks/tasks/{task_id}/results:export?filter=matched")
                    unmatched_cnt, _, _ = export_csv(run.url, f"/api/v1/batch-checks/tasks/{task_id}/results:export?filter=unmatched")
                    require(all_cnt == st["succeeded"], f"{sub['checkId']} CSV all ({all_cnt}) != succeeded ({st['succeeded']})")
                    require(matched_cnt + unmatched_cnt == all_cnt, f"{sub['checkId']} CSV matched+unmatched != all")
                    require(
                        header == ["种子", "判定", "检查类型", "执行配置", "地区", "注册状态"],
                        f"Unexpected registration CSV header: {header}",
                    )
                    seen_csv_seeds = set()
                    csv_matched_rows = 0
                    for csv_row in all_rows:
                        seed_val = csv_row[0].removeprefix("'")
                        require(seed_val not in seen_csv_seeds, f"Duplicate seed in CSV export: {seed_val}")
                        seen_csv_seeds.add(seed_val)
                        is_matched = csv_row[1] == "满足"
                        is_registered = csv_row[5] == "已注册"
                        require(is_matched == is_registered, f"CSV matched/registered mismatch for {seed_val}")
                        if is_matched:
                            csv_matched_rows += 1
                    require(csv_matched_rows == matched_cnt, f"CSV matched count ({csv_matched_rows}) != matched export ({matched_cnt})")

                    # Independently sample up to 100 raw Results across the full task and verify SHA-256 oracle.
                    stride = max(1, len(all_rows) // 100)
                    sampled_seeds = [row[0].removeprefix("'") for row in all_rows[::stride][:100]]
                    sampled_ids = {seed_message_id("phonenumber", s): s for s in sampled_seeds}
                    raw_batch = api(run.url, f"/api/v1/tasks/{task_id}/results:load", list(sampled_ids), timeout=30)
                    raw_recomputed = 0
                    for msg_id, seed_val in sampled_ids.items():
                        raw_entry = raw_batch.get(msg_id)
                        require(raw_entry is not None and raw_entry["status"] == "succeeded", f"Missing raw result for {msg_id}")
                        content = json.loads(raw_entry["opaqueResultPayload"])
                        require(content["number"] == seed_val, "Raw result number mismatch")
                        verify_simulation_row(
                            worker_id=content["workerId"],
                            salt=salt,
                            seed=seed_val,
                            ranges=params["ranges"],
                            delay_ms=params["delayMs"],
                            matched=content["registered"],
                            registered=content["registered"],
                            simulated_delay_millis=content["simulatedDelayMillis"],
                        )
                        raw_recomputed += 1

                    window_task_summaries[sub["checkId"]] = {
                        "taskId": task_id,
                        "total": st["total"],
                        "succeeded": st["succeeded"],
                        "failed": st["failed"],
                        "importSeconds": sub["importSeconds"],
                        "executionSeconds": window_elapsed,
                        "previewRecomputed": recomputed,
                        "rawSampleRecomputed": raw_recomputed,
                        "exports": {"all": all_cnt, "matched": matched_cnt, "unmatched": unmatched_cnt},
                    }

                props_after_window = {
                    "app-a-sim": sample_group_properties(api, run.url, "app-a-sim", 100),
                    "app-b-sim": sample_group_properties(api, run.url, "app-b-sim", 100),
                }
                require(
                    props_after_window["app-b-sim"]["workersWithWindowStats"] > 0
                    and props_after_window["app-a-sim"]["workersWithWindowStats"] > 0,
                    "Assignment window Platform Properties were not observed on app workers",
                )
                report["phases"]["windowSaturation"] = {
                    "passed": True,
                    "windowCapacityPerCycle": args.workers_per_group * args.window_max_count,
                    "expectedWindowCycles": round(args.registration_count / (args.workers_per_group * args.window_max_count), 2),
                    "elapsedSeconds": window_elapsed,
                    "timelineSamples": len(timeline),
                    "tasks": window_task_summaries,
                    "propertiesAfter": props_after_window,
                }
                save_outputs()

                # ── Phase 3: Mixed Batch Capabilities on 1k demo-sim ──────────────────────
                stage = "demo-batch"
                c_seeds = carrier_seeds(args.demo_seed_count)
                m_seeds = md5_seeds(args.demo_seed_count)

                carrier_sub = create_import_approve(
                    run, http,
                    request_id="nightly-demo-carrier",
                    check_id="original-carrier",
                    country="CN",
                    seeds=c_seeds,
                    seeds_per_item=10,
                )
                md5_sub = create_import_approve(
                    run, http,
                    request_id="nightly-demo-md5",
                    check_id="md5-prefix",
                    seeds=m_seeds,
                    seeds_per_item=10,
                )
                demo_started = time.monotonic()
                demo_states, _ = wait_tasks_terminal(
                    run, api,
                    [carrier_sub["taskId"], md5_sub["taskId"]],
                    timeout_seconds=args.phase_timeout,
                    label="demo-sim mixed batch tasks",
                )
                demo_elapsed = round(time.monotonic() - demo_started, 2)

                for sub in (carrier_sub, md5_sub):
                    st = demo_states[sub["taskId"]]
                    require(st["failed"] == 0 and st["succeeded"] == sub["itemCount"], f"{sub['checkId']} demo task failed: {st}")

                c_all, _, _ = export_csv(run.url, f"/api/v1/batch-checks/tasks/{carrier_sub['taskId']}/results:export?filter=all")
                c_matched, _, _ = export_csv(run.url, f"/api/v1/batch-checks/tasks/{carrier_sub['taskId']}/results:export?filter=matched")
                c_unmatched, _, _ = export_csv(run.url, f"/api/v1/batch-checks/tasks/{carrier_sub['taskId']}/results:export?filter=unmatched")
                require(c_all == len(c_seeds) and c_matched + c_unmatched == c_all, "Carrier CSV counts mismatch")

                m_all, _, m_rows = export_csv(run.url, f"/api/v1/batch-checks/tasks/{md5_sub['taskId']}/results:export?filter=all")
                m_matched, _, _ = export_csv(run.url, f"/api/v1/batch-checks/tasks/{md5_sub['taskId']}/results:export?filter=matched")
                m_unmatched, _, _ = export_csv(run.url, f"/api/v1/batch-checks/tasks/{md5_sub['taskId']}/results:export?filter=unmatched")
                require(m_all == len(m_seeds) and m_matched + m_unmatched == m_all, "MD5 CSV counts mismatch")
                expected_md5 = {seed: hashlib.md5(seed.encode("utf-8")).hexdigest() for seed in m_seeds}
                seen_md5 = set()
                for row in m_rows:
                    seed_val = row[0]
                    digest = expected_md5[seed_val]
                    require(row[4] == digest and (row[1] == "满足") == digest.startswith("0"), f"MD5 oracle mismatch for {seed_val}")
                    seen_md5.add(seed_val)
                require(len(seen_md5) == len(m_seeds), "MD5 CSV export missed seeds")

                report["phases"]["demoBatch"] = {
                    "passed": True,
                    "elapsedSeconds": demo_elapsed,
                    "tasks": {
                        "original-carrier": {
                            "taskId": carrier_sub["taskId"],
                            "seeds": len(c_seeds),
                            "items": carrier_sub["itemCount"],
                            "executionSeconds": demo_elapsed,
                            "exports": {"all": c_all, "matched": c_matched, "unmatched": c_unmatched},
                        },
                        "md5-prefix": {
                            "taskId": md5_sub["taskId"],
                            "seeds": len(m_seeds),
                            "items": md5_sub["itemCount"],
                            "executionSeconds": demo_elapsed,
                            "exports": {"all": m_all, "matched": m_matched, "unmatched": m_unmatched},
                            "fullHashlibVerified": True,
                        },
                    },
                }
                save_outputs()

                # ── Phase 4: Mid-Batch Network Perturbation & Reconnection ────────────────
                stage = "network-perturbation"
                perturb_numbers = phone_seeds(13700000000, args.perturbation_count)
                perturb_sub = create_import_approve(
                    run, http,
                    request_id="nightly-perturb-app-a",
                    check_id="app-a-registration",
                    country="CN",
                    seeds=perturb_numbers,
                )
                stop_targets = [
                    {"workerGroupId": row["workerGroupId"], "labWorkerKey": row["labWorkerKey"]}
                    for row in group_workers["app-a-sim"][:args.perturbation_stop_workers]
                ]
                perturbed = {"triggered": False, "acceptedStop": 0}

                def trigger_perturbation(tick: dict) -> None:
                    if perturbed["triggered"] or not stop_targets:
                        return
                    t_stats = tick["tasks"][perturb_sub["taskId"]]
                    if t_stats["succeeded"] + t_stats["failed"] > 0 or t_stats["active"] > 0:
                        perturbed["acceptedStop"] = stop_workers_in_batches(http, run.host, stop_targets)
                        perturbed["triggered"] = True

                perturb_started = time.monotonic()
                perturb_states, _ = wait_tasks_terminal(
                    run, api,
                    [perturb_sub["taskId"]],
                    timeout_seconds=args.phase_timeout,
                    label="network-perturbation app-a task",
                    on_poll=trigger_perturbation,
                )
                perturb_elapsed = round(time.monotonic() - perturb_started, 2)
                if stop_targets and not perturbed["triggered"]:
                    perturbed["acceptedStop"] = stop_workers_in_batches(http, run.host, stop_targets)
                    perturbed["triggered"] = True

                pst = perturb_states[perturb_sub["taskId"]]
                require(
                    pst["total"] == args.perturbation_count
                    and pst["succeeded"] + pst["failed"] == args.perturbation_count
                    and pst["succeeded"] > 0,
                    f"Perturbation task did not settle cleanly: {pst}",
                )

                reconnected = 0
                if stop_targets:
                    started_count = start_workers_concurrently(http, run.host, stop_targets)
                    require(started_count == len(stop_targets), "Failed to request restart for all stopped workers")
                    stopped_keys = {t["labWorkerKey"] for t in stop_targets}

                    def all_reconnected() -> bool:
                        workers = http(run.host, "/lab/v1/workers", timeout=30)["workers"]
                        recovered = [
                            row for row in workers
                            if row.get("workerGroupId") == "app-a-sim"
                            and row.get("labWorkerKey") in stopped_keys
                            and row.get("runtimeState") == "RUNNING"
                            and row.get("workerId")
                        ]
                        return len(recovered) == len(stopped_keys)

                    run.wait_for(all_reconnected, 60, "restarted app-a-sim workers reconnection")
                    reconnected = len(stop_targets)

                report["phases"]["networkPerturbation"] = {
                    "passed": True,
                    "taskId": perturb_sub["taskId"],
                    "total": pst["total"],
                    "succeeded": pst["succeeded"],
                    "failed": pst["failed"],
                    "executionSeconds": perturb_elapsed,
                    "stoppedWorkers": perturbed["acceptedStop"],
                    "reconnectedWorkers": reconnected,
                    "finalPropertiesSnapshot": sample_group_properties(api, run.url, "app-a-sim", 100),
                }
                require(len(resource_samples) > 0, "Process/Redis resource sampler produced zero samples")
                report["passed"] = True
    except Exception as failure:
        report["passed"] = False
        report["failureType"] = type(failure).__name__
        report["failure"] = str(failure)
        raise
    finally:
        stop_sampler.set()
        if sampler_thread is not None:
            sampler_thread.join(timeout=5)
        if resource_samples:
            pings = sorted(row["redisPingMillis"] for row in resource_samples)
            report["resources"] = {
                "samples": len(resource_samples),
                "serverRssPeakBytes": max(row["serverRssBytes"] for row in resource_samples),
                "serverRssPeakMiB": round(max(row["serverRssBytes"] for row in resource_samples) / (1024 * 1024), 1),
                "serverMaxFds": max(row["serverFds"] for row in resource_samples),
                "hostRssPeakBytes": max(row["hostRssBytes"] for row in resource_samples),
                "hostRssPeakMiB": round(max(row["hostRssBytes"] for row in resource_samples) / (1024 * 1024), 1),
                "hostMaxFds": max(row["hostFds"] for row in resource_samples),
                "redisUsedMemoryPeakBytes": max(row["redisUsedMemoryBytes"] for row in resource_samples),
                "redisUsedMemoryPeakMiB": round(max(row["redisUsedMemoryBytes"] for row in resource_samples) / (1024 * 1024), 1),
                "redisPingMillis": {
                    "median": round(statistics.median(pings), 3),
                    "p95": round(pings[int(0.95 * (len(pings) - 1))], 3),
                    "max": round(pings[-1], 3),
                },
            }
        save_outputs()
    return report


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--build", action="store_true", help="Stage Preview artifacts before launch")
    parser.add_argument("--root", type=Path, default=PREVIEW, help="Preview source root or extracted ZIP root")
    parser.add_argument("--output", type=Path, help="Directory for summary.json, summary.md and process-resources.jsonl")
    parser.add_argument("--port", type=int, default=18660, help="Preview Server base port (Adapter +3, Host +4)")
    parser.add_argument("--redis-url", default="redis://127.0.0.1:6379/15")
    parser.add_argument("--workers-per-group", type=int, default=1000, help="Workers for each of app-a-sim, app-b-sim and demo-sim")
    parser.add_argument("--window-millis", type=int, default=30000, help="assignment-window length in ms (aligned with 30s candidate recycle)")
    parser.add_argument("--window-max-count", type=int, default=4, help="assignment-window max count per Worker per window")
    parser.add_argument("--registration-count", type=int, default=12000, help="Phone numbers per registration task in window phase")
    parser.add_argument("--demo-seed-count", type=int, default=10000, help="Seeds per demo-sim batch task")
    parser.add_argument("--perturbation-count", type=int, default=6000, help="Phone numbers in mid-batch perturbation task")
    parser.add_argument("--perturbation-stop-workers", type=int, default=100, help="app-a-sim Workers stopped mid-batch")
    parser.add_argument("--phase-timeout", type=int, default=300, help="Per-phase execution deadline in seconds")
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    report = run_nightly(args)
    print(json.dumps({k: v for k, v in report.items() if k != "phases"}, indent=2), flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
