"""Build and verify the opt-in Chat companion of a Release Preview Runtime."""
from __future__ import annotations

import argparse
import gzip
import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess


MODELS = {
    "qwen3-0.6b": (8080, 2, "provider-a"),
    "qwen3-1.7b": (8081, 1, "provider-b"),
}
ALIASES = {"alpha": "qwen3-0.6b", "beta": "qwen3-0.6b", "gamma": "qwen3-1.7b"}
GROUP = "chat-workers"
RUNTIME_OVERRIDES = {
    "xa": {"mass": {
        "scenarios": {"llm": {"enabled": True, "default-model": "qwen3-0.6b",
                    "models": [{"id": "qwen3-0.6b", "refill-count": 2}, {"id": "qwen3-1.7b", "refill-count": 1}]}},
        "users": {"role-permission-grants-json": '{"admin":["chat.use"]}'},
        "worker-assembly": {"target-pools": {
            "pools": {"chat-model-target": {
                "function-name": "worker.chat.model",
                "dimensions": [{"name": "model", "source": "worker", "property-key": "chat.models", "required": True, "multi-value": True}],
            }},
            "groups": {GROUP: {"pools": {"chat-model-target": {}}}},
        }},
    }},
}
SYSTEMD = ("xa-mass-chat-providers.service", "xa-mass-chat-worker@.service", "60-chat-reference.conf")
CONTENTS = {"compose.json", "runtime.env", "images.tar.gz", "start-worker.py",
            "operator/upgrade_host.py", "operator/chat_reference.py"} | {f"systemd/{name}" for name in SYSTEMD}
SHA256 = re.compile(r"[0-9a-f]{64}")
VERSION = re.compile(r"[0-9]+\.[0-9]+\.[0-9]+")


def digest(path: Path) -> str:
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def read_json(path: Path):
    return json.loads(path.read_text(encoding="utf-8"))


def write_json(path: Path, value) -> None:
    path.write_text(json.dumps(value, indent=2) + "\n", encoding="utf-8")


def image_tag(version: str, model: str) -> str:
    return f"xa-mass/chat-provider:{version}-{model}"


def image_identity(tag: str) -> str:
    raw = subprocess.check_output(["docker", "image", "inspect", tag], text=True)
    image, = json.loads(raw)
    if (image["Os"], image["Architecture"]) != ("linux", "amd64"):
        raise ValueError("Chat Provider image must be linux/amd64")
    return image["Id"]


def compose(version: str) -> dict:
    return {"services": {
        alias: {
            "image": image_tag(version, model),
            "pull_policy": "never",
            "restart": "unless-stopped",
            "ports": [f"127.0.0.1:{port}:8080"],
            "environment": {"LLAMA_ARG_N_PARALLEL": str(slots), "LLAMA_ARG_THREADS": "2"},
        }
        for model, (port, slots, alias) in MODELS.items()
    }}


def content_paths(root: Path) -> set[str]:
    files = set()
    for path in root.rglob("*"):
        if path.is_symlink() or not (path.is_dir() or path.is_file()):
            raise ValueError("Chat bundle can contain only regular files and directories")
        if path.is_file():
            files.add(path.relative_to(root).as_posix())
    return files


def verify(bundle: Path, version: str, commit: str) -> dict:
    if not bundle.is_dir() or bundle.is_symlink():
        raise ValueError("Chat bundle must be a regular directory")
    files = content_paths(bundle)
    manifest = read_json(bundle / "manifest.json")
    if (manifest["schemaVersion"] != 1 or not VERSION.fullmatch(version)
            or not re.fullmatch(r"[0-9a-f]{40}", commit)
            or (manifest["version"], manifest["gitCommit"]) != (version, commit)):
        raise ValueError("Chat bundle version or commit differs from Runtime")
    proof = manifest["proof"]
    if (any(type(proof[name]) is not int or proof[name] < 1 for name in ("runId", "producerAttempt", "previewAttempt"))
            or not SHA256.fullmatch(proof["previewSha256"])):
        raise ValueError("Chat bundle has invalid Proof coordinates")
    hashes = manifest["sha256"]
    jars = set(hashes) - CONTENTS
    if (files != set(hashes) | {"manifest.json"} or not CONTENTS <= set(hashes) or not jars
            or not all(re.fullmatch(r"worker/lib/[A-Za-z0-9_.-]+\.jar", name) for name in jars)
            or not any(Path(name).name.startswith("xa-mass-chat-") for name in jars)):
        raise ValueError("Chat bundle contents differ from the manifest")
    for name, expected in hashes.items():
        if not SHA256.fullmatch(expected) or digest(bundle / name) != expected:
            raise ValueError(f"Chat bundle SHA256 mismatch: {name}")
    images = manifest["images"]
    if set(images) != set(MODELS) or any(
            not re.fullmatch(r"sha256:[0-9a-f]{64}", value) for value in images.values()):
        raise ValueError("Chat bundle must identify both Provider images")
    if read_json(bundle / "compose.json") != compose(version):
        raise ValueError("Chat Compose must use the pinned image tags and private ports")
    return manifest


def build(args: argparse.Namespace) -> dict:
    if not VERSION.fullmatch(args.version):
        raise ValueError("Chat bundle requires a release SemVer")
    receipt = read_json(args.preview_receipt)
    preview = read_json(args.preview / "preview-manifest.json")
    if not receipt["passed"] or receipt["gitCommit"] != args.commit or preview["gitCommit"] != args.commit:
        raise ValueError("Verified Preview must identify the release commit")
    out = args.output
    lib = out / "worker/lib"
    lib.mkdir(parents=True)
    jar = args.preview / "chat-worker/llm-worker.jar"
    if digest(jar) != preview["sha256"]["chat-worker/llm-worker.jar"]:
        raise ValueError("Chat Worker differs from verified Preview")
    # The deployed 4.18 systemd template consumes its original classpath and main.
    shutil.copyfile(jar, lib / "xa-mass-chat-worker.jar")
    here = Path(__file__).resolve().parent
    assets = here / "chat_reference_assets"
    shutil.copytree(assets / "systemd", out / "systemd")
    shutil.copyfile(assets / "start-worker.py", out / "start-worker.py")
    (out / "operator").mkdir()
    for name in ("chat_reference.py", "upgrade_host.py"):
        shutil.copyfile(here / name, out / "operator" / name)
    write_json(out / "compose.json", compose(args.version))
    (out / "runtime.env").write_text(
        "SPRING_APPLICATION_JSON='" + json.dumps(RUNTIME_OVERRIDES, separators=(",", ":")) + "'\n",
        encoding="utf-8",
    )
    tags, image_ids = [], {}
    for model, source in zip(MODELS, (args.image_small, args.image_large), strict=True):
        tag = image_tag(args.version, model)
        subprocess.run(["docker", "image", "tag", source, tag], check=True)
        tags.append(tag)
        image_ids[model] = image_identity(tag)
    with subprocess.Popen(["docker", "save", *tags], stdout=subprocess.PIPE) as export:
        with gzip.open(out / "images.tar.gz", "wb", compresslevel=1) as archive:
            shutil.copyfileobj(export.stdout, archive, length=1024 * 1024)
        if export.wait() != 0:
            raise RuntimeError("Docker could not export both Chat Provider images")
    manifest = {
        "schemaVersion": 1, "version": args.version, "gitCommit": args.commit,
        "proof": {"runId": args.run_id, "producerAttempt": args.attempt,
                  "previewAttempt": receipt["producerAttempt"], "previewSha256": receipt["archiveSha256"]},
        "images": image_ids,
        "sha256": {name: digest(out / name) for name in sorted(content_paths(out))},
    }
    write_json(out / "manifest.json", manifest)
    return verify(out, args.version, args.commit)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    for flag in ("preview", "preview-receipt", "output"):
        parser.add_argument(f"--{flag}", type=Path, required=True)
    for flag in ("version", "commit", "image-small", "image-large"):
        parser.add_argument(f"--{flag}", required=True)
    for flag in ("run-id", "attempt"):
        parser.add_argument(f"--{flag}", type=int, required=True)
    manifest = build(parser.parse_args())
    print(json.dumps({key: manifest[key] for key in ("version", "gitCommit", "proof", "images")}))


if __name__ == "__main__":
    main()
