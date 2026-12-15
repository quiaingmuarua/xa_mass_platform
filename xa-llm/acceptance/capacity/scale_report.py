"""Keep one-window exploration and three independent confirmation results separate."""

from collections import Counter, defaultdict
import json
import statistics

from .challenge_metrics import VALID
from .challenge_report import save
from .publication import jsonl


def aggregate(rows):
    by_key = defaultdict(list)
    for row in rows:
        by_key[row["phase"], row["point"], row["target"]].append(row)
    groups = []
    for (phase, point, rate), group in by_key.items():
        eligible = [r for r in group if r["status"] in VALID]
        minimum = 2 if phase == "confirmation" else 1

        def middle(fn):
            numbers = [v for r in eligible if (v := fn(r)) is not None]
            return statistics.median(numbers) if len(numbers) >= minimum else None

        groups.append(
            dict(
                phase=phase,
                point=point,
                target=rate,
                settings=group[0]["settings"],
                repetitions=len(group),
                valid=len(eligible),
                statuses=dict(Counter(r["status"] for r in group)),
                stable=phase == "confirmation"
                and {r["repetition"] for r in group} == {1, 2, 3}
                and len(group) == 3
                and all(r["status"] == "achieved" for r in group),
                verifiedQps=middle(lambda r: r["metrics"]["verifiedQps"]),
                p99Ms=middle(lambda r: r["metrics"]["e2eMs"].get("p99")),
                rejectRate=middle(lambda r: r["metrics"]["rejectRate"]),
                timeoutRate=middle(lambda r: r["metrics"]["timeoutRate"]),
                success=middle(lambda r: r["metrics"]["cohortSuccess"]),
                cpuMs=middle(lambda r: r["costs"].get("cpuMillisPerSuccess")),
                redisPerSuccess=middle(lambda r: r["costs"].get("redisPerSuccess")),
                participants=middle(lambda r: r["participating"]),
                maxReservations=middle(lambda r: r["sessionBatch"]["peak"]),
                drainSeconds=middle(lambda r: r["drainSeconds"]),
            )
        )
    return groups


def deployment(w):
    record = {
        k: w[k]
        for k in (
            "phase",
            "point",
            "settings",
            "rep",
            "step",
            "rates",
            "failure",
            "startupSeconds",
            "ingress",
            "gateway",
            "initialSessions",
            "finalSessions",
            "idle",
            "idleTotals",
            "probes",
            "checks",
            "coldTimeout",
            "properties",
            "cleanup",
            "monitorDisabled",
        )
        if k in w
    }
    record["registered"] = sum(host.get("registered", 0) for host in w["startup"].values())
    record["verified"] = len(w.get("workerDigests", {}))
    record["hosts"] = w.get("startup", {})
    record["privacy"] = bool(
        w.get("redis", {}).get("complete")
        and w["redis"].get("positiveControl")
        and not any(w["redis"]["hitCounts"].values())
    )
    return record


def fmt(value):
    return "—" if value is None else f"{value:.2f}"


def publish(directory, state):
    groups = aggregate(state["results"])
    worlds = [deployment(w) for w in state["worlds"]]
    windows = list(jsonl(directory / "cases.jsonl"))
    complete = all(
        w.get("cleanup")
        and w["privacy"]
        and w["step"] == "complete"
        and w.get("monitorDisabled")
        and len(w["rates"]) == len(w["probes"])
        and w["verified"] == w["settings"]["workers"]
        for w in worlds
    )
    save(
        directory / "reconciliation.json",
        dict(
            complete=complete,
            worlds=worlds,
            windows=[dict(case=c["case"], rep=c["repetition"], **c["reconciliation"]) for c in windows],
        ),
    )
    valid = [r for r in state["results"] if r["status"] in VALID]
    peak = max(valid, key=lambda r: r["metrics"]["verifiedQps"], default=None)
    best = max((g["target"] for g in groups if g["stable"]), default=None)
    summary = dict(
        schemaVersion=1,
        coldTimeouts=[
            dict(point=w["point"], phase=w["phase"], rep=w["rep"]) for w in worlds if w.get("coldTimeout")
        ],
        priorInterruptions=(
            json.loads((directory / "interruptions.json").read_text())
            if (directory / "interruptions.json").exists()
            else []
        ),
        source=json.loads((directory / "environment.json").read_text())["commit"],
        complete=complete,
        ceilings=state["ceiling"],
        selected=state["selected"],
        groups=groups,
        stableRate=best,
        highestWindow=(
            dict(case=peak["case"], rep=peak["repetition"], verifiedQps=peak["metrics"]["verifiedQps"])
            if peak
            else None
        ),
    )
    save(directory / "summary.json", summary)
    lines = [
        "# XA LLM scale exploration",
        "",
        f"Source {summary['source']} · complete {complete}",
        f"Highest stable confirmed rate {best or 'unobserved'}/s. See reconciliation.json for idle resources and recovery.",
        f"Earlier interrupted environments: {len(summary['priorInterruptions'])}. "
        f"Additional cold timeouts: {len(summary['coldTimeouts'])}. Window scores never certify cold-start health.",
        "Each scan row is one observation. Confirmation rows use medians of at least two valid repetitions.",
        "",
        "|Phase|Point|Target/s|Valid|Verified/s|p99 ms|Refused %|Workers used|CPU ms/success|Redis/success|Stable|",
        "|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---|",
    ]
    for g in groups:
        lines.append(
            f"|{g['phase']}|{g['point']}|{g['target']}|{g['valid']}/{g['repetitions']}|"
            f"{fmt(g['verifiedQps'])}|{fmt(g['p99Ms'])}|{fmt(None if g['rejectRate'] is None else 100*g['rejectRate'])}|"
            f"{fmt(g['participants'])}|{fmt(g['cpuMs'])}|{fmt(g['redisPerSuccess'])}|{'yes' if g['stable'] else '—'}|"
        )
    (directory / "summary.md").write_text("\n".join(lines) + "\n")
    if not complete:
        raise ValueError("Incomplete qualification, evidence or cleanup")
