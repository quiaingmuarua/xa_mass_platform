"""Verify and unpack the selected CI Preview for a product consumer."""
import argparse
import hashlib
import json
from pathlib import Path
import zipfile


PREVIEW = "xa-mass-scenario-preview-0.1.0-preview"


def unpack_candidate(inputs, destination, receipt, *, artifact_name, producer_attempt, commit, sha256):
    if producer_attempt <= 0 or artifact_name != f"xa-mass-scenario-preview-{producer_attempt}":
        raise ValueError("Preview artifact name differs from its producer attempt")
    verified = json.loads((inputs / "archive-verification.json").read_text(encoding="utf-8"))
    if (verified.get("passed") is not True or verified.get("gitCommit") != commit
            or verified.get("archiveSha256") != sha256):
        raise ValueError("Preview producer receipt differs from the selected commit or ZIP")
    with (inputs / f"{PREVIEW}.zip").open("rb") as stream:
        if hashlib.file_digest(stream, "sha256").hexdigest() != sha256:
            raise ValueError("Downloaded Preview ZIP differs from the producer SHA256")
        with zipfile.ZipFile(stream) as bundle:
            if json.loads(bundle.read(f"{PREVIEW}/preview-manifest.json")).get("gitCommit") != commit:
                raise ValueError("Packaged Preview manifest differs from the selected commit")
            destination.mkdir(parents=True, exist_ok=False)
            bundle.extractall(destination)
    verified.update(artifactName=artifact_name, producerAttempt=producer_attempt)
    receipt.parent.mkdir(parents=True, exist_ok=True)
    receipt.write_text(json.dumps(verified, indent=2) + "\n", encoding="utf-8")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--input", required=True, type=Path)
    parser.add_argument("--destination", required=True, type=Path)
    parser.add_argument("--receipt", required=True, type=Path)
    parser.add_argument("--artifact-name", required=True)
    parser.add_argument("--producer-attempt", required=True, type=int)
    parser.add_argument("--commit", required=True)
    parser.add_argument("--sha256", required=True)
    args = parser.parse_args()
    unpack_candidate(args.input, args.destination, args.receipt, artifact_name=args.artifact_name,
                     producer_attempt=args.producer_attempt, commit=args.commit, sha256=args.sha256)


if __name__ == "__main__":
    main()
