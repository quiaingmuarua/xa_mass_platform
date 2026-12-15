"""Fixed open-loop challenge. Calibration, controls and recovery never enter the target score."""

import json
import time

from coding_host import check
from . import challenge_metrics as metrics, matrix, report
from .provider import CONFIG, PROFILES, SHORT_STREAM
from .world import A, B, world

RATES = (100, 250, 500, 1000)
TOPOLOGY = {"left": (32, [A]), "right": (32, [B])}


def plan(repetitions, case=None, smoke=False):
    result = []
    for i in range(repetitions):
        if case:
            rates = [int(case.split("-")[1])]
        else:
            rates = list(RATES[i:] + RATES[:i])
        profiles = [("challenge", rates)]
        if not case and not smoke:
            profiles.extend([("default-ingress", [100]), ("expanded-candidates", [500, 1000])])
        for config, targets in profiles:
            result.append(dict(config=config, rates=targets, rep=i + 1))
    return result


def record(w, directory, name, rep, rate, warm, seconds, ceiling, direct=False, sdk=False, observe=None):
    print("begin", name, rep, time.strftime("%H:%M:%S"), flush=True)
    loads = [matrix.paced(rate)]
    if sdk:
        loads = [dict(rate=rate / 2, profile=SHORT_STREAM, model=m, group=m) for m in (A, B)]
    batch = w.batch(loads, warm, seconds, direct, fast=not sdk)
    w.monitor.validate()
    result = metrics.analyze(name, rep, rate, w, batch, direct, ceiling)
    result.update(warmup=warm, client="anthropic" if sdk else "aiohttp")
    rows, calls, _, start, end = batch
    if observe:
        observe(result, batch)
    report.append(directory / "cases.jsonl", result)
    for row in metrics.timeline(rows, calls, start, end):
        report.append(directory / "timeline.jsonl", dict(case=name, rep=rep, **row))
    with (directory / "trace.jsonl").open("a") as out:
        for r in rows:
            line = dict(r, case=name, rep=rep, origin=calls.get(r["cid"]))
            for k in ("cid", "mid", "worker"):
                if line.get(k):
                    line[k] = report.digest(line[k])
            out.write(json.dumps(line, separators=(",", ":")) + "\n")
    print(
        name,
        rep,
        result["status"],
        result["limits"],
        result["metrics"]["qps"],
        result["metrics"]["outcomes"],
        flush=True,
    )
    check(result["status"] != "failed", "Execution integrity failure")
    return result


def recover(w):
    # Allow the rate limiter to refill before the next independent probe.
    time.sleep(1)
    probe = w.batch([matrix.closed(1, SHORT_STREAM, group=m, model=m, once=True) for m in (A, B)], 0, 1)
    proof = report.reconcile(*probe[:3], w.workers, w.topology)
    check(proof["complete"] == 2 and not proof["errors"] and w.qualified(), "Post-load probe failed")
    return proof


def run(args, assets, save):
    smoke = args.suite == "challenge-smoke"
    reps = 1 if smoke else args.repetitions or 3
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=False, mode=0o700)
    selection = plan(reps, args.case, smoke)
    import aiohttp

    contract = dict(
        version=SHORT_STREAM,
        measurementVersion=1,
        profile=PROFILES[SHORT_STREAM],
        topology=TOPOLOGY,
        transport="HTTP/1.1",
        aiohttp=aiohttp.__version__,
        processors=4,
        heapsMiB=dict(runtime=2048, perHost=1024),
        rates=RATES,
        sessionLimit=64,
        candidates=dict(primary=32, expanded=64),
        bindingSeconds=5,
        leaseSeconds=60,
        defaultIngress=dict(rate=30, burst=60),
        directSeconds=5 if smoke else 20,
        controlRate=25,
        ingress=CONFIG["ingress"],
        warmup=2 if smoke else 15,
        seconds=5 if smoke else 30,
        plan=selection,
        inFlight=512,
        generators=4,
        deadline=76,
        drain=90,
        diagnostic=args.diagnostics,
        smoke=smoke,
        source=args.source_dir is not None,
    )
    save(output / "workload.json", contract)
    worlds = []
    ceiling = 0
    try:
        with assets(args.source_dir or args.release_dir, output) as kit:
            for i, spec in enumerate(selection):
                config, rep = spec["config"], spec["rep"]
                identity = dict(index=i, **spec)
                worlds.append(identity)
                kit.candidates = 64 if config == "expanded-candidates" else 32
                with world(
                    kit, output, TOPOLOGY, identity, config == "default-ingress", args.diagnostics == "jfr"
                ) as w:
                    identity["precheck"] = recover(w)
                    w.measure()
                    if i == 0:
                        for rate in (1250, *RATES):
                            result = record(
                                w, output, f"direct-{rate}", 1, rate, 2, 5 if smoke else 20, 0, direct=True
                            )
                            if result["status"] == "achieved":
                                ceiling = max(rate, ceiling)
                                if rate == 1250:
                                    break
                        for sdk in (True, False):
                            result = record(
                                w,
                                output,
                                "sdk-control" if sdk else "light-control",
                                1,
                                25,
                                2,
                                4 if smoke else 10,
                                ceiling,
                                sdk=sdk,
                            )
                            check(result["metrics"]["complete"] > 0, "Missing consumer control evidence")
                        identity["controls"] = recover(w)
                    identity["probes"] = []
                    for rate in spec["rates"]:
                        name = f"{'stream' if config == 'challenge' else config}-{rate}"
                        record(w, output, name, rep, rate, contract["warmup"], contract["seconds"], ceiling)
                        identity["probes"].append(recover(w))
                        save(output / "worlds.json", worlds)
                save(output / "worlds.json", worlds)
    finally:
        save(output / "worlds.json", worlds)
    from .challenge_report import publish

    publish(output, args.history)
