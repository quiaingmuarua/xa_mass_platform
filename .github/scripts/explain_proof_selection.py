#!/usr/bin/env python3
"""Explain which claim-driven proof lanes a Git diff selects."""

from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import subprocess
import sys

from check_proof_selection import EXPECTED_FILTERS, ROOT, lane_matches, load_filters


def prerequisites(lanes: set[str]) -> dict[str, bool]:
    apk = bool(lanes & {"android_consumer", "android_emulator"})
    preview = bool(lanes & {"chat_provider", "product_coexistence"})
    return {
        "android_apk": apk,
        "candidate_distributions": apk or preview or bool(lanes & {"independent_consumer", "runtime_distribution"}),
        "candidate_preview": preview,
    }


def capacity_checks_owner(lanes: set[str]) -> str:
    if "chat_provider" in lanes:
        return "chat-provider"
    return "changes" if "llm_capacity_checks" in lanes else "skipped"


def changed_paths(base: str) -> list[str]:
    result = subprocess.run(
        ["git", "diff", "--name-only", "--no-renames", f"{base}...HEAD"],
        cwd=ROOT,
        check=True,
        capture_output=True,
        text=True,
        encoding="utf-8",
    )
    return sorted(path for path in result.stdout.splitlines() if path)


def explain(base: str, filtered: set[str] | None = None, manual: bool = False) -> set[str]:
    filters = load_filters()
    paths = changed_paths(base)
    print(f"base={base}")
    print(f"changedFiles={len(paths)}")
    selected: dict[str, list[str]] = {}
    for path in paths:
        lanes = sorted(
            lane
            for lane, rules in filters.items()
            if lane_matches(path, rules)
        )
        print(f"file {path}: {', '.join(lanes) if lanes else 'no path-selected lane'}")
        for lane in lanes:
            selected.setdefault(lane, []).append(path)

    # paths-filter uses the event file list, including GitHub's PR rename semantics.
    # Local runs explain the repository diff. Manual dispatch always runs the full gate.
    lanes = set(selected) if filtered is None else filtered
    if manual:
        lanes = EXPECTED_FILTERS
    print("selectedLanes=" + (",".join(sorted(lanes - {"llm_capacity_checks"})) or "none"))
    print("llm_capacity_checks=" + capacity_checks_owner(lanes))
    for job, active in prerequisites(lanes).items():
        print(f"{job}={'selected' if active else 'skipped'}")
    print("always=changes,docs_contract,proof_gate")
    for lane in sorted(selected):
        print(f"reason {lane}: matched {len(selected[lane])} changed path(s)")
        for path in selected[lane]:
            print(f"  - {path}")
    return lanes


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Explain proof-lane selection for changes since a base ref."
    )
    parser.add_argument("--base", default="origin/main")
    parser.add_argument("--github-outputs", action="store_true",
                        help="Use the event's paths-filter selection and export producer job decisions")
    options = parser.parse_args()
    try:
        filtered = None
        if options.github_outputs:
            filtered = set(json.loads(os.environ["FILTERED_LANES"]))
            if not filtered <= EXPECTED_FILTERS:
                raise ValueError(f"Unexpected path filters: {sorted(filtered - EXPECTED_FILTERS)}")
        lanes = explain(options.base, filtered, os.environ.get("GITHUB_EVENT_NAME") == "workflow_dispatch")
        if options.github_outputs:
            with Path(os.environ["GITHUB_OUTPUT"]).open("a", encoding="utf-8") as output:
                print(f"capacity_checks_owner={capacity_checks_owner(lanes)}", file=output)
                for job, active in prerequisites(lanes).items():
                    print(f"{job}={str(active).lower()}", file=output)
        return 0
    except (KeyError, OSError, ValueError, subprocess.CalledProcessError) as error:
        print(f"Could not explain proof selection: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
