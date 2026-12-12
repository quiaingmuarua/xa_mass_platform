"""Build the XA LLM Host with a selected Worker SDK, or exercise that build against a selected Preview."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import sys
import tempfile
import zipfile

APP = Path(__file__).resolve().parent
JAR = "llm-worker.jar"
EXAMPLE = "worker.example.json"
MODULES = ("xa-mass-java-worker", "xa-mass-worker-core", "xa-mass-worker-delivery-contract")
FIXTURE = "examples/independent-runtime"
GATEWAY = tuple(f"staging_ingress/{name}.py" for name in ("__init__", "gateway", "renderer"))
PREVIEW = "xa-mass-scenario-preview-0.1.0-preview"


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def digest(path):
    with path.open("rb") as data:
        return hashlib.file_digest(data, "sha256").hexdigest()


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def write(path, obj):
    path.write_text(json.dumps(obj, indent=2, sort_keys=True) + "\n", encoding="utf-8")


def sdk_identity(candidate):
    version, commit = candidate["version"], candidate["gitCommit"]
    sha = candidate["archives"]["sdk"]["sha256"]
    require(re.fullmatch(r"\d+\.\d+\.\d+", version) and re.fullmatch(r"[0-9a-f]{40}", commit)
            and re.fullmatch(r"[0-9a-f]{64}", sha), "Invalid candidate SDK identity")
    return {"version": version, "gitCommit": commit, "archiveSha256": sha}


def unpack(archive, root, dest):
    # A fresh directory with one known root also prevents old repository metadata shadowing the SDK.
    dest.mkdir()
    seen = set()
    with zipfile.ZipFile(archive) as bundle:
        for entry in bundle.infolist():
            name = entry.filename.rstrip("/")
            parts = name.split("/")
            require(parts[0] == root and not ({"", ".", ".."} & set(parts)) and "\\" not in name
                    and ":" not in name and not stat.S_ISLNK(entry.external_attr >> 16)
                    and name.casefold() not in seen, "Unexpected or duplicate ZIP path")
            seen.add(name.casefold())
            bundle.extract(entry, dest)
    return dest / root


def module_path(name, version):
    return f"repository/com/xa/mass/{name}/{version}/{name}-{version}.jar"


def sdk_contents(archive, identity):
    require(digest(archive) == identity["archiveSha256"], "SDK ZIP differs from candidate SHA-256")
    version = identity["version"]
    root = f"xa-mass-worker-sdk-{version}"
    with zipfile.ZipFile(archive) as sdk:
        manifest = json.loads(sdk.read(f"{root}/manifest.json"))
        require(manifest["schemaVersion"] == 2 and manifest["repository"] == "repository"
                and manifest["version"] == version and manifest["gitCommit"] == identity["gitCommit"],
                "SDK manifest differs from candidate version or commit")
        jars = {n: hashlib.sha256(sdk.read(f"{root}/{module_path(n, version)}")).hexdigest() for n in MODULES}
        gateway = {n: hashlib.sha256(sdk.read(f"{root}/{FIXTURE}/{n}")).hexdigest() for n in GATEWAY}
    return root, jars, gateway


def build(args):
    work = args.work_dir.resolve()
    work.mkdir(parents=True, exist_ok=True)
    identity = sdk_identity(read(args.candidate))
    with tempfile.TemporaryDirectory(prefix="host-build-", dir=work) as temporary:
        tmp = Path(temporary)
        archive = tmp / "sdk.zip"
        shutil.copyfile(args.sdk_zip, archive)
        root, jars, gateway = sdk_contents(archive, identity)
        sdk = unpack(archive, root, tmp / "inputs")
        fixture = sdk / FIXTURE
        wrapper = [str(fixture / "gradlew.bat")] if os.name == "nt" else ["sh", str(fixture / "gradlew")]
        out = tmp / "gradle-build"
        subprocess.run([*wrapper, "--console=plain", "--project-cache-dir", str(tmp / "project-cache"),
                        "-p", str(APP / "worker-host"), f"-PxaMassSdkRoot={sdk}", f"-PxaMassCommit={identity['gitCommit']}",
                        f"-PxaMassVersion={identity['version']}", f"-PhostBuildDir={out}", "test", "jar"],
                       cwd=APP / "worker-host", check=True)
        require(read(out / "sdk-jars.json") == jars, "Host dependencies differ from the selected SDK repository")
        host = work / "host"
        host.mkdir(exist_ok=True)
        shutil.copyfile(out / "libs" / JAR, tmp / JAR)
        shutil.copyfile(APP / "worker-host" / EXAMPLE, tmp / EXAMPLE)
        files = {name: digest(tmp / name) for name in (JAR, EXAMPLE)}
        for name in files:
            (tmp / name).replace(host / name)
        write(host / "manifest.json", {"sha256": files})
        for name in GATEWAY:
            target = work / "gateway" / name
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(fixture / name, target)
        archive.replace(work / "sdk.zip")
        write(tmp / "build-host.json", {"sdk": identity, "sdkJars": jars, "sha256": files, "gatewaySha256": gateway})
        (tmp / "build-host.json").replace(work / "build-host.json")
    print(f"Built {host / JAR}  SHA-256 {files[JAR]}")


def validate_build(work):
    build = read(work / "build-host.json")
    _, jars, gateway = sdk_contents(work / "sdk.zip", build["sdk"])
    require(build["sdkJars"] == jars and build["gatewaySha256"] == gateway and
            all(digest(work / "gateway" / n) == h for n, h in gateway.items()), "SDK evidence differs from build")
    hashes = {n: digest(work / "host" / n) for n in (JAR, EXAMPLE)}
    require(build["sha256"] == hashes == read(work / "host/manifest.json")["sha256"], "Built Host fingerprint changed")
    return build


def preview_identity(archive, receipt):
    require(receipt.get("passed") is True and re.fullmatch(r"[0-9a-f]{40}", receipt["gitCommit"])
            and digest(archive) == receipt["archiveSha256"], "Preview differs from verification receipt")
    with zipfile.ZipFile(archive) as bundle:
        manifest = json.loads(bundle.read(f"{PREVIEW}/preview-manifest.json"))
    require(manifest["gitCommit"] == receipt["gitCommit"], "Preview manifest commit differs from receipt")
    return {k: receipt[k] for k in ("gitCommit", "archiveSha256", "producerAttempt") if k in receipt}


def verify(args):
    work = args.work_dir.resolve()
    output = work / "reference"
    output.mkdir(parents=True, exist_ok=True)
    summary = output / "summary.json"
    write(summary, {"passed": False, "stage": "verify-build"})
    build = validate_build(work)
    inputs = {"sdk": build["sdk"], "sdkJars": build["sdkJars"]}
    write(summary, dict(inputs, passed=False, stage="verify-preview"))
    runtime = preview_identity(args.preview_zip, read(args.preview_receipt))
    inputs["preview"] = runtime
    write(summary, dict(inputs, passed=False, stage="unpack-preview"))
    with tempfile.TemporaryDirectory(prefix="host-verify-", dir=work) as temporary:
        root = unpack(args.preview_zip, PREVIEW, Path(temporary) / "inputs")
        command = [sys.executable, str(APP / "acceptance/run_provider_proof.py"), "--root", str(root),
                   "--candidate-host", str(work / "host"), "--gateway-fixture", str(work / "gateway"),
                   "--provider-image", args.provider_image, "--secondary-provider-image", args.secondary_provider_image,
                   "--output", str(output)]
        if args.client_wheel is not None:
            command.extend(["--client-wheel", str(args.client_wheel.resolve())])
        write(summary, dict(inputs, passed=False, stage="start-runner"))
        result = subprocess.run(command)
        proof = read(summary)
        if result.returncode or not proof.get("passed") or proof.get("hostJarSha256") != build["sha256"][JAR]:
            if proof.get("passed"):
                proof.update(stage="verify-executed-host", failure="Executed Host differs from build receipt")
            proof["passed"] = False
        write(summary, dict(proof, **inputs))
        result.check_returncode()
        require(proof["passed"] is True, "Host proof failed at " + proof["stage"])
        print(f"Verified dispatch evidence: {output / 'summary.json'}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    make = commands.add_parser("build-host")
    check = commands.add_parser("verify-host")
    for sub in (make, check):
        sub.add_argument("--work-dir", required=True, type=Path)
    make.add_argument("--sdk-zip", required=True, type=Path)
    make.add_argument("--candidate", required=True, type=Path)
    check.add_argument("--preview-zip", required=True, type=Path)
    check.add_argument("--preview-receipt", required=True, type=Path)
    check.add_argument("--client-wheel", type=Path, help="Reuse this wheel instead of building the local client")
    check.add_argument("--provider-image", default="xa-mass/chat-provider:qwen3-0.6b")
    check.add_argument("--secondary-provider-image", default="xa-mass/chat-provider:qwen3-1.7b")
    args = parser.parse_args()
    (build if args.action == "build-host" else verify)(args)


if __name__ == "__main__":
    main()
