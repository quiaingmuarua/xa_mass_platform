"""One task campaign and one serial short-stream control over the same mixed supply."""

import time

from . import budget, delivery_metrics as metrics, journey, mixed, report, source, world

SPEC = journey.SPEC


def workload(smoke, interrupt=False):
    if interrupt and not smoke:
        raise ValueError("No fault injection in measured workloads")
    return dict(
        version=SPEC["version"],
        smoke=smoke,
        interrupt=interrupt,
        tasks=SPEC,
        topology=mixed.topology(smoke),
        candidates=4 if smoke else 256,
        sessions=512,
        virtualThreads=True,
        assignmentBatch=SPEC["assignmentBatch"],
        leaseMs=60000,
        requestTemplateBytes=journey.precheck(mixed.MODEL),
        resourceLimits=budget.LIMITS,
        cpuPlacement=budget.PLACEMENT,
        clientProcesses=mixed.PROCESSES,
        perProcess=mixed.IN_FLIGHT,
        seed=journey.provider.CONFIG["seed"],
        rates=SPEC["rates"],
        ingress=dict(
            journey.provider.CONFIG["ingress"],
            worker_connection_limit=512,
            worker_total_connection_limit=1024,
            worker_connections=8192,
        ),
    )


def validate_batch(w, job, batch):
    tasks, proof = metrics.reconcile(w, job, batch)
    if proof["errors"]:
        print("Integrity errors", proof["errors"], "totals", proof, flush=True)
        raise ValueError("Delivery correlation failure")
    ids = {r["mid"] for r in batch[0] if r.get("mid")}
    if not ids.isdisjoint(w.message_ids):
        raise ValueError("Repeated message identity across phases")
    w.message_ids.update(ids)
    w.receipts += proof["receipts"]
    return tasks, proof


def preflight(w, smoke, kind, identity):
    # Exercise both directions with the disposable Redis disclosure observer still active.
    job, batch = mixed.batch(w, "multi", 1 if smoke else 5, 10, speed=10)
    _, proof = validate_batch(w, job, batch)
    identity["precheck"] = proof
    if not smoke and set(proof["paths"]) != {"local", "remote"}:
        raise ValueError("Cold precheck needs verified local and remote deliveries")
    print("Cold precheck", proof["complete"], "/", proof["offered"], flush=True)
    w.measure()
    # Let JVM startup and cold supply settle before the one direct calibration.
    # Never pause the arrival clock or repeat a measurement based on its score.
    if not smoke:
        time.sleep(30)
    speed = 10 if smoke else 1
    if kind == "short":
        rate, span = (50, 5) if smoke else (SPEC["short"]["calibration"], 20)
    else:
        rate, span = (1, 5) if smoke else (40, 45)
    job, batch = mixed.batch(w, kind, rate, span, speed=speed, direct=True)
    _, proof = validate_batch(w, job, batch)
    rows, origins = batch[:2]
    identity["direct"] = dict(
        rate=rate,
        **proof,
        senderMs=report.percentiles(metrics.sender_lag(rows)),
        lagMs=report.percentiles(c["lag"] for c in origins.values()),
    )
    lag = identity["direct"]["lagMs"].get("p99")
    print("Direct calibration", proof["complete"], "/", proof["offered"], "origin p99 ms", lag, flush=True)
    # A failed control is not a capacity result. Preserve the observed primary
    # window for diagnosis but do not select another load from an invalid run.
    identity["calibrated"] = (
        proof["complete"] == proof["offered"]
        and lag is not None
        and lag <= 100
        and identity["direct"]["senderMs"].get("p99", 101) <= 100
    )
    start = time.monotonic()
    time.sleep(5 if smoke else 20)
    return metrics.cpu(w.monitor.samples, start, time.monotonic(), None, 0, 0)


def measure(w, smoke, idle, cases, name, *, interrupt=False):
    speed = 10 if smoke else 1
    recovery = name == "overload"
    short = name == "short"
    rate = (15 if smoke else SPEC["short"]["rate"]) if short else SPEC["rates"][name]
    seconds = 10 if smoke else SPEC["seconds"]
    guard = 5 if smoke else SPEC["guard"]
    if short:
        seconds, guard = (15, 3) if smoke else (SPEC["short"]["seconds"], SPEC["short"]["warmup"])
    elif recovery:
        seconds, guard = (5 if smoke else 60), 0
    if smoke and not short:
        rate = dict(main=1, up=2, down=1, overload=10)[name]
    print("Measuring", name, rate, "per second for", seconds, "seconds", flush=True)
    job, batch = mixed.batch(
        w,
        "short" if short else "multi",
        rate,
        seconds,
        speed=speed,
        guard=guard,
        interrupt=interrupt,
        recovery=(10 if smoke else 180) if recovery else 0,
    )
    tasks, proof = validate_batch(w, job, batch)
    start = batch[3]
    if guard:
        proof["guards"] = metrics.guard_outcomes(batch[0], start, start + seconds)
    windows = [(name, start, start + seconds)]
    if recovery:
        windows.append(("recovery", start + seconds + (5 if smoke else 60), job["end"]))
    if short:
        width = seconds // 3
        windows = [(f"short-{i + 1}", start + i * width, start + (i + 1) * width) for i in range(3)]
    for label, a, b in windows:
        row, timeline = metrics.evaluate(w, label, job, batch, a, b, tasks, proof, idle)
        if interrupt and row["outcomes"].get("interrupted") != 1:
            raise ValueError("The planned smoke interruption was not observed")
        if short:
            row["inside90"] = sum(
                start <= r["due"] < start + seconds
                and r["outcome"] == "complete"
                and r["stop"] < start + seconds
                for r in batch[0]
            )
            row["warmCarry90"] = sum(
                r["due"] < start and r["outcome"] == "complete" and start <= r["stop"] < start + seconds
                for r in batch[0]
            )
        if not w.identity["calibrated"]:
            row["issues"].append("directCalibration")
        row["failures"] = metrics.quality(row, smoke)
        print(
            label,
            row["successful"],
            "/",
            row["planned"],
            "effective",
            round(row["effective"], 2),
            row["failures"],
            row["issues"],
            flush=True,
        )
        cases.append(row)
        report.append(w.output / "cases.jsonl", row)
        for point in timeline:
            report.append(w.output / "timeline.jsonl", dict(case=label, rep=1, **point))
    return cases[-1]


def campaign(kit, out, spec, label, cases, identity):
    smoke = spec["smoke"]
    kit.scale = dict(
        sessions=spec["sessions"],
        virtualThreads=spec["virtualThreads"],
        tomcat=640,
        ingress=spec["ingress"],
        batch=spec["assignmentBatch"],
    )
    kit.candidates = spec["candidates"]
    print("Starting mixed supply", label, flush=True)
    with budget.isolated(identity.setdefault("budget", {})) as kit.budget:
        with world.world(kit, out, spec["topology"], identity, False) as w:
            mixed.verify_launch(w.run.process.pid, spec)
            identity["assignmentBatch"] = spec["assignmentBatch"]
            mixed.verify_return(w, "eligibleAtStart")
            w.budget.verify_placement(w.pids, "beforeCalibration")
            idle = identity["idle"] = preflight(w, smoke, label, identity)
            w.budget.verify_placement(w.pids, "beforeLoad")
            if label == "short":
                measure(w, smoke, idle, cases, "short")
            else:
                if not smoke:
                    job, batch = mixed.batch(w, "multi", SPEC["rates"]["warmup"], 20)
                    _, identity["warmup"] = validate_batch(w, job, batch)
                main = measure(w, smoke, idle, cases, "main", interrupt=spec["interrupt"])
                direction = metrics.branch(main, smoke)
                if direction:
                    measure(w, smoke, idle, cases, direction)
                    measure(w, smoke, idle, cases, "overload")
            mixed.verify_return(w, "eligibleAfterDrain")
            w.budget.verify_placement(w.pids, "afterDrain")
            w.budget.snapshot()


def run(args, save):
    from . import delivery_report

    out = args.output.resolve()
    out.mkdir(parents=True, exist_ok=False, mode=0o700)
    spec = workload(args.suite != "delivery", args.suite == "delivery-smoke-down")
    save(out / "workload.json", spec)
    cases, worlds = [], []
    with source.source_assets(args.source_dir, out) as kit:
        for label in ("tasks", "short"):
            identity = {"name": label}
            worlds.append(identity)
            try:
                campaign(kit, out, spec, label, cases, identity)
            finally:
                save(out / "worlds.json", worlds)
    delivery_report.publish(out, spec, cases, worlds, args.history)
