"""Manual scale sweep on one verified source build. No public endpoints or profile changes."""

from collections import Counter
from contextlib import ExitStack
import hashlib
import json
from pathlib import Path
import re
import resource
import subprocess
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


def startup_failure(host, progress, began):
    """Only after timeout, record state counts for the owned JVM. Never retain a raw dump."""
    progress["seconds"] = time.monotonic() - began
    process = host.processes[0]
    try:
        rows = json.loads(host.status.read_text())["replicas"]
        progress["states"] = dict(Counter(r["state"] for r in rows))
        if process.poll() is not None:
            return
        progress["resources"] = measurement.perf.process_sample(process.pid)
        result = subprocess.run(["jcmd", str(process.pid), "Thread.print"], capture_output=True, timeout=12)
        if result.returncode == 0:
            # Aggregate only JVM states and the first SDK/application method on scheduler carriers.
            dump = result.stdout.decode(errors="replace")
            progress["threadStates"] = dict(Counter(re.findall(r"java.lang.Thread.State: (\w+)", dump)))
            carriers = re.findall(r'^"ForkJoinPool-[^\n]+\n.*?(?=\n\n)', dump, re.M | re.S)
            methods = [re.search(r"at ((?:com\.xa\.mass\.|okhttp3\.)[\w.$]+)\(", c) for c in carriers]
            progress["carrierMethods"] = dict(Counter(m[1] if m else "noApplicationFrame" for m in methods))
        # Java 21 Thread.print omits unmounted virtual threads. Only retain method histograms.
        with tempfile.TemporaryDirectory(dir=host.dir) as tmp:
            path = Path(tmp) / "threads.json"
            cmd = ["jcmd", str(process.pid), "Thread.dump_to_file", "-format=json", str(path)]
            if subprocess.run(cmd, capture_output=True, timeout=12).returncode == 0:
                groups = json.loads(path.read_text())["threadDump"]["threadContainers"]
                counts = Counter()
                for group in groups:
                    for thread in group["threads"]:
                        for frame in thread.get("stack", []):
                            first = re.search(r"(?:com\.xa\.mass\.|okhttp3\.)[\w.$]+", frame)
                            if first:
                                counts[first[0]] += 1
                                break
                progress["applicationMethods"] = dict(counts.most_common(15))
    except (OSError, KeyError, ValueError, subprocess.SubprocessError):
        progress["observationIncomplete"] = True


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


def idle_sample_peaks(samples, start, end, hosts):
    """Sum across Host JVMs before taking a peak. Never substitute a partial sample."""
    points = [[role for name, role in sample.items() if name.startswith("host-")]
              for sample in samples if start <= sample["t"] < end]
    if not points or any(len(row) != hosts for row in points):
        return {}
    return {
        key: max(sum(role[key] for role in row) for row in points)
        for key in ("nativeThreads", "openFileDescriptors")
        if all(key in role for row in points for role in row)
    }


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


def probe(w, identity, *, cold=False):
    """Probe with new synthetic inputs during recovery. Keep every failed pair outside scores."""
    began = time.monotonic()
    observation = dict(step=identity["step"], attempts=[])
    identity.setdefault("checks", []).append(observation)
    for offset in (1, 10, 25, 50, 80, 110):
        time.sleep(max(0, began + offset - time.monotonic()))
        if time.monotonic() - began >= 120:
            break
        batch = w.batch(
            [challenge.matrix.closed(1, SHORT_STREAM, group=m, model=m, once=True) for m in (A, B)], 0, 1
        )
        proof = report.reconcile(*batch[:3], w.workers, w.topology)
        qualified = w.qualified()
        pair = {
            r["model"]: dict(
                outcome=r["outcome"],
                binding=bool(r.get("worker")),
                reachedOrigin=r["cid"] in batch[1],
                elapsed=r["end"] - r["start"],
            )
            for r in batch[0]
        }
        observation["attempts"].append(
            dict(after=time.monotonic() - began, qualified=qualified, models=pair, evidence=proof)
        )
        check(not proof["errors"] and set(pair) == {A, B}, "Invalid recovery evidence")
        if proof["complete"] == 2 and qualified and time.monotonic() - began <= 120:
            return proof
        print("probe", identity["point"], identity["step"], offset, pair, flush=True)
        if (
            cold
            and qualified
            and all(
                r["outcome"] == "complete"
                or (
                    r["outcome"] == "http_504"
                    and r.get("mid")
                    and not r.get("worker")
                    and r["cid"] not in batch[1]
                )
                for r in batch[0]
            )
        ):
            # A cold binding timeout is an observation, never a successful pair.
            # Separate a sparse startup observation from the post-load recovery gate.
            identity["coldTimeout"] = True
            return proof
    raise TimeoutError("No healthy model pair in the recovery window")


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
    identity["controlProbe"] = probe(w, identity)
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
            identity["precheck"] = probe(w, identity, cold=True)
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
            identity["idleSamplePeaks"] = idle_sample_peaks(w.monitor.samples, start, start + 30, n)
            for rate in rates:
                identity["step"] = f"measure-{rate}"
                result = record(w, directory, identity, rate, state["ceiling"][n])
                identity["step"] = f"recover-{rate}"
                stamp = time.monotonic()
                proof = probe(w, identity)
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
        harness={
            p.name: hashlib.sha256(p.read_bytes()).hexdigest()
            for p in Path(__file__).parent.glob("*.py")
            if p.name not in ("plot_scale.py", "scale_report.py")
        },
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


def resume(previous, output, signature, state):
    """Carry only complete, cleaned worlds. Leave the original interrupted output intact."""
    from .publication import read, jsonl

    data = read(previous / "scan.json")
    check(
        data["contract"] == signature and data["digest"] == fingerprint(data["results"]),
        "Unrelated or damaged scan checkpoint",
    )
    points = {r["point"] for r in data["results"]}
    attempts = read(previous / "worlds.json")
    worlds = [w for w in attempts if w["point"] in points and w["phase"] == "scan"]
    check(
        len(worlds) == len(points)
        and all(
            w.get("cleanup")
            and w["step"] == "complete"
            and w["rates"] == scan(None)[w["point"]]
            and w["settings"] == configuration(w["point"])
            and w["monitorDisabled"]
            and w["redis"]["complete"]
            and not any(w["redis"]["hitCounts"].values())
            for w in worlds
        ),
        "Unverified previous environment",
    )
    rows = data["results"]
    check(
        sorted((r["point"], r["target"]) for r in rows)
        == sorted((p, r) for p in points for r in scan(None)[p]),
        "Incomplete previous point",
    )
    carried = {(r["case"], r["repetition"]) for r in rows}
    all_windows = list(jsonl(previous / "cases.jsonl"))
    check([c for c in all_windows if (c["case"], c["repetition"]) in carried] == rows, "Changed window")
    for n in {w["settings"]["hosts"] for w in worlds}:
        controls = [
            c
            for c in all_windows
            if c["case"].startswith(f"direct-{n}-") or c["case"] in (f"sdk-control-{n}", f"light-control-{n}")
        ]
        check(len(controls) >= 3 and all(c["status"] != "failed" for c in controls), "Missing calibration")
        state["ceiling"][n] = max(
            (c["target"] for c in controls if c["direct"] and c["status"] == "achieved"), default=0
        )
        carried.update((c["case"], c["repetition"]) for c in controls)
    for line in all_windows:
        if (line["case"], line["repetition"]) in carried:
            report.append(output / "cases.jsonl", line)
    for line in jsonl(previous / "timeline.jsonl"):
        if (line["case"], line["rep"]) in carried:
            report.append(output / "timeline.jsonl", line)
    state["worlds"].extend(worlds)
    state["results"].extend(rows)
    return sorted(points)


def resume_confirmations(previous, output, signature, selected, state):
    """Re-select before reusing any completed independent repetitions."""
    from .publication import read, jsonl

    check(read(previous / "workload.json")["digest"] == signature, "Different confirmation inputs")
    keep = set()
    for w in read(previous / "worlds.json"):
        if w["phase"] != "confirmation" or w["point"] not in selected or w["step"] != "complete":
            continue
        i = w["rep"] - 1
        check(
            i in range(3)
            and w["rates"] == list(CONFIRM[i:] + CONFIRM[:i])
            and w["settings"] == configuration(w["point"])
            and w["cleanup"]
            and w["monitorDisabled"]
            and w["redis"]["positiveControl"]
            and w["redis"]["complete"]
            and not any(w["redis"]["hitCounts"].values())
            and len(w["probes"]) == 4,
            "Invalid prior confirmation",
        )
        state["worlds"].append(w)
        keep.add((w["point"], w["rep"]))
    rows = [
        r
        for r in jsonl(previous / "cases.jsonl")
        if r.get("phase") == "confirmation" and (r["point"], r["repetition"]) in keep
    ]
    check(
        sorted((r["point"], r["repetition"], r["target"]) for r in rows)
        == sorted((p, i, rate) for p, i in keep for rate in CONFIRM),
        "Missing confirmation windows",
    )
    identifiers = set()
    for r in rows:
        check(
            not r["reconciliation"]["errors"] and r["settings"] == configuration(r["point"]),
            "Unverified prior confirmation",
        )
        report.append(output / "cases.jsonl", r)
        identifiers.add((r["case"], r["repetition"]))
    for row in jsonl(previous / "timeline.jsonl"):
        if (row["case"], row["rep"]) in identifiers:
            report.append(output / "timeline.jsonl", row)
    state["results"].extend(rows)
    return keep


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

        carried = []
        if args.scale_resume:
            carried = resume(args.scale_resume, path, signature, state)
            failed = json.loads((args.scale_resume / "worlds.json").read_text())
            from .scale_report import deployment

            prior = [deployment(w) for w in failed if w.get("failure")]
            previous_interruptions = args.scale_resume / "interruptions.json"
            if previous_interruptions.exists():
                prior = json.loads(previous_interruptions.read_text()) + prior
            save(path / "interruptions.json", prior)
            save(
                path / "resumed.json",
                dict(
                    points=carried,
                    contract=signature,
                    priorCalibration=json.loads((args.scale_resume / "environment.json").read_text())[
                        "calibration"
                    ],
                ),
            )
            save(
                path / "scan.json",
                dict(contract=signature, digest=fingerprint(state["results"]), results=state["results"]),
            )
        if args.scale_phase == "confirmation":
            state["results"] = load_scan(args.scale_scan, signature)
        else:
            for point, rates in scan(args.scale_phase).items():
                if point in carried:
                    continue
                one(point, "scan", 1, rates)
                save(
                    path / "scan.json",
                    dict(contract=signature, digest=fingerprint(state["results"]), results=state["results"]),
                )
        if args.scale_phase not in ("admission", "supply"):
            state["selected"] = choose(state["results"])
            save(path / "selection.json", state["selected"])
            check(state["selected"], "No valid selection")
            completed = (
                resume_confirmations(args.scale_resume, path, signature, state["selected"], state)
                if args.scale_resume
                else set()
            )
            save(path / "worlds.json", state["worlds"])
            for i in range(3):
                for point in state["selected"]:
                    if (point, i + 1) in completed:
                        continue
                    one(point, "confirmation", i + 1, CONFIRM[i:] + CONFIRM[:i])
    from .scale_report import publish

    publish(path, state)
    check(all(w["step"] == "complete" for w in state["worlds"]), "Partial scale experiment")
