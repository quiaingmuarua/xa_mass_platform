"""Compare the actual Actions dependency results with the owner decisions."""
from __future__ import annotations

import json
import os
from pathlib import Path

from check_proof_selection import EXPECTED_FILTERS
from explain_proof_selection import prerequisites


# Inline checks are covered by the selection job. Consumers and producers
# expose their decisions using the workflow's existing snake_case outputs.
INLINE = {"android_consumer", "llm_capacity_checks", "evaluation_checks"}
DECISIONS = {key.replace("_", "-"): key for key in (EXPECTED_FILTERS - INLINE) | set(prerequisites(set()))}
DECISIONS["android-emulator-worker"] = DECISIONS.pop("android-emulator")
ALWAYS = {"changes", "docs-contract"}
RELEASE = "chat-release-consumer"


def evaluate(jobs: dict, *, manual: bool) -> list[str]:
    expected = ALWAYS | set(DECISIONS) | {RELEASE}
    if set(jobs) != expected:
        raise ValueError(f"Unaccounted or missing dependencies: {sorted(set(jobs) ^ expected)}")
    options = jobs["changes"]["outputs"]
    if options.get("preflight") != "success":
        raise ValueError("Missing selection and credential checks")
    results = []
    for job, task in sorted(jobs.items()):
        if job in DECISIONS:
            choice = options.get(DECISIONS[job])
            if choice not in {"true", "false"} or (manual and choice != "true"):
                raise ValueError(f"Missing or incomplete decision for {job}")
            selected = choice == "true"
        else:
            selected = job in ALWAYS or manual
        required = "success" if selected else "skipped"
        actual = task.get("result")
        if actual != required:
            raise ValueError(f"{job} expected {required}, got {actual}")
        results.append(f"- {job}: {actual}")

    android, runtime, usage, delivery = (options[k] for k in (
        "android_suite", "runtime_suite", "usage_evidence", "provider_delivery"))
    if (android not in {"all", "mixed", "batch-checks", "messages"}
            or runtime not in {"all", "package", "installation", "gateway"}
            or (usage, delivery) not in {("true", "true"), ("true", "false"), ("false", "true")}):
        raise ValueError("Missing or invalid proof stage decisions")
    if manual and (android, runtime, usage, delivery) != ("all", "all", "true", "true"):
        raise ValueError("Manual Proof requires every stage")
    if options.get("android_consumer") not in {"true", "false"}:
        raise ValueError("Missing Android SDK consumer decision")
    lanes = {lane for lane in EXPECTED_FILTERS if options.get(lane) == "true"}
    for producer, needed in prerequisites(lanes, android).items():
        if needed != (options[producer] == "true"):
            raise ValueError(f"{producer} disagrees with its consumers")

    wanted = set()
    if usage == "true":
        wanted.add("product-coexistence" if options["candidate_preview"] == "true" else "chat-provider")
    receipts = {job for job in ("product-coexistence", "chat-provider")
                if jobs[job].get("outputs", {}).get("usage_outcome") == "success"}
    if receipts != wanted:
        raise ValueError(f"Usage expected {sorted(wanted)}, got {sorted(receipts)}")
    return results


if __name__ == "__main__":
    results = evaluate(json.loads(os.environ["PROOF_JOBS"]),
                       manual=os.environ["GITHUB_EVENT_NAME"] == "workflow_dispatch")
    Path(os.environ["GITHUB_STEP_SUMMARY"]).write_text("\n".join(results) + "\n", encoding="utf-8")
