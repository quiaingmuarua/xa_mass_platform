#!/usr/bin/env python3
"""Promote exact full-Proof ZIP bytes to a resumable GitHub Draft Release."""
from __future__ import annotations

import argparse
from datetime import datetime
import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))
from distribution.release_metadata import metadata
from forward_inputs import baseline
from distribution.archive_tools import verify_runtime, verify_sdk, verify_simulator
sys.path.insert(0, str(ROOT / "xa-llm/worker-host/packaging"))
import chat_host_release as chat
REQUIRED_JOBS = {
    "Forward Upgrade", "Select proof lanes", "Docs Contract", "JVM Contracts", "Redis Owner",
    "Runtime Boundary", "Worker Dynamic Matching",
    "Android Host", "Android APK Assembly", "Android Worker Proof", "Frontend",
    "Runtime And Worker SDK Distribution", "Candidate Distribution Archives", "Product Coexistence",
    "Boot Business Composition", "Candidate Preview Archive", "Chat Provider", "Chat Release Consumer", "Independent Runtime Consumer", "Proof Gate",
}
COMPONENTS = ("server-runtime", "worker-sdk", "worker-simulator")


def require(condition: bool, message: str) -> None:
    if not condition:
        raise ValueError(message)


def gh(*arguments: str):
    result = subprocess.run(["gh", *arguments], capture_output=True, text=True, encoding='utf-8')
    if result.returncode:
        if "(HTTP 404)" in result.stderr:
            raise FileNotFoundError("GitHub resource unavailable")
        raise RuntimeError("GitHub operation failed: " + " ".join(arguments[:3]))
    return result.stdout


def api(endpoint: str):
    return json.loads(gh("api", "--method", "GET", endpoint))


def validate_run(run: dict, jobs: list[dict], commit: str, repository: str) -> None:
    require(run.get("head_sha") == commit, "Proof SHA differs from release commit")
    require(run.get("event") == "workflow_dispatch", "Release requires the complete manual Proof")
    require(run.get("path") == ".github/workflows/proof-ci.yml", "Unexpected proof workflow")
    require(run.get("repository", {}).get("full_name") == repository, "Unexpected proof repository")
    require(run.get("status") == "completed" and run.get("conclusion") == "success", "Proof has not succeeded")
    names = {job.get("name") for job in jobs}
    require(REQUIRED_JOBS <= {str(name).split(" / ", 1)[0] for name in names}, "Proof is missing required jobs")
    require(all(job.get("status") == "completed" and job.get("conclusion") == "success" for job in jobs),
            "Proof contains failed, incomplete or skipped jobs")


def execution_time(record: dict, field: str) -> datetime:
    value = record.get(field)
    require(isinstance(value, str), f"Missing execution time: {field}")
    result = datetime.fromisoformat(value)
    require(result.tzinfo is not None, f"Missing execution time zone: {field}")
    return result


def candidate_artifact_attempt(repository: str, run: dict, jobs: list[dict],
                               producer_job: str = "Candidate Distribution Archives") -> int:
    attempt = run.get("run_attempt")
    require(type(attempt) is int and attempt > 0, "Invalid Proof run attempt")
    producers = [job for job in jobs if job["name"] == producer_job]
    require(len(producers) == 1, "Expected one candidate archive producer")
    if attempt == 1:
        return attempt

    # A selective rerun projects successful jobs with new IDs and run_attempt
    # values. Their original execution timestamps survive that projection.
    started = execution_time(producers[0], "started_at")
    completed = execution_time(producers[0], "completed_at")
    require(started <= completed, "Invalid candidate archive producer interval")
    boundary = execution_time(run, "run_started_at")
    while started < boundary:
        require(attempt > 1 and completed <= boundary, "Candidate execution is outside a single Proof attempt")
        attempt -= 1
        previous = api(f"repos/{repository}/actions/runs/{run['id']}/attempts/{attempt}")
        require(previous.get("id") == run["id"] and previous.get("head_sha") == run["head_sha"]
                and previous.get("run_attempt") == attempt, "Candidate attempt history differs from the Proof run")
        previous_start = execution_time(previous, "run_started_at")
        require(previous_start < boundary, "Candidate attempt history is out of order")
        boundary = previous_start
    return attempt


def validate_artifacts(artifacts: list[dict], attempt: int) -> list[str]:
    expected = [f"xa-mass-{component}-{attempt}" for component in COMPONENTS]
    for name in expected:
        require_artifact(artifacts, name)
    return expected


def require_artifact(artifacts: list[dict], name: str) -> None:
    found = [artifact for artifact in artifacts if artifact.get("name") == name]
    require(len(found) == 1 and not found[0].get("expired", True), f"Proof artifact unavailable: {name}")


def archive_manifest(path: Path, component: str, version: str, commit: str) -> dict:
    root = f"xa-mass-{component}-{version}"
    with zipfile.ZipFile(path) as archive:
        manifest = json.loads(archive.read(root + "/manifest.json"))
    require(manifest.get("version") == version, "Archive version differs from release tag")
    require(manifest.get("gitCommit") == commit, "Archive commit differs from Proof SHA")
    require(manifest.get("schemaVersion") == {"server-runtime": 6, "worker-sdk": 2, "worker-simulator": 3}[component],
            "Archive manifest schema differs from the current contract")
    return manifest


def digest(path: Path) -> str:
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def release_contract(version: str) -> str:
    major, minor, _ = version.split(".")
    path = ROOT / "distribution/server" / f"RELEASE-{major}.{minor}.md"
    require(path.is_file(), f"Release contract unavailable: {path.name}")
    return path.read_text(encoding="utf-8")


def checksum(path: Path) -> Path:
    sidecar = path.with_name(path.name + ".sha256")
    content = f"{digest(path)}  {path.name}\n"
    if sidecar.exists():
        require(sidecar.read_text(encoding="utf-8") == content, "Existing checksum differs")
    else:
        sidecar.write_bytes(content.encode("utf-8"))
    return sidecar


def validate_draft(release: dict, tag: str, assets: list[Path]) -> None:
    require(release.get("tag_name") == tag and release.get("draft") is True,
            "Release already published or coordinate differs; it cannot be overwritten")
    names = [asset.get("name") for asset in release.get("assets", [])]
    require(len(names) == len(set(names)), "Draft contains duplicate assets")
    require(set(names) <= {path.name for path in assets}, "Draft contains unexpected assets")


def verify_existing_asset(expected: Path, downloaded: Path) -> None:
    require(downloaded.is_file() and digest(expected) == digest(downloaded),
            "Existing Draft asset differs; no asset will be overwritten")


def paged(endpoint: str, key: str | None) -> list[dict]:
    output = []
    separator = "&" if "?" in endpoint else "?"
    page = 1
    while True:
        payload = api(f"{endpoint}{separator}per_page=100&page={page}")
        batch = payload[key] if key else payload
        output.extend(batch)
        if len(batch) < 100:
            return output
        page += 1


def find_run(repository: str, commit: str, *, run_id: int | None = None) -> tuple[dict, list[str]]:
    runs = paged(f"repos/{repository}/actions/workflows/proof-ci.yml/runs?event=workflow_dispatch&head_sha={commit}", "workflow_runs")
    require(bool(runs), "No complete manual Proof exists for release SHA")
    run = max(runs, key=lambda value: value["id"])
    require(run_id is None or run["id"] == run_id, "A newer manual proof exists, reconcile it before publication")
    # Read current attempt status, never promote an older successful attempt.
    run = api(f"repos/{repository}/actions/runs/{run['id']}")
    jobs = paged(f"repos/{repository}/actions/runs/{run['id']}/attempts/{run['run_attempt']}/jobs", "jobs")
    validate_run(run, jobs, commit, repository)
    artifacts = paged(f"repos/{repository}/actions/runs/{run['id']}/artifacts", "artifacts")
    attempt = candidate_artifact_attempt(repository, run, jobs)
    runtime_artifacts = validate_artifacts(artifacts, attempt)
    chat_attempt = candidate_artifact_attempt(repository, run, jobs, "Chat Provider")
    consumer_attempt = candidate_artifact_attempt(repository, run, jobs, "Chat Release Consumer")
    preview_attempt = candidate_artifact_attempt(repository, run, jobs, "Candidate Preview Archive")
    require_artifact(artifacts, f"xa-mass-chat-release-{chat_attempt}")
    require_artifact(artifacts, f"xa-mass-chat-release-proof-{consumer_attempt}")
    require_artifact(artifacts, f"xa-mass-scenario-preview-{preview_attempt}")
    require_artifact(artifacts, f"xa-mass-llm-worker-host-{chat_attempt}")
    require_artifact(artifacts, f"xa-llm-check-{chat_attempt}")
    require_artifact(artifacts, f"distribution-candidate-{attempt}")
    upgrade_attempt = candidate_artifact_attempt(repository, run, jobs, "Forward Upgrade")
    require_artifact(artifacts, f"forward-upgrade-{upgrade_attempt}")
    return dict(run, upgrade_attempt=upgrade_attempt, chat_producer_attempt=chat_attempt, runtime_producer_attempt=attempt,
                chat_consumer_attempt=consumer_attempt, preview_producer_attempt=preview_attempt,
                proof_job_count=len(jobs)), runtime_artifacts


def verify_tag(repository: str, tag: str, commit: str) -> None:
    obj = api(f"repos/{repository}/git/ref/tags/{tag}")["object"]
    while obj["type"] == "tag":
        obj = api(f"repos/{repository}/git/tags/{obj['sha']}")["object"]
    require(obj["type"] == "commit" and obj["sha"] == commit, "Tag does not point to release commit")
    comparison = api(f"repos/{repository}/compare/{commit}...main")
    require(comparison["status"] in {"identical", "ahead"}, "Release commit does not belong to main")


def candidate_receipt(repository, run):
    with tempfile.TemporaryDirectory(prefix="release-candidate-") as tmp:
        gh("run", "download", str(run["id"]), "--repo", repository, "--name",
           f"distribution-candidate-{run['runtime_producer_attempt']}", "--dir", tmp)
        return json.loads((Path(tmp) / "candidate.json").read_text(encoding="utf-8"))


def chat_evidence(repository, run, version, commit, candidate=None):
    with tempfile.TemporaryDirectory(prefix="chat-release-evidence-") as tmp:
        gh("run","download",str(run["id"]),"--repo",repository,"--name",
           f"xa-mass-chat-release-proof-{run['chat_consumer_attempt']}","--dir",tmp)
        evidence=json.loads((Path(tmp)/"release-proof.json").read_text())
        standalone_file = Path(tmp) / "standalone.json"
        require(standalone_file.is_file() and digest(standalone_file) == evidence.get("standaloneSha256"),
                "Missing or changed independent Host evidence")
        standalone = json.loads(standalone_file.read_text())
        cli = Path(tmp) / "cli"
        cli.mkdir()
        gh("run", "download", str(run["id"]), "--repo", repository, "--name",
           f"xa-llm-check-{run['chat_producer_attempt']}", "--dir", str(cli))
        archive = cli / "xa-llm-check.zip"
        require(archive.is_file() and digest(archive) == standalone.get("gatewayCliSha256"),
                "Java consumer differs from Chat Provider artifact")
        if candidate is None:
            candidate = candidate_receipt(repository, run)
        require(evidence.get("anthropicSdk") == "2.20.0", "Unexpected Messages SDK version")
    runtime, host = evidence.get("runtime", {}), evidence.get("hostBuild", {})
    require(runtime.get("producerAttempt") == host.get("sdkProducerAttempt") == run["runtime_producer_attempt"]
            and runtime.get("version") == candidate["version"] == version
            and runtime.get("gitCommit") == candidate["gitCommit"] == commit
            and runtime.get("serverJarSha256") == candidate["serverJarSha256"]
            and runtime.get("archiveSha256") == candidate["archives"]["runtime"]["sha256"]
            and host.get("sdk") == dict(version=version, gitCommit=commit,
                                        archiveSha256=candidate["archives"]["sdk"]["sha256"])
            and host.get("sha256", {}).get("llm-worker.jar") == evidence["jarSha256"],
            "Deployed Runtime or SDK differs from the candidate distribution")
    proof=evidence["proof"]
    expected={chat.host_name(version),*(chat.image_name(version,m) for m,_,_ in chat.MODELS.values())}
    require(evidence["passed"] is True and evidence["version"]==version and evidence["gitCommit"]==commit and
            (proof["runId"],proof["producerAttempt"],proof["previewAttempt"])==
            (run["id"],run["chat_producer_attempt"],run["preview_producer_attempt"]) and
            set(evidence["files"])==expected and all(re.fullmatch(r"[a-f0-9]{64}",h) for h in evidence["files"].values()),
            "Release Chat consumer proof differs from selected assets or original attempts")
    independent = standalone.get("gatewayOnly", {})
    chat.verify_gateway_receipt(independent)
    shared = standalone.get("sharedCapacity", {})
    require(standalone.get("passed") is True and independent.get("passed") is True and shared.get("passed") is True
            and shared.get("personalDiscovery") is True
            and shared.get("offlineCheck") is True and shared.get("sourcesVerified") is True
            and standalone.get("stage") == "complete"
            and standalone.get("gitCommit") == commit and standalone.get("version") == version
            and standalone.get("proof") == proof and standalone.get("anthropicSdk") == evidence["anthropicSdk"]
            and standalone.get("archiveSha256") == evidence["files"][chat.host_name(version)]
            and standalone.get("jarSha256") == independent.get("hostJarSha256") == evidence["jarSha256"]
            and shared.get("runtime") == independent.get("runtime") == runtime,
            "Independent Host proof differs from reference consumption")
    return evidence


def standalone_host_release(version):
    return tuple(map(int, version.split("."))) >= (4, 19, 0)


def validate_upgrade(proof, source, target, producer_attempt):
    require(isinstance(proof, dict) and proof.get("schemaVersion") == 1
            and proof.get("source") == source and proof.get("target") == target
            and proof.get("producerAttempt") == producer_attempt
            and all(proof.get(field) is True for field in ("passed", "cleanup", "noChange", "assetContinuity"))
            and proof.get("calls") == 2 and proof.get("recoveryPoints") == 1,
            "Forward upgrade evidence does not match source, target or exercised behavior")


def forward_evidence(repository, run, source_tag, target):
    with tempfile.TemporaryDirectory(prefix="upgrade-evidence-") as tmp:
        gh("run", "download", str(run["id"]), "--repo", repository, "--name",
           f"forward-upgrade-{run['upgrade_attempt']}", "--dir", tmp)
        proof = json.loads((Path(tmp) / "forward.json").read_bytes())
    validate_upgrade(proof, baseline(repository, source_tag), target, run["runtime_producer_attempt"])
    return {key: proof[key] for key in ("source", "target", "schemaVersion", "producerAttempt", "calls",
                                       "recoveryPoints", "assetContinuity", "cleanup", "noChange", "passed")}


def verified_release(repository, run, version, commit, *, source_tag=None):
    """Reconstruct the expected public file set from the verified producers only."""
    candidate = candidate_receipt(repository, run)
    evidence = chat_evidence(repository, run, version, commit, candidate)
    files = dict(evidence["files"])
    for component, key in zip(COMPONENTS, ("runtime", "sdk", "simulator")):
        sha = candidate["simulatorSha256"] if key == "simulator" else candidate["archives"][key]["sha256"]
        require(re.fullmatch("[a-f0-9]{64}", sha), f"Invalid {component} candidate digest")
        files[f"xa-mass-{component}-{version}.zip"] = sha
    upgrade = forward_evidence(repository, run, source_tag or metadata(ROOT)["upgradeFrom"],
                               dict(version=version, commit=commit, sha256=candidate["archives"]["runtime"]["sha256"]))
    receipt = dict(upgrade=upgrade, schemaVersion=1, repository=repository, version=version, gitCommit=commit,
                   proofRunId=run["id"], proofAttempt=run["run_attempt"],
                   runtimeAttempt=run["runtime_producer_attempt"], serverJarSha256=candidate["serverJarSha256"],
                   files=files)
    return evidence, receipt


def receipt_name(version):
    return f"xa-mass-release-{version}.json"


def receipt_bytes(receipt):
    return (json.dumps(receipt, sort_keys=True, indent=2) + "\n").encode()


def notes(contract, run, commit):
    upgrade = ("\nForward upgrade verified from " + run["upgrade_from"] + ".\n" if "upgrade_from" in run else "")
    return contract + upgrade + f"\nVerified full Proof: {run['html_url']}\n\nCommit: `{commit}`\n"


def verify_candidate_files(paths, receipt):
    for path in paths:
        require(digest(path) == receipt["files"][path.name],
                f"Promoted archive differs from the original proof: {path.name}")


def promote_host(repository, run, version, commit, output, evidence):
    assets = []
    with tempfile.TemporaryDirectory(prefix="chat-assets-", dir=output) as tmp:
        for asset in ("xa-mass-llm-worker-host", "xa-mass-chat-release"):
            gh("run", "download", str(run["id"]), "--repo", repository, "--name",
               f"{asset}-{run['chat_producer_attempt']}", "--dir", tmp)
        for name, h in evidence["files"].items():
            p = Path(tmp) / name
            require(p.is_file() and p.stat().st_size < chat.LIMIT and digest(p) == h and
                    (Path(tmp) / (name + ".sha256")).read_text().strip() == f"{h}  {name}", "Chat Release archive differs")
            dest = output / name
            if dest.exists():
                verify_existing_asset(p, dest)
            else:
                shutil.move(str(p), dest)
            assets.append(dest)
    hm = chat.inspect_kit(output / chat.host_name(version), version, commit)
    require(hm["proof"] == evidence["proof"] and hm["sha256"]["llm-worker.jar"] == evidence["jarSha256"] and
            all(evidence["files"][i["asset"]] == i["sha256"] for i in hm["images"].values()), "Draft differs from exercised Host")
    return assets


def prepare(repository: str, tag: str, commit: str, output: Path) -> None:
    require(bool(re.fullmatch(r"v[0-9]+\.[0-9]+\.[0-9]+", tag)), "Release tag must be v<major>.<minor>.<patch>")
    require(bool(re.fullmatch(r"[0-9a-f]{40}", commit)), "Release commit must be a full SHA")
    version = tag[1:]
    contract = release_contract(version)
    verify_tag(repository, tag, commit)
    run, artifact_names = find_run(repository, commit)
    output.mkdir(parents=True, exist_ok=True)
    output = output.resolve()
    archives = []
    for component, artifact_name in zip(COMPONENTS, artifact_names):
        name = f"xa-mass-{component}-{version}.zip"
        with tempfile.TemporaryDirectory(prefix="proof-artifact-", dir=output) as temporary:
            directory = Path(temporary).resolve()
            require(directory.is_relative_to(output), "Artifact staging escaped output directory")
            gh("run", "download", str(run["id"]), "--repo", repository,
               "--name", artifact_name, "--dir", str(directory))
            source = directory / name
            require(source.is_file(), f"Expected archive missing: {name}")
            archive_manifest(source, component, version, commit)
            destination = output / name
            if destination.exists():
                verify_existing_asset(source, destination)
            else:
                shutil.copyfile(source, destination)
            archives.append(destination)
    # Content belongs to Distribution's existing archive validators.
    verify_runtime(archives[0], version)
    verify_sdk(archives[1], version)
    verify_simulator(archives[2], version)
    if standalone_host_release(version):
        require(metadata(ROOT)["version"] == version, "Tag differs from distribution/release.json")
        evidence, receipt = verified_release(repository, run, version, commit)
        run["upgrade_from"] = "v" + receipt["upgrade"]["source"]["version"]
        verify_candidate_files(archives, receipt)
        archives.extend(promote_host(repository, run, version, commit, output, evidence))
        record = output / receipt_name(version)
        data = receipt_bytes(receipt)
        require(not record.exists() or record.read_bytes() == data, "Release receipt differs")
        record.write_bytes(data)
        archives.append(record)
    assets = [*archives, *(checksum(path) for path in archives)]

    release = next((candidate for candidate in paged(f"repos/{repository}/releases", None)
                    if candidate.get("tag_name") == tag), None)
    if release is None:
        request = output / "draft-request.json"
        request.write_text(json.dumps({"tag_name": tag, "name": "XA Mass " + tag,
                                       "draft": True, "body": notes(contract, run, commit)}),
                           encoding="utf-8")
        # The create response is authoritative; listing immediately afterwards
        # may not yet expose the new Draft to the workflow token.
        release = json.loads(gh("api", "--method", "POST", f"repos/{repository}/releases",
                                "--input", str(request)))
    validate_draft(release, tag, assets)
    if standalone_host_release(version):
        require(release["body"].strip() == notes(contract, run, commit).strip(),
                "Existing Draft release notes or proof identity changed")
    existing = {asset["name"] for asset in release.get("assets", [])}
    with tempfile.TemporaryDirectory(prefix="draft-assets-", dir=output) as temporary:
        directory = Path(temporary).resolve()
        require(directory.is_relative_to(output), "Draft staging escaped output directory")
        for path in assets:
            if path.name in existing:
                gh("release", "download", tag, "--repo", repository, "--pattern", path.name, "--dir", str(directory))
                verify_existing_asset(path, directory / path.name)
        for path in assets:
            if path.name not in existing:
                gh("release", "upload", tag, str(path), "--repo", repository)
    release = api(f"repos/{repository}/releases/{release['id']}")
    validate_draft(release, tag, assets)
    require({asset['name'] for asset in release['assets']} == {path.name for path in assets}, "Draft assets are incomplete")
    print(f"Draft ready: {tag} commit={commit} proofRun={run['id']} assets={len(assets)}")


def check_preflight(repository: str, tag: str, commit: str) -> dict:
    """Validate release prerequisites before pushing a tag or promoting a Draft."""
    require(bool(re.fullmatch(r"v[0-9]+\.[0-9]+\.[0-9]+", tag)), "Release tag must be v<major>.<minor>.<patch>")
    require(bool(re.fullmatch(r"[0-9a-f]{40}", commit)), "Release commit must be a full SHA")
    version = tag[1:]
    release_contract(version)
    workflow_version = metadata(ROOT)["version"]
    require(
        workflow_version == version,
        f"distribution/release.json version={workflow_version} differs from requested {version}",
    )
    comparison = api(f"repos/{repository}/compare/{commit}...main")
    require(comparison["status"] in {"identical", "ahead"}, "Release commit does not belong to main")
    proof_run_id: int | None = None
    proof_status = "ready"
    run = {}
    try:
        run, _ = find_run(repository, commit)
        if standalone_host_release(version):
            verified_release(repository, run, version, commit)
        proof_run_id = int(run["id"])
    except ValueError as missing:
        proof_status = str(missing)
    summary = {
        "tag": tag,
        "version": version,
        "commit": commit,
        "workflowVersion": workflow_version,
        "contractPresent": True,
        "commitOnMain": True,
        "manualProofRunId": proof_run_id,
        "manualProofAttempt": run.get("run_attempt"),
        "manualProofJobCount": run.get("proof_job_count"),
        "runtimeProducerAttempt": run.get("runtime_producer_attempt"),
        "chatProducerAttempt": run.get("chat_producer_attempt"),
        "previewProducerAttempt": run.get("preview_producer_attempt"),
        "chatConsumerAttempt": run.get("chat_consumer_attempt"),
        "manualProofStatus": proof_status,
        "readyToTag": proof_run_id is not None,
    }
    print(json.dumps(summary, indent=2))
    return summary


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repository", required=True)
    parser.add_argument("--tag", required=True)
    parser.add_argument("--commit", required=True)
    parser.add_argument("--output", type=Path, default=ROOT / "build/release-candidate")
    parser.add_argument("--check", action="store_true",
                        help="Preflight release contract, proof-ci.yml version, and manual Proof availability without creating a Draft")
    options = parser.parse_args()
    if options.check:
        summary = check_preflight(options.repository, options.tag, options.commit)
        if not summary["readyToTag"]:
            raise SystemExit(2)
        return
    prepare(options.repository, options.tag, options.commit, options.output)


if __name__ == "__main__":
    main()
