"""Reconcile every request first. Score only whole tasks and clip work in monotonic time."""

from collections import Counter, defaultdict
from math import ceil

from . import challenge_metrics, journey, provider, report, scale


def verify_plan(job, rows):
    """Re-derive the ledger independently of how many jobs reached the gateway."""
    indexed = {r["cid"]: r for r in rows}
    if len(indexed) != len(rows):
        raise ValueError("Repeated request identifier")
    tasks = []
    for index in range(job["processes"]):
        parents = {}
        for task, due, kind, parent, pos in journey.schedule(dict(job, index=index)):
            session = parents.pop(parent) if parent is not None else task
            if kind == 0 and parent is None:
                parents[pos] = task
            key = task if parent is None else session + "/" + task
            group = []
            for cid in journey.rounds(key, kind, job["speed"]):
                row = indexed.pop(cid, None)
                if not row or (row["task"], row["due"], row["session"], row["kind"]) != (
                    task,
                    due,
                    session,
                    kind,
                ):
                    raise ValueError("Missing or changed scheduled request")
                if group and group[-1]["outcome"] != "complete" and row["outcome"] != "blocked":
                    raise ValueError("Continuation after failure")
                if kind is not None:
                    row["serviceSeconds"] = journey.profile(cid)["durationMs"] / 1000
                group.append(row)
            tasks.append(group)
    if indexed:
        raise ValueError("Unplanned request")
    return tasks


def paths(rows, workers):
    return dict(
        Counter(
            "remote" if workers[r["worker"]][0] == "remote" else "local"
            for r in rows
            if r["outcome"] == "complete" and r.get("worker") in workers
        )
    )


def reconcile(w, job, batch):
    rows, calls, log, _, _ = batch
    tasks = verify_plan(job, rows)
    direct = bool(job.get("direct"))
    probes = challenge_metrics.ingress(w.probes)
    for r in rows:
        gate = probes.get(r["cid"], {})
        for key in ("mid", "worker"):
            if r.get(key) and gate.get(key) and gate[key] != r[key]:
                raise ValueError("Conflicting client and ingress evidence")
            # Keep server-side correlation after a client disconnect. Never use
            # this to fill missing success evidence or infer client delivery.
            if gate.get(key) and not r.get(key) and r["outcome"] != "complete":
                r[key] = gate[key]
                r["gatewayOnly"] = True
    receipts = report.RECEIPT.findall(log)
    proof = report.reconcile(
        rows,
        calls,
        log,
        w.workers,
        w.topology,
        direct,
        dynamic_profile=lambda r: (
            journey.profile(r["cid"]) if r["kind"] is not None else provider.PROFILES[provider.SHORT_STREAM]
        ),
    )
    errors = Counter(proof["errors"])
    if not direct:
        proof["paths"] = paths(rows, w.workers)
    busy = defaultdict(list)
    receipt = {mid: (m, wid) for mid, m, wid, _ in receipts}
    for row in rows:
        origin = calls.get(row["cid"])
        if direct:
            continue
        gate = probes.pop(row["cid"], None)
        if gate:
            row["gateway"] = gate
        if "http" in row and (not gate or gate["status"] != row["http"]):
            errors["missingIngress"] += 1
        if row.get("http") in (400, 401, 403, 404, 413) or 300 <= row.get("http", 0) < 400:
            errors["unexpectedAdmission"] += 1
        wid = row.get("worker")
        if row.get("mid") in receipt and wid and receipt[row["mid"]] != (row["model"], wid):
            errors["receiptMismatch"] += 1
        if origin and wid:
            busy[wid].append((origin["at"], origin["end"]))
        if row["outcome"] == "complete" and ("first" not in row or "stop" not in row):
            errors["missingStop"] += 1
        if row["outcome"] == "complete" and row.get("selection") not in (
            ("independent",) if row["kind"] is None else ("initial", "reused", "borrowed")
        ):
            errors["selection"] += 1
    if probes:
        errors["unmatchedIngress"] += len(probes)
    for intervals in busy.values():
        intervals.sort()
        if any(b[0] < a[1] for a, b in zip(intervals, intervals[1:])):
            errors["overlappingWorker"] += 1
    proof.update(errors=dict(errors), taskCount=len(tasks))
    return tasks, proof


def task_ok(group, deadline):
    return all(r["outcome"] == "complete" for r in group) and group[-1]["stop"] <= group[0]["due"] + deadline


def duration(r):
    if r["kind"] is None:
        return 0.008
    return r["serviceSeconds"]


def clipped(a, b, start, end):
    return max(0, min(b, end) - max(a, start))


def occupancy(tasks, origins, start, end, deadline):
    useful = busy = delivered = failed = 0.0
    for group in tasks:
        ok = task_ok(group, deadline)
        if ok and start <= group[-1]["stop"] < end:
            delivered += sum(duration(r) for r in group)
        for r in group:
            c = origins.get(r["cid"])
            if c:
                busy += clipped(c["at"], c["end"], start, end)
                if ok:
                    useful += clipped(c["at"], min(c["end"], c["at"] + duration(r)), start, end)
                else:
                    failed += clipped(c["at"], c["end"], start, end)
    return dict(
        failedSeconds=failed,
        busySeconds=busy,
        usefulSeconds=useful,
        busy=busy / (end - start),
        effective=useful / (end - start),
        completedEquivalent=delivered / (end - start),
    )


def affinity(tasks, workers, start, end):
    counts = Counter()
    prior = {}
    borrowed = set()
    for r in sorted((r for group in tasks for r in group), key=lambda r: r["planned"]):
        sid = r["session"]
        if r["outcome"] == "blocked":
            continue
        choice = r.get("selection")
        actual = workers.get(r.get("worker"), (None,))[0]
        inside = start <= r["due"] < end
        if inside:
            counts[
                choice if choice in ("initial", "independent", "reused", "borrowed") else "unobserved"
            ] += 1
            if r["outcome"] != "complete":
                counts["failed"] += 1
        if r["outcome"] != "complete" or not actual:
            continue
        if choice == "initial":
            prior[sid] = actual
        elif choice in ("borrowed", "reused") and sid in prior:
            if (prior[sid] == actual) != (choice == "reused"):
                raise ValueError("Provider selection conflicts with verified execution")
            if choice == "borrowed":
                borrowed.add(sid)
            elif sid in borrowed:
                borrowed.remove(sid)
                if inside:
                    counts["returned"] += 1
    n = counts["reused"] + counts["borrowed"]
    return dict(counts, observed=n, reuseRatio=counts["reused"] / n if n else None)


def cpu(samples, start, end, idle, useful, finished):
    resources = report.resources(samples, start, end)
    if not resources or resources["maxGap"] > 3 or resources["samples"] < (end - start) * 0.8:
        raise ValueError("Insufficient resource coverage")
    roles = resources["roles"]
    names = [
        k for k in roles if k in ("runtime", "nginx", "redis") or k.startswith(("host-", "nginx-child-"))
    ]
    cores = sum(roles[k]["cpuCores"] for k in names)
    rss = max(sum(s[k]["rssBytes"] for k in names) for s in samples if start <= s["t"] < end)
    window = end - start
    result = dict(
        platformCores=cores,
        simultaneousPeakMiB=rss / 2**20,
        sampleSeconds=resources["seconds"],
        maxGap=resources["maxGap"],
        swapChanged=resources["swapChanged"],
        machineBusy=resources["machineBusy"],
        redisOps=roles["redis"]["commands"] / resources["seconds"],
        network=resources["network"],
        roles=roles,
        samples=resources["samples"],
    )
    if idle:
        for name in names:
            item = roles[name]
            item["cpuMsPerStop"] = item["cpuCores"] * window * 1000 / finished if finished else None
        for label, denominator in (("perEffectiveSecond", useful), ("perTask", finished)):
            result[label] = (
                dict(
                    cpuMs=cores * window * 1000 / denominator,
                    extraCpuMs=(cores - idle["platformCores"]) * window * 1000 / denominator,
                    redisCommands=result["redisOps"] * window / denominator,
                    extraRedisCommands=(result["redisOps"] - idle["redisOps"]) * window / denominator,
                )
                if denominator
                else None
            )
    return result


def p99(values):
    data = sorted(values)
    return data[ceil(0.99 * len(data)) - 1] if data else None


def sender_lag(rows):
    return (r["wireAt"] - r["planned"] - r.get("sessionWait", 0) for r in rows if "wireAt" in r)


def timeline(tasks, origins, start, end, deadline):
    """One row per second. Include warm carry-in and actual stops separately."""
    bins = [Counter() for _ in range(round(end - start))]

    def point(t, key):
        if start <= t < end:
            bins[int(t - start)][key] += 1

    # Right-edge backlog includes any work left from the guard interval.
    for group in tasks:
        due = group[0]["due"]
        finished = max(r.get("end", r["planned"]) for r in group)
        for i in range(max(0, int(due - start)), min(len(bins), ceil(finished - start) - 1)):
            bins[i]["pendingTasks"] += 1
        point(due, "planned")
        ok = task_ok(group, deadline)
        if ok:
            point(group[-1]["stop"], "completed")
            point(due, "successfulCohort")
        for r in group:
            if "wireAt" in r:
                point(r["wireAt"], "submitted")
                for i in range(max(0, int(r["wireAt"] - start)), min(len(bins), ceil(r["end"] - start) - 1)):
                    bins[i]["inFlight"] += 1
            if r["outcome"] != "complete":
                point(r["planned"], challenge_metrics.outcome(r))
            origin = origins.get(r["cid"])
            if origin:
                a, b = origin["at"], origin["end"]
                for i in range(max(0, int(a - start)), min(len(bins), ceil(b - start))):
                    bins[i]["busySeconds"] += clipped(a, b, start + i, start + i + 1)
                    if ok:
                        bins[i]["usefulSeconds"] += clipped(
                            a, min(b, a + duration(r)), start + i, start + i + 1
                        )
    return [dict(second=i + 1, counts=dict(v)) for i, v in enumerate(bins)]


def resource_series(points, samples, start, end):
    """Add only interval deltas and simultaneous RSS. Missing samples remain visible."""
    for before, now in zip(samples, samples[1:]):
        if not start <= now["t"] < end:
            continue
        span = now["t"] - before["t"]
        cores = {
            key: round((now[key]["cpuSeconds"] - before[key]["cpuSeconds"]) / span, 4)
            for key in now
            if key not in ("machine", "t")
        }
        platform = [k for k in cores if k in ("runtime", "nginx", "redis") or k.startswith("host-")]
        point = points[int(now["t"] - start)]
        point["resources"] = dict(
            span=round(span, 4),
            cores=cores,
            redisCommands=now["redis"]["commands"] - before["redis"]["commands"],
            platformRssMiB=round(sum(now[k]["rssBytes"] for k in platform) / 2**20, 2),
        )


def guard_outcomes(rows, start, end):
    """Separate complete request cohorts by task arrival, including their later tool calls."""
    before, after = Counter(), Counter()
    for row in rows:
        if row["due"] < start:
            before[challenge_metrics.outcome(row)] += 1
        elif row["due"] >= end:
            after[challenge_metrics.outcome(row)] += 1
    return dict(before=dict(before), after=dict(after))


def evaluate(w, name, job, batch, start, end, tasks, proof, idle):
    rows, calls, log, _, _ = batch
    deadline = float("inf") if job["kind"] == "short" else journey.SPEC["taskDeadline"] / job["speed"]
    cohort = [t for t in tasks if start <= t[0]["due"] < end]
    scheduled = [r for t in cohort for r in t]
    successes = [t for t in cohort if task_ok(t, deadline)]
    finished = [t for t in tasks if task_ok(t, deadline) and start <= t[-1]["stop"] < end]
    work = occupancy(tasks, calls, start, end, deadline)
    pairs = [(r, calls[r["cid"]]) for r in scheduled if r["cid"] in calls]
    extra = [
        r["first"] - r["planned"] - (c["first"] - c["at"]) for r, c in pairs if "first" in r and "first" in c
    ]
    segments = dict(
        additionalFirstMs=report.percentiles(extra),
        toOriginMs=report.percentiles(c["at"] - r["planned"] for r, c in pairs),
        originFirstMs=report.percentiles(c["first"] - c["at"] for _, c in pairs if "first" in c),
        firstForwardMs=report.percentiles(
            r["first"] - c["first"] for r, c in pairs if "first" in r and "first" in c
        ),
        terminalMs=report.percentiles(r["stop"] - c["end"] for r, c in pairs if "stop" in r),
        streamGapMs=report.percentiles(r["gap"] for r in scheduled if "last" in r and "gap" in r),
        taskMs=report.percentiles(t[-1]["stop"] - t[0]["due"] for t in successes),
        originLagMs=report.percentiles(c["lag"] for _, c in pairs),
        sessionWaitMs=report.percentiles(r["sessionWait"] for r in scheduled if "sessionWait" in r),
        toolWaitMs=report.percentiles(r["toolWait"] for r in scheduled if "toolWait" in r),
        firstMs=report.percentiles(r["first"] - r["planned"] for r in scheduled if "first" in r),
        senderLagMs=report.percentiles(sender_lag(scheduled)),
    )
    roles = cpu(w.monitor.samples, start, end, idle, work["usefulSeconds"], len(finished))
    outcomes = Counter(challenge_metrics.outcome(r) for r in scheduled)
    supply = {}
    for provider_id, (n, _) in w.topology.items():
        group = [
            v for v in calls.values() if v["provider"] == provider_id and v["end"] >= start and v["at"] < end
        ]
        supply[provider_id] = report.utilization(group, start, end, n)
        seats = Counter(
            r["worker"]
            for r in scheduled
            if r["outcome"] == "complete" and w.workers[r["worker"]][0] == provider_id
        )
        supply[provider_id].update(seats=n, participating=len(seats), verified=sum(seats.values()))
    observed = scale.sample(log)
    issues = []
    if proof["errors"]:
        issues.append("integrity")
    if outcomes["late"] or (p99(sender_lag(scheduled)) or 0) > 0.1:
        issues.append("generatorLag")
    if (p99(c["lag"] for _, c in pairs) or 0) > 0.1:
        issues.append("originLag")
    if outcomes["refused"]:
        issues.append("clientCapacity")
    if roles["swapChanged"]:
        issues.append("swap")
    task_outcomes = Counter(
        next(
            (r["outcome"] for r in t if r["outcome"] != "complete"),
            "complete" if task_ok(t, deadline) else "deadline",
        )
        for t in cohort
    )
    result = dict(
        case=name,
        rep=1,
        seconds=round(end - start),
        planned=len(cohort),
        successful=len(successes),
        completeInside=len(finished),
        completedAfter=sum(t[-1]["stop"] >= end for t in successes),
        carryIn=sum(t[0]["due"] < start for t in finished),
        inFlightStart=sum(r.get("wireAt", end) < start <= r.get("end", 0) for r in rows),
        inFlightEnd=sum(r.get("wireAt", end) < end <= r.get("end", 0) for r in rows),
        plannedCalls=len(scheduled),
        sent=sum("wireAt" in r for r in scheduled),
        blocked=outcomes["blocked"],
        unsent=sum("wireAt" not in r and r["outcome"] != "blocked" for r in scheduled),
        outcomes=dict(outcomes),
        taskOutcomes=dict(task_outcomes),
        paths=paths(scheduled, w.workers),
        missingFirst=sum("wireAt" in r and "first" not in r for r in scheduled),
        noBindingObserved=sum("wireAt" in r and not r.get("worker") for r in scheduled),
        inputBytes=report.percentiles((r["input"] for r in scheduled if "input" in r), scale=1),
        integrity=proof,
        issues=issues,
        timing=segments,
        additionalFirstP99=p99(extra),
        workerCount=len({r["worker"] for r in scheduled if r.get("worker")}),
        batchPeakSessions=max((v["intervalPeak"] for v in observed), default=None),
        providers=supply,
        affinity=affinity(tasks, w.workers, start, end),
        resources=roles,
        budget=w.budget.snapshot(),
        **work,
    )
    points = timeline(tasks, calls, start, end, deadline)
    resource_series(points, w.monitor.samples, start, end)
    return result, points


def quality(row, smoke=False):
    """Never round a value to decide a gate. Lower probe need not deliver 340 out of 300."""
    failures = []
    if row["case"].startswith("short"):
        if row["inside90"] < (10 if smoke else 1000) * row["seconds"] * 3:
            failures.append("shortCarry")
        if row["completeInside"] < (10 if smoke else 1000) * row["seconds"]:
            failures.append("shortQps")
        return failures
    if row["case"] == "overload":
        return failures
    if row["case"] == "recovery" and set(row["paths"]) != {"local", "remote"}:
        failures.append("recoveryPaths")
    if row["successful"] * 1000 < row["planned"] * 999:
        failures.append("taskSuccess")
    if row["additionalFirstP99"] is None or row["additionalFirstP99"] > 0.5:
        failures.append("firstDelta")
    if row["case"] == "main" and not smoke and row["usefulSeconds"] < 204000:
        failures.append("capacity")
    return failures


def branch(row, smoke=False):
    if row["issues"]:
        return None
    return "down" if quality(row, smoke) else "up"
