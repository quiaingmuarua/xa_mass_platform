"""Reconcile the entire cohort including warmup and drain. Measure only steady-state windows."""

from collections import Counter
import hashlib
import json
import math
import re

from .measurement import resources
from .provider import PROFILES, count

RECEIPT = re.compile(r"Messages verified messageId=([^ ]+) model=([^ ]+) workerId=([^ ]+) upstreamStatus=(\d+)")


def percentiles(values, scale=1000):
    data = sorted(values)
    result = {"n": len(data)}
    if data:
        for key, p in (("p50", 0.5), ("p95", 0.95), ("p99", 0.99), ("max", 1)):
            result[key] = round(data[math.ceil(len(data) * p) - 1] * scale, 3)
    return result


def digest(text):
    return hashlib.sha256(text.encode()).hexdigest()


def reconcile(rows, calls, log, workers, topology, direct=False, *, dynamic_profile=None):
    receipts = Counter(RECEIPT.findall(log))
    errors = Counter()
    submitted, mids = set(), set()
    by_mid = Counter(mid for mid, *_ in receipts.elements())
    if any(n != 1 for n in by_mid.values()):
        errors["duplicateReceipt"] += 1
    for r in rows:
        cid = r["cid"]
        if cid in submitted:
            errors["duplicateCall"] += 1
        submitted.add(cid)
        mid, wid = r.get("mid"), r.get("worker")
        if mid:
            if mid in mids:
                errors["duplicateMessage"] += 1
            mids.add(mid)
        model = r["model"]
        if wid and (wid not in workers or model not in workers[wid][2]):
            errors["wrongWorker"] += 1
        if r["outcome"] == "corrupt" or r.get("identity") is False or r.get("block") is False:
            errors["content"] += 1
        origin = calls.get(cid)
        if dynamic_profile:
            profile = dynamic_profile(r)
        else:
            profile = PROFILES[r["profile"]] if origin else None
        if origin:
            name = origin["provider"]
            if (
                origin["model"] != model
                or model not in topology[name][1]
                or not direct
                and wid
                and (wid not in workers or name != workers[wid][0])
            ):
                errors["wrongProvider"] += 1
            if (
                r.get("input") != origin["input"]
                or "inputKiB" in profile and abs(origin["input"] - profile["inputKiB"] * 1024) > 32
            ):
                errors["requestSize"] += 1
            if not direct and origin["concurrent"] > topology[name][0]:
                errors["overlapBeyondSlots"] += 1
            if origin["outcome"] == "failed":
                errors["fixture"] += 1
        if r["outcome"] == "complete":
            if (
                not origin
                or origin["outcome"] != "complete"
                or r["events"] != origin["events"]
                or origin["deltas"] != count(profile)
            ):
                errors["missingOriginEvidence"] += 1
            if not direct and (not mid or not wid or receipts[mid, model, wid, "200"] != 1):
                errors["missingReceipt"] += 1
    for (mid, model, wid, status), n in receipts.items():
        if n != 1 or mid not in mids or model not in workers.get(wid, (None, None, []))[2]:
            errors["uncorrelatedReceipt"] += 1
    if set(calls) - submitted:
        errors["unmatchedUpstream"] = len(set(calls) - submitted)
    return dict(
        offered=len(rows),
        withMessage=len(mids),
        provider=len(calls),
        receipts=sum(receipts.values()),
        complete=sum(r["outcome"] == "complete" for r in rows),
        upstream=dict(Counter(x["outcome"] for x in calls.values())),
        errors=dict(errors),
    )


def stats(rows, calls, start, end):
    cohort = [r for r in rows if start <= r["planned"] < end]
    finished = [r for r in rows if r["outcome"] == "complete" and start <= r["stop"] < end]
    begun = [r for r in cohort if r["cid"] in calls]
    pairs = [(r, calls[r["cid"]]) for r in begun]
    duration = end - start
    byte_count = sum(r["bytes"] for r in finished)
    completed = sum(r["outcome"] == "complete" for r in cohort)
    return dict(
        offered=len(cohort),
        submitted=sum("wireAt" in r for r in cohort),
        admitted=sum(bool(r.get("mid")) for r in cohort),
        started=len(begun),
        complete=completed,
        windowCompletions=len(finished),
        outcomes=dict(Counter(r["outcome"] for r in cohort)),
        http=dict(Counter(str(r.get("http")) for r in cohort)),
        qps=round(len(finished) / duration, 4),
        ssePerSec=round(sum(r["events"] for r in finished) / duration, 2),
        deltasPerSec=round(sum(r["deltas"] for r in finished) / duration, 2),
        bodyBytesPerSec=round(byte_count / duration, 2),
        encodedBytesPerSec=round(
            sum(calls[r["cid"]]["bytes"] for r in finished if r["cid"] in calls) / duration, 2
        ),
        inputBytes=percentiles((r["input"] for r in cohort if "input" in r), scale=1),
        generatorMs=percentiles(r.get("wireAt", r["start"]) - r["planned"] for r in cohort),
        headerMs=percentiles(r["head"] - r["start"] for r in cohort if "head" in r),
        ttftMs=percentiles(r["first"] - r["start"] for r in cohort if "first" in r),
        e2eMs=percentiles(r["stop"] - r["start"] for r in cohort if r["outcome"] == "complete"),
        toProviderMs=percentiles(c["at"] - r["start"] for r, c in pairs),
        providerTtftMs=percentiles(c["first"] - c["at"] for _, c in pairs if "first" in c),
        firstDeliveryMs=percentiles(r["first"] - c["first"] for r, c in pairs if "first" in r and "first" in c),
        terminalMs=percentiles(r["stop"] - c["end"] for r, c in pairs if "stop" in r),
        cancelMs=percentiles(
            c["end"] - r["close"]
            for r, c in pairs
            if "close" in r and c["outcome"] == "disconnected" and c["end"] >= r["close"]
        ),
        originOutcomes=dict(Counter(c["outcome"] for _, c in pairs)),
        providerLagMs=percentiles(c["lag"] for _, c in pairs),
        writeBlockedMs=percentiles(c["block"] for _, c in pairs),
    )


def utilization(calls, start, end, slots):
    busy = sum(max(0, min(end, c["end"]) - max(start, c["at"])) for c in calls)
    return dict(
        peak=max((c["concurrent"] for c in calls if start <= c["at"] < end), default=0),
        busySeconds=round(busy, 4),
        utilization=round(busy / slots / (end - start), 5),
        startsPerSec=round(sum(start <= c["at"] < end for c in calls) / (end - start), 3),
    )


def summarize(name, rep, batch, world, direct=False):
    rows, calls, log, start, end = batch
    proof = reconcile(rows, calls, log, world.workers, world.topology, direct)
    metrics = stats(rows, calls, start, end)
    if not direct:
        participation = Counter(r.get("worker") for r in rows if start <= r["planned"] < end)
        metrics["workers"] = {
            f"{p}/{i}": participation[w]
            for w, (p, i, _) in world.workers.items()
        }
    groups = {
        k: stats([r for r in rows if r["group"] == k], calls, start, end)
        for k in sorted({r["group"] for r in rows})
    }
    load = {
        k: utilization([c for c in calls.values() if c["provider"] == k], start, end, capacity)
        for k, (capacity, _) in world.topology.items()
    }
    machine = resources(world.monitor.samples, start, end)
    costs = {}
    if machine:
        cpu = 1000 * sum(
            v["cpuCores"] for k, v in machine["roles"].items() if k == "runtime" or k.startswith("host-")
        )
        active = sum(c["busySeconds"] for c in load.values()) / (end - start)
        for key, value, denom in (
            ("cpuMillisPerSuccess", cpu, metrics["qps"]),
            ("redisPerSuccess", machine["redisOps"], metrics["qps"]),
            ("redisPerProviderSecond", machine["redisOps"], active),
            ("cpuMillisPerThousandEvents", cpu * 1000, metrics["ssePerSec"]),
            ("cpuMillisPerMiB", cpu * 2**20, metrics["bodyBytesPerSec"]),
        ):
            costs[key] = round(value / denom, 4) if denom and not direct else None
    issues = []
    if not machine or machine["maxGap"] > 3:
        issues.append("sampling")
    if machine.get("swapChanged"):
        issues.append("swap")
    if metrics["generatorMs"].get("p99", 0) > 100 and not metrics["outcomes"].get("refused"):
        issues.append("generatorLag")
    if metrics["providerLagMs"].get("p99", 0) > 100 and name not in ("slow", "stall"):
        issues.append("originLag")
    status = (
        "failed"
        if proof["errors"]
        else (
            "invalid"
            if issues
            else (
                "saturated"
                if any(k not in ("cancel", "slow_close", "stall_close", "complete") for k in metrics["outcomes"])
                else "measured"
            )
        )
    )
    return dict(
        case=name,
        repetition=rep,
        start=start,
        seconds=end - start,
        direct=direct,
        status=status,
        issues=issues,
        reconciliation=proof,
        metrics=metrics,
        groups=groups,
        providers=load,
        resources=machine,
        costs=costs,
    )


def append(path, record):
    with path.open("a") as out:
        out.write(json.dumps(record, separators=(",", ":"), allow_nan=False) + "\n")
