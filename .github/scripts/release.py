#!/usr/bin/env python3
"""Observe, prepare or publish one XA Mass version from an authorized operator's checkout."""
from __future__ import annotations

import argparse
import base64
import hashlib
import json
from pathlib import Path
import re
import sys
import tempfile
import time

import prepare_release as promotion
from prepare_release import api, gh, paged, require, receipt_name, receipt_bytes
from distribution.release_metadata import parse

DEFAULT_REPO = "quiaingmuarua/xa_mass_platform"


def sha(data):
    return hashlib.sha256(data).hexdigest()


def remote_text(repo, path, commit):
    data = api(f"repos/{repo}/contents/{path}?ref={commit}")
    require(data.get("encoding") == "base64", "Cannot read release metadata at selected commit")
    return base64.b64decode(data["content"]).decode("utf-8")


def tag_commit(repo, tag):
    ref = f"refs/tags/{tag}"
    entries = api(f"repos/{repo}/git/matching-refs/tags/{tag}")
    obj = next((r["object"] for r in entries if r["ref"] == ref), None)
    if obj is None:
        return None
    while obj["type"] == "tag":
        obj = api(f"repos/{repo}/git/tags/{obj['sha']}")["object"]
    require(obj["type"] == "commit", "Expected a commit tag")
    return obj["sha"]


def asset_hash(repo, release, asset):
    advertised = asset.get("digest") or ""
    if advertised:
        require(re.fullmatch("sha256:[0-9a-f]{64}", advertised), "Invalid GitHub asset digest")
        return advertised[7:]
    # A missing digest on an older asset costs one download, never a new build.
    return sha(download(repo, release, asset["name"]))


def download(repo, release, name):
    with tempfile.TemporaryDirectory(prefix="release-read-") as tmp:
        gh("release", "download", release["tag_name"], "--repo", repo, "--pattern", name, "--dir", tmp)
        return (Path(tmp) / name).read_bytes()


def archives(version):
    return {*(f"xa-mass-{name}-{version}.zip" for name in promotion.COMPONENTS),
            promotion.chat.host_name(version),
            *(promotion.chat.image_name(version, model) for model, _, _ in promotion.chat.MODELS.values())}


def verify_assets(repo, release, version, commit, expected=None):
    """For a Draft the trusted receipt comes from CI. An immutable release stands on its own."""
    published = not release["draft"]
    require(release["tag_name"] == "v" + version and not release.get("prerelease"), "Unexpected release coordinates")
    require(not published or release.get("immutable") is True, "Published release is not immutable")
    require(published or expected is not None, "Draft needs matching complete proof")
    assets = {item["name"]: item for item in release["assets"]}
    require(len(assets) == len(release["assets"]), "Duplicate assets")
    files = archives(version)
    manifest = receipt_name(version)
    historical = published and tuple(map(int, version.split("."))) <= (5, 4, 0) and manifest not in assets
    if not historical:
        files.add(manifest)
    wanted = files | {name + ".sha256" for name in files}
    require(set(assets) <= wanted, "Unexpected release assets")
    complete = set(assets) == wanted
    require(complete or not published, "Published release is incomplete")
    # A partial upload may also contain a conflicting file. Verify what exists
    # before spending another run on the original tag workflow.
    require(all(item["state"] == "uploaded" and item["size"] > 0 for item in assets.values()),
            "Asset upload incomplete")
    if historical:
        # Previous immutable releases have no extra receipt. Check the original sidecars.
        hashes = {name: asset_hash(repo, release, assets[name]) for name in files}
    else:
        require(isinstance(expected, dict), "Missing release receipt")
        require((expected["schemaVersion"], expected["repository"], expected["version"], expected["gitCommit"])
                == (1, repo, version, commit) and set(expected["files"]) == files - {manifest},
                "Release receipt identity mismatch")
        if published:
            require(all(type(expected.get(k)) is int and expected[k] > 0
                        for k in ("proofRunId", "proofAttempt", "runtimeAttempt")),
                    "Published Proof coordinates missing or invalid")
            upgrade = expected.get("upgrade", {})
            source = upgrade.get("source", {})
            require(type(source.get("releaseId")) is int and source["releaseId"] > 0
                    and re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", source.get("version", ""))
                    and tuple(map(int, source["version"].split("."))) < tuple(map(int, version.split(".")))
                    and re.fullmatch("[0-9a-f]{40}", source.get("commit", ""))
                    and re.fullmatch("[0-9a-f]{64}", source.get("sha256", "")),
                    "Published upgrade source missing or invalid")
            runtime = expected["files"][f"xa-mass-server-runtime-{version}.zip"]
            promotion.validate_upgrade(upgrade, source, dict(version=version, commit=commit, sha256=runtime),
                                       expected["runtimeAttempt"])
        hashes = {**expected["files"], manifest: sha(receipt_bytes(expected))}
    for name, value in hashes.items():
        require(re.fullmatch("[a-f0-9]{64}", value), "Missing asset SHA-256")
        if not historical and name in assets:
            require(asset_hash(repo, release, assets[name]) == value, f"Digest mismatch: {name}")
        sidecar = name + ".sha256"
        if sidecar in assets:
            require(asset_hash(repo, release, assets[sidecar]) == sha(f"{value}  {name}\n".encode()),
                    f"Checksum mismatch: {name}")
    return complete


def runs(repo, workflow, query):
    return paged(f"repos/{repo}/actions/workflows/{workflow}.yml/runs?{query}", "workflow_runs")


def inspect(opts):
    repo, version = opts.repository, opts.version
    tag = "v" + version
    tagged = tag_commit(repo, tag)
    releases = [r for r in paged(f"repos/{repo}/releases", None) if r["tag_name"] == tag]
    require(len(releases) <= 1 and (tagged or not releases), "Release and tag disagree")
    release = releases[0] if releases else None
    report = dict(version=version, repository=repo, tag=tag, tagExists=bool(tagged),
                  releaseId=release["id"] if release else None)

    def result(stage, action=None, **extra):
        return dict(**report, stage=stage, nextAction=action, **extra)

    if opts.run_id:
        selected = api(f"repos/{repo}/actions/runs/{opts.run_id}")
        require(selected.get("path") == ".github/workflows/proof-ci.yml" and
                selected["event"] == "workflow_dispatch", "Expected manual Proof CI")
        require(not opts.commit or selected["head_sha"] == opts.commit, "Proof differs from requested commit")
        opts.commit = selected["head_sha"]
    require(not tagged or not opts.commit or tagged == opts.commit, "Tag points to another commit")
    if release and not release["draft"]:
        manifest = receipt_name(version)
        receipt = None
        if any(asset["name"] == manifest for asset in release["assets"]):
            receipt = json.loads(download(repo, release, manifest))
        require(verify_assets(repo, release, version, tagged, receipt), "Unverified publication")
        if receipt:
            report.update(proofRunId=receipt["proofRunId"], proofAttempt=receipt["proofAttempt"],
                          upgradeFrom="v" + receipt["upgrade"]["source"]["version"],
                          upgrade=receipt["upgrade"])
        return result("published" if opts.command == "status" else "no_change", commit=tagged,
                      url=release["html_url"], assetsVerified=len(release["assets"]))

    # A release-specific dispatch is a recoverable pin, even after main advances.
    if not opts.commit and not tagged:
        named = [r for r in runs(repo, "proof-ci", "event=workflow_dispatch&branch=main")
                 if r["display_title"] == "Release " + tag]
        if named:
            opts.commit = max(named, key=lambda r: r["id"])["head_sha"]
    tip = api(f"repos/{repo}/git/ref/heads/main")["object"]["sha"]
    commit = opts.commit or tagged or tip
    require(re.fullmatch("[0-9a-f]{40}", commit), "Invalid release commit")
    opts.commit = report["commit"] = commit
    if commit != tip:
        require(api(f"repos/{repo}/compare/{commit}...main")["status"] in {"ahead", "identical"},
                "Selected release is not on main")
    meta = parse(remote_text(repo, "distribution/release.json", commit))
    if meta["version"] != version:
        return result("metadata_required", "merge_release_metadata", foundVersion=meta["version"])
    report["upgradeFrom"] = meta["upgradeFrom"]
    major, minor, _ = version.split(".")
    notes_path = f"distribution/server/RELEASE-{major}.{minor}.md"
    try:
        contract = remote_text(repo, notes_path, commit).replace("\r\n", "\n")
    except FileNotFoundError:
        return result("metadata_required", "merge_release_notes", path=notes_path)
    if not contract.strip():
        return result("metadata_required", "merge_release_notes", path=notes_path)
    proofs = runs(repo, "proof-ci", f"event=workflow_dispatch&head_sha={commit}")
    if not proofs:
        require(not tagged and not opts.run_id and commit == tip, "No matching Proof at the locked commit")
        return result("proof_required", "dispatch_proof")
    proof = max(proofs, key=lambda r: r["id"])
    require(not opts.run_id or opts.run_id == proof["id"], "A different latest proof exists for this commit")
    report.update(proofRunId=proof["id"], proofAttempt=proof["run_attempt"])
    if proof["status"] != "completed":
        return result("proof_running", "wait_for_existing_proof")
    if proof["conclusion"] != "success":
        return result("proof_failed", "review_latest_proof", conclusion=proof["conclusion"])
    if tagged:
        builders = runs(repo, "release-server-runtime", f"event=push&head_sha={commit}")
        builder = max((r for r in builders if r.get("head_branch") == tag), key=lambda r: r["id"], default=None)
        if (not release and not builder) or (builder and builder["status"] != "completed"):
            return result("draft_incomplete" if release else "tag_created", "wait_for_tag_workflow",
                          draftRunId=builder["id"] if builder else None)
    run, _ = promotion.find_run(repo, commit, run_id=proof["id"])
    _, receipt = promotion.verified_release(repo, run, version, commit, source_tag=meta["upgradeFrom"])
    run["upgrade_from"] = meta["upgradeFrom"]
    report["upgrade"] = receipt["upgrade"]
    if not tagged:
        return result("candidate_verified", "create_tag")
    if release:
        require(release["body"].strip() == promotion.notes(contract, run, commit).strip(),
                "Draft notes or proof coordinates differ")
        if verify_assets(repo, release, version, commit, receipt):
            return result("draft_ready", "publish", assetsVerified=len(release["assets"]))
    require(builder, "Partial Draft has no matching tag workflow. Inspect its creation before continuing.")
    return result("draft_incomplete", "resume_draft", draftRunId=builder["id"])


def execute(opts):
    opts.version = opts.version.removeprefix("v")
    require(re.fullmatch(r"[\w.-]+/[\w.-]+", opts.repository), "Expected owner/repository")
    require(re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", opts.version), "Expected major.minor.patch")
    repo, tag = opts.repository, "v" + opts.version
    deadline = time.monotonic() + opts.wait
    attempted = set()
    while True:
        state = inspect(opts)
        action = state["nextAction"]
        if opts.command == "status" or action is None or state["stage"] in {"proof_failed", "metadata_required"}:
            return state
        if action in ("wait_for_tag_workflow", "wait_for_existing_proof") or action in attempted:
            if time.monotonic() >= deadline:
                return state
            time.sleep(min(30, max(0, deadline - time.monotonic())))
            continue
        attempted.add(action)
        commit = state["commit"]
        if action == "dispatch_proof":
            outcome = gh("workflow", "run", "proof-ci.yml", "--repo", repo, "--ref", "main",
                         "-f", "release_version=" + opts.version, "-f", "release_commit=" + commit)
            match = re.search(r"/actions/runs/([0-9]+)", outcome)
            if match:
                opts.run_id = int(match[1])
            if not opts.wait:
                return dict(state, stage="proof_running", proofRunId=opts.run_id,
                            nextAction="wait_for_existing_proof")
        elif action == "create_tag":
            gh("api", "--method", "POST", f"repos/{repo}/git/refs", "-f", f"ref=refs/tags/{tag}",
               "-f", "sha=" + commit)
        elif action == "resume_draft":
            # Retry the original tag job at its pinned checkout. Never force-update the tag.
            gh("run", "rerun", str(state["draftRunId"]), "--repo", repo)
            if not opts.wait:
                return dict(state, nextAction="wait_for_tag_workflow")
        elif action == "publish":
            if opts.command != "publish":
                return state
            promotion.verify_tag(repo, tag, commit)
            gh("release", "edit", tag, "--repo", repo, "--draft=false", "--verify-tag")
            published = inspect(opts)
            require(published["stage"] == "no_change" and published["releaseId"] == state["releaseId"],
                    "Publication unconfirmed")
            return dict(published, stage="published")
        else:
            raise ValueError("Unknown release action")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("status", "prepare", "publish"))
    parser.add_argument("--version", required=True, help="Release number or tag, e.g. 5.5.0 or v5.5.0")
    parser.add_argument("--repository", default=DEFAULT_REPO)
    parser.add_argument("--commit")
    parser.add_argument("--run-id", type=int)
    parser.add_argument("--wait", type=int, default=0, metavar="SECONDS")
    opts = parser.parse_args()
    try:
        report = execute(opts)
        code = 0 if report["stage"] in {"published", "no_change", "draft_ready"} else 2
    except (ValueError, KeyError, TypeError, RuntimeError, OSError) as exc:
        report = dict(stage="conflict", version=opts.version, commit=opts.commit, runId=opts.run_id,
                      reason=str(exc), nextAction="reconcile_remote_state")
        code = 3
    print(json.dumps(report, indent=2))
    return code


if __name__ == "__main__":
    sys.exit(main())
