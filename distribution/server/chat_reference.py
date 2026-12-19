"""Build and verify the opt-in Chat companion of a Release Preview Runtime."""
from __future__ import annotations

import argparse
import gzip
import hashlib
import json
import os
import sys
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
                    "candidate-count": 32, "models": [{"id": "qwen3-0.6b"}, {"id": "qwen3-1.7b"}]}},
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


# One reviewed cutover on the external Basic deployment. Never derive an ID
# from a prefix or infer that another provider offers an interchangeable model.
MODEL_CUTOVER = {
    "github-copilot": ("copilot/claude-haiku-4.5", "claude-haiku-4.5", "Anthropic"),
    "google-free": ("google/models/gemini-3.1-flash-lite", "gemini-3.1-flash-lite", "Google"),
}
MODEL_RENAMES = {old: new for old, new, _ in MODEL_CUTOVER.values()}


def strict_json(raw: str):
    def unique(pairs):
        result = dict(pairs)
        if len(pairs) != len(result):
            raise ValueError("Duplicate JSON field")
        return result

    def invalid_number(_):
        raise ValueError("Invalid number")

    try:
        return json.loads(raw, object_pairs_hook=unique, parse_constant=invalid_number)
    except (ValueError, RecursionError):
        raise ValueError("Invalid or duplicate JSON field") from None


def _fields(value, allowed):
    if not isinstance(value, dict) or value.keys() - allowed:
        raise ValueError("Unexpected configuration structure")


def rename_catalog(llm, rows):
    """Change only the exact installed pair and a possible default reference."""
    if (not isinstance(rows, list) or len(rows) != len(MODEL_RENAMES)
            or any(not isinstance(r, dict) or set(r) != {"from", "to"}
                   or not isinstance(r["from"], str) for r in rows)
            or {r["from"]: r["to"] for r in rows} != MODEL_RENAMES):
        raise ValueError("Expected the two reviewed model renames only")
    if (not isinstance(llm, dict) or llm.get("enabled") is not True or not llm.get("channel-id")
            or not isinstance(llm.get("models"), list)
            or not isinstance(llm.get("consumption", {}), dict)
            or llm.get("consumption", {}).get("enabled", False)):
        raise ValueError("Expected installed external platform-key catalog")
    models = {}
    names = set()
    for entry in llm["models"]:
        _fields(entry, {"id", "model-provider", "allowed-user-ids", "coding-only", "aliases"})
        aliases = entry.get("aliases", [])
        if not isinstance(aliases, list) or type(entry.get("coding-only", False)) is not bool:
            raise ValueError("Invalid installed model")
        for name in [entry.get("id"), *aliases]:
            if not isinstance(name, str) or not name or name in names or name in MODEL_RENAMES.values():
                raise ValueError("Duplicate, conflicting or already migrated model name")
            names.add(name)
        models[entry["id"]] = entry
    default = llm.get("default-model")
    if not isinstance(default, str) or default not in models or not MODEL_RENAMES.keys() <= models.keys():
        raise ValueError("Incomplete installed model catalog")
    for old, _, maker in MODEL_CUTOVER.values():
        # An absent startup label requires the operator's global definition check.
        label = models[old].get("model-provider", maker)
        if label not in (maker, maker.lower()):
            raise ValueError("Unexpected model maker")
    for old, new in MODEL_RENAMES.items():
        models[old]["id"] = new
    llm["default-model"] = MODEL_RENAMES.get(default, default)


def _rename_host(config):
    _fields(config, {"hostKey", "runtimeApiBaseUrl", "statusFile", "gatewayCredentialFile",
                     "apiProviders", "providers"})
    if not all(isinstance(config.get(k), str) and config[k] for k in
               ("hostKey", "runtimeApiBaseUrl", "statusFile", "gatewayCredentialFile")):
        raise ValueError("Expected a complete external Basic Host")
    providers = config.get("providers")
    channels = config.setdefault("apiProviders", {})
    if not isinstance(providers, dict) or not isinstance(channels, dict) or not MODEL_CUTOVER.keys() <= providers.keys():
        raise ValueError("Expected both reviewed providers")
    new_ids = set(MODEL_RENAMES.values())
    affected = {}
    for provider, instance in providers.items():
        _fields(instance, {"apiProvider", "usageType", "endpoint", "models", "maxParallel",
                           "awaitHealth", "clientWorkerKeys", "apiKeys", "apiKeyFile", "authentication"})
        if "apiKeys" in instance:
            raise ValueError("Normalize inline apiKeys separately before generating a private copy")
        models = instance.get("models")
        if (not isinstance(models, list) or not models or not all(isinstance(m, str) for m in models)
                or len(set(models)) != len(models) or new_ids.intersection(models)):
            raise ValueError("Invalid or already migrated model set")
        targets = set(models).intersection(MODEL_RENAMES)
        if provider not in MODEL_CUTOVER:
            if targets:
                raise ValueError("Unexpected provider with source model")
            continue
        old, new, _ = MODEL_CUTOVER[provider]
        if targets != {old} or type(instance.get("maxParallel")) is not int or instance["maxParallel"] < 1:
            raise ValueError("Unexpected provider model or capacity")
        if "apiProvider" in instance:
            local = instance["apiProvider"]
            if (not isinstance(local, str) or local not in channels
                    or "endpoint" in instance or "authentication" in instance):
                raise ValueError("Invalid channel reference")
        else:
            local = provider
            if local in channels or not isinstance(instance.get("endpoint"), str):
                raise ValueError("Conflicting inline channel")
            # Preserve implicit loopback authentication. Unlinked local channels
            # omit authentication when the inline source did, even without a key.
            spec = {"endpoint": instance.pop("endpoint"), "modelMapping": {m: m for m in models}}
            if "authentication" in instance:
                spec["authentication"] = instance.pop("authentication")
            channels[local] = spec
            instance["apiProvider"] = local
        spec = channels[local]
        if not isinstance(spec, dict):
            raise ValueError("Invalid local channel")
        if "definitionId" in spec or "definitionRevision" in spec:
            raise ValueError("Use explicit adoption for linked channels")
        endpoint = spec.get("endpoint")
        if not isinstance(endpoint, str) or not endpoint.startswith(("http://127.0.0.1:", "https://")):
            raise ValueError("Unrecognized local or HTTPS endpoint")
        if (spec.get("authentication", "bearer" if endpoint.startswith("http:") else None)
                not in ("bearer", "x-api-key")
                or (endpoint.startswith("https:") and not instance.get("apiKeyFile"))):
            raise ValueError("Check original channel authentication and credential reference")
        affected.setdefault(local, set()).add(old)
        instance["models"] = [new if m == old else m for m in models]
    for local, spec in channels.items():
        _fields(spec, {"endpoint", "authentication", "modelMapping", "definitionId", "definitionRevision"})
        mapping = spec.get("modelMapping")
        if (not isinstance(mapping, dict) or not mapping or not all(isinstance(v, str) for v in mapping.values())
                or new_ids.intersection(mapping) or mapping.keys() & MODEL_RENAMES.keys() != affected.get(local, set())):
            raise ValueError("Unexpected channel model coverage")
        if local not in affected:
            continue
        if any(mapping[name] != name for name in affected[local]):
            raise ValueError("Unreviewed upstream mapping")
        updated = {MODEL_RENAMES.get(k, k): v for k, v in mapping.items()}
        if any(updated.get(v, v) != v for v in updated.values()):
            raise ValueError("Chained model mapping")
        spec["modelMapping"] = updated
    return {p: providers[p]["maxParallel"] for p in MODEL_CUTOVER}


def migrate_model_ids(source: Path, output: Path):
    """Produce a private sibling candidate. Do not load any credential files."""
    try:
        if source.is_symlink() or not source.is_file() or output.parent.resolve() != source.parent.resolve():
            raise ValueError("Expected a local file and a sibling candidate")
        config = strict_json(source.read_text(encoding="utf-8"))
        capacities = _rename_host(config)
        reserved = [config["statusFile"], config["gatewayCredentialFile"]]
        reserved.extend(p["apiKeyFile"] for p in config["providers"].values() if "apiKeyFile" in p)
        if any(not isinstance(path, str) or output.resolve() == (source.parent / path).resolve() for path in reserved):
            raise ValueError("Reserved Host file")
        content = json.dumps(config, indent=2, allow_nan=False).encode() + b"\n"
        with open(output, "xb", opener=lambda path, flags: os.open(path, flags, 0o600)) as file:
            try:
                file.write(content)
                file.flush()
            except OSError:
                file.close()
                output.unlink(missing_ok=True)
                raise
        return {"modelRenames": MODEL_RENAMES, "maxParallel": capacities, "requiresHostCheck": True}
    except (OSError, UnicodeError, TypeError, RecursionError, RuntimeError):
        raise ValueError("Cannot generate private candidate. Check input and use a new sibling file") from None


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    if sys.argv[1:2] == ["migrate-model-ids"]:
        parser.prog += " migrate-model-ids"
        parser.add_argument("--config", type=Path, required=True)
        parser.add_argument("--output", type=Path, required=True)
        args = parser.parse_args(sys.argv[2:])
        try:
            result = migrate_model_ids(args.config, args.output)
        except ValueError as error:
            parser.error(str(error))
        print(json.dumps(result))
        return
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
