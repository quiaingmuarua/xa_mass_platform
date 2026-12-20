#!/usr/bin/env python3
"""Explain which claim-driven proof lanes a Git diff selects."""

from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import subprocess
import sys

from check_proof_selection import EXPECTED_FILTERS, ROOT, lane_matches, load_filters, matches


# Subsets of the existing job, not additional jobs. Unknown shared inputs take the full path.
CHAT_RISKS = {
    "repair": ("**/Repair*.java", "**/repair_task.py", "**/coding_project.py", "**/coding_host.py"),
    "gatewayOnly": ("**/AccessKeyFilter.java", "**/Usage*.java", "**/ClientModels.java", "**/TaskCaller.java",
                    "**/ChatStreamingHandler.java", "**/ApiProviderConfig.java", "**/Consumption*.java",
                    "transport/java-worker/**", "transport/worker-core/**", "transport/worker-delivery-contract/**",
                    "distribution/worker-sdk/**",
                    "**/Message*.java", "**/CallObserver.java", "**/InMemoryCallObserver.java",
                    "**/ProviderAffinity.java", "**/TaskRpcStream*.java", "**/Stream*.java",
                    "**/gateway_process.py", "**/consume_release.py", "**/requirements-sdk.txt",
                    "**/acceptance/java/**", "**/sdk_evidence.py", "**/messages_proof.py"),
    "members": ("**/Member*.java", "**/UserDirectory.java", "**/TaskCaller.java", "**/UserController.java",
                "**/AccessKeyFilter.java", "**/member_proof.py", "**/Usage*.java", "**/ClientModels.java",
                "**/shared_capacity.py", "**/messages_proof.py", "**/sdk_evidence.py"),
    "personal": ("**/Consumption*.java", "**/Supply*.java", "**/ClientModels.java", "**/Model*.java",
                 "**/AccessKeyFilter.java", "**/TaskCaller.java", "**/StreamRoutes.java",
                 "**/MessagesController.java", "**/worker-host/src/provider/**"),
    "cutover": ("**/model_identity_proof.py", "**/chat_reference.py", "**/MessagesModelToken.java",
                "**/ApiProviderConfig.java", "**/ClientModels.java", "**/worker-host/src/provider/**"),
    "builtIn": ("**/builtin_proof.py", "**/BuiltIn*.java", "**/Managed*.java", "**/gateway_process.py",
                "**/worker-host/src/provider/**", "**/Supply*.java", "**/acceptance/java/**"),
    "sharedCapacity": ("**/shared_capacity.py", "**/consume_release.py", "**/ChatResources.java",
                       "worker_matching_jvm/**", "kernel*/**", "**/worker-host/src/main/**"),
    "providerAffinity": ("**/ProviderAffinity.java", "**/MessageInputs.java", "**/Usage*.java",
                         "**/shared_capacity.py", "**/ChatResources.java", "worker_matching_jvm/**", "kernel*/**"),
    "recovery": ("**/BusinessWorker.java", "**/gateway_process.py", "**/worker-host/src/**", "transport/**",
                 "**/acceptance/java/**", "**/TaskRpcStream*.java", "**/Stream*.java", "**/MessagesResponse.java"),
    "preview": ("**/preview_runtime.py", "**/ProviderOwnerCheck.java", "**/candidate_host.py",
                "**/preview_host_origin.py", "**/worker-host/packaging/**", "**/WorkerProvider*.java",
                "**/WorkerPreparation*.java", "**/WorkerIdentity*.java", "**/run_preview.py",
                "**/application-preview.yaml", "**/prepare-preview/**", "**/consume-preview/**"),
    "liveness": ("transport/netty-adapter/**", "**/*WebSocket*.java", "**/WorkerConnection*.java",
                 "**/WorkerRoute*.java", "**/adapter_relay.py", "**/RedisWorkerScoreCore.java",
                 "**/WorkerEligibilityRefillPolicy.java", "**/CandidateRecycleHints.java",
                 "**/PoolRefillCoordinator.java", "**/WorkerCandidatePool.java", "**/TargetPoolPolicy.java"),
    "image": ("xa-llm/providers/**", "**/worker-host/packaging/**", "**/chat_reference.py"),
}

ALL_CHAT = frozenset(CHAT_RISKS)


def chat_selection(paths: list[str], manual: bool = False) -> set[str]:
    if manual:
        return set(ALL_CHAT)
    selected = set()
    for path in paths:
        hits = {name for name, patterns in CHAT_RISKS.items() if any(matches(path, rule) for rule in patterns)}
        if path.startswith("xa-llm/acceptance/java/") and Path(path).name.startswith("Repair"):
            hits = {"repair"}
        if path.startswith("xa-llm/acceptance/") and Path(path).name in (
                "shared_capacity.py", "builtin_proof.py", "model_identity_proof.py",
                "messages_proof.py", "sdk_evidence.py"):
            hits.update({"personal", "cutover"})
            if not path.endswith("model_identity_proof.py"):
                hits.update({"sharedCapacity", "providerAffinity", "builtIn"})
        selected.update(hits or ALL_CHAT)
        selected.add("repair")
    if "liveness" in selected:
        selected.add("preview")
    return selected


def prerequisites(lanes: set[str], checks=()) -> dict[str, bool]:
    apk = bool(lanes & {"android_consumer", "android_emulator"})
    preview = "product_coexistence" in lanes or bool({"preview", "image"} & set(checks))
    return {
        "android_apk": apk,
        "candidate_distributions": apk or preview or bool(lanes & {
            "independent_consumer", "runtime_distribution", "chat_provider"}),
        "candidate_preview": preview,
    }


def capacity_checks_owner(lanes: set[str]) -> str:
    if "llm_capacity_checks" not in lanes:
        return "skipped"
    return "chat-provider" if "chat_provider" in lanes else "changes"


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


def explain(base: str, filtered: set[str] | None = None, manual: bool = False, chat_files=None, output=None) -> set[str]:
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
    if chat_files is None:
        chat_files = selected.get("chat_provider", []) if filtered is None else []
    checks = chat_selection(chat_files, manual)
    if ("chat_provider" in lanes) != bool(checks):
        raise ValueError("Chat selection and event file list disagree")
    producer = prerequisites(lanes, checks)
    print("chatChecks=" + ",".join(sorted(checks)))
    if output is not None:
        standard = checks - {"preview", "image", "liveness"}
        # Fail on the ordinary consumer task before starting the specialized deployments.
        ordered = sorted(standard, key=lambda name: (name != "repair", name))
        print("chat_checks=" + ",".join(ordered), file=output)
        print("preview_checks=" + ",".join(sorted(checks & {"preview", "liveness"})), file=output)
        print("chat_image=" + str("image" in checks).lower(), file=output)
        print("evaluation=" + str("llm_evaluation_checks" in lanes).lower(), file=output)
        print(f"capacity_checks_owner={capacity_checks_owner(lanes)}", file=output)
        for job, active in producer.items():
            print(f"{job}={str(active).lower()}", file=output)
    print("selectedLanes=" + (",".join(sorted(lanes - {"llm_capacity_checks", "llm_evaluation_checks"})) or "none"))
    print("llm_capacity_checks=" + capacity_checks_owner(lanes))
    print("llm_evaluation_checks=" + ("changes" if "llm_evaluation_checks" in lanes else "skipped"))
    for job, active in producer.items():
        print(f"{job}={'selected' if active else 'skipped'}")
    print("always=changes,docs_contract,proof_gate")
    if chat_files:
        selected["chat_provider"] = chat_files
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
        manual = os.environ.get("GITHUB_EVENT_NAME") == "workflow_dispatch"
        if options.github_outputs:
            files = json.loads(os.environ.get("CHAT_FILES") or "[]")
            if not isinstance(files, list) or not all(isinstance(path, str) for path in files):
                raise ValueError("Invalid Chat event file list")
            with Path(os.environ["GITHUB_OUTPUT"]).open("a", encoding="utf-8") as output:
                explain(options.base, filtered, manual, files, output)
        else:
            explain(options.base, manual=manual)
        return 0
    except (KeyError, OSError, ValueError, subprocess.CalledProcessError) as error:
        print(f"Could not explain proof selection: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
