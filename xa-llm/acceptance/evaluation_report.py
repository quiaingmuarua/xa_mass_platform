"""Safe, additive evaluation records. Amounts use a fixed reference price, never a bill."""
from collections import Counter
from datetime import datetime, timezone
import json
import os
from pathlib import Path
from hashlib import sha256
import subprocess
import time

import anthropic
from coding_host import MODELS, check
from evaluation_tasks import BENCHMARK

FLASH = MODELS["deepseek-tools"]
QWEN = ("qwen3-0.6b", "qwen3-1.7b")
PRICE = dict(version="2026-12-14-peak", currency="CNY", unit="millionTokens",
             url="https://api-docs.deepseek.com/zh-cn/quick_start/pricing/",
             read=0.04, miss=2, output=8)
OBSERVATIONS = Path(__file__).parent / "observations"
DEPLOYMENT = OBSERVATIONS / "2026-12-23-v4.29.0-staging/summary.json"
WORKER_BASELINE = OBSERVATIONS / "2026-12-16-v4.24.0-staging/summary.json"


def digest(value):
    return sha256(value.encode()).hexdigest()


def utc_hour():
    return int(time.time() // 3600)


class Ledger:
    """One exclusive batch. Recovery never replays a partially sent task."""
    def __init__(self, path, mode, hour):
        self.hour = hour if mode == "hourly" else None
        self.limits = {FLASH: 8, **dict.fromkeys(QWEN, 1)} if mode == "hourly" else {FLASH: 36}
        self.used = Counter()
        self.ids = set()
        self.path = path
        path.parent.mkdir(exist_ok=True, parents=True, mode=0o700)
        self.write("x", dict(utcHour=self.hour, limits=self.limits))
        fd = os.open(path.parent, os.O_RDONLY)
        try:
            os.fsync(fd)
        finally:
            os.close(fd)

    def write(self, mode, data):
        with self.path.open(mode) as stream:
            stream.write(json.dumps(data) + "\n")
            stream.flush()
            os.fsync(stream.fileno())

    def reserve(self, model, task, turn, max_tokens):
        check(self.hour is None or utc_hour() == self.hour, "Expired hourly slot")
        check(0 < max_tokens <= (2048 if model == FLASH else 32) and self.used[model] < self.limits.get(model, 0)
              and (task, turn) not in self.ids, "Invalid reservation")
        self.write("a", dict(model=model, task=task, turn=turn))
        self.ids.add((task, turn))
        self.used[model] += 1

    def summary(self):
        return {k: dict(limit=v, submitted=self.used[k], remaining=v-self.used[k]) for k, v in self.limits.items()}


def usage(row, final):
    """Only the final cumulative DeepSeek usage is billable evidence."""
    for field in ("input_tokens", "output_tokens", "cache_read_input_tokens", "cache_creation_input_tokens"):
        value = final.get(field)
        row[field] = value if type(value) is int and value >= 0 else None
    i, o, r, w = (row[k] for k in ("input_tokens", "output_tokens", "cache_read_input_tokens",
                                  "cache_creation_input_tokens"))
    row["totalInput"] = None if None in (i, r, w) else i + r + w
    row["normalizedCny"] = (round((i * PRICE["miss"] + o * PRICE["output"] + r * PRICE["read"]) / 1e6, 8)
                            if row["model"] == FLASH and w == 0 and None not in (i, o, r) else None)


def ratio(n, d):
    return round(n/d, 6) if d else None


def cache(rows):
    known = [r for r in rows if r.get("totalInput") is not None]
    read = sum(r["cache_read_input_tokens"] for r in known)
    total = sum(r["totalInput"] for r in known)
    return dict(requests=len(rows), observed=len(known), read=read, totalInput=total, hit=ratio(read, total),
                knownSavingsCny=round(read*(PRICE["miss"]-PRICE["read"])/1e6, 8))


def metric(n, d):
    return dict(numerator=n, denominator=d, rate=ratio(n, d))


def aggregate(tasks, rows):
    passed = {t["id"] for t in tasks if t["outcome"] == "passed"}
    complete = [r for r in rows if r["terminal"] == "complete"]
    known = [r for r in rows if r.get("normalizedCny") is not None]
    subtotal = round(sum(r["normalizedCny"] for r in known), 8)
    failed = round(sum(r["normalizedCny"] for r in known if r["task"] not in passed), 8)
    cost = subtotal if len(rows) == len(known) and rows else None
    return dict(
        completion=metric(len(passed), len(tasks)),
        correctness=metric(len(passed), sum(t["outcome"] in ("passed", "incorrect_answer", "test_failed") for t in tasks)),
        tools=metric(sum(bool(r.get("validTool")) for r in rows), 2 * len(tasks)),
        execution=metric(len(complete), len(rows)),
        coverage=metric(sum(t["outcome"] not in ("evaluation_error", "not_run", "evidence_invalid")
                            for t in tasks), len(tasks)),
        outcomes=dict(Counter(t["outcome"] for t in tasks)),
        cost=dict(knownCny=subtotal, totalCny=cost, failedCny=failed if cost is not None else None,
                  perPlannedCny=round(cost/len(tasks), 8) if cost is not None and tasks else None,
                  perSuccessCny=round(cost/len(passed), 8) if cost is not None and passed else None,
                  executionsPerSuccess=ratio(len(rows), len(passed)), usageCoverage=metric(len(known), len(rows))),
        cache=dict(overall=cache(rows), first=cache([r for r in rows if r["turn"] == 1]),
                   followUp=cache([r for r in rows if r["turn"] == 2]),
                   **{k: cache([r for r in rows if r.get("relation") == k]) for k in ("same", "cross")}),
        transitions=dict(Counter(r["relation"] for r in rows if r.get("relation"))),
        tokens={k: sum(r.get(k) or 0 for r in known) if known else None for k in
                ("input_tokens", "output_tokens", "cache_read_input_tokens", "cache_creation_input_tokens")},
        workers=dict(Counter(f"{r['provider']}/{r['replica']}" for r in rows if r.get("provider"))))


def markdown(report):
    def display(v):
        return "unknown" if v is None else str(v)
    def fraction(metric):
        return f"{metric['numerator']}/{metric['denominator']}"
    a = report["flash"]
    cost = a["cost"]
    lines = ["## XA LLM · " + report["mode"], report["startedAt"] + " · " + report["benchmarkVersion"],
             "", f"Run **{report['runStatus']}** · Evidence **{report['evidenceStatus']}** · Stage {report['stage']}",
             "", "### Quality", "", "| Group | Passed | Correct | Tools | Complete streams | Coverage |",
             "|---|---|---|---|---|---|"]
    for label, stats in {"Flash": a, **report["families"], **report["conditions"]}.items():
        lines.append("| " + label + " | " + " | ".join(fraction(stats[k]) for k in
                     ("completion", "correctness", "tools", "execution", "coverage")) + " |")
    lines += ["", "### Standardized cost (CNY)", "",
              f"Total {display(cost['totalCny'])} · per success {display(cost['perSuccessCny'])} · "
              f"failed tasks {display(cost['failedCny'])} · usage {fraction(cost['usageCoverage'])}",
              "", *[f"- {label} · {display(group['cost']['totalCny'])} CNY"
                    for label, group in {**report["families"], **report["conditions"]}.items()],
              "", "### Cache", "", "| Segment | Read / input tokens | Hit | Observed |", "|---|---|---|---|"]
    for k, c in a["cache"].items():
        value = "unknown" if c["hit"] is None else f"{c['hit']:.1%}"
        lines.append(f"| {k} | {c['read']} / {c['totalInput']} | {value} | {c['observed']}/{c['requests']} |")
    lines += ["", "### Scheduling and reference probes", ""]
    if "expectedDeployment" in report:
        base = report["expectedDeployment"]
        lines.append(f"- Deployment baseline · Runtime {base['runtime']} · external Host {base['host']}")
        if "builtInRevision" in base:
            lines.append(f"- Built-in supply revision {base['builtInRevision']} · observed {base['builtInObservedAt']}"
                         f" · {base['workerIdentities']} identities in the combined baseline")
    lines += [f"- Worker association failed · {reason} · {count}" for reason, count in report.get("bindingErrors", {}).items()]
    lines += [f"- {k} · {v} executions" for k, v in a["workers"].items()]
    lines += [f"- {k} · {v}" for k, v in report["reference"].items()]
    lines += ["", "### Tasks", ""] + [f"- {t['id']} · {t['name']} · {t['arm']} · {t.get('verification', t['outcome'])}"
                                      for t in report["tasks"]]
    lines += ["", "### Budget", ""] + [f"- {k} · {v['submitted']}/{v['limit']}" for k, v in report["budget"].items()]
    return "\n".join(lines) + "\n"


def initial(mode):
    commit = os.getenv("GITHUB_SHA") or subprocess.run(["git", "rev-parse", "HEAD"], capture_output=True,
                                                       text=True).stdout.strip()
    return dict(schemaVersion=1, benchmarkVersion=BENCHMARK, price=PRICE, mode=mode, sdk=anthropic.__version__,
                startedAt=datetime.now(timezone.utc).isoformat(), callerCommit=commit,
                runId=os.getenv("GITHUB_RUN_ID"), attempt=os.getenv("GITHUB_RUN_ATTEMPT"),
                runStatus="failed", stage="setup", evidenceStatus="incomplete", tasks=[], budget={})


def publish(path, report, executions):
    tasks = report["tasks"]
    rows = [r for r in executions if r["model"] == FLASH]
    for t in tasks:
        group = [r for r in rows if r["task"] == t["id"]]
        t.update(executions=len(group), normalizedCny=aggregate([t], group)["cost"]["totalCny"])
    def split(key):
        result = {}
        for value in sorted({t[key] for t in tasks}):
            items = [t for t in tasks if t[key] == value]
            selected = {t["id"] for t in items}
            result[value] = aggregate(items, [r for r in rows if r["task"] in selected])
        return result
    report.update(taskOutcome=dict(Counter(t["outcome"] for t in tasks)), flash=aggregate(tasks, rows),
                  bindingErrors=dict(Counter(r["bindingError"] for r in executions if r.get("bindingError"))),
                  families=split("family"), conditions=split("arm"),
                  reference={r["model"]: r["terminal"] for r in executions if r["model"] in QWEN},
                  finishedAt=datetime.now(timezone.utc).isoformat())
    for name, data in (("tasks", tasks), ("executions", executions)):
        (path / (name + ".jsonl")).write_text("".join(json.dumps(x) + "\n" for x in data))
    for name, data in (("summary", report), ("budget", report["budget"])):
        (path / (name + ".json")).write_text(json.dumps(data, indent=2) + "\n")
    (path / "summary.md").write_text(markdown(report), encoding="utf-8")
