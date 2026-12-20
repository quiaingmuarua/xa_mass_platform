"""Download previous scheduled scalar records only. Extraction never writes archived paths."""

from io import BytesIO
import json
import os
from pathlib import Path
import subprocess
import sys
from zipfile import ZipFile, BadZipFile


def api(path):
    return subprocess.check_output(
        ["gh", "api", f"repos/{os.environ['GITHUB_REPOSITORY']}/actions/{path}"],
        stderr=subprocess.DEVNULL,
        timeout=35,
    )


def record(blob, run):
    with ZipFile(BytesIO(blob)) as archive:
        if archive.getinfo("run-record.json").file_size > 2**20:
            raise ValueError("Unexpected report size")
        data = json.loads(archive.read("run-record.json"))
    if (
        str(run["id"]) != data["runId"]
        or data["commit"] != run["head_sha"]
        or str(run["run_attempt"]) != data["attempt"]
        or data["event"] != "schedule"
    ):
        raise ValueError("Run identity mismatch")
    return data


def download(directory):
    directory.mkdir(parents=True, exist_ok=False)
    try:
        path = "workflows/xa-llm-streaming-performance.yml/runs?branch=main&event=schedule&status=completed&per_page=100"
        runs = json.loads(api(path))["workflow_runs"]
        for run in runs:
            rid = run["id"]
            if run["conclusion"] not in ("success", "failure") or str(rid) == os.environ["GITHUB_RUN_ID"]:
                continue
            name = f"streaming-performance-{rid}-{run['run_attempt']}"
            items = json.loads(api(f"runs/{rid}/artifacts?name={name}"))["artifacts"]
            if len(items) != 1 or items[0]["expired"] or items[0]["size_in_bytes"] > 16 * 2**20:
                continue
            try:
                data = record(api(f"artifacts/{items[0]['id']}/zip"), run)
            except (KeyError, ValueError, BadZipFile, subprocess.SubprocessError):
                (directory / "unavailable").touch()
                continue
            (directory / f"{rid:020}.json").write_text(json.dumps(data))
    except (OSError, ValueError, KeyError, subprocess.SubprocessError):
        (directory / "unavailable").touch()
        print("Historical comparison unavailable. Current measurements remain independent.")


if __name__ == "__main__":
    download(Path(sys.argv[1]))
