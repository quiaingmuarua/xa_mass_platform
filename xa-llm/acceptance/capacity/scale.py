"""Manual scale sweep on one verified source build. No public endpoints or profile changes."""

from contextlib import ExitStack
import hashlib
import json
from pathlib import Path
import re
import resource
import tempfile
import time
from types import SimpleNamespace

from coding_host import check
from . import challenge, challenge_metrics, measurement, report
from .provider import PROFILES, SHORT_STREAM
from .source import source_assets
from .world import A, B, World

INGRESS = dict(
    admin_requests_per_second=4000,
    admin_request_burst=4000,
    worker_connection_limit=1536,
    worker_total_connection_limit=2048,
    worker_connections=8192,
    worker_requests_per_second=1000,
    worker_request_burst=2048,
)
CONFIRM = (500, 1000, 1500, 2000)
ADMISSION = ("A0", "A1", "A2", "A3", "A4")
SUPPLY = ("A4", *(f"B{i}" for i in range(1, 11)), "C1", "C3")
# A4 is also B0. B5 and B10 are the controls C0 and C2.
SUPPLY_PAIRS = [
    (64, 64),
    (128, 64),
    (128, 128),
    (256, 128),
    (256, 256),
    (256, 256),
    (512, 256),
    (512, 512),
    (1024, 512),
    (1024, 1000),
]


def configuration(name):
    if name in ADMISSION:
        return dict(
            sessions=(64, 64, 128, 256, 512)[int(name[1])],
            tomcat=200 if name == "A0" else 640,
            workers=64,
            hosts=2,
            candidates=32,
            batch=100,
        )
    if name in ("C1", "C3"):
        return dict(configuration("B5" if name == "C1" else "B10"), batch=1000)
    if name not in SUPPLY:
        raise ValueError("Unknown scale point")
    workers, candidates = SUPPLY_PAIRS[int(name[1:]) - 1]
    return dict(
        sessions=512,
        tomcat=640,
        workers=workers,
        hosts=2 if int(name[1:]) <= 5 else 8,
        candidates=candidates,
        batch=100,
    )


def scan(phase):
    names = (
        ADMISSION
        if phase == "admission"
        else SUPPLY if phase == "supply" else dict.fromkeys(ADMISSION + SUPPLY)
    )
    return {
        name: sorted(
            ({500, 1000} if name in ADMISSION and phase != "supply" else set())
            | ({1000, 2000} if name in SUPPLY and phase != "admission" else set())
        )
        for name in names
    }


def choose(rows):
    valid = [c for c in rows if c["status"] in challenge_metrics.VALID and c["phase"] == "scan"]

    def best(rate, accepts):
        eligible = [r for r in valid if r["target"] == rate and accepts(r)]
        if not eligible:
            return None
        threshold = 0.95 * max(c["metrics"]["verifiedQps"] for c in eligible)

        def tie(c):
            cost = c["costs"].get("cpuMillisPerSuccess")
            return (
                c["settings"]["workers"],
                c["settings"]["sessions"],
                cost if cost is not None else float("inf"),
                c["point"],
            )

        return min((c for c in eligible if c["metrics"]["verifiedQps"] >= threshold), key=tie)["point"]

    required = {c["point"] for c in valid}
    picks = [
        "A0" if "A0" in required else None,
        best(1000, lambda r: r["point"] in ADMISSION),
        best(1000, lambda r: r["settings"]["batch"] == 100),
        best(2000, lambda r: True),
        "B10" if "B10" in required else None,
    ]
    return list(dict.fromkeys(x for x in picks if x))


def topology(config):
    return {
        f"host-{i+1}": (config["workers"] // config["hosts"], [A if i % 2 == 0 else B])
        for i in range(config["hosts"])
    }


def verify_properties(rows, expected, seen):
    for row in rows:
        wid = row["workerId"]
        check(wid in expected, "Unrecognized Worker ID")
        props = row.get("workerProperties")
        if not props:
            continue
        name, ordinal, models = expected[wid]
        check(
            json.loads(props["chat.models"]) == models
            and props.get("llm.providerId") == name
            and props.get("llm.hostKey") == "capacity-" + name
            and props.get("llm.replica") == str(ordinal),
            "Inconsistent Worker capabilities",
        )
        seen.add(wid)


def sample(text):
    samples = []
    for match in re.finditer(r"LLM sessions \{([^}\n]+)\}", text):
        samples.append({k: int(v) for k, v in re.findall(r"(\w+)=(\d+)", match[1])})
    return samples


def quiescent(w):
    # Only inspect the new tail. A sample after the final HTTP close covers asynchronous writer exit.
    offset = w.log.stat().st_size
    end = time.monotonic() + 10
    while time.monotonic() < end:
        time.sleep(0.25)
        with w.log.open("rb") as log:
            log.seek(offset)
            samples = sample(log.read().decode(errors="replace"))
        if samples and samples[-1]["reservedSlots"] == 0 and samples[-1]["active"] == 0:
            state = samples[-1]
            check(
                state["maxActiveSessions"] == w.scale["sessions"] and state["queuedBytes"] == 0,
                "Reservation or buffer mismatch",
            )
            return state
    raise TimeoutError("No drained session observation")


def totals(resources):
    roles = resources.get("roles", {})
    hosts = [r for name, r in roles.items() if name.startswith("host-")]
    return dict(
        cores=sum(r["cpuCores"] for r in roles.values()),
        hostCores=sum(r["cpuCores"] for r in hosts),
        hostRssMiB=sum(r["endRssMiB"] for r in hosts),
        hostThreads=sum(r["nativeThreads"] for r in hosts),
        hostFds=sum(r["openFileDescriptors"] for r in hosts),
        redisOps=resources.get("redisOps", 0),
    )


def record(w, path, identity, rate, ceiling):
    before = quiescent(w)
    label = f"{identity['phase']}-{identity['point']}-{rate}"

    def observe(row, batch):
        after = quiescent(w)
        rows, calls, log, start, end = batch
        samples = sample(log) + [after]
        roles = totals(row["resources"])
        workers = {r["worker"] for r in rows if start <= r["planned"] < end and r["outcome"] == "complete"}
        admission = dict(
            peak=max(r["intervalPeak"] for r in samples),
            end=after["reservedSlots"],
            start=before["reservedSlots"],
            samples=len(samples),
            rejected=after["rejectedSessions"] - before["rejectedSessions"],
            overflows=after["overflows"] - before["overflows"],
        )
        check(admission["peak"] <= identity["settings"]["sessions"], "Session limit exceeded")
        row.update(
            phase=identity["phase"],
            point=identity["point"],
            settings=identity["settings"],
            registered=len(w.workers),
            verified=len(w.seen),
            participating=len(workers),
            participation=len(workers) / len(w.workers),
            sessionBatch=admission,
            totals=roles,
            aboveIdle=(
                {k: v - identity["idleTotals"][k] for k, v in roles.items()} if row["resources"] else None
            ),
        )

    return challenge.record(w, path, label, identity["rep"], rate, 15, 30, ceiling, observe=observe)


def calibrate(w, directory, identity):
    n = len(w.topology)
    ceiling = 0
    for rate in (2500, *CONFIRM):
        result = challenge.record(w, directory, f"direct-{n}-{rate}", 1, rate, 2, 20, 0, direct=True)
        if result["status"] == "achieved":
            ceiling = max(rate, ceiling)
            if rate == 2500:
                break
    for sdk in (True, False):
        name = "sdk" if sdk else "light"
        test = challenge.record(w, directory, f"{name}-control-{n}", 1, 25, 2, 10, ceiling, sdk=sdk)
        check(test["metrics"]["complete"] > 0, "Missing client control")
    identity["controlProbe"] = challenge.recover(w)
    return ceiling


def experiment(kit, directory, point, phase, rep, rates, state):
    cfg = configuration(point)
    kit = SimpleNamespace(**vars(kit), candidates=cfg["candidates"], scale=dict(cfg, ingress=INGRESS))
    identity = dict(
        phase=phase, point=point, settings=cfg, rep=rep, rates=list(rates), probes=[], step="start"
    )
    state["worlds"].append(identity)
    print("world", phase, rep, point, rates, time.strftime("%H:%M:%S"), flush=True)
    # Close the entire owned stack even if just one configuration cannot start or recover.
    with tempfile.TemporaryDirectory(prefix="xa-scale-") as tmp, ExitStack() as stack:
        try:
            w = World(stack, Path(tmp), kit.runtime, kit, directory, topology(cfg), False, False, identity)
            identity["step"] = "precheck"
            identity["precheck"] = challenge.recover(w)
            w.measure()
            n = cfg["hosts"]
            if n not in state["ceiling"]:
                identity["step"] = "calibration"
                state["ceiling"][n] = calibrate(w, directory, identity)
            identity["step"] = "idle"
            identity["initialSessions"] = quiescent(w)
            start = time.monotonic()
            time.sleep(30)
            w.monitor.validate()
            identity["idle"] = measurement.resources(w.monitor.samples, start, start + 30)
            check(identity["idle"], "Missing idle samples")
            identity["idleTotals"] = totals(identity["idle"])
            for rate in rates:
                identity["step"] = f"measure-{rate}"
                result = record(w, directory, identity, rate, state["ceiling"][n])
                identity["step"] = f"recover-{rate}"
                stamp = time.monotonic()
                proof = challenge.recover(w)
                identity["probes"].append(dict(rate=rate, elapsed=time.monotonic() - stamp, **proof))
                w.monitor.validate()
                state["results"].append(result)
            identity["finalSessions"] = quiescent(w)
            identity["step"] = "complete"
        except Exception as exc:
            identity["failure"] = type(exc).__name__
            print("World interrupted", point, identity["step"], type(exc).__name__, flush=True)
            # A failed setup or drain has no comparable score. Never hide integrity failures.
            if not isinstance(exc, TimeoutError) or identity["step"] == "calibration":
                raise
    identity["cleanup"] = True


def fingerprint(obj):
    return hashlib.sha256(json.dumps(obj, sort_keys=True).encode()).hexdigest()


def contract(environment):
    return dict(
        version="scale-v1",
        profile=PROFILES[SHORT_STREAM],
        source=environment["commit"],
        inputs=environment["releases"],
        matrix={k: configuration(k) for k in scan(None)},
        machine={
            k: environment[k] for k in ("cpu", "affinity", "limits", "nofile", "image", "java", "python")
        },
        ingress=INGRESS,
        generators=8,
        inFlight=2048,
        seconds=30,
        warmup=15,
        idleSeconds=30,
    )


def load_scan(paths, signature):
    found = {}
    for path in paths:
        data = json.loads((path / "scan.json").read_text())
        check(
            data["contract"] == signature and data["digest"] == fingerprint(data["results"]),
            "Different or corrupted scale scan",
        )
        for row in data["results"]:
            key = row["point"], row["target"]
            check(
                row["settings"] == configuration(row["point"])
                and row["phase"] == "scan"
                and row["target"] in scan(None)[row["point"]],
                "Unexpected scan condition",
            )
            if key not in found:
                found[key] = row
    check(set(found) == {(p, r) for p, rs in scan(None).items() for r in rs}, "Incomplete scan")
    return list(found.values())


def run(args, save):
    import psutil

    path = args.output.resolve()
    path.mkdir(parents=True, exist_ok=False, mode=0o700)
    soft, hard = resource.getrlimit(resource.RLIMIT_NOFILE)
    if soft < 8192 and (hard == -1 or hard >= 8192):
        resource.setrlimit(resource.RLIMIT_NOFILE, (8192, hard))
    check(resource.getrlimit(resource.RLIMIT_NOFILE)[0] >= 8192, "Insufficient file descriptors")
    state = dict(worlds=[], results=[], ceiling={}, selected=[])
    with source_assets(args.source_dir.resolve(), path) as kit:
        environment = json.loads((path / "environment.json").read_text())
        spec = contract(environment)
        signature = fingerprint(spec)
        save(
            path / "workload.json",
            dict(
                contract=spec,
                digest=signature,
                phase=args.scale_phase or "full",
                availableMemory=psutil.virtual_memory().available,
                nproc=environment["nproc"],
            ),
        )

        def one(p, phase, rep, rates):
            try:
                experiment(kit, path, p, phase, rep, rates, state)
            finally:
                save(path / "worlds.json", state["worlds"])

        if args.scale_phase == "confirmation":
            state["results"] = load_scan(args.scale_scan, signature)
        else:
            for point, rates in scan(args.scale_phase).items():
                one(point, "scan", 1, rates)
                save(
                    path / "scan.json",
                    dict(contract=signature, digest=fingerprint(state["results"]), results=state["results"]),
                )
        if args.scale_phase not in ("admission", "supply"):
            state["selected"] = choose(state["results"])
            save(path / "selection.json", state["selected"])
            check(state["selected"], "No valid selection")
            for i in range(3):
                for point in state["selected"]:
                    one(point, "confirmation", i + 1, CONFIRM[i:] + CONFIRM[:i])
    from .scale_report import publish

    publish(path, state)
    check(all(w["step"] == "complete" for w in state["worlds"]), "Partial scale experiment")
