"""Copy the aggregate allowlist into an empty directory. Never upload the private tree."""

import json
from collections import Counter
import os
from pathlib import Path
import re
import shutil
import sys

FILES = (
    "summary.md",
    "summary.json",
    "cases.jsonl",
    "timeline.jsonl",
    "environment.json",
    "workload.json",
    "reconciliation.json",
    "run-record.json",
)
PRIVATE = re.compile(
    r'xak_|authorization|bearer |"(?:prompt|headers|apiKey|messages|commandLine|credential|cid|mid|sessionId|workerId|messageId|body|tool_result|secret|token)"\s*:',
    re.IGNORECASE,
)


def check_windows(source, summary):
    cases = [json.loads(line) for line in (source / "cases.jsonl").read_text().splitlines()]
    rep = "rep" if summary.get("schemaVersion") == 2 else "repetition"
    windows = {(c["case"], c[rep]): c["seconds"] for c in cases}
    if not windows or len(windows) != len(cases) or len(windows) != summary["windows"]:
        raise ValueError("Incomplete case evidence")
    expected = Counter(
        (name, rep, second)
        for (name, rep), seconds in windows.items()
        for second in range(1, int(seconds) + 1)
    )
    samples = Counter()
    for line in (source / "timeline.jsonl").read_text().splitlines():
        row = json.loads(line)
        samples[row["case"], row["rep"], row["second"]] += 1
    if samples != expected:
        raise ValueError("Missing or duplicate timeline samples")


def stage(source, public, status, commit):
    public.mkdir(parents=True, exist_ok=False)
    try:
        if status != "success":
            raise ValueError("Incomplete job")
        for name in FILES:
            path = source / name
            if path.is_symlink() or not path.is_file():
                raise ValueError("Missing report")
            data = path.read_text()
            if not data or PRIVATE.search(data):
                raise ValueError("Unexpected aggregate content")
            if name.endswith(".jsonl"):
                for line in data.splitlines():
                    json.loads(line)
            elif name.endswith(".json"):
                json.loads(data)
        meta = json.loads((source / "run-record.json").read_text())
        summary = json.loads((source / "summary.json").read_text())
        if meta["commit"] != commit or any(summary[k] != value for k, value in meta.items()):
            raise ValueError("Unexpected run identity")
        check_windows(source, summary)
        if meta.get("schemaVersion") == 2:
            from capacity.delivery_report import validate
            validate(source, meta, summary, json.loads((source / "reconciliation.json").read_text()))
        if not all(
            json.loads((source / "reconciliation.json").read_text())[k] for k in ("privacy", "cleanup")
        ):
            raise ValueError("Incomplete cleanup")
    except (KeyError, OSError, TypeError, ValueError, IndexError):
        failure = dict(
            schemaVersion=1,
            commit=commit,
            status="failed",
            eligible=False,
            runId=os.getenv("GITHUB_RUN_ID"),
            attempt=os.getenv("GITHUB_RUN_ATTEMPT"),
        )
        for name in ("summary.json", "run-record.json"):
            (public / name).write_text(json.dumps(failure) + "\n")
        (public / "summary.md").write_text(
            "Incomplete or unverified experiment. Check the failed job step.\n"
        )
        if status == "success":
            raise
        return
    for name in FILES:
        shutil.copyfile(source / name, public / name)


if __name__ == "__main__":
    if sys.argv[1] == "--gate":
        from capacity.delivery_report import gate
        gate(Path(sys.argv[2]))
    else:
        stage(Path(sys.argv[1]), Path(sys.argv[2]), os.environ["STATUS"], os.environ["GITHUB_SHA"])
