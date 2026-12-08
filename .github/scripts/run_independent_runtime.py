"""Run the consumer example from an identified SDK ZIP on the matching Runtime ZIP."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import zipfile


class InvalidInput(ValueError):
    """Fixed diagnostic text and validated Release artifact names only."""


def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def github(endpoint):
    return json.loads(subprocess.check_output(["gh", "api", endpoint], stderr=subprocess.PIPE))


def resolve_release(repository, tag, scheduled):
    if not re.fullmatch(r"[\w.-]+/[\w.-]+", repository):
        raise InvalidInput("Invalid repository")
    if tag and not re.fullmatch(r"v\d+\.\d+\.\d+", tag):
        raise InvalidInput("Specify a stable vMAJOR.MINOR.PATCH tag")
    release = github(f"repos/{repository}/releases/" + (f"tags/{tag}" if tag else "latest"))
    actual = release["tag_name"]
    if (not re.fullmatch(r"v\d+\.\d+\.\d+", actual) or tag and tag != actual
            or release.get("draft") is not False or release.get("prerelease") is not False
            or release.get("immutable") is not True):
        raise InvalidInput("Expected the selected immutable stable Release")
    if tuple(map(int, actual[1:].split("."))) < (4, 15, 0):
        if scheduled and not tag:
            return None
        raise InvalidInput("The independent Java consumer requires SDK v2 (Release 4.15.0 or later)")
    target = github(f"repos/{repository}/git/ref/tags/{actual}")["object"]
    for _ in range(8):
        if target.get("type") != "tag" or not re.fullmatch(r"[0-9a-f]{40}", target.get("sha", "")):
            break
        target = github(f"repos/{repository}/git/tags/{target['sha']}")["object"]
    commit = target.get("sha", "")
    if target.get("type") != "commit" or not re.fullmatch(r"[0-9a-f]{40}", commit):
        raise InvalidInput("Could not resolve the Release tag to its commit")
    assets = {}
    asset_ids = set()
    for component in ("server-runtime", "worker-sdk"):
        archive = f"xa-mass-{component}-{actual[1:]}.zip"
        for name in (archive, archive + ".sha256"):
            matches = [a for a in release["assets"] if a["name"] == name and a["state"] == "uploaded"]
            if len(matches) != 1 or not re.fullmatch(r"sha256:[a-f0-9]{64}", matches[0].get("digest") or ""):
                raise InvalidInput(f"Missing or ambiguous verified Release asset: {name}")
            asset_id = matches[0].get("id")
            if type(asset_id) is not int or asset_id <= 0 or asset_id in asset_ids:
                raise InvalidInput(f"Invalid or duplicate Release asset ID: {name}")
            asset_ids.add(asset_id)
            assets[name] = {"id": asset_id, "sha256": matches[0]["digest"][7:]}
    return {"repository": repository, "tag": actual, "commit": commit,
            "releaseId": release["id"], "assets": assets}


def download(lock, directory):
    for name, asset in lock["assets"].items():
        path = directory / name
        with path.open("xb") as stream:
            subprocess.run(["gh", "api", "-H", "Accept: application/octet-stream",
                            f"repos/{lock['repository']}/releases/assets/{asset['id']}"],
                           stdout=stream, stderr=subprocess.PIPE, check=True)
        if sha256(path) != asset["sha256"]:
            raise InvalidInput(f"Release asset digest mismatch: {name}")

    version = lock["tag"][1:]
    archives = []
    for component in ("server-runtime", "worker-sdk"):
        archive = directory / f"xa-mass-{component}-{version}.zip"
        digest = lock["assets"][archive.name]["sha256"]
        if (directory / (archive.name + ".sha256")).read_text().split() != [digest, archive.name]:
            raise InvalidInput(f"SHA256 sidecar mismatch: {archive.name}")
        archives.extend([str(archive), digest])
    return archives


def unique_member(archive, name):
    if archive.namelist().count(name) != 1:
        raise InvalidInput(f"Missing or duplicate archive member: {name}")
    return archive.read(name)


class ExampleFailure(Exception):
    def __init__(self, exit_code, report_saved):
        super().__init__("Packaged consumer failed or did not report a confirmed success")
        self.exit_code = exit_code
        self.report_saved = report_saved


def run_example(version, commit, runtime, runtime_sha, sdk, sdk_sha, redis_url, output):
    if not re.fullmatch(r"\d+\.\d+\.\d+", version) or not re.fullmatch(r"[a-f0-9]{40}", commit):
        raise InvalidInput("Invalid candidate coordinates")
    if sha256(Path(sdk)) != sdk_sha or sha256(Path(runtime)) != runtime_sha:
        raise InvalidInput("Candidate bytes differ from producer SHA256")
    with tempfile.TemporaryDirectory(prefix="xa-mass-release-entry-") as temporary:
        entry = Path(temporary) / "run.py"
        for component, path, schema in (("server-runtime", runtime, 6), ("worker-sdk", sdk, 2)):
            root = f"xa-mass-{component}-{version}"
            with zipfile.ZipFile(path) as archive:
                manifest = json.loads(unique_member(archive, root + "/manifest.json"))
                if (manifest.get("schemaVersion"), manifest.get("gitCommit"), manifest.get("version")) != (schema, commit, version):
                    raise InvalidInput(f"{component} manifest identity mismatch")
                if component == "worker-sdk":
                    entry.write_bytes(unique_member(archive, root + "/examples/independent-runtime/run.py"))
        env = {k: os.environ[k] for k in ("PATH", "JAVA_HOME", "HOME", "LANG", "LC_ALL", "GRADLE_USER_HOME")
               if k in os.environ}
        summary = Path(temporary) / "summary.json"
        proc = subprocess.run([sys.executable, str(entry), "--runtime-zip", str(Path(runtime).resolve()),
                        "--sdk-zip", str(Path(sdk).resolve()), "--version", version, "--commit", commit,
                        "--runtime-sha256", runtime_sha, "--sdk-sha256", sdk_sha,
                        "--redis-url", redis_url, "--output", str(summary)], cwd=temporary, env=env)
        report = None
        if summary.is_file():
            try:
                report = json.loads(summary.read_text(encoding="utf-8"))
            except ValueError:
                pass
        if isinstance(report, dict) and type(report.get("passed")) is bool:
            if proc.returncode == 0 and report["passed"]:
                output.write_bytes(summary.read_bytes())
                return
            if not report["passed"]:
                output.write_bytes(summary.read_bytes())
                raise ExampleFailure(proc.returncode, True)
        raise ExampleFailure(proc.returncode, False)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_subparsers(dest="mode", required=True)
    candidate = modes.add_parser("candidate")
    for key in ("runtime-zip", "sdk-zip", "version", "commit", "runtime-sha256", "sdk-sha256"):
        candidate.add_argument("--" + key, required=True)
    release = modes.add_parser("release")
    release.add_argument("--repository", required=True)
    release.add_argument("--tag", default="")
    release.add_argument("--scheduled", action="store_true")
    for mode in (candidate, release):
        mode.add_argument("--redis-url", required=True)
        mode.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    args.output.parent.mkdir(parents=True, exist_ok=True)
    stage = "verify-archives"
    try:
        if args.mode == "candidate":
            run_example(args.version, args.commit, args.runtime_zip, args.runtime_sha256, args.sdk_zip,
                        args.sdk_sha256, args.redis_url, args.output)
            return
        stage = "resolve-release"
        lock = resolve_release(args.repository, args.tag, args.scheduled)
        if lock is None:
            print("Awaiting publication of the first SDK v2 Release. Consumer proof did not run.")
            args.output.write_text(json.dumps({"status": "awaiting_first_sdk_v2_release"}) + "\n")
            return
        args.output.with_name("release.json").write_text(json.dumps(lock, indent=2) + "\n")
        stage = "download-assets"
        with tempfile.TemporaryDirectory(prefix="xa-mass-release-assets-") as temporary:
            artifacts = download(lock, Path(temporary))
            stage = "verify-archives"
            run_example(lock["tag"][1:], lock["commit"], *artifacts, args.redis_url, args.output)
    except Exception as error:
        if isinstance(error, ExampleFailure) and error.report_saved:
            raise
        if isinstance(error, ExampleFailure):
            stage = "execute-example"
        failure = {"passed": False, "stage": stage, "failureType": type(error).__name__}
        if isinstance(error, InvalidInput):
            failure["reason"] = str(error)
        elif isinstance(error, subprocess.CalledProcessError):
            failure["reason"] = "GitHub Release request failed"
            failure["exitCode"] = error.returncode
        elif isinstance(error, ExampleFailure):
            failure["exitCode"] = error.exit_code
        args.output.write_text(json.dumps(failure) + "\n")
        raise


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        # Child command arguments and external error messages may contain private deployment coordinates.
        print(f"Independent Runtime proof failed ({type(error).__name__}). See the summary.", file=sys.stderr)
        sys.exit(1)
