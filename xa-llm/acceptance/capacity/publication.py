"""Offline projection. A private directory may contain raw traces and JFR. Publish only named redacted files."""

from collections import Counter, defaultdict
import hashlib
import json
from pathlib import Path
from statistics import median


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def jsonl(path):
    with path.open(encoding="utf-8") as source:
        for line in source:
            yield json.loads(line)


def occupancy(rows, start, end):
    """Time at each upstream concurrency. Provider activity never proves Kernel eligibility."""
    changes = [(start, 0), (end, 0)]
    for origin in rows:
        left, right = max(start, origin["at"]), min(end, origin["end"])
        if right > left:
            changes.extend([(left, 1), (right, -1)])
    previous, active = start, 0
    for timestamp, step in sorted(changes):
        if timestamp > previous:
            yield previous, timestamp, active
        previous = timestamp
        active += step


def contention(case, rows):
    """Compare each short failure with the windows in which B filled every compatible slot."""
    result = {}
    start, end = case["start"], case["start"] + case["seconds"]
    for group, side, slots in (("A", "left", 12), ("C", "right", 4)):
        failures = [
            r for r in rows if r["group"] == group and r["outcome"] != "complete" and start <= r["planned"] < end
        ]
        until = max([end] + [r["end"] for r in failures])
        busy = [r["origin"] for r in rows if r["origin"]]
        shared = [
            r["origin"] for r in rows if r["group"] == "B" and r["origin"] and r["origin"]["provider"] == side
        ]
        full = [(lo, hi) for lo, hi, n in occupancy(shared, start, until) if n == slots]
        seconds = [sum(max(0, min(r["end"], hi) - max(r["start"], lo)) for lo, hi in full) for r in failures]
        other = [o for o in busy if o["provider"] != side]
        peak_elsewhere = max((n for lo, hi in full for _, _, n in occupancy(other, lo, hi)), default=None)
        result[group] = dict(
            failures=len(failures),
            failedBeforeProvider=sum(not r["origin"] for r in failures),
            http504=sum(r["outcome"] == "http_504" for r in failures),
            allSlotsBusyWithBSeconds=round(sum(min(hi, end) - lo for lo, hi in full if lo < end), 3),
            longestFullSeconds=round(max((hi - lo for lo, hi in full), default=0), 3),
            failuresOverlappingFullMoreThan4800ms=sum(s > 4.8 for s in seconds),
            peakOtherOriginWhileFull=peak_elsewhere,
        )
    return result


def shared_observations(path, cases):
    if not any(c["case"].startswith("shared-") for c in cases):
        return
    groups = defaultdict(list)
    with (path / "trace.jsonl").open() as trace:
        for line in trace:
            if "shared-" in line:
                row = json.loads(line)
                groups[row["case"], row["rep"]].append(row)
    for c in cases:
        if c["case"].startswith("shared-"):
            rows = groups[c["case"], c["repetition"]]
            if len(rows) != c["reconciliation"]["offered"]:
                raise ValueError("Missing contention data")
            c["contention"] = contention(c, rows)


def med(seq):
    data = [x for x in seq if x is not None]
    return round(median(data), 5) if data else None


def key_metrics(cases):
    # Do not aggregate tail samples across windows of different size. These are medians of case percentiles.
    metrics = [c["metrics"] for c in cases]
    keys = ("qps", "ssePerSec", "deltasPerSec", "bodyBytesPerSec", "encodedBytesPerSec")
    result = {k: med(r[k] for r in metrics) for k in keys}
    result.update(
        {
            k: med(c["costs"].get(k) for c in cases)
            for k in (
                "cpuMillisPerSuccess",
                "redisPerSuccess",
                "redisPerProviderSecond",
                "cpuMillisPerThousandEvents",
                "cpuMillisPerMiB",
            )
        }
    )
    for field in (
        "ttftMs",
        "toProviderMs",
        "e2eMs",
        "firstDeliveryMs",
        "terminalMs",
        "generatorMs",
        "providerLagMs",
    ):
        result[field] = {k: med(r[field].get(k) for r in metrics) for k in ("p50", "p95", "p99", "max")}
    result["providerUtilization"] = (
        {name: med(c["providers"][name]["utilization"] for c in cases) for name in cases[0]["providers"]}
        if cases and not cases[0]["direct"]
        else {}
    )
    result["cpuCores"] = (
        {
            name: med(c["resources"]["roles"][name]["cpuCores"] for c in cases)
            for name in ("runtime", "redis", "nginx")
        }
        if cases
        else {}
    )
    result["redisOps"] = med(c["resources"]["redisOps"] for c in cases)
    result["hostCores"] = med(
        sum(v["cpuCores"] for k, v in c["resources"]["roles"].items() if k.startswith("host-")) for c in cases
    )
    result["groups"] = {}
    if cases:
        for name in cases[0]["groups"]:
            groups = [c["groups"][name] for c in cases]
            result["groups"][name] = dict(
                ttftP95=med(g["ttftMs"].get("p95") for g in groups),
                providerP95=med(g["toProviderMs"].get("p95") for g in groups),
                complete=sum(g["complete"] for g in groups),
                offered=sum(g["offered"] for g in groups),
            )
    return result


def compact(c):
    keep = (
        "case",
        "repetition",
        "seconds",
        "status",
        "issues",
        "direct",
        "size",
        "loads",
        "providers",
        "reconciliation",
        "recovery",
        "backpressureObserved",
        "receivePressure",
        "costs",
        "contention",
    )
    item = {k: c[k] for k in keep if k in c}
    item["metrics"] = c["metrics"]
    if len(c["groups"]) > 1:
        item["groups"] = c["groups"]
    m = c["resources"]
    item["resources"] = {k: v for k, v in m.items() if k != "roles"}
    for name, row in m.get("roles", {}).items():
        if not name.startswith(("client", "directClient")):
            item["resources"][name] = row
    item["resources"]["generatorCores"] = round(
        sum(
            v["cpuCores"]
            for k, v in m.get("roles", {}).items()
            if k.startswith("directClient" if c["direct"] else "client")
        ),
        5,
    )
    if "fiveMinuteWindows" in c:
        item.update(fiveMinuteWindows=c["fiveMinuteWindows"], idle=c["idle"])
    return item


def summarize(cases):
    sets = defaultdict(list)
    for row in cases:
        sets[row["case"]].append(row)
    results = {}
    for key, group in sets.items():
        valid = [r for r in group if r["status"] in ("measured", "saturated") and r["resources"]]
        results[key] = dict(
            statuses=dict(Counter(c["status"] for c in group)),
            usable=len(valid),
            observations=len(group),
            qpsRuns=[r["metrics"]["qps"] for r in group],
            median=key_metrics(valid),
        )
    for name in ("short", "standard"):
        start = results.get(name + "-8", {}).get("median", {}).get("qps")
        for n in (8, 16, 32, 64):
            entry = results.get(name + "-" + str(n))
            if entry and start and entry["median"]["qps"] is not None:
                entry["median"]["scalingEfficiency"] = round(entry["median"]["qps"] / start * 8 / n, 4)
    return results


def display(value):
    return "—" if value is None else f"{value:.3f}".rstrip("0").rstrip(".")


def table(heads, rows):
    return [
        "",
        "| " + " | ".join(heads) + " |",
        "|" + "---|" * len(heads),
        *["| " + " | ".join(str(x) if isinstance(x, str) else display(x) for x in row) + " |" for row in rows],
        "",
    ]


def markdown(data):
    lines = [
        "# XA LLM streaming capacity",
        "",
        "Local release-pair experiment. Medians use measured and saturated repetitions only. "
        "Individual results retain invalid runs. Tails are medians of per-window percentiles. "
        "Closed-loop rates include demand stalls. The 64-session limit remains enabled.",
        "",
        "## Windows and delivery",
    ]
    lines += table(
        ["Case", "Usable", "Complete/s", "SSE/s", "TTFT p95 ms", "E2E p99 ms", "CPU ms/success", "Redis/success"],
        (
            (
                key,
                f"{item['usable']}/{item['observations']}",
                m["qps"],
                m["ssePerSec"],
                m["ttftMs"]["p95"],
                m["e2eMs"]["p99"],
                m["cpuMillisPerSuccess"],
                m["redisPerSuccess"],
            )
            for key, item in data.items()
            for m in [item["median"]]
        ),
    )
    lines += [
        "## Shared capacity",
        "",
        "Each model's request cohort includes the drain. The hop to the Provider includes admission and delivery.",
    ]
    if any(key.startswith("shared") for key in data):
        lines += table(
            ["Case", "Model", "Complete/offered", "Time to Provider p95 ms", "TTFT p95 ms"],
            (
                (key, name, str(g["complete"]) + "/" + str(g["offered"]), g["providerP95"], g["ttftP95"])
                for key, item in data.items()
                if key.startswith("shared")
                for name, g in sorted(item["median"]["groups"].items())
            ),
        )
    lines += ["## Scaling at fixed JVM settings"]
    lines += table(
        ["Case", "Efficiency vs 8", "Origin utilization", "Runtime cores", "Host cores", "Redis ops/s"],
        (
            (
                key,
                m["scalingEfficiency"],
                m["providerUtilization"].get("primary"),
                m["cpuCores"].get("runtime"),
                m["hostCores"],
                m["redisOps"],
            )
            for key, item in data.items()
            for m in [item["median"]]
            if "scalingEfficiency" in m
        ),
    )
    return "\n".join(lines)


def publish(path):
    cases = list(jsonl(path / "cases.jsonl"))
    shared_observations(path, cases)
    env = read(path / "environment.json")
    config = read(path / "workload.json")
    worlds = read(path / "worlds.json")
    expected = Counter({c["name"]: c["repetitions"] for c in config["cases"]})
    if Counter(c["case"] for c in cases) != expected or not all(
        w.get("cleanup")
        and w.get("monitorDisabled")
        and w["redis"]["positiveControl"]
        and w["redis"]["complete"]
        and not any(w["redis"]["hitCounts"].values())
        for w in worlds
    ):
        raise ValueError("Incomplete cases, cleanup or privacy witness")
    data = summarize(cases)
    identity = hashlib.sha256(json.dumps(config, sort_keys=True).encode()).hexdigest()
    counts = Counter(c["status"] for c in cases)
    summary = dict(
        schemaVersion=1,
        machine=env["cpu"],
        releases=env["releases"],
        runCommit=env["commit"],
        settingsSha256=identity,
        windows=len(cases),
        counts=dict(counts),
        cases=data,
    )
    full = [r for r in cases if not r["direct"]]
    checks = {
        k: sum(r["reconciliation"][k] for r in full)
        for k in ("offered", "withMessage", "provider", "receipts", "complete")
    }
    checks.update(
        excludesDirect=True,
        includesWarmupAndDrain=True,
        errors=[
            [r["case"], r["repetition"], r["reconciliation"]["errors"]]
            for r in full
            if r["reconciliation"]["errors"]
        ],
    )
    for name, record in (("summary", summary), ("reconciliation", checks)):
        (path / (name + ".json")).write_text(json.dumps(record, indent=2) + "\n")
    (path / "summary.md").write_text(markdown(data), encoding="utf-8")
    with (path / "window-summary.jsonl").open("w") as out:
        for c in cases:
            out.write(json.dumps(compact(c), separators=(",", ":")) + "\n")
    with (path / "resources.jsonl").open("w") as out:
        for w in worlds:
            for row in jsonl(path / f"world-{w['index']}" / "resources.jsonl"):
                out.write(json.dumps(dict(world=w["index"], **row), separators=(",", ":")) + "\n")
    issues = [c for c in cases if c["issues"] or c["status"] != "measured"]
    lines = [
        "# Review queue",
        "",
        "Only non-measured windows and explicit diagnostic flags are listed below.",
        "",
        *[
            f"- {r['case']} #{r['repetition']} · {r['status']} · {', '.join(r['issues']) or r['metrics']['outcomes']}"
            for r in issues
        ],
    ]
    (path / "findings.md").write_text("\n".join(lines) + "\n")
    print(dict(counts))


if __name__ == "__main__":
    import sys

    publish(Path(sys.argv[1]))
