"""Join the load client, private ingress log, origin and verified execution receipt."""

from collections import Counter
import math

from . import report

VALID = {"achieved", "below_target", "saturated"}
LIMITS = (100, 250, 500, 1000, 5000)


def ingress(probes):
    result = {}
    for line in probes.splitlines():
        cid, status, upstream, limiter, *evidence = line.split()
        if cid == "-":
            continue
        if cid in result:
            raise ValueError("Repeated gateway submission")
        result[cid] = dict(status=int(status), upstream=upstream, limiter=limiter)
        if evidence:
            mid, wid = evidence
            result[cid].update(mid=None if mid == "-" else mid, worker=None if wid == "-" else wid)
    return result


def outcome(row):
    result = row["outcome"]
    if result == "http_429":
        gate = row.get("gateway", {})
        if gate.get("limiter") == "REJECTED":
            return "gateway_429"
        if gate.get("upstream") == "429":
            return "runtime_429"
    if result in ("http_504", "http_502"):
        return result + ("_bound" if row.get("worker") else "_no_binding_observed")
    if result == "incomplete":
        if not row.get("head"):
            return "unknown_submission" if "wireAt" in row else "client_before_write"
        return "stream_eof"
    return result


def bucket(rows, calls, start, end, metrics, direct):
    # Counts by arrival cohort include drain. Rates below count actual events inside the window.
    cohort = [r for r in rows if start <= r["planned"] < end]
    observed = [calls[r["cid"]] for r in rows if r["cid"] in calls]
    outcomes = Counter(outcome(r) for r in cohort)
    duration = end - start
    planned = len(cohort)
    metrics["withMessageId"] = metrics.pop("admitted")
    metrics.update(
        outcomes=dict(outcomes),
        planned=planned,
        withWorker=sum(bool(r.get("worker")) for r in cohort),
        withReceipt=sum(bool(r.get("receipt")) for r in cohort),
        closedOrigins=sum(calls.get(r["cid"], {}).get("outcome") == "complete" for r in cohort),
        offeredQps=planned / duration,
        submittedQps=sum(start <= r.get("wireAt", -1) < end for r in rows) / duration,
        providerStartQps=sum(start <= c["at"] < end for c in observed) / duration,
        cohortSuccess=outcomes["complete"] / planned,
        afterWindow=sum(r["outcome"] == "complete" and r["stop"] >= end for r in cohort),
        lateOffers=sum(r.get("offered", r["start"]) - r["planned"] > 0.100 for r in cohort),
        offerLagMs=report.percentiles(r.get("offered", r["start"]) - r["planned"] for r in cohort),
        enqueueMs=report.percentiles(r["wireAt"] - r["start"] for r in cohort if "wireAt" in r),
        providerDurationMs=report.percentiles(c["end"] - c["at"] for c in observed if start <= c["at"] < end),
        completionByMs={
            str(ms): sum(r["outcome"] == "complete" and r["stop"] - r["planned"] <= ms / 1000 for r in cohort)
            / planned
            for ms in LIMITS
        },
        timeoutRate=sum(n for k, n in outcomes.items() if k.startswith("http_504") or k == "client_timeout")
        / planned,
        rejectRate=sum(outcomes[k] for k in ("refused", "gateway_429", "runtime_429", "http_429")) / planned,
    )
    if not direct:
        metrics["verifiedQps"] = metrics["qps"]


def timeline(rows, calls, start, end):
    seconds = [Counter() for _ in range(round(end - start))]

    def point(t, name):
        if start <= t < end:
            seconds[int(t - start)][name] += 1

    def interval(a, b, name):
        # At each second's right edge, including work left over from warmup.
        for index in range(max(0, math.ceil(a - start) - 1), min(len(seconds), math.ceil(b - start) - 1)):
            seconds[index][name] += 1

    for r in rows:
        point(r["planned"], "planned")
        if "wireAt" in r:
            point(r["wireAt"], "submitted")
            interval(r["wireAt"], r["end"], "inFlight")
        if r["outcome"] == "complete":
            point(r["stop"], "complete")
        else:
            key = outcome(r)
            if key.startswith("http_504") or key == "client_timeout":
                key = "timeout"
            point(r.get("end", r["start"]), key)
    for c in calls.values():
        interval(c["at"], c["end"], "activeOrigins")
        point(c["at"], "originStarts")
    return [dict(second=i + 1, counts=dict(s)) for i, s in enumerate(seconds)]


def classify(metrics, errors, issues):
    if errors:
        return "failed"
    if issues:
        return "invalid"
    if metrics["rejectRate"]:
        return "saturated"
    if metrics["cohortSuccess"] != 1 or metrics["attainment"] < 0.99:
        return "below_target"
    return "achieved"


def analyze(name, rep, rate, w, batch, direct, ceiling):
    rows, calls, log, start, end = batch
    probes = ingress(w.probes)
    verified = set(report.RECEIPT.findall(log))
    receipt_ids = {v[0] for v in verified}
    for r in rows:
        if r["cid"] in probes:
            r["gateway"] = probes.pop(r["cid"])
        r["receipt"] = (r.get("mid"), r["model"], r.get("worker"), "200") in verified
        r["group"] = r["model"]
    result = report.summarize(name, rep, batch, w, direct)
    errors = result["reconciliation"]["errors"]
    if probes:
        errors["unmatchedIngress"] = len(probes)
    if not direct:
        for r in rows:
            if "http" in r and r.get("gateway", {}).get("status") != r["http"]:
                errors["gatewayEvidence"] = errors.get("gatewayEvidence", 0) + 1
            if r.get("http") in (400, 401, 403, 404) or 300 <= r.get("http", 0) < 400:
                errors["unexpectedAdmission"] = errors.get("unexpectedAdmission", 0) + 1
            if r.get("mid") in receipt_ids and r.get("worker") and not r["receipt"]:
                errors["wrongBinding"] = errors.get("wrongBinding", 0) + 1
    m = result["metrics"]
    bucket(rows, calls, start, end, m, direct)
    for model, group in result["groups"].items():
        bucket([r for r in rows if r["model"] == model], calls, start, end, group, direct)
    if (
        m["planned"] != rate * round(end - start)
        or sum(m["outcomes"].values()) != m["planned"]
        or any(g["planned"] * 2 != m["planned"] for g in result["groups"].values())
    ):
        errors["unaccounted"] = 1
    issues = result["issues"]
    if m["lateOffers"] or m["generatorMs"].get("p99", 0) > 100:
        if "generatorLag" not in issues:
            issues.append("generatorLag")
    if not direct and rate > ceiling:
        issues.append("outsideCalibration")
    if errors:
        for metrics in [m, *result["groups"].values()]:
            metrics["verifiedQps"] = None
    m["attainment"] = m["qps"] / rate if not errors else None
    result.update(
        target=rate,
        status=classify(m, errors, issues),
        valid=not (issues or errors),
        drainSeconds=max(0, max(r.get("end", r["start"]) for r in rows) - end),
        candidateCount=w.candidates,
        ingress=w.identity["gateway"],
        limits=sorted(k for k in m["outcomes"] if k != "complete") + issues + sorted(errors),
    )
    if not direct and result["resources"]:
        roles = result["resources"]["roles"]

        def cores(names):
            return sum(v["cpuCores"] for k, v in roles.items() if k.startswith(names))

        consumed = cores(("host-", "runtime"))
        harness = cores(("origin-", "load", "client"))
        total = sum(v["cpuCores"] for v in roles.values())
        result["costs"].update(
            verifiedPerCpuCore=m["qps"] / consumed if consumed and not errors else None,
            harnessCpuShare=harness / total if total else None,
            observedCores=total,
        )
    return result
