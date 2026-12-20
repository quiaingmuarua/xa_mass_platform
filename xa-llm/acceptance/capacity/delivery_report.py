"""Verify measured stages and publish separate delivery and throughput decisions."""

from collections import Counter, defaultdict
import hashlib
import json
from math import isclose
import os
import statistics

from .challenge_report import save
from .delivery_metrics import branch, quality
from .publication import jsonl, read

EVIDENCE = ("cases.jsonl", "timeline.jsonl", "workload.json", "environment.json", "reconciliation.json")


def fingerprint(value):
    raw = json.dumps(value, sort_keys=True, separators=(",", ":"), allow_nan=False)
    return hashlib.sha256(raw.encode()).hexdigest()


def hashes(path):
    return {name: hashlib.sha256((path / name).read_bytes()).hexdigest() for name in EVIDENCE}


def experiment(case):
    return "short" if case.startswith("short-") else "tasks"


def status(issues, misses):
    return "invalid" if issues else "miss" if misses else "passed"


def verify_counts(row, smoke):
    name = row["case"]
    short = experiment(name) == "short"
    if row["integrity"]["errors"] or row["failures"] != quality(row, smoke):
        raise ValueError("Incorrect delivery evidence")
    if (
        sum(row["taskOutcomes"].values()) != row["planned"]
        or row["taskOutcomes"].get("complete", 0) != row["successful"]
        or sum(row["paths"].values()) != row["outcomes"].get("complete", 0)
        or row["rep"] != 1
        or row["plannedCalls"] != row["sent"] + row["blocked"] + row["unsent"]
        or sum(row["outcomes"].values()) != row["plannedCalls"]
        or row["outcomes"].get("blocked", 0) != row["blocked"]
        or row["successful"] > row["planned"]
        or row["successful"] - row["completedAfter"] + row["carryIn"] != row["completeInside"]
        or row["usefulSeconds"] > row["busySeconds"] + 1e-6
        or not isclose(row["effective"] * row["seconds"], row["usefulSeconds"], abs_tol=1e-6)
        or not isclose(row["busy"] * row["seconds"], row["busySeconds"], abs_tol=1e-6)
    ):
        raise ValueError("Incomplete request or time accounting")
    if not smoke:
        counts = dict(main=18000, up=19200, down=15000, overload=2400, recovery=1200)
        n = counts.get(name, 30300)
        secs = dict(overload=60, recovery=120).get(name, 30 if short else 600)
        if row["planned"] != n or row["seconds"] != secs or row["plannedCalls"] != n * (1 if short else 3):
            raise ValueError("Wrong window or workload")


def verdict(rows, smoke):
    if not rows:
        raise ValueError("Missing main")
    direction = branch(rows[0], smoke)
    expected = ["main"]
    if direction:
        expected += [direction, "overload", "recovery"]
    expected += ["short-1", "short-2", "short-3"]
    if [r["case"] for r in rows] != expected:
        raise ValueError("Missing, repeated or wrong adaptive branch")
    short = rows[-3:]
    for row in rows:
        if row["case"] not in ("main", "up", "down", "short-1"):
            continue
        guards = row["integrity"]["guards"]
        scored = short if row["case"] == "short-1" else [row]
        total = sum(item["plannedCalls"] for item in scored)
        if (
            sum(guards["before"].values()) != sum(guards["after"].values())
            or total + 2 * sum(guards["before"].values()) != row["integrity"]["offered"]
        ):
            raise ValueError("Inconsistent prefill or tail cohort")
    inside = short[0]["inside90"]
    if (
        any(r["inside90"] != inside or r["warmCarry90"] != short[0]["warmCarry90"] for r in short)
        or inside != sum(r["completeInside"] for r in short) - short[0]["warmCarry90"]
        or short[0]["warmCarry90"] < short[0]["carryIn"]
    ):
        raise ValueError("Short Stream carry or drain mismatch")
    issues, missed, measures = [], [], {}
    for r in rows:
        name = r["case"]
        verify_counts(r, smoke)
        issues.extend(name + "/" + x for x in r["issues"])
        if name not in ("up", "down"):
            missed.extend(name + "/" + x for x in r["failures"])
        measures[name] = dict(
            verifiedPerSecond=r["completeInside"] / r["seconds"],
            successRate=r["successful"] / r["planned"],
            effective=r["effective"],
            extraFirstP99Ms=r["timing"]["additionalFirstMs"].get("p99"),
            runtimeCores=r["resources"]["roles"]["runtime"]["cpuCores"],
            platformCores=r["resources"]["platformCores"],
            peakMiB=r["resources"]["simultaneousPeakMiB"],
            **(r["resources"]["perTask"] or {}),
        )
    results = {
        key: status(any(experiment(x) == key for x in issues), any(experiment(x) == key for x in missed))
        for key in ("tasks", "short")
    }
    return dict(
        status=status(issues, missed),
        experiments=results,
        branch=direction,
        issues=issues,
        missed=missed,
        measures=measures,
    )


def history_of(current, directory):
    matches = []
    skipped = Counter()
    if directory:
        for path in sorted(directory.glob("*.json"), reverse=True):
            try:
                old = read(path)
                if (
                    old.get("schemaVersion") != 2
                    or old.get("event") != "schedule"
                    or not old.get("eligible")
                    or old.get("workload") != current["workload"]
                    or old.get("status") not in ("passed", "miss")
                ):
                    skipped["notComparable"] += 1
                elif (
                    old["settingsSha256"] != current["settingsSha256"]
                    or old["machine"] != current["machine"]
                    or old["assignmentBatch"] != current["assignmentBatch"]
                    or any(
                        old["calibration"][k] != current["calibration"][k]
                        for k in ("workload", "calibrationJarSha256", "parallelThreads")
                    )
                ):
                    skipped["configurationOrRunner"] += 1
                else:
                    matches.append(old)
            except (KeyError, ValueError, OSError):
                skipped["unreadable"] += 1
    comparison = {}
    for case, measures in current["measures"].items():
        if current["experiments"][experiment(case)] == "invalid":
            continue
        previous = [v for v in matches if case in v.get("measures", {})][:7]
        diffs = {}
        for key, value in measures.items():
            prior = [r["measures"][case].get(key) for r in previous]
            prior = [x for x in prior if isinstance(x, (float, int))]
            if prior and value is not None:
                diffs[key] = value - statistics.median(prior)
        comparison[case] = dict(runIds=[r["runId"] for r in previous], changes=diffs)
    return dict(
        available=len(matches),
        skipped=dict(skipped),
        byCase=comparison,
        incomplete=bool(directory and (directory / "unavailable").exists()),
    )


def markdown(record, rows):
    main = rows[0]
    seats = record["seats"]
    title = "Smoke only" if record["smoke"] else "XA LLM mixed delivery"
    results = record["experiments"]
    lines = [
        f"# {title} · {record['status']}",
        "",
        f"**Tasks {results['tasks']}** · **Short Stream {results['short']}** · "
        f"2 CPUs / 4 GiB · {seats} slots · {record['commit']}",
        "",
        f"Observed **{main['effective']:.2f} / {seats}** effective ({main['effective'] / seats:.2%}) "
        f"with {main['busy']:.2f} busy. Completed {main['successful']:,} of {main['planned']:,} planned tasks.",
    ]
    if record["issues"]:
        lines += ["", "**Invalid measurements are diagnostic only.** See limitations by window below."]
    if not record["smoke"]:
        latency = main["additionalFirstP99"]
        gap = (
            f"{max(0, latency * 1000 - 500):.3f} ms above 500 ms" if latency is not None else "no first delta"
        )
        lines += [
            "",
            f"Main deficit · {max(0, 204000 - main['usefulSeconds']):,.2f} effective seconds "
            f"· {max(0, 17982 - main['successful']):,} tasks · {gap}.",
            f"Short Stream scheduled and completed inside 90 s · {rows[-1]['inside90']:,} / 90,000. "
            f"Both endpoints in window · {rows[-1]['inside90'] / 90:,.2f}/s. Each 30 s window needs 30,000 completions.",
        ]
    lines += [
        "",
        "|Window|Successful cohort|Busy|Effective|Stops/s¹|Extra first p99 ms|Misses and limitations|",
        "|---|---:|---:|---:|---:|---:|---|",
    ]
    for r in rows:
        t = r["timing"]["additionalFirstMs"].get("p99", "—")
        limits = ", ".join(r["issues"] + r["failures"]) or "—"
        lines.append(
            f"|{r['case']}|{r['successful']}/{r['planned']}|{r['busy']:.2f}|{r['effective']:.2f}|"
            f"{r['completeInside'] / r['seconds']:.2f}|{t}|{limits}|"
        )
    lines += [
        "",
        "¹ Window stops count whole tasks, or complete Messages responses in Short Stream.",
        "Cohort counts include drain. The probe reports its own quality and cannot replace the main window.",
        "",
        "## Delivery and backlog",
        "",
        "|Window|Stops|Carry in|After window|In flight start → end|Workers|Sent / blocked / unsent|Request outcomes|",
        "|---|---:|---:|---:|---:|---:|---:|---|",
    ]
    for r in rows:
        outcomes = ", ".join(f"{k} {v}" for k, v in sorted(r["outcomes"].items()))
        lines.append(
            f"|{r['case']}|{r['completeInside']}|{r['carryIn']}|{r['completedAfter']}|"
            f"{r['inFlightStart']} → {r['inFlightEnd']}|{r['workerCount']}|"
            f"{r['sent']} / {r['blocked']} / {r['unsent']}|{outcomes}|"
        )
    lines += [
        "",
        "|Window|Local verified|Remote verified|No binding observed|Sent without first delta|Failed generation s|Completed equivalent|",
        "|---|---:|---:|---:|---:|---:|---:|",
    ]
    for r in rows:
        lines.append(
            f"|{r['case']}|{r['paths'].get('local', 0)}|{r['paths'].get('remote', 0)}|"
            f"{r['noBindingObserved']}|{r['missingFirst']}|{r['failedSeconds']:.2f}|{r['completedEquivalent']:.2f}|"
        )
    lines += [
        "",
        "Completed equivalent counts planned generation seconds in verified tasks finishing in the window, "
        "divided by window duration. Missing binding evidence cannot establish whether a Worker executed.",
    ]
    lines += [
        "",
        "## Outside the scoring windows",
        "",
        "Request outcomes grouped by the planned arrival of the task. All three short windows share one pair of guards.",
        "",
        "|Load|Before|After|",
        "|---|---|---|",
    ]
    for r in rows:
        guards = r["integrity"].get("guards")
        if guards and r["case"] not in ("short-2", "short-3"):
            counts = [
                ", ".join(f"{k} {n}" for k, n in sorted(guards[side].items())) for side in ("before", "after")
            ]
            lines.append(f"|{r['case'].removesuffix('-1')}|{'|'.join(counts)}|")
    lines += [
        "",
        "## Observed p99 in milliseconds",
        "",
        "|Window|Client lag|Origin drift|To origin|First forward|Stream gap|Terminal forward|Task|",
        "|---|---:|---:|---:|---:|---:|---:|---:|",
    ]
    for r in rows:
        fields = (
            "senderLagMs",
            "originLagMs",
            "toOriginMs",
            "firstForwardMs",
            "streamGapMs",
            "terminalMs",
            "taskMs",
        )
        lines.append(f"|{r['case']}|" + "|".join(str(r["timing"][k].get("p99", "—")) for k in fields) + "|")
    lines += [
        "",
        "Dashes indicate no samples. Time to origin includes ingress, scheduling and transport.",
        "",
        "## Resource cost",
        "",
        "|Window|Runtime cores|Platform cores|Peak simultaneous MiB|CPU ms/stop|Redis commands/stop|CPU ms/useful s|Redis commands/useful s|",
        "|---|---:|---:|---:|---:|---:|---:|---:|",
    ]
    for r in rows:
        v = r["resources"]
        costs = []
        for k in ("perTask", "perEffectiveSecond"):
            unit = v[k]
            for n, delta in (("cpuMs", "extraCpuMs"), ("redisCommands", "extraRedisCommands")):
                costs.append(f"{unit[n]:.2f} ({unit[delta]:+.2f})" if unit else "—")
        lines.append(
            f"|{r['case']}|{v['roles']['runtime']['cpuCores']:.3f}|{v['platformCores']:.3f}|"
            f"{v['simultaneousPeakMiB']:.1f}|" + "|".join(costs) + "|"
        )
    lines += [
        "",
        "Platform includes the Runtime with its local Workers, remote Host, Redis and Nginx. "
        "Figures in parentheses subtract idle cost. Failed work is charged. "
        "Generators and model simulators are excluded. Zero delivery has undefined unit cost.",
        "",
        "## Provider affinity",
        "",
        "|Window|Initial|Reused|Borrowed|Returned|Unobserved|Reuse rate|",
        "|---|---:|---:|---:|---:|---:|---:|",
    ]
    for r in rows[:-3]:
        counts = r["affinity"]
        ratio = counts["reuseRatio"]
        items = [str(counts.get(k, 0)) for k in ("initial", "reused", "borrowed", "returned", "unobserved")]
        lines.append("|" + "|".join([r["case"], *items, f"{ratio:.2%}" if ratio is not None else "—"]) + "|")
    lines += [
        "",
        f"Comparable scheduled records · {record['history']['available']}.",
        f"Experiment assignment batch · {record['assignmentBatch']}.",
    ]
    return "\n".join(lines) + "\n"


def eligible(record):
    return not record["smoke"] and record["status"] != "invalid" and record["event"] == "schedule"


def publish(out, spec, cases, worlds, history):
    env = read(out / "environment.json")
    if not all(
        w["cleanup"]
        and w["monitorDisabled"]
        and w["redis"]["complete"]
        and w["redis"]["positiveControl"]
        and not any(w["redis"]["hitCounts"].values())
        for w in worlds
    ):
        raise ValueError("Incomplete privacy or cleanup proof")
    decision = verdict(cases, spec["smoke"])
    seats = sum(n for n, _ in spec["topology"].values())
    record = dict(
        schemaVersion=2,
        workload=spec["version"],
        commit=env["commit"],
        seats=seats,
        smoke=spec["smoke"],
        settingsSha256=fingerprint(spec),
        runId=os.getenv("GITHUB_RUN_ID", "local"),
        attempt=os.getenv("GITHUB_RUN_ATTEMPT", "1"),
        event=os.getenv("GITHUB_EVENT_NAME", "local"),
        inputs=env["releases"],
        machine={k: env[k] for k in ("cpu", "affinity", "limits", "nofile")},
        assignmentBatch=worlds[0]["assignmentBatch"],
        calibration=env["calibration"],
        **decision,
    )
    record["eligible"] = eligible(record)
    save(
        out / "reconciliation.json",
        dict(
            cleanup=True,
            privacy=True,
            worlds=[
                dict(
                    name=w["name"],
                    assignmentBatch=w["assignmentBatch"],
                    verifiedReceipts=w["verifiedReceipts"],
                    seats=len(w["workerDigests"]),
                    startup=w["startupSeconds"],
                    eligibleAtStart=w["eligibleAtStart"],
                    eligibleAfterDrain=w["eligibleAfterDrain"],
                    budget=w["budget"],
                    idle=w["idle"],
                    drained=w["drained"],
                    direct=w["direct"],
                    precheck=w["precheck"],
                )
                for w in worlds
            ],
        ),
    )
    record["evidence"] = hashes(out)
    save(out / "run-record.json", record)
    summary = dict(record, windows=len(cases), history=history_of(record, history))
    save(out / "summary.json", summary)
    (out / "summary.md").write_text(markdown(summary, cases))
    print("Delivery evidence complete", record["status"], record["missed"], record["issues"], flush=True)


def validate(path, record, summary, proof):
    """Recompute the adaptive branch and gate from the staged numbers, including red runs."""
    from .delivery import workload

    spec = read(path / "workload.json")
    expected = json.loads(json.dumps(workload(record["smoke"], spec["interrupt"])))
    if spec != expected or record["settingsSha256"] != fingerprint(spec):
        raise ValueError("Unexpected workload or budget")
    env = read(path / "environment.json")
    if (
        record["commit"] != env["commit"]
        or record["inputs"] != env["releases"]
        or record["calibration"] != env["calibration"]
        or record["eligible"] != eligible(record)
        or record["seats"] != (4 if record["smoke"] else 400)
        or record["workload"] != spec["version"]
        or record["assignmentBatch"] != spec["assignmentBatch"]
        or any(record["machine"][key] != env[key] for key in ("cpu", "affinity", "limits", "nofile"))
    ):
        raise ValueError("Unexpected build or configuration")
    if hashes(path) != record["evidence"]:
        raise ValueError("Changed evidence")
    rows = list(jsonl(path / "cases.jsonl"))
    if any(record[k] != v for k, v in verdict(rows, record["smoke"]).items()):
        raise ValueError("Gate does not match measured results")
    if summary["windows"] != len(rows) or summary["windows"] != len({r["case"] for r in rows}):
        raise ValueError("Missing window")
    if (path / "summary.md").read_text() != markdown(summary, rows):
        raise ValueError("Summary inconsistent with measured windows")
    totals = defaultdict(Counter)
    for sample in jsonl(path / "timeline.jsonl"):
        totals[sample["case"]].update(sample["counts"])
    for r in rows:
        counts = totals[r["case"]]
        for key, field in (
            ("planned", "planned"),
            ("completed", "completeInside"),
            ("successfulCohort", "successful"),
            ("busySeconds", "busySeconds"),
            ("usefulSeconds", "usefulSeconds"),
        ):
            if not isclose(counts[key], r[field], abs_tol=1e-6):
                raise ValueError("Timeline does not match window totals")
    if [w["name"] for w in proof["worlds"]] != ["tasks", "short"]:
        raise ValueError("Missing deployment")
    for w in proof["worlds"]:
        b = w["budget"]
        if (
            w["assignmentBatch"] != record["assignmentBatch"]
            or w["seats"] != record["seats"]
            or w["drained"]["reservedSlots"]
            or w["drained"]["queuedBytes"]
            or w["drained"]["active"]
            or w["seats"] != w["eligibleAtStart"]
            or w["seats"] != w["eligibleAfterDrain"]
            or b["limits"] != spec["resourceLimits"]
            or len(b["runtimeCPUs"]) != 2
            or set(b["runtimeCPUs"]) & set(b["helperCPUs"])
            or b["redisMiB"] != 1024
        ):
            raise ValueError("Invalid roster, budget or drain")
        direct = w["direct"]
        valid = (
            direct["offered"] == direct["complete"]
            and direct["lagMs"].get("p99", 101) <= 100
            and direct["senderMs"].get("p99", 101) <= 100
        )
        if not record["smoke"]:
            expected_direct = (40, 5400) if w["name"] == "tasks" else (1250, 25000)
            if (direct["rate"], direct["offered"]) != expected_direct or set(w["precheck"]["paths"]) != {
                "local",
                "remote",
            }:
                raise ValueError("Missing control samples")
        if any(
            ("directCalibration" in r["issues"]) == valid for r in rows if experiment(r["case"]) == w["name"]
        ):
            raise ValueError("Direct control result mismatch")


def gate(path):
    from .stage_report import check_windows

    record = read(path / "run-record.json")
    if record.get("schemaVersion") != 2:
        raise SystemExit("Missing verified delivery evidence")
    summary = read(path / "summary.json")
    check_windows(path, summary)
    proof = read(path / "reconciliation.json")
    if not proof["privacy"] or not proof["cleanup"] or any(summary[k] != v for k, v in record.items()):
        raise ValueError("Unverified aggregate")
    validate(path, record, summary, proof)
    if record["status"] != "passed" or record["smoke"]:
        raise SystemExit("Delivery Nightly did not pass. See the staged results for measured gaps.")
    print("Delivery and Short Stream gates passed")
