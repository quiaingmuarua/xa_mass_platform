#!/usr/bin/env python3
"""Explain which claim-driven proof lanes a Git diff selects."""

from __future__ import annotations

import argparse
import os
import re
from pathlib import Path
import subprocess
import sys

from check_proof_selection import EXPECTED_FILTERS, ROOT, load_filters, selected_lanes


def prerequisites(lanes: set[str], android_suite: str = "all") -> dict[str, bool]:
    # The TLS consumer builds three APKs from its own pinned origin and CA.
    # Only the local demo consumes the separate four-variant APK archive.
    apk = "android_consumer" in lanes or ("android_emulator" in lanes and android_suite != "mixed")
    preview = "product_coexistence" in lanes
    return {
        "android_apk": apk,
        "candidate_distributions": apk or preview or bool(lanes & {"android_emulator", "chat_provider", "independent_consumer", "runtime_distribution", "forward_upgrade"}),
        "candidate_preview": preview,
    }


def capacity_checks_owner(lanes: set[str]) -> str:
    return "changes" if "llm_capacity_checks" in lanes else "skipped"


def git(*args: str) -> str:
    return subprocess.check_output(["git", *args], cwd=ROOT).decode("utf-8")


def verify_event(event: str, base: str, head: str, pr_head: str) -> None:
    if event not in {"push", "pull_request", "workflow_dispatch"}:
        raise ValueError("Unsupported Proof event")
    if not re.fullmatch("[0-9a-f]{40}", base) or base == "0" * 40:
        raise ValueError("A verified event baseline is required")
    if git("rev-parse", "HEAD").strip() != head:
        raise ValueError("Checkout differs from the event SHA")
    if event == "pull_request" and git("show", "-s", "--format=%P", "HEAD").split() != [base, pr_head]:
        raise ValueError("Expected the merge of the event base and PR head, in that order")


def changed_paths(base: str) -> list[str]:
    # Compare the tested tree with its baseline. Include both sides of moves and
    # preserve non-ASCII names, tabs and newlines without Git's quoting.
    start = git("rev-parse", "--verify", "--end-of-options", base + "^{commit}").strip()
    paths = git("diff", "--name-only", "-z", "--no-renames", start, "HEAD", "--")
    return sorted(path for path in paths.split("\0") if path)


def outstanding_base(before: str, successful: list[str]) -> str | None:
    """A canceled/failed main run cannot discharge any paths for its successor."""
    for sha in successful:
        if not re.fullmatch("[0-9a-f]{40}", sha):
            raise ValueError("Invalid main proof SHA")
        if subprocess.run(["git", "merge-base", "--is-ancestor", sha, before],
                          cwd=ROOT, stderr=subprocess.DEVNULL).returncode == 0:
            return sha
    return None


def stages(selected: dict[str, list[str]], manual: bool) -> dict[str, str]:
    """Narrow only when *all* reasons for this owner have a known independent entry."""
    android = selected.get("android_emulator", [])
    proof = "integrations/android-worker-proof/src/main/java/com/xa/mass/integration/androidworkerproof/"
    demo = "xa-android/worker-demo/src/main/java/com/xa/mass/android/workerdemo/"
    batch = ("scenarios/batch-checks-jvm/src/main/", "server_jvm/src/main/java/com/xa/mass/server/credits/")
    messages = {demo + name + ".java" for name in (
        "AndroidMessageDemo", "AndroidMessageNotifications", "MessagesActivity", "MessageReplyReceiver")}
    messages.update({proof + "AndroidWorkerMessagesMain.java", "xa-android/config/messages-runtime.yaml",
                     "xa-android/worker-demo/src/main/res/layout/activity_messages.xml"})
    suite = "all"
    if android and not manual:
        if all(p.startswith("integrations/independent-runtime/") or
               p in {".github/scripts/run_independent_runtime.py", ".github/workflows/independent-runtime-nightly.yml"}
               for p in android):
            suite = "mixed"
        elif all(p.startswith(batch) or p in {proof + "AndroidWorkerBatchChecksMain.java",
                 "xa-android/config/batch-checks-runtime.yaml", "xa-android/config/batch-checks-configuration.json"}
                 for p in android):
            suite = "batch-checks"
        elif all(p.startswith("scenarios/message-campaigns-jvm/src/main/") or p in messages for p in android):
            suite = "messages"

    # An installer-only edit cannot alter the separately shipped simulator, gateway
    # or Host. The ZIP, import, systemd, Runtime and consumer checks still execute.
    distribution = selected.get("runtime_distribution", [])
    installer = ("distribution/server/deployment/", "distribution/server/deployment_proof.py",
                 "distribution/server/xa_mass_db.py", "distribution/server/postgres_import_proof.py",
                 "distribution/server/src/test/python/test_deployment")
    installation_only = bool(distribution) and all(p.startswith(installer) for p in distribution)

    chat = set(selected.get("chat_provider", ()))
    usage_inputs = {"xa-llm/acceptance/" + filename for filename in (
        "usage_proof.py", "invitation_proof.py", "external_login.py", "remote_hosts.py")}
    usage_inputs.add(".github/scripts/run_usage_receipts.sh")
    # These two scripts are entry points, never an input to provider delivery.
    usage_only = bool(chat) and chat <= {"xa-llm/acceptance/usage_proof.py", "xa-llm/acceptance/invitation_proof.py"}
    return {
        "android_suite": suite,
        "runtime_suite": "installation" if installation_only and not manual else "all",
        "usage_evidence": str(manual or bool(chat & usage_inputs)).lower(),
        "provider_delivery": str(manual or not usage_only).lower(),
    }


def affected(path: str, filters: dict[str, list[str]]) -> set[str]:
    lanes = selected_lanes(path, filters)
    # An explicit single-owner test exemption is safe only for a plain class.
    # An inherited/tagged test may have moved to a different JUnit task. Expand
    # its coverage rather than prohibiting a new base class or extension.
    if path.startswith("server_jvm/src/test/") and lanes == {"jvm_contracts"}:
        source = ROOT / path
        if not source.is_file() or re.search(r"@(?:[\w.]+\.)?Tags?\b|\bextends\b|\bimplements\b",
                                             source.read_text(encoding="utf-8")):
            lanes.update({"redis_owner", "runtime_boundary"})
    return lanes


def explain(base: str, *, manual: bool = False, outstanding: str | None = None, output=None) -> set[str]:
    filters = load_filters()
    paths = changed_paths(base)
    if outstanding and outstanding != base:
        paths = sorted(set(paths).union(changed_paths(outstanding)))
        print(f"Unverified history since {outstanding} included")
    print(f"base={base} changedFiles={len(paths)}")
    selected: dict[str, list[str]] = {}
    for path in paths:
        lanes = sorted(affected(path, filters))
        if not lanes and "/src/main/" in path and not path.endswith(".md"):
            raise ValueError(f"Production input has no proof owner: {path!r}")
        print(f"file {path!r}: {', '.join(lanes) if lanes else 'no path-selected lane'}")
        for lane in lanes:
            selected.setdefault(lane, []).append(path)

    lanes = set(EXPECTED_FILTERS) if manual else set(selected)
    print("selectedLanes=" + (",".join(sorted(lanes - {"llm_capacity_checks"})) or "none"))
    print("llm_capacity_checks=" + capacity_checks_owner(lanes))
    phases = stages(selected, manual)
    for job, active in prerequisites(lanes, phases["android_suite"]).items():
        print(f"{job}={'selected' if active else 'skipped'}")
        if output:
            print(f"{job}={str(active).lower()}", file=output)
    for name, value in phases.items():
        print(f"{name}={value}")
        if output:
            print(f"{name}={value}", file=output)
    print("always=changes,docs_contract,proof_gate")
    for lane in sorted(selected):
        print(f"reason {lane}: matched {len(selected[lane])} changed path(s)")
        for path in selected[lane]:
            print(f"  - {path!r}")
    return lanes


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Explain proof-lane selection for changes since a base ref."
    )
    parser.add_argument("--base", default="origin/main")
    parser.add_argument("--github-outputs", action="store_true",
                        help="Validate the CI checkout and export owners and their prerequisites")
    options = parser.parse_args()
    try:
        event = os.environ.get("GITHUB_EVENT_NAME", "") if options.github_outputs else ""
        if options.github_outputs:
            verify_event(event, options.base, os.environ["GITHUB_SHA"], os.environ.get("PR_HEAD_SHA", ""))
        print(f"target={git('rev-parse', 'HEAD').strip()} tree={git('rev-parse', 'HEAD^{tree}').strip()}")
        if not options.github_outputs:
            explain(options.base)
        else:
            outstanding = None
            full = event == "workflow_dispatch"
            if event == "push":
                outstanding = outstanding_base(options.base, os.environ.get("SUCCESSFUL_MAIN", "").split())
                if not outstanding:
                    print("No verified ancestor available. Selecting all ordinary checks.")
                    full = True
            with Path(os.environ["GITHUB_OUTPUT"]).open("a", encoding="utf-8") as output:
                lanes = explain(options.base, manual=full, outstanding=outstanding, output=output)
                if "GITHUB_STEP_SUMMARY" in os.environ:
                    with Path(os.environ["GITHUB_STEP_SUMMARY"]).open("a", encoding="utf-8") as summary:
                        print(f"Tested `{git('rev-parse', 'HEAD').strip()}` (tree `{git('rev-parse', 'HEAD^{tree}').strip()}`) "
                              f"against `{options.base}`.", file=summary)
                        if event == "pull_request":
                            print(f"PR head `{os.environ['PR_HEAD_SHA']}`.", file=summary)
                        if outstanding:
                            print(f"Last proven main ancestor `{outstanding}`.", file=summary)
                        print("Full selection." if full else "Selected by change.", file=summary)
                        print(", ".join(sorted(lanes)) or "Baseline checks only.", file=summary)
                for lane in sorted(EXPECTED_FILTERS):
                    print(f"{lane}={str(lane in lanes).lower()}", file=output)
                print(f"capacity_checks_owner={capacity_checks_owner(lanes)}", file=output)
        return 0
    except (KeyError, OSError, ValueError, subprocess.CalledProcessError) as error:
        print(f"Could not explain proof selection: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
