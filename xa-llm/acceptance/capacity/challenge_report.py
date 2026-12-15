"""Publish only aggregate evidence. Compare eligible scheduled runs, never private traces."""

from collections import Counter
from pathlib import Path
import hashlib
import json
import os
import statistics

from .challenge_metrics import VALID
from .publication import read, jsonl


def save(path, data):
    path.write_text(json.dumps(data, indent=2, allow_nan=False) + "\n")


def spread(values):
    items = [v for v in values if v is not None]
    return dict(
        n=len(items),
        median=statistics.median(items) if len(items) >= 2 else None,
        min=min(items, default=None),
        max=max(items, default=None),
    )


def scores(case):
    m = case["metrics"]
    return dict(
        verifiedQps=m["verifiedQps"],
        attainment=m["attainment"],
        p99Ms=m["e2eMs"].get("p99"),
        timeoutRate=m["timeoutRate"],
        rejectRate=m["rejectRate"],
        cohortSuccess=m["cohortSuccess"],
        cpuMs=case["costs"].get("cpuMillisPerSuccess"),
        redisOps=case["costs"].get("redisPerSuccess"),
    )


def aggregate(cases):
    result = {}
    for name in sorted({c["case"] for c in cases if not c["direct"]}):
        group = [c for c in cases if c["case"] == name]
        valid = [scores(c) for c in group if c["status"] in VALID]
        result[name] = dict(
            target=group[0]["target"],
            statuses=dict(Counter(c["status"] for c in group)),
            stable=len(group) == 3 and all(c["status"] == "achieved" for c in group),
            valid=len(valid),
            limits=sorted({k for c in group for k in c["limits"]}),
            measures={k: spread([r[k] for r in valid]) for k in scores(group[0])},
        )
    return result


def compare(record, history):
    skipped = Counter()
    matches = []
    if history:
        for path in sorted(history.glob("*.json"), reverse=True):
            try:
                prev = read(path)
                if (
                    prev["settingsSha256"] != record["settingsSha256"]
                    or prev["machine"] != record["machine"]
                    or prev["event"] != "schedule"
                    or not prev["eligible"]
                    or prev["schemaVersion"] != record["schemaVersion"]
                ):
                    skipped["configurationOrRunner"] += 1
                    continue
                matches.append(prev)
            except (ValueError, KeyError, OSError):
                skipped["unreadable"] += 1
    deltas = {}
    for name, row in record["cases"].items():
        if row["valid"] < 2:
            continue
        earlier = [p for p in matches if p["cases"].get(name, {}).get("valid", 0) >= 2][:7]
        delta = {}
        for key, item in row["measures"].items():
            older = [p["cases"][name]["measures"][key]["median"] for p in earlier]
            values = [v for v in older if v is not None]
            if values and item["median"] is not None:
                median = statistics.median(values)
                delta[key] = dict(n=len(values), median=median, change=item["median"] - median)
        deltas[name] = dict(runIds=[p["runId"] for p in earlier], differences=delta)
    return dict(
        skipped=dict(skipped),
        byCase=deltas,
        available=len(matches),
        incomplete=bool(history and (history / "unavailable").exists()),
    )


def validate(spec, worlds, cases):
    expected = Counter(
        (f"{'stream' if s['config']=='challenge' else s['config']}-{rate}", s["rep"])
        for s in spec["plan"]
        for rate in s["rates"]
    )
    expected.update((name, 1) for name in ["sdk-control", "light-control", "direct-1250"])
    if any(c["case"] == "direct-1250" and c["status"] != "achieved" for c in cases):
        expected.update((f"direct-{n}", 1) for n in (100, 250, 500, 1000))
    if expected != Counter((r["case"], r["repetition"]) for r in cases):
        raise ValueError("Missing or duplicate windows")
    if len(worlds) != len(spec["plan"]) or any(r["status"] == "failed" for r in cases):
        raise ValueError("Execution failure or missing deployment")
    for w in worlds:
        if not (
            w.get("cleanup")
            and w.get("monitorDisabled")
            and w["redis"]["complete"]
            and w["redis"]["positiveControl"]
            and not any(w["redis"]["hitCounts"].values())
            and len(w["probes"]) == len(w["rates"])
            and len(w["workerDigests"]) == 64
        ):
            raise ValueError("Missing resource, privacy or cleanup evidence")


def fmt(n):
    return "—" if n is None else f"{n:.3f}"


def markdown(summary, cases):
    trend = summary["history"]
    ceiling = summary["directCeiling"]
    highest = max(
        (c["target"] for k, c in summary["cases"].items() if k.startswith("stream-") and c["stable"]),
        default=None,
    )
    lines = [
        "# XA LLM Streaming Performance",
        "",
        f"Commit {summary['commit']} · {summary['source']} · {summary['machine']['cpu']}",
        f"Direct calibration up to {ceiling}/s. Highest stable main rate {highest or 'unobserved'}.",
        "Stable requires three achieved windows. QPS counts verified stops in the window.",
        "",
        "## 1,000/s main challenge",
        "",
    ]
    kilo = [c for c in cases if c["case"] == "stream-1000"]
    if not kilo:
        lines.append("Not selected.")
    for c in kilo:
        m = c["metrics"]
        lines += [
            f"- Repeat {c['repetition']} **{c['status']}** · {m['verifiedQps']:.2f}/s · "
            f"{m['attainment']:.2%} · {m['submitted']}/{m['planned']} submitted, "
            f"{m['started']} reached origin, {m['withReceipt']} receipts, {m['complete']} complete after drain. "
            f"Outcomes {m['outcomes']}. Validity issues {c['issues']}.",
            "  "
            + " · ".join(
                f"{k} {v['verifiedQps']:.2f}/s, {v['complete']}/{v['planned']} complete"
                for k, v in c["groups"].items()
            ),
        ]
    lines += [
        "",
        "## Individual windows",
        "",
        "|Case|Rep|Verdict|Planned|Submitted|Verified/s¹|Cohort success|p99 ms|CPU ms/success|Redis/success|Limits|",
        "|---|---:|---|---:|---:|---:|---:|---:|---:|---:|---|",
    ]
    for c in cases:
        m = c["metrics"]
        lines.append(
            f"|{c['case']}|{c['repetition']}|{c['status']}|{m['planned']}|{m['submitted']}|"
            f"{m['qps']:.2f}|{m['cohortSuccess']:.2%}|{fmt(m['e2eMs'].get('p99'))}|"
            f"{fmt(c['costs'].get('cpuMillisPerSuccess'))}|{fmt(c['costs'].get('redisPerSuccess'))}|"
            f"{', '.join(c['limits'])}|"
        )
    lines += [
        "",
        "¹ Direct rows count client completions only. Invalid windows are excluded from comparisons.",
        "CPU includes Runtime and Hosts. The cohort includes drain. All failed attempts consume resources.",
        "",
        "## Changes from comparable scheduled runs",
        "",
        f"Matching records {trend['available']}. Exclusions {trend['skipped']}. "
        f"History retrieval incomplete {trend['incomplete']}.",
    ]
    for name, item in trend["byCase"].items():
        if item["differences"]:
            changes = ", ".join(f"{k} {v['change']:+.4g}" for k, v in item["differences"].items())
            lines.append(f"- {name} vs {len(item['runIds'])} earlier runs · {changes}")
    if not any(item["differences"] for item in trend["byCase"].values()):
        lines.append("Insufficient comparable history.")
    return "\n".join(lines) + "\n"


def publish(path, history=None):
    path = Path(path)
    env = read(path / "environment.json")
    spec = read(path / "workload.json")
    worlds = read(path / "worlds.json")
    cases = list(jsonl(path / "cases.jsonl"))
    validate(spec, worlds, cases)
    ident = hashlib.sha256(json.dumps(spec, sort_keys=True).encode()).hexdigest()
    meta = dict(
        schemaVersion=1,
        runId=os.getenv("GITHUB_RUN_ID"),
        attempt=os.getenv("GITHUB_RUN_ATTEMPT"),
        event=os.getenv("GITHUB_EVENT_NAME", "local"),
        commit=env["commit"],
        settingsSha256=ident,
        source="source" if spec["source"] else "release",
        workload=spec["version"],
        machine={k: env[k] for k in ("cpu", "affinity", "limits", "nofile")},
        calibration=env["calibration"],
        inputs=env["releases"],
        cases=aggregate(cases),
        eligible=spec["source"] and len(spec["plan"]) == 9 and spec["diagnostic"] == "off",
        directCeiling=max(
            (r["target"] for r in cases if r["direct"] and r["status"] == "achieved"), default=0
        ),
    )
    meta["artifact"] = (
        f"streaming-performance-{meta['runId']}-{meta['attempt']}" if meta["runId"] else "local"
    )
    save(
        path / "reconciliation.json",
        dict(
            cleanup=True,
            privacy=True,
            worlds=len(worlds),
            workersPerWorld=[len(w["workerDigests"]) for w in worlds],
            windows=[dict(case=c["case"], rep=c["repetition"], **c["reconciliation"]) for c in cases],
        ),
    )
    save(path / "run-record.json", meta)
    summary = dict(meta, history=compare(meta, history), windows=len(cases))
    save(path / "summary.json", summary)
    (path / "summary.md").write_text(markdown(summary, cases))
    print("Challenge evidence complete", summary["windows"], flush=True)
