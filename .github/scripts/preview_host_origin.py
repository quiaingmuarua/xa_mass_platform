"""Bind the independent Host build to the Preview producer and check it again at the consumer."""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import sys
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "xa-llm"))
from run_consumer import EXAMPLE, GATEWAY, JAR, MODULES, PREVIEW, digest, read, require, validate_build, write


def bind_or_check(args):
    receipt = read(args.receipt)
    if args.build:
        origin = validate_build(args.build)
        origin["sdkProducerAttempt"] = args.sdk_attempt
    else:
        origin = receipt["hostBuild"]
    require(args.sdk_attempt > 0 and origin["sdkProducerAttempt"] == args.sdk_attempt and
            origin["sdk"] == {"gitCommit": args.commit, "version": args.version, "archiveSha256": args.sdk_sha256}
            and receipt["gitCommit"] == args.commit and receipt["passed"] is True,
            "Host build differs from the selected SDK producer or Preview commit")
    require(set(origin["sdkJars"]) == set(MODULES) and set(origin["gatewaySha256"]) == set(GATEWAY),
            "Incomplete Host SDK evidence")
    archive = args.input / (PREVIEW + ".zip")
    require(digest(archive) == receipt["archiveSha256"], "Preview archive differs from its receipt")
    with zipfile.ZipFile(archive) as z:
        manifest = json.loads(z.read(f"{PREVIEW}/preview-manifest.json"))
        require(manifest["gitCommit"] == args.commit, "Packaged Preview commit mismatch")
        for name in (JAR, EXAMPLE):
            with z.open(f"{PREVIEW}/chat-worker/{name}") as stream:
                sha = hashlib.file_digest(stream, "sha256").hexdigest()
            require(sha == origin["sha256"][name] == manifest["sha256"]["chat-worker/" + name],
                    "Packaged Host differs from the independent build")
    for name in GATEWAY:
        path = args.input / "gateway" / name
        if args.build:
            path.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(args.build / "gateway" / name, path)
        require(digest(path) == origin["gatewaySha256"][name], "Gateway differs from candidate SDK fixture")
    if args.build:
        write(args.receipt, dict(receipt, hostBuild=origin))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for key in ("input", "receipt"):
        parser.add_argument("--" + key, required=True, type=Path)
    parser.add_argument("--build", type=Path, help="Producer only: independent build directory")
    for key in ("sdk-sha256", "commit", "version"):
        parser.add_argument("--" + key, required=True)
    parser.add_argument("--sdk-attempt", type=int, required=True)
    bind_or_check(parser.parse_args())
