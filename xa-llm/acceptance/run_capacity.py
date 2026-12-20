"""Run loopback-only XA LLM experiments from pinned releases or a verified source build."""

import argparse
from contextlib import contextmanager
from datetime import datetime, timezone
from itertools import groupby
import json
import os
from pathlib import Path
import signal
import statistics
import sys
import tempfile
import time
from types import SimpleNamespace

# Spawned load and origin processes import this module. Keep build and SDK
# dependencies in the controller so they cannot add startup or GC stalls.


def save(path, data):
    tmp = path.with_suffix(".tmp")
    tmp.write_text(json.dumps(data, indent=2, allow_nan=False) + "\n")
    tmp.replace(path)


@contextmanager
def assets(source, output):
    from capacity import measurement
    from coding_host import VERSION
    from redis_witness import isolated_redis
    from run_coding_task import release
    from run_evaluation import Platform

    with tempfile.TemporaryDirectory(prefix="xa-capacity-assets-") as tmp:
        root = Path(tmp)
        metadata = measurement.environment()
        pins = metadata["releases"] = {}
        rt, gateway, _ = release(source, root, pins, platform=Platform)
        host = root / "llm-worker-host" / f"xa-mass-llm-worker-host-{VERSION}"
        with isolated_redis(root, measurement.perf.REDIS_IMAGE) as (client, _):
            metadata["calibration"] = measurement.calibrate(client, root)
        save(output / "environment.json", metadata)
        yield SimpleNamespace(runtime=rt, gateway=gateway, host=host)


def baseline_case(w, case, rep, runs, output):
    from capacity import matrix, measurement, report
    from capacity.provider import CONFIG, clock
    from coding_host import check

    name = case["name"]
    loads = case["loads"]
    if "percent" in case:
        reference = [
            r["metrics"]["qps"]
            for r in runs
            if r["case"] == "short-" + str(case["size"]) and r["status"] in ("measured", "saturated")
        ]
        check(reference and min(reference) > 0, "Missing usable closed-loop reference")
        loads = [matrix.paced(round(statistics.median(reference) * case["percent"] / 100, 4))]
    print(f"start {name} #{rep} {datetime.now(timezone.utc).isoformat()}", flush=True)
    direct = case.get("direct", False)
    batch = w.batch(loads, case["warmup"], case["seconds"], direct)
    w.monitor.validate()
    result = report.summarize(name, rep, batch, w, direct)
    result.update(size=case["size"], loads=loads, warmup=case["warmup"])
    rows, calls, _, start, end = batch
    if name == "soak":
        result["fiveMinuteWindows"] = [
            dict(
                metrics=report.stats(rows, calls, t, t + 300),
                resources=measurement.resources(w.monitor.samples, t, t + 300),
            )
            for t in (start + 300 * i for i in range(6))
        ]
        time.sleep(120)
        result["idle"] = measurement.resources(w.monitor.samples, clock() - 120, clock())
    if case.get("recovery") or name == "soak":
        recovery = []
        waiting = {r["worker"] for r in rows if r.get("close") and r.get("worker")}
        reused = {}
        until = clock() + CONFIG["defaults"]["recovery"]
        while True:
            probe = w.batch([matrix.closed(case["size"], "short", once=True)], 0, 1)
            check(not report.reconcile(*probe[:3], w.workers, w.topology)["errors"], "Bad recovery receipt")
            good = [r for r in probe[0] if r["outcome"] == "complete"]
            for r in good:
                if r["worker"] in waiting:
                    reused.setdefault(r["worker"], round(r["stop"] - end, 3))
            recovery.append(dict(afterSeconds=round(clock() - end, 3), passed=len(good)))
            if len(good) == case["size"] and waiting == reused.keys() or clock() >= until:
                break
            time.sleep(1)
        result["recovery"] = dict(
            probes=recovery, closedWorkers=len(waiting), reusedAfterWindowSeconds=sorted(reused.values())
        )
        if len(good) < case["size"] or waiting != reused.keys():
            result["issues"].append("recoveryIncomplete")
        if name in ("slow", "stall"):
            interference = result["groups"]["disturbance"]
            result["backpressureObserved"] = interference["writeBlockedMs"].get("max", 0) > 100
            result["receivePressure"] = dict(
                queuedBytes=[r["queuedOnClient"] for r in rows if "queuedOnClient" in r],
                bufferSizes=sorted({r["receiveBuffer"] for r in rows if "receiveBuffer" in r}),
            )
        report.append(output / "recovery.jsonl", dict(case=name, rep=rep, **result["recovery"]))
    report.append(output / "cases.jsonl", result)
    report.append(output / "reconciliation.jsonl", dict(case=name, rep=rep, **result["reconciliation"]))
    # Private per-request trace stays under the fresh local build directory.
    with (output / "trace.jsonl").open("a") as out:
        for r in rows:
            line = dict(r, origin=calls.get(r["cid"]), case=name, rep=rep)
            for key in ("mid", "cid", "worker"):
                if line.get(key):
                    line[key] = report.digest(line[key])
            out.write(json.dumps(line, separators=(",", ":")) + "\n")
    runs.append(result)
    print(
        name,
        rep,
        result["status"],
        result["issues"],
        result["metrics"]["qps"],
        result["metrics"]["outcomes"],
        result["reconciliation"]["errors"],
        flush=True,
    )
    check(result["status"] != "failed", "Execution integrity failure")
    if direct:
        check(result["status"] == "measured", "Fixture calibration failed")


def run(args):
    from capacity import matrix, publication, report
    from capacity.provider import CONFIG
    from capacity.world import world
    from coding_host import check

    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=False, mode=0o700)
    workloads = matrix.select(args.suite, args.case)
    if args.start_at:
        index = next(i for i, c in enumerate(workloads) if c["name"] == args.start_at)
        workloads = workloads[index:]
    save(output / "workload.json", dict(config=CONFIG, cases=workloads, diagnostics=args.diagnostics))
    cases, deployments = [], []
    with assets(args.release_dir.resolve(), output) as kit:
        if args.suite == "preflight":
            return

        def grouping(case):
            return (case["size"], case.get("mixed", False), case.get("default", False), case.get("direct", False))

        for idx, (_, group) in enumerate(groupby(workloads, grouping)):
            active = list(group)
            case = active[0]
            path = output / f"world-{idx}"
            path.mkdir()
            identity = dict(first=case["name"], index=idx)
            deployments.append(identity)
            try:
                with world(
                    kit,
                    path,
                    matrix.topology(case),
                    identity,
                    case.get("default", False),
                    args.diagnostics == "jfr",
                ) as w:
                    # Privacy + binding precheck runs outside every measurement interval.
                    probe = w.batch([matrix.closed(2, "short", once=True)], 0, 1)
                    proof = report.reconcile(*probe[:3], w.workers, w.topology)
                    check(proof["complete"] == 2 and not proof["errors"], "Bad precheck")
                    if case.get("direct"):
                        w.direct_pool()
                    w.measure()
                    for stage in active:
                        for rep in range(1, stage["repetitions"] + 1):
                            baseline_case(w, stage, rep, cases, output)
            finally:
                save(output / "worlds.json", deployments)
    publication.publish(output)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    origin = parser.add_mutually_exclusive_group(required=True)
    origin.add_argument("--release-dir", type=Path)
    origin.add_argument("--source-dir", type=Path)
    parser.add_argument("--history", type=Path)
    parser.add_argument("--repetitions", type=int, choices=[1, 3])
    parser.add_argument("--output", type=Path, required=True)
    choice = parser.add_mutually_exclusive_group(required=True)
    from capacity import challenge, matrix
    fixed = [f"stream-{n}" for n in challenge.RATES]
    choice.add_argument("--suite", choices=["preflight", "smoke", "baseline", "challenge", "challenge-smoke", "scale",
                                      "delivery", "delivery-smoke", "delivery-smoke-down"])
    parser.add_argument("--scale-phase", choices=["admission", "supply", "confirmation"])
    parser.add_argument("--scale-scan", type=Path, action="append", default=[])
    parser.add_argument("--scale-resume", type=Path, help="Resume a stopped full scan into a fresh output")
    choice.add_argument("--case", choices=[c["name"] for c in matrix.plan()] + fixed)
    parser.add_argument(
        "--start-at",
        choices=["reference", "soak"],
        help="Run an independent baseline suffix after a stopped campaign",
    )
    parser.add_argument("--diagnostics", choices=["off", "jfr"], default="off")
    args = parser.parse_args()
    if args.suite == "scale":
        if not args.source_dir or args.history or args.repetitions:
            parser.error("Scale requires --source-dir and owns repetition selection")
        if (args.scale_phase == "confirmation") != bool(args.scale_scan):
            parser.error("Supply --scale-scan input(s) only for standalone confirmation")
        if args.scale_resume and args.scale_phase:
            parser.error("--scale-resume applies to the full scale suite")
    elif args.scale_phase or args.scale_scan or args.scale_resume:
        parser.error("Scale phase options require --suite scale")
    if args.start_at and args.suite != "baseline":
        parser.error("--start-at requires --suite baseline and a fresh output")
    if args.diagnostics != "off" and not args.case:
        parser.error("Choose one --case for a diagnostic run")
    if not sys.platform.startswith("linux"):
        parser.error("Run under Linux or WSL")
    os.umask(0o077)
    for key in ("ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN", "ANTHROPIC_BASE_URL", "XA_MASS_API_KEY"):
        os.environ.pop(key, None)

    def terminate(*_):
        raise KeyboardInterrupt

    signal.signal(signal.SIGTERM, terminate)
    if args.suite in ("delivery", "delivery-smoke", "delivery-smoke-down"):
        if not args.source_dir or args.repetitions:
            parser.error("Delivery requires one source set and owns repetition selection")
        from capacity import delivery
        delivery.run(args, save)
    elif args.suite == "scale":
        from capacity import scale
        scale.run(args, save)
    elif args.case in fixed or args.suite in ("challenge", "challenge-smoke"):
        inputs = assets
        if args.source_dir:
            from capacity.source import source_assets
            inputs = source_assets
        challenge.run(args, inputs, save)
    else:
        if args.repetitions or args.source_dir or args.history:
            parser.error("Challenge options require a fixed workload")
        run(args)


if __name__ == "__main__":
    main()
