"""Offline XA LLM configuration review and one-way migration. Never activate a Host."""
from __future__ import annotations

import argparse
import json
import os
import re
from pathlib import Path

GROUP = "chat-workers"


def read_json(path: Path):
    return strict_json(path.read_text(encoding="utf-8"))


def write_json(path: Path, value) -> None:
    path.write_text(json.dumps(value, indent=2) + "\n", encoding="utf-8")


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


def _write_candidate(config, output):
    content = json.dumps(config, indent=2, allow_nan=False).encode() + b"\n"
    with open(output, "xb", opener=lambda path, flags: os.open(path, flags, 0o600)) as file:
        try:
            file.write(content)
            file.flush()
        except OSError:
            file.close()
            output.unlink(missing_ok=True)
            raise


def binding_candidate(config, bindings):
    """Require exact per-instance operator intent. Never read credential contents."""
    _fields(config, {"hostKey", "runtimeApiBaseUrl", "statusFile", "providerAccessKeyFile",
                     "gatewayCredentialFile", "management", "apiProviders", "providers", "requireQualifiedChannels"})
    _fields(bindings, {"hostKey", "providerAccessKeyFile", "providers", "enableManagement"})
    if "enableManagement" in bindings:
        if bindings["enableManagement"] is not True or "management" in config:
            raise ValueError("Management requires explicit initial opt-in")
        config["management"] = {"enabled": True, "revision": 1}
    instances, reviewed = config.get("providers"), bindings.get("providers")
    channels = config.setdefault("apiProviders", {})
    key_file = bindings.get("providerAccessKeyFile")
    if (not isinstance(config.get("hostKey"), str) or not config["hostKey"]
            or bindings.get("hostKey") != config["hostKey"] or not isinstance(channels, dict)
            or not isinstance(instances, dict) or not instances or not isinstance(reviewed, dict)
            or reviewed.keys() != instances.keys() or not isinstance(key_file, str) or not key_file
            or not isinstance(config.get("runtimeApiBaseUrl"), str)
            or not config["runtimeApiBaseUrl"].startswith("https://")
            or config.get("providerAccessKeyFile", key_file) != key_file
            or "providerAccessKeyFile" in config and "gatewayCredentialFile" in config):
        raise ValueError("Review exact Host, HTTPS Runtime, Provider credential reference and all instance IDs")
    if "management" in config:
        _fields(config["management"], {"enabled", "revision", "lastOperationId", "lastDigest"})
    original = set(channels)
    checked, coordinates, counts = {}, set(), {}
    for instance, p in instances.items():
        _fields(p, {"apiProvider", "usageType", "endpoint", "models", "maxParallel", "awaitHealth",
                    "clientWorkerKeys", "apiKeys", "apiKeyFile", "authentication", "enabled"})
        if "apiKeys" in p:
            raise ValueError("Normalize inline apiKeys before migration")
        models, count = p.get("models"), p.get("maxParallel")
        if (not isinstance(models, list) or not models or not all(isinstance(m, str) and m for m in models)
                or len(set(models)) != len(models) or type(count) is not int or not 1 <= count <= 15000
                or not re.fullmatch(r"[a-zA-Z0-9_-]{1,64}", instance)):
            raise ValueError("Invalid model set, instance ID or capacity")
        counts[instance] = count
        clients = p.get("clientWorkerKeys", [f"{config['hostKey']}/{instance}/{i + 1}" for i in range(count)])
        if (not isinstance(clients, list) or len(clients) != count or len(set(clients)) != count
                or any(not isinstance(k, str) or not k for k in clients) or coordinates.intersection(clients)):
            raise ValueError("Conflicting client registration coordinates")
        coordinates.update(clients)
        row = reviewed[instance]
        _fields(row, {"apiProvider", "definitionId", "definitionRevision", "addressMode", "authentication",
                      "modelMapping", "endpoint"})
        local, definition, rev = row.get("apiProvider"), row.get("definitionId"), row.get("definitionRevision")
        if (not all(isinstance(i, str) and re.fullmatch("[a-zA-Z0-9_-]{1,64}", i) for i in (local, definition))
                or type(rev) is not int or rev < 1 or row.get("addressMode") not in ("fixed", "host")):
            raise ValueError("Expected explicit channel coordinates and target policy")
        if "apiProvider" in p:
            if (local != p["apiProvider"] or local not in original or "endpoint" in p or "authentication" in p):
                raise ValueError("Changing an existing channel is not supported")
            spec = channels[local]
            _fields(spec, {"endpoint", "authentication", "modelMapping", "definitionId", "definitionRevision", "addressMode"})
        else:
            if local in original or local in checked:
                raise ValueError("Inline resources require distinct new local names")
            spec = {"endpoint": p.pop("endpoint", None), "modelMapping": {m: m for m in models}}
            if "authentication" in p:
                spec["authentication"] = p.pop("authentication")
            p["apiProvider"] = local
        endpoint, mapping = spec.get("endpoint"), spec.get("modelMapping")
        if (not isinstance(endpoint, str) or endpoint != row.get("endpoint") or not isinstance(mapping, dict)
                or mapping != row.get("modelMapping") or not set(models) <= mapping.keys()
                or not all(isinstance(v, str) and v for v in mapping.values())
                or spec.get("definitionId", definition) != definition or spec.get("definitionRevision", rev) != rev
                or ("definitionId" in spec) != ("definitionRevision" in spec)
                or "definitionId" in spec and spec.get("addressMode", "fixed") != row["addressMode"]):
            raise ValueError("Review channel target, existing definition and exact mapping")
        auth = spec.get("authentication", "bearer" if endpoint.startswith("http://") else None)
        if "apiKeyFile" not in p:
            if (row["addressMode"] != "host" or auth != "none" and
                    ("definitionId" in spec or not endpoint.startswith("http://127.0.0.1:"))):
                raise ValueError("Check unauthenticated local service")
            auth = "none"
        if (auth != row.get("authentication") or auth not in ("none", "bearer", "x-api-key")
                or ("apiKeyFile" in p) != (auth != "none")):
            raise ValueError("Review each instance credential and authentication separately")
        target = dict(spec, authentication=auth, definitionId=definition, definitionRevision=rev)
        if row["addressMode"] == "host":
            target["addressMode"] = "host"
        if checked.setdefault(local, target) != target:
            raise ValueError("Conflicting bindings for a shared local channel")
    if original - checked.keys() or sum(counts.values()) > 15000:
        raise ValueError("Unreviewed channels or invalid Host capacity")
    channels.update(checked)
    previous = "provider" if "providerAccessKeyFile" in config else "basic" if "gatewayCredentialFile" in config else "local"
    config.pop("gatewayCredentialFile", None)
    config.update(requireQualifiedChannels=True, providerAccessKeyFile=key_file)
    return {"previousAuthentication": previous, "registrationMayChange": previous != "provider",
            "maxParallel": counts, "channels": len(checked), "requiresHostCheck": True}


def inspect_provider_bindings(source: Path):
    """Inventory only. Report incomplete coordinates without inferring a definition or reading secrets."""
    try:
        if source.is_symlink() or not source.is_file():
            raise ValueError("Expected a local configuration")
        config = strict_json(source.read_text(encoding="utf-8"))
        providers, channels = config["providers"], config.get("apiProviders", {})
        if not isinstance(providers, dict) or not isinstance(channels, dict):
            raise ValueError("Expected Host providers")
        auth = "provider" if "providerAccessKeyFile" in config else "basic" if "gatewayCredentialFile" in config else "local"
        report = []
        for identity, p in providers.items():
            if not re.fullmatch(r"[a-zA-Z0-9_-]{1,64}", identity):
                raise ValueError("Invalid instance ID")
            issues = []
            channel = channels.get(p.get("apiProvider"))
            if channel is None:
                issues.append("missing-channel" if "apiProvider" in p else "inline")
                channel = p
            definition = channel.get("definitionId")
            if not definition:
                issues.append("unbound")
            elif not re.fullmatch(r"[a-zA-Z0-9_-]{1,64}", definition):
                raise ValueError("Invalid definition ID")
            subset, mapping = p.get("models"), channel.get("modelMapping")
            if (not isinstance(subset, list) or not subset or len(set(subset)) != len(subset)
                    or channel is not p and (not isinstance(mapping, dict) or not set(subset) <= mapping.keys())):
                issues.append("model-conflict")
            if "apiKeys" in p:
                issues.append("inline-credentials")
            capacity = p["maxParallel"]
            if type(capacity) is not int or not 1 <= capacity <= 15000:
                raise ValueError("Invalid capacity")
            method = channel.get("authentication")
            mode = channel.get("addressMode", "fixed" if definition else None)
            report.append(dict(providerId=identity, definitionId=definition, maxParallel=capacity, issues=issues,
                               authentication=method if method in ("none", "bearer", "x-api-key") else "check",
                               addressMode=mode if mode in ("fixed", "host") else "check"))
        return dict(instances=report, count=len(report), maxParallel=sum(r["maxParallel"] for r in report),
                    previousAuthentication=auth, registrationMayChange=auth != "provider", requiresReview=True)
    except (AttributeError, KeyError, OSError, UnicodeError, TypeError, RecursionError, RuntimeError):
        raise ValueError("Cannot inspect local Host file") from None


def migrate_provider_bindings(source: Path, bindings: Path, output: Path):
    try:
        if (source.is_symlink() or bindings.is_symlink() or not source.is_file() or not bindings.is_file()
                or output.parent.resolve() != source.parent.resolve()):
            raise ValueError("Expected a local configuration and sibling candidate")
        config = strict_json(source.read_text(encoding="utf-8"))
        plan = strict_json(bindings.read_text(encoding="utf-8"))
        old_gateway = config.get("gatewayCredentialFile") if isinstance(config, dict) else None
        result = binding_candidate(config, plan)
        paths = [config["statusFile"], *(p["apiKeyFile"] for p in config["providers"].values() if "apiKeyFile" in p)]
        if old_gateway is not None:
            paths.append(old_gateway)
        runtime = (source.parent / config["providerAccessKeyFile"]).resolve()
        if (runtime in {source.resolve(), bindings.resolve(), output.resolve()}
                or any(not isinstance(p, str) or not p or (source.parent / p).resolve() in {output.resolve(), runtime}
                       for p in paths)):
            raise ValueError("Reserved Host file or conflicting credential reference")
        _write_candidate(config, output)
        return result
    except (KeyError, OSError, UnicodeError, TypeError, RecursionError, RuntimeError):
        raise ValueError("Cannot generate private candidate. Check input and use a new sibling file") from None


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=["migrate-provider-bindings"])
    parser.add_argument("--config", type=Path, required=True)
    parser.add_argument("--inspect", action="store_true")
    parser.add_argument("--bindings", type=Path)
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    if args.inspect and (args.bindings or args.output) or not args.inspect and not (args.bindings and args.output):
        parser.error("Supply either --inspect or both --bindings and --output")
    try:
        result = inspect_provider_bindings(args.config) if args.inspect else migrate_provider_bindings(
            args.config, args.bindings, args.output)
    except ValueError as error:
        parser.error(str(error))
    print(json.dumps(result))


if __name__ == "__main__":
    main()
