#!/usr/bin/env python3
"""Idempotent Release Preview host upgrade helper for XA Mass Runtime.

Standardizes the manual SSH checklist into one auditable, pure-stdlib Python CLI:
  1. Single-operator lock check on /etc/xa-mass/operations.log
  2. Immutable ZIP SHA256 + manifest.json verification (schemaVersion=6)
  3. WAL-safe online SQLite backup (sqlite3.Connection.backup) + config snapshot
  4. Immutable extraction into /opt/xa-mass/releases/<tag>/
  5. Default Nginx staging-ingress re-render from the new archive + unified diff + nginx -t
  6. Stop xa-mass.service -> switch symlink & start-runtime -> reload Nginx -> start service
  7. Wait for loopback /actuator/health/readiness=200 -> update release.json, deployment.json, operations.log

Never logs or copies secret contents to stdout, and never clears Redis or deletes live data.
"""
from __future__ import annotations

import argparse
from contextlib import closing
from dataclasses import dataclass
from datetime import datetime, timezone
import difflib
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import shutil
import socket
import sqlite3
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
import zipfile

import chat_reference


TAG_RE = re.compile(r"^v([0-9]+\.[0-9]+\.[0-9]+)$")
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
JAR_ARG_RE = re.compile(r"(-jar\s+)(\S+)")


@dataclass(frozen=True)
class HostPaths:
    etc_dir: Path = Path("/etc/xa-mass")
    opt_dir: Path = Path("/opt/xa-mass")
    var_lib_dir: Path = Path("/var/lib/xa-mass")
    nginx_conf: Path = Path("/etc/nginx/nginx.conf")
    ingress_deployment_json: Path = Path("/etc/xa-mass/ingress/deployment.json")
    backup_parent: Path = Path("/var/tmp")
    service_name: str = "xa-mass.service"
    nginx_service: str = "nginx.service"
    readiness_url: str = "http://127.0.0.1:18182/actuator/health/readiness"
    systemd_dir: Path = Path("/etc/systemd/system")
    run_dir: Path = Path("/run")

    @property
    def release_json(self) -> Path:
        return self.etc_dir / "release.json"

    @property
    def deployment_json(self) -> Path:
        return self.etc_dir / "deployment.json"

    @property
    def operations_log(self) -> Path:
        return self.etc_dir / "operations.log"

    @property
    def releases_dir(self) -> Path:
        return self.opt_dir / "releases"

    @property
    def current_link(self) -> Path:
        return self.opt_dir / "current"

    @property
    def start_runtime(self) -> Path:
        return self.opt_dir / "bin" / "start-runtime"


def utc_now() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def utc_compact() -> str:
    return datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def find_open_operations(log_path: Path) -> list[str]:
    """Return operation IDs that have a 'start' entry without a matching 'done'/'aborted'/'failed'."""
    if not log_path.is_file():
        return []
    open_ops: dict[str, str] = {}
    for raw in log_path.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        parts = [part.strip() for part in line.split("|")]
        if len(parts) < 4:
            continue
        phase, op_id = parts[1].lower(), parts[2]
        if phase == "start":
            open_ops[op_id] = line
        elif phase in {"done", "completed", "aborted", "failed", "rollback"}:
            open_ops.pop(op_id, None)
    return list(open_ops.keys())


def append_operation_log(log_path: Path, phase: str, op_id: str, summary: str, actor: str) -> None:
    log_path.parent.mkdir(parents=True, exist_ok=True)
    sanitized = " ".join(summary.replace("|", "/").split())
    line = f"{utc_now()} | {phase} | {op_id} | {sanitized} | {actor}\n"
    with log_path.open("a", encoding="utf-8") as handle:
        handle.write(line)


def verify_archive(zip_path: Path, tag: str, expected_sha256: str) -> dict:
    match = TAG_RE.fullmatch(tag)
    if not match:
        raise ValueError(f"Tag must match v<major>.<minor>.<patch>: {tag}")
    version = match.group(1)
    if not SHA256_RE.fullmatch(expected_sha256.lower()):
        raise ValueError("expected_sha256 must be a 64-character lowercase hex SHA256")
    if not zip_path.is_file():
        raise FileNotFoundError(f"Runtime ZIP not found: {zip_path}")
    actual = sha256_file(zip_path)
    if actual != expected_sha256.lower():
        raise ValueError(f"ZIP SHA256 mismatch: expected={expected_sha256.lower()} actual={actual}")
    root_name = f"xa-mass-server-runtime-{version}"
    with zipfile.ZipFile(zip_path) as archive:
        manifest_member = f"{root_name}/manifest.json"
        if manifest_member not in archive.namelist():
            raise ValueError(f"Missing {manifest_member} in archive")
        manifest = json.loads(archive.read(manifest_member).decode("utf-8"))
        jar_rel = manifest.get("serverJar")
        if not isinstance(jar_rel, str) or f"{root_name}/{jar_rel}" not in archive.namelist():
            raise ValueError(f"Archive is missing declared serverJar: {jar_rel}")
    if manifest.get("version") != version:
        raise ValueError(f"Manifest version {manifest.get('version')} != tag version {version}")
    if manifest.get("schemaVersion") != 6:
        raise ValueError(f"Unsupported runtime manifest schemaVersion: {manifest.get('schemaVersion')}")
    return manifest


def backup_sqlite_database(source: Path, destination: Path) -> None:
    """Create a WAL-safe consistent snapshot using SQLite online backup API."""
    destination.parent.mkdir(parents=True, exist_ok=True)
    src_uri = source.resolve().as_uri() + "?mode=ro"
    with closing(sqlite3.connect(src_uri, uri=True)) as src_conn:
        with closing(sqlite3.connect(str(destination))) as dst_conn:
            src_conn.backup(dst_conn)


def preserve_file_metadata(source: Path, destination: Path) -> None:
    if os.name == "posix":
        original, copied = source.stat(), destination.stat()
        if (original.st_uid, original.st_gid) != (copied.st_uid, copied.st_gid):
            os.chown(destination, original.st_uid, original.st_gid)
    shutil.copystat(source, destination)


def backup_host_files(paths: HostPaths, directory: Path, batch_config: Path | None) -> None:
    directory.mkdir(mode=0o700, parents=True, exist_ok=False)
    files = [
        (paths.release_json, "release.json"),
        (paths.deployment_json, "deployment.json"),
        (paths.etc_dir / "runtime.yaml", "runtime.yaml"),
        (paths.etc_dir / "worker-groups.json", "worker-groups.json"),
        (paths.ingress_deployment_json, "ingress/deployment.json"),
        (paths.nginx_conf, "nginx.conf"),
        (paths.start_runtime, "start-runtime"),
    ]
    if batch_config is not None:
        files.append((batch_config, "batch-checks/configuration.json"))
    for source, relative in files:
        if source != batch_config and not source.is_file():
            continue
        destination = directory / relative
        destination.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
        shutil.copyfile(source, destination)
        preserve_file_metadata(source, destination)
    for name in ("control-plane.sqlite", "task-history-4.4.sqlite"):
        database = paths.var_lib_dir / name
        if database.is_file():
            snapshot = directory / name
            backup_sqlite_database(database, snapshot)
            if quick_check_sqlite(snapshot) != "ok":
                raise RuntimeError(f"Recovery point quick_check failed for {name}")
            preserve_file_metadata(database, snapshot)


def quick_check_sqlite(path: Path) -> str:
    src_uri = path.resolve().as_uri() + "?mode=ro"
    with closing(sqlite3.connect(src_uri, uri=True)) as conn:
        row = conn.execute("PRAGMA quick_check").fetchone()
    return str(row[0]) if row else "empty"


def rewrite_start_runtime_script(content: str, new_jar_path: Path) -> str:
    updated, count = JAR_ARG_RE.subn(rf"\1{new_jar_path.as_posix()}", content, count=1)
    if count != 1:
        raise ValueError("Could not locate single '-jar <path>' argument in start-runtime")
    return updated


def atomic_write_text(path: Path, content: str, mode: int | None = None) -> None:
    stat_before = path.stat() if path.exists() else None
    with tempfile.NamedTemporaryFile("w", encoding="utf-8", dir=str(path.parent), delete=False) as tmp:
        tmp.write(content)
        tmp_path = Path(tmp.name)
    try:
        if mode is not None:
            os.chmod(tmp_path, mode)
        elif stat_before is not None:
            os.chmod(tmp_path, stat_before.st_mode & 0o7777)
        if stat_before is not None and hasattr(os, "chown"):
            try:
                os.chown(tmp_path, stat_before.st_uid, stat_before.st_gid)
            except PermissionError:
                pass
        os.replace(tmp_path, path)
    except Exception:
        tmp_path.unlink(missing_ok=True)
        raise


def render_nginx_from_archive(extracted_root: Path, ingress_config: Path, output_path: Path) -> str:
    ingress_dir = (extracted_root / "examples" / "staging-ingress").resolve()
    if not ingress_dir.is_dir():
        raise FileNotFoundError(f"Archive missing staging-ingress renderer: {ingress_dir}")
    # Resolve the renderer from this verified ZIP even when invoked beside an older checkout.
    proc = subprocess.run(
        [sys.executable, "-m", "staging_ingress", "render", "--config", str(ingress_config.resolve()), "--output", str(output_path.resolve())],
        cwd=ingress_dir,
        capture_output=True,
        text=True,
    )
    if proc.returncode != 0:
        raise RuntimeError(f"staging_ingress render failed: {proc.stderr.strip() or proc.stdout.strip()}")
    return output_path.read_text(encoding="utf-8")


def unified_diff_text(before: str, after: str, from_label: str, to_label: str) -> str:
    return "".join(
        difflib.unified_diff(
            before.splitlines(keepends=True),
            after.splitlines(keepends=True),
            fromfile=from_label,
            tofile=to_label,
        )
    )


def run_cmd(args: list[str], *, check: bool = True) -> subprocess.CompletedProcess[str]:
    proc = subprocess.run(args, capture_output=True, text=True)
    if check and proc.returncode != 0:
        raise RuntimeError(f"Command failed ({proc.returncode}): {' '.join(args)}\n{proc.stderr.strip() or proc.stdout.strip()}")
    return proc


def wait_for_readiness(url: str, timeout_seconds: int = 60) -> dict:
    deadline = time.monotonic() + timeout_seconds
    last_error = "not polled"
    while time.monotonic() < deadline:
        try:
            with urllib.request.urlopen(url, timeout=3) as resp:
                body = json.loads(resp.read().decode("utf-8"))
                if resp.status == 200 and body.get("status") == "UP":
                    return body
                last_error = f"HTTP {resp.status}: {body}"
        except Exception as exc:  # noqa: BLE001
            last_error = str(exc)
        time.sleep(1.5)
    raise RuntimeError(f"Runtime readiness timed out after {timeout_seconds}s ({url}): {last_error}")


def build_release_record(
    *,
    tag: str,
    sha256: str,
    manifest: dict,
    repository: str,
    release_id: int | None,
    asset_id: int | None,
) -> dict:
    version = tag[1:]
    record = {
        "source": "github-immutable-release",
        "release": f"https://github.com/{repository}/releases/tag/{tag}",
        "downloadUrl": f"https://github.com/{repository}/releases/download/{tag}/xa-mass-server-runtime-{version}.zip",
        "sha256": sha256.lower(),
        "manifest": manifest,
    }
    if release_id is not None:
        record["releaseId"] = release_id
    if asset_id is not None:
        record["assetId"] = asset_id
    return record


def update_deployment_record(
    existing: dict,
    *,
    release_record: dict,
    extracted_root: Path,
    runtime_pid: str,
    reason: str,
    nginx_sha256: str | None,
    proof_run_id: int | None,
    proof_attempt: int | None = None,
    proof_job_count: int | None = None,
) -> dict:
    updated = json.loads(json.dumps(existing)) if existing else {}
    now = utc_now()
    updated["updatedAt"] = now
    updated["release"] = release_record
    updated["activation"] = {
        "status": "active",
        "activatedAt": now,
        "runtimePid": runtime_pid,
        "directory": extracted_root.as_posix(),
        "lastRestartAt": now,
        "lastRestartReason": reason,
    }
    if proof_run_id is not None:
        updated["proof"] = {
            "runId": proof_run_id,
            "event": "workflow_dispatch",
            "commit": release_record["manifest"]["gitCommit"],
        }
        if proof_attempt is not None:
            updated["proof"]["attempt"] = proof_attempt
        if proof_job_count is not None:
            updated["proof"]["allJobs"] = f"{proof_job_count} successful"
    elif (updated.get("proof") or {}).get("commit") != release_record["manifest"]["gitCommit"]:
        updated.pop("proof", None)
    if nginx_sha256 is not None:
        updated.setdefault("ingress", {})
        updated["ingress"]["renderedFromRelease"] = release_record["release"]
        updated["ingress"]["renderedFromCommit"] = release_record["manifest"]["gitCommit"]
        updated["ingress"]["nginxConfSha256"] = nginx_sha256
        updated["ingress"]["updatedAt"] = now
    return updated


def installation(paths: HostPaths, deployment: dict) -> dict:
    """Compare installed bytes with the host's records. Never return configuration values."""
    release = chat_reference.read_json(paths.release_json) if paths.release_json.is_file() else {}
    manifest = release.get("manifest", {})
    version = manifest.get("version")
    root = paths.current_link.resolve() if paths.current_link.is_symlink() else None
    activation = deployment.get("activation", {})
    ingress = deployment.get("ingress", {})
    registered = deployment.get("configurationSha256", {})
    mismatch = [p for p, h in registered.items() if not Path(p).is_file() or sha256_file(Path(p)) != h]
    nginx = sha256_file(paths.nginx_conf) if paths.nginx_conf.is_file() else None
    if ingress.get("nginxConfSha256") and ingress["nginxConfSha256"] != nginx:
        mismatch.append("ingress.nginxConfSha256")
    if release != deployment.get("release"):
        mismatch.append("release.json")
    if not root or root.parent != paths.releases_dir.resolve() / f"v{version}" or str(root) != activation.get("directory"):
        mismatch.append("current")
    if not root or not (root / "manifest.json").is_file() or chat_reference.read_json(root / "manifest.json") != manifest:
        mismatch.append("manifest.json")
    jar = root / manifest["serverJar"] if root and manifest.get("serverJar") else None
    start = JAR_ARG_RE.search(paths.start_runtime.read_text()) if paths.start_runtime.is_file() else None
    if not jar or not start or Path(start[2]).resolve() != jar or not jar.is_file():
        mismatch.append("start-runtime")
    jar_hash = sha256_file(jar) if jar and jar.is_file() else None
    if release.get("jarSha256") and release["jarSha256"] != jar_hash:
        mismatch.append("serverJar")
    pid = run_cmd(["systemctl", "show", "-p", "MainPID", "--value", paths.service_name], check=False).stdout.strip()
    if not pid.isdigit() or int(pid) == 0:
        mismatch.append("runtimePid")
    elif paths.run_dir == Path("/run"):
        command = Path("/proc") / pid / "cmdline"
        if not command.is_file() or os.fsencode(str(jar)) not in command.read_bytes().split(b"\0"):
            mismatch.append("runningJar")
    return dict(installedVersion=version, installedCommit=manifest.get("gitCommit"),
                archiveSha256=release.get("sha256"), jarSha256=jar_hash,
                jarHashRecorded=bool(release.get("jarSha256")), currentSymlink=str(root) if root else None,
                runtimePid=pid, recordedPid=activation.get("runtimePid"), rendererCommit=ingress.get("renderedFromCommit"),
                nginxConfSha256=nginx, configurationFiles=len(registered), differences=mismatch)


def cmd_preflight(paths: HostPaths) -> dict:
    open_ops = find_open_operations(paths.operations_log)
    deployment = chat_reference.read_json(paths.deployment_json) if paths.deployment_json.is_file() else {}
    summary = installation(paths, deployment)
    host = deployment.get("chatExternalHost", {})
    llm = host.get("llm", {})
    state, name = host.get("publicAcceptance"), host.get("recoveryPoint")
    recovery = "unknown"
    if name:
        backup = paths.backup_parent / name
        if backup.exists() or backup.is_symlink():
            try:
                record = checked_backup(paths, backup)
                recovery = "matched" if record["tag"] == f"v{summary['installedVersion']}" else "invalid"
            except (OSError, KeyError, ValueError):
                recovery = "invalid"
        else:
            recovery = "missing"
            if state == "passed" and paths.operations_log.is_file():
                marker = f" | done | cleanup-v{summary['installedVersion']}-"
                if any(marker in line and line.split(" | ")[0] >= deployment.get("activation", {}).get("activatedAt", "~")
                       for line in paths.operations_log.read_text().splitlines()):
                    recovery = "cleaned"
    databases = {str(p): quick_check_sqlite(p) for p in paths.var_lib_dir.glob("*.sqlite") if p.is_file()}
    clear = not open_ops and not summary["differences"] and all(v == "ok" for v in databases.values())
    summary.update(checkedAt=utc_now(), openOperations=open_ops, lockClear=not open_ops,
                   sqliteQuickCheck=databases, authenticationMode=host.get("authenticationMode"),
                   llm={k: llm[k] for k in ("modelCount", "aliasCount", "providerAffinity", "channelId",
                                            "candidateCount", "executionLeaseSeconds") if k in llm},
                   publicAcceptance=state, recoveryPoint=name, recoveryStatus=recovery,
                   canUpgrade=clear and (not host or (state == "passed" and recovery == "cleaned")),
                   canRollback=clear and state == "pending" and recovery == "matched",
                   canCleanup=clear and state == "passed" and recovery == "matched")
    print(json.dumps(summary, indent=2, ensure_ascii=False))
    if not clear or recovery in ("invalid", "missing"):
        raise RuntimeError("Resolve open operations, installation drift or missing recovery point before proceeding")
    return summary


@dataclass(frozen=True)
class ChatInstallation:
    paths: HostPaths
    bundle: Path
    manifest: dict
    ingress: dict
    groups: dict
    gateway_source: Path

    @property
    def config(self) -> Path:
        return self.paths.etc_dir / "chat-reference"

    @property
    def drop_in(self) -> Path:
        return self.paths.systemd_dir / f"{self.paths.service_name}.d" / chat_reference.SYSTEMD[-1]

    def files(self) -> tuple[Path, ...]:
        return (
            self.paths.etc_dir / "worker-groups.json",
            self.paths.ingress_deployment_json,
            self.config / "gateway.json", self.config / "host.json",
            *(self.config / f"{alias}.json" for alias in chat_reference.ALIASES),
            *(self.paths.systemd_dir / name for name in chat_reference.SYSTEMD[:-1]),
            self.drop_in,
        )


# The old 4.18 drop-in coupled the application declaration and four local
# services. Only the declaration survives on an external-host Runtime.
LOCAL_CHAT = [f"xa-mass-chat-worker@{name}.service" for name in chat_reference.ALIASES]
LOCAL_CHAT.append(chat_reference.SYSTEMD[0])


def external_files(paths: HostPaths) -> tuple[Path, ...]:
    drop_ins = paths.systemd_dir / f"{paths.service_name}.d"
    return (paths.start_runtime, paths.nginx_conf, paths.release_json, paths.deployment_json,
            paths.etc_dir / "chat-external.env", drop_ins / "60-chat-external.conf",
            drop_ins / chat_reference.SYSTEMD[-1],
            *(paths.systemd_dir / name for name in chat_reference.SYSTEMD[:-1]))


def external_plan(paths: HostPaths, prior: dict) -> bool:
    if (not paths.current_link.is_symlink() or not paths.current_link.is_dir()
            or paths.current_link.resolve().parent.parent != paths.releases_dir.resolve()
            or not TAG_RE.fullmatch(paths.current_link.resolve().parent.name)):
        raise ValueError("External Host upgrade needs a recoverable current Runtime")
    ingress = chat_reference.read_json(paths.ingress_deployment_json)
    group = chat_reference.GROUP
    if (group not in ingress["worker_groups"] or ingress.get("provider_group") == group or
            "extension.worker.chat.turn" not in chat_reference.read_json(
                paths.etc_dir / "worker-groups.json").get(group, {}).get("eventCodes", [])):
        raise ValueError("Expected the existing Basic Chat Group and event")
    env, external, legacy, *units = external_files(paths)[4:]
    if prior.get("chatExternalHost"):
        if (prior.get("chatReference") or any(p.exists() for p in (legacy, *units))
                or not external.is_file() or not env.is_file()):
            raise ValueError("Conflicting external Chat deployment")
        return False
    current = paths.current_link / "chat-reference"
    record = prior.get("chatReference")
    if (not record or external.exists() or env.exists()
            or sha256_file(current / "manifest.json") != record["manifestSha256"]):
        raise ValueError("Unverified co-located Chat installation")
    manifest = chat_reference.read_json(current / "manifest.json")
    for name, file in [("runtime.env", current / "runtime.env"),
                       *((f"systemd/{p.name}", p) for p in (legacy, *units))]:
        source = current / name
        if (sha256_file(source) != manifest["sha256"][name] or
                file.read_text() != source.read_text().replace("@CHAT_ROOT@", str(current))
                .replace("@CHAT_CONFIG@", str(paths.etc_dir / "chat-reference"))):
            raise ValueError(f"Unexpected co-located Chat file: {name}")
    expected = "SPRING_APPLICATION_JSON='" + json.dumps(chat_reference.RUNTIME_OVERRIDES, separators=(",", ":")) + "'"
    if (current / "runtime.env").read_text().strip() != expected:
        raise ValueError("Review existing Chat declaration before migration")
    return True


def llm_overlay(paths: HostPaths, prior: dict, config_file: Path) -> tuple[str, dict]:
    """Replace only the known external Basic overlay. Never merge arbitrary Spring overrides."""
    record = prior.get("chatExternalHost", {})
    env, unit = external_files(paths)[4:6]
    hashes = prior.get("configurationSha256", {})
    if (record.get("authenticationMode") != "basic" or
            any(hashes.get(str(p)) != sha256_file(p) for p in (env, unit)) or
            unit.read_text().strip() != f"[Service]\nEnvironmentFile={env}"):
        raise ValueError("Unverified external Basic configuration")
    prefix = "SPRING_APPLICATION_JSON='"
    raw = env.read_text().strip()
    if not raw.startswith(prefix) or not raw.endswith("'"):
        raise ValueError("Unexpected external environment format")
    previous = chat_reference.strict_json(raw[len(prefix):-1])
    declaration = json.loads(json.dumps(chat_reference.RUNTIME_OVERRIDES))
    mass = declaration["xa"]["mass"]
    current = previous["xa"]["mass"]
    old = current.get("scenarios", {}).get("llm", {})
    expected = json.loads(json.dumps(mass))
    expected["scenarios"]["llm"] = old
    expected["kernel-pacer"] = {"execution-lease-by-group": {chat_reference.GROUP: "60s"}}
    try:
        config = chat_reference.strict_json(config_file.read_text(encoding="utf-8"))
    except (OSError, UnicodeError):
        raise ValueError("Cannot read private LLM input") from None
    if isinstance(config, dict) and set(config) == {"modelRenames"}:
        summary = record.get("llm", {})
        if (not isinstance(summary, dict) or not isinstance(old, dict)
                or not isinstance(old.get("models"), list)
                or summary.get("modelCount") != len(old["models"])
                or summary.get("defaultModel") != old.get("default-model")
                or summary.get("channelId") != old.get("channel-id")
                or summary.get("candidateCount", old.get("candidate-count")) != old.get("candidate-count")
                or summary.get("authenticationMode", "basic") != "basic"):
            raise ValueError("Installed LLM summary does not match catalog")
        chat_reference.rename_catalog(old, config["modelRenames"])
        if ("aliasCount" in summary and
                summary["aliasCount"] != sum(len(m.get("aliases", [])) for m in old["models"])):
            raise ValueError("Installed alias count does not match catalog")
        summary = dict(summary, defaultModel=old["default-model"], modelRenames=chat_reference.MODEL_RENAMES)
        rendered = json.dumps(previous, separators=(",", ":"), allow_nan=False)
        if "'" in rendered:
            raise ValueError("Unsafe external environment quoting")
        return prefix + rendered + "'\n", summary
    if "channel-id" in old and isinstance(config, dict) and set(config) == {"models"}:
        # Only a full list of the existing names and their desired aliases. Preserve all policies.
        rows = config["models"]
        installed = old["models"]
        if (not isinstance(rows, list) or len(rows) != len(installed) or not installed
                or old.get("enabled") is not True):
            raise ValueError("Expected all installed models in order")
        names = {model["id"] for model in installed}
        for model, row in zip(installed, rows):
            if (not isinstance(row, dict) or set(row) != {"id", "aliases"} or row["id"] != model["id"]
                    or not isinstance(row["aliases"], list)):
                raise ValueError("Only explicit aliases of installed models may change")
            for alias in row["aliases"]:
                if (not isinstance(alias, str) or not 1 <= len(alias) <= 128 or alias in names or
                        any(not re.fullmatch(r"[a-zA-Z0-9_.-]+", part) or part in (".", "..") for part in alias.split("/"))):
                    raise ValueError("Invalid or duplicate model alias")
                names.add(alias)
            if row["aliases"]:
                model["aliases"] = row["aliases"]
            else:
                model.pop("aliases", None)
        summary = dict(record["llm"], aliasCount=len(names) - len(installed))
        return prefix + json.dumps(previous, separators=(",", ":")) + "'\n", summary
    if "candidate-count" in old:
        # A 4.23 cutover changes inventory, never the model catalog or role overlay.
        expected["users"] = current.get("users")
        if (previous != {"xa": {"mass": expected}} or old.get("enabled") is not True
                or set(old) != {"enabled", "default-model", "models", "candidate-count"}
                or not old["models"] or not isinstance(current.get("users"), dict)):
            raise ValueError("Review existing 4.23 external Messages declaration before upgrade")
        if (not isinstance(config, dict) or set(config) != {"candidateCount", "channelId", "providerAffinity"}
                or type(config["candidateCount"]) is not int or not 1 <= config["candidateCount"] <= 1000
                or not isinstance(config["channelId"], str)
                or not re.fullmatch(r"project-rpc-llm-[a-z0-9][a-z0-9-]{0,47}", config["channelId"])
                or config["channelId"] == "project-rpc-llm-inference"
                or type(config["providerAffinity"]) is not bool):
            raise ValueError("Expected a new LLM channelId, candidateCount and providerAffinity")
        old.update({"channel-id": config["channelId"], "candidate-count": config["candidateCount"]})
        if config["providerAffinity"]:
            dimensions = current["worker-assembly"]["target-pools"]["pools"]["chat-model-target"]["dimensions"]
            dimensions.extend({"name": name, "source": "worker", "property-key": key, "required": True}
                              for name, key in (("host", "llm.hostKey"), ("provider", "llm.providerId")))
        summary = dict(config, authenticationMode="basic", modelCount=len(old["models"]),
                       defaultModel=old["default-model"], propertyKey="chat.models", multiValue=True,
                       executionLeaseSeconds=60)
        return prefix + json.dumps(previous, separators=(",", ":")) + "'\n", summary
    if (set(previous) != {"xa"} or set(previous["xa"]) != {"mass"} or
            old.get("enabled") is not True or not old.get("models") or
            set(old) != {"enabled", "default-model", "models"} or
            any(set(m) != {"id", "refill-count"} for m in old["models"]) or
            current != expected):
        raise ValueError("Review existing 4.22 external Messages declaration before upgrade")

    if not isinstance(config, dict) or set(config) != {"defaultModel", "models", "executionLeaseSeconds", "candidateCount"}:
        raise ValueError("Expected defaultModel, models, candidateCount and executionLeaseSeconds")
    if type(config["candidateCount"]) is not int or not 1 <= config["candidateCount"] <= 1000:
        raise ValueError("Invalid candidateCount")
    models = config["models"]
    if not isinstance(models, list) or not 1 <= len(models) <= 100:
        raise ValueError("Expected 1 to 100 model declarations")
    ids = set()
    for model in models:
        if not isinstance(model, dict) or "id" not in model or set(model) - {"id", "allowed-user-ids", "coding-only"}:
            raise ValueError("Invalid model declaration")
        name = model["id"]
        if (not isinstance(name, str) or not 1 <= len(name) <= 128 or name in ids or
                any(not re.fullmatch(r"[a-zA-Z0-9_.-]+", part) or part in (".", "..") for part in name.split("/"))):
            raise ValueError("Invalid or duplicate model ID")
        allowed = model.get("allowed-user-ids", [])
        if (not isinstance(allowed, list) or any(not isinstance(u, str) or not re.fullmatch(
                r"[1-9a-z][0-9a-z]{3,8}", u) for u in allowed) or len(set(allowed)) != len(allowed)):
            raise ValueError("Invalid allowed-user-ids")
        if type(model.get("coding-only", False)) is not bool:
            raise ValueError("Invalid coding-only")
        # Empty JSON arrays disappear in SPRING_APPLICATION_JSON flattening. Bind an explicit empty list.
        if model.get("allowed-user-ids") == []:
            model["allowed-user-ids"] = ""
        ids.add(name)
    default, lease = config["defaultModel"], config["executionLeaseSeconds"]
    if not isinstance(default, str) or default not in ids:
        raise ValueError("Undeclared default model")
    if type(lease) is not int or lease != 60:
        raise ValueError("The Messages deployment requires executionLeaseSeconds=60")
    mass["scenarios"]["llm"].update({"default-model": default, "models": models, "candidate-count": config["candidateCount"]})
    mass["kernel-pacer"] = {"execution-lease-by-group": {chat_reference.GROUP: f"{lease}s"}}
    summary = dict(authenticationMode="basic", candidateCount=config["candidateCount"], modelCount=len(ids), defaultModel=default,
                   propertyKey="chat.models", multiValue=True, executionLeaseSeconds=lease)
    return prefix + json.dumps(declaration, separators=(",", ":")) + "'\n", summary


def stop_local_chat() -> None:
    # The 4.18 Java launchers can exit 143 on an explicit systemd stop.
    # Require that exact process to have exited. Never clear unrelated failures.
    workers = {
        unit: run_cmd(["systemctl", "show", unit, "-p", "MainPID", "--value"]).stdout.strip()
        for unit in LOCAL_CHAT if unit.startswith("xa-mass-chat-worker@")
    }
    run_cmd(["systemctl", "stop", *LOCAL_CHAT])
    for unit in LOCAL_CHAT:
        state = run_cmd(["systemctl", "is-active", unit], check=False).stdout.strip()
        if state == "failed" and unit in workers and workers[unit].isdigit() and int(workers[unit]) > 0:
            fields = ["MainPID", "ExecMainPID", "ExecMainStatus", "Result"]
            info = run_cmd(["systemctl", "show", unit, "-p", ",".join(fields)]).stdout
            observed = dict(line.split("=", 1) for line in info.splitlines() if "=" in line)
            if (observed.get("MainPID") == "0" and observed.get("ExecMainPID") == workers[unit]
                    and observed.get("ExecMainStatus") == "143" and observed.get("Result") == "exit-code"):
                run_cmd(["systemctl", "reset-failed", unit])
                state = run_cmd(["systemctl", "is-active", unit], check=False).stdout.strip()
        if state != "inactive":
            raise RuntimeError(f"Local Chat service did not stop cleanly: {unit} ({state})")


def detach_chat(paths: HostPaths) -> None:
    stop_local_chat()
    if run_cmd(["ss", "-Hltn", "sport = :8080 or sport = :8081"]).stdout.strip():
        raise RuntimeError("Local model ports still in use")
    env, external, legacy, *units = external_files(paths)[4:]
    declaration = json.loads(json.dumps(chat_reference.RUNTIME_OVERRIDES))
    # Project access is still required. Existing users and role seeds are untouched.
    declaration["xa"]["mass"]["users"]["role-permission-grants-json"] = (
        '{"admin":["chat.use"],"operator":["chat.use"]}')
    atomic_write_text(env, "SPRING_APPLICATION_JSON='" + json.dumps(declaration, separators=(",", ":")) + "'\n", 0o600)
    atomic_write_text(external, f"[Service]\nEnvironmentFile={env}\n", 0o644)
    for file in (legacy, *units):
        file.unlink()
    run_cmd(["systemctl", "daemon-reload"])


def retire_sms_permission(paths: HostPaths, backup: Path, *, restore: bool = False) -> None:
    """Offline 4.20 cutover only. Never replace the directory or its access keys."""
    database = paths.var_lib_dir / "control-plane.sqlite"
    marker = backup / "retired-grant.json"
    if restore and not marker.is_file():
        return
    if not restore and not database.is_file():
        return
    with closing(sqlite3.connect(database.resolve().as_uri() + "?mode=rw", uri=True)) as db, db:
        db.execute("BEGIN IMMEDIATE")
        current = dict(db.execute("SELECT role_id, permissions_json FROM cp_roles"))
        if restore:
            original = chat_reference.read_json(marker)
        else:
            original = {role: raw for role, raw in current.items() if "sms.use" in json.loads(raw)}
            if not original:
                return
            atomic_write_text(marker, json.dumps(original), 0o600)
        for role, raw in original.items():
            grants = json.loads(raw)
            if not isinstance(grants, list) or not all(isinstance(p, str) for p in grants):
                raise ValueError("Unexpected role permissions")
            remaining = [p for p in grants if p != "sms.use"]
            if restore and current.get(role) == raw:
                continue
            if restore and json.loads(current[role]) != remaining:
                raise ValueError("Role changed after activation, reconcile before restoring")
            db.execute("UPDATE cp_roles SET permissions_json = ? WHERE role_id = ?",
                       (raw if restore else json.dumps(remaining, separators=(",", ":")), role))


def external_backup(paths: HostPaths, backup: Path, tag: str) -> None:
    snapshots = snapshot_files(external_files(paths), backup / "switch")
    # The Release Preview uses a local Redis. Keep a private, checked recovery
    # point without changing persistence settings or restoring it on rollback.
    run_cmd(["redis-cli", "--rdb", str(backup / "redis.rdb")])
    run_cmd(["redis-check-rdb", str(backup / "redis.rdb")])
    shutil.copytree(paths.etc_dir, backup / "etc", copy_function=shutil.copy2, symlinks=True)
    users = paths.var_lib_dir / "users.json"
    if users.is_file():
        shutil.copy2(users, backup / "users.json")
    record = dict(tag=tag, previous=str(paths.current_link.resolve()),
                  files=[sha256_file(p) if p else None for _, p in snapshots])
    atomic_write_text(backup / "switch.json", json.dumps(record), 0o600)


def checked_backup(paths: HostPaths, backup: Path) -> dict:
    if (backup.is_symlink() or backup.resolve().parent != paths.backup_parent.resolve()
            or not re.fullmatch(r"(upgrade-|xa-mass-backup-v)\d+\.\d+\.\d+-\d{8}T\d{6}Z", backup.name)):
        raise ValueError("Unexpected recovery directory")
    record = chat_reference.read_json(backup / "switch.json")
    if not TAG_RE.fullmatch(record["tag"]) or not backup.name.startswith(
            ("upgrade-" + record["tag"][1:] + "-", "xa-mass-backup-" + record["tag"] + "-")):
        raise ValueError("Unexpected recovery version")
    return record


def restore_external(paths: HostPaths, backup: Path, timeout: int) -> None:
    record = checked_backup(paths, backup)
    previous = Path(record["previous"])
    if (not previous.is_dir() or previous.resolve().parent.parent != paths.releases_dir.resolve()
            or not TAG_RE.fullmatch(previous.parent.name) or previous.parent.name == record["tag"]):
        raise ValueError("Previous installation unavailable")
    snapshots = []
    for i, (path, digest) in enumerate(zip(external_files(paths), record["files"], strict=True)):
        stored = backup / "switch" / str(i)
        if digest and sha256_file(stored) != digest:
            raise ValueError("Corrupt recovery file")
        snapshots.append((path, stored if digest else None))
    run_cmd(["systemctl", "stop", paths.service_name])
    retire_sms_permission(paths, backup, restore=True)
    restore_files(snapshots)
    switch_current(paths, previous)
    run_cmd(["systemctl", "daemon-reload"])
    run_cmd(["/usr/sbin/nginx", "-t", "-g", "user www-data;"])
    run_cmd(["systemctl", "reload", paths.nginx_service])
    run_cmd(["systemctl", "start", paths.service_name])
    wait_for_readiness(paths.readiness_url, timeout_seconds=timeout)


def cmd_rollback(paths: HostPaths, args: argparse.Namespace) -> None:
    record = checked_backup(paths, args.backup_dir)
    active = chat_reference.read_json(paths.deployment_json).get("chatExternalHost", {})
    if (find_open_operations(paths.operations_log) or active.get("publicAcceptance") != "pending"
            or active.get("recoveryPoint") != args.backup_dir.name
            or not paths.current_link.resolve().is_relative_to(paths.releases_dir.resolve() / record["tag"])):
        raise ValueError("Expected the pending external Host activation and its own recovery point")
    op = f"rollback-{record['tag']}-{utc_compact()}"
    append_operation_log(paths.operations_log, "start", op, "Restore previous Runtime and ingress", args.actor)
    try:
        restore_external(paths, args.backup_dir, args.readiness_timeout)
    except (Exception, KeyboardInterrupt):
        append_operation_log(paths.operations_log, "failed", op, "Rollback needs operator recovery", args.actor)
        raise
    append_operation_log(paths.operations_log, "done", op, "Previous Runtime ready, verify Workers", args.actor)


def plan_chat(paths: HostPaths, args: argparse.Namespace, runtime_manifest: dict) -> ChatInstallation | None:
    prior = chat_reference.read_json(paths.deployment_json) if paths.deployment_json.is_file() else {}
    already_active = bool(prior.get("chatReference"))
    if getattr(args, "chat_external_host", False):
        if args.skip_ingress or args.chat_reference_bundle:
            raise ValueError("External Host requires a separate Runtime and checked ingress")
        return None
    if prior.get("chatExternalHost"):
        raise ValueError("Use --chat-external-host for the installed external Host mode")
    bundle = args.chat_reference_bundle
    if bundle is None:
        if already_active:
            raise ValueError("The active Chat workload requires a matching bundle for this Runtime upgrade")
        return None
    if args.skip_ingress:
        raise ValueError("Chat upgrade must validate and apply the Worker ingress")
    manifest = chat_reference.verify(bundle, runtime_manifest["version"], runtime_manifest["gitCommit"])
    producer_attempt = args.chat_producer_attempt or args.proof_attempt
    if ((args.proof_run_id, producer_attempt) != (manifest["proof"]["runId"], manifest["proof"]["producerAttempt"])
            or args.proof_attempt is None or producer_attempt > args.proof_attempt):
        raise ValueError("Chat bundle Proof run or producer attempt differs from the release")
    if platform.machine().lower() not in ("x86_64", "amd64"):
        raise ValueError("Chat Provider images require an amd64 host")
    run_cmd(["docker", "info", "--format", "{{.ServerVersion}}"])
    run_cmd(["docker", "compose", "version", "--short"])
    if not already_active:
        for port, _, _ in chat_reference.MODELS.values():
            with socket.socket() as tester:
                tester.bind(("127.0.0.1", port))
    worker_groups = paths.etc_dir / "worker-groups.json"
    groups = chat_reference.read_json(worker_groups) if worker_groups.exists() else {}
    chat_group = {"attributes": {}, "eventCodes": ["extension.worker.chat.turn"]}
    if chat_reference.GROUP in groups and groups[chat_reference.GROUP] != chat_group:
        raise ValueError("Existing chat-workers declaration differs from the reference workload")
    groups[chat_reference.GROUP] = chat_group
    ingress = chat_reference.read_json(paths.ingress_deployment_json)
    if chat_reference.GROUP == ingress.get("provider_group"):
        raise ValueError("chat-workers requires the trusted Worker gateway realm")
    ingress["worker_groups"] = sorted(set(ingress["worker_groups"]) | {chat_reference.GROUP})
    password_file = Path(ingress["worker_password_file"])
    gateway_source = paths.ingress_deployment_json.parent / "private/worker.json"
    try:
        credential = chat_reference.read_json(gateway_source)
        if (not isinstance(credential, dict) or set(credential) != {"keyId", "secret"}
                or not all(isinstance(value, str) and value.strip() for value in credential.values())):
            raise ValueError()
        if not password_file.is_absolute() or not any(
                line.partition(":")[0] == credential["keyId"]
                for line in password_file.read_text(encoding="utf-8").splitlines()):
            raise ValueError()
    except (OSError, ValueError):
        raise ValueError("The existing private trusted Worker credential is unavailable or invalid") from None
    return ChatInstallation(paths, bundle, manifest, ingress, groups, gateway_source)


def snapshot_files(files: tuple[Path, ...], directory: Path) -> list[tuple[Path, Path | None]]:
    directory.mkdir(mode=0o700)
    snapshots = []
    for index, path in enumerate(files):
        if path.is_file():
            snapshot = directory / str(index)
            shutil.copyfile(path, snapshot)
            preserve_file_metadata(path, snapshot)
        else:
            snapshot = None
        snapshots.append((path, snapshot))
    return snapshots


def restore_files(snapshots: list[tuple[Path, Path | None]]) -> None:
    for path, snapshot in snapshots:
        if snapshot is None:
            path.unlink(missing_ok=True)
        else:
            with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as target:
                temporary = Path(target.name)
            try:
                shutil.copyfile(snapshot, temporary)
                preserve_file_metadata(snapshot, temporary)
                os.replace(temporary, path)
            finally:
                temporary.unlink(missing_ok=True)


def switch_current(paths: HostPaths, target: Path) -> None:
    temporary = paths.opt_dir / f".current.tmp.{os.getpid()}"
    temporary.unlink(missing_ok=True)
    try:
        os.symlink(target, temporary)
        os.replace(temporary, paths.current_link)
    finally:
        temporary.unlink(missing_ok=True)


def load_chat_images(chat: ChatInstallation, extracted_root: Path) -> None:
    destination = extracted_root / "chat-reference"
    shutil.copytree(chat.bundle, destination)
    installed = chat_reference.verify(destination, chat.manifest["version"], chat.manifest["gitCommit"])
    if installed != chat.manifest:
        raise ValueError("Chat bundle changed while staging")
    # Artifact transfer may use root-only modes. Grant the systemd Worker account
    # read and traversal access on the installed companion explicitly.
    for path in (destination, *destination.rglob("*")):
        shutil.chown(path, user="root", group="xa-mass")
        path.chmod(0o750 if path.is_dir() else 0o640)
    run_cmd(["docker", "load", "-i", str(destination / "images.tar.gz")])
    for model, expected in installed["images"].items():
        if chat_reference.image_identity(chat_reference.image_tag(installed["version"], model)) != expected:
            raise ValueError(f"Loaded Chat Provider image differs for {model}")
    run_cmd(["docker", "compose", "-f", str(destination / "compose.json"), "config", "--quiet"])


def install_chat_configuration(chat: ChatInstallation) -> None:
    paths, config = chat.paths, chat.config
    config.mkdir(mode=0o750, exist_ok=True)
    atomic_write_text(paths.etc_dir / "worker-groups.json", json.dumps(chat.groups, indent=2) + "\n")
    atomic_write_text(paths.ingress_deployment_json, json.dumps(chat.ingress, indent=2) + "\n")

    gateway = config / "gateway.json"
    atomic_write_text(gateway, chat.gateway_source.read_text(encoding="utf-8"), mode=0o640)

    port = chat.ingress.get("https_port", 443)
    authority = chat.ingress["worker_host"] + (f":{port}" if port != 443 else "")
    atomic_write_text(config / "host.json", json.dumps({
        "gateway": "https://" + authority,
        "runtimeReadiness": paths.readiness_url,
    }) + "\n", mode=0o640)
    for alias, model in chat_reference.ALIASES.items():
        port, _, provider = chat_reference.MODELS[model]
        atomic_write_text(config / f"{alias}.json", json.dumps({
            "endpoint": f"http://127.0.0.1:{port}/v1/messages", "model": model,
            "providerId": provider, "apiKey": "local", "gatewayCredentialFile": "gateway.json",
        }) + "\n", mode=0o640)
    shutil.chown(config, user="root", group="xa-mass")
    for path in (gateway, config / "host.json", *(config / f"{alias}.json" for alias in chat_reference.ALIASES)):
        shutil.chown(path, user="root", group="xa-mass")

    chat_root = paths.current_link / "chat-reference"
    for name in chat_reference.SYSTEMD:
        destination = chat.drop_in if name == chat_reference.SYSTEMD[-1] else paths.systemd_dir / name
        destination.parent.mkdir(parents=True, exist_ok=True)
        unit = (chat_root / "systemd" / name).read_text(encoding="utf-8")
        atomic_write_text(destination, unit.replace("@CHAT_ROOT@", str(chat_root))
                          .replace("@CHAT_CONFIG@", str(config)), mode=0o644)
    run_cmd(["systemctl", "daemon-reload"])


def wait_for_chat(chat: ChatInstallation, timeout: int) -> dict:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            workers = {alias: chat_reference.read_json(
                chat.paths.run_dir / f"xa-mass-chat-{alias}/ready.json")["workerId"]
                for alias in chat_reference.ALIASES}
            for port, _, _ in chat_reference.MODELS.values():
                with urllib.request.urlopen(f"http://127.0.0.1:{port}/health", timeout=2) as response:
                    if json.load(response)["status"] != "ok":
                        raise ValueError("Chat Provider is warming up")
            if all(workers.values()) and len(set(workers.values())) == len(workers):
                return workers
        except (OSError, ValueError, KeyError):
            pass
        time.sleep(1)
    raise RuntimeError("Chat Providers and three distinct Workers did not become ready")


def cmd_upgrade(paths: HostPaths, args: argparse.Namespace) -> dict:
    open_ops = find_open_operations(paths.operations_log)
    if open_ops:
        raise RuntimeError(f"Refusing upgrade: unclosed operation(s) in {paths.operations_log}: {open_ops}")

    if args.proof_run_id is None and (args.proof_attempt is not None or args.proof_job_count is not None):
        raise ValueError("Proof attempt and job count require --proof-run-id")
    if any(value is not None and value < 1 for value in (args.proof_run_id, args.proof_attempt, args.proof_job_count)):
        raise ValueError("Proof run ID, attempt and job count must be positive")
    batch_config = args.batch_checks_config
    if batch_config is None:
        standard = paths.var_lib_dir / "batch-checks" / "configuration.json"
        if standard.exists():
            batch_config = standard
    if batch_config is not None and not batch_config.is_file():
        raise FileNotFoundError(f"Active Batch Checks configuration is missing: {batch_config}")

    manifest = verify_archive(args.zip, args.tag, args.sha256)
    chat = plan_chat(paths, args, manifest)
    external = getattr(args, "chat_external_host", False)
    prior = chat_reference.read_json(paths.deployment_json) if external else {}
    detach = external and external_plan(paths, prior)
    retained = prior.get("chatExternalHost", {})
    if retained:
        if retained.get("publicAcceptance") != "passed":
            raise ValueError("Complete pending acceptance or rollback before upgrading")
        if (retained.get("authenticationMode") != "basic" or
                any(prior.get("configurationSha256", {}).get(str(p)) != sha256_file(p)
                    for p in external_files(paths)[4:6])):
            raise ValueError("Unverified external Basic configuration")
        if installation(paths, prior)["differences"]:
            raise ValueError("Resolve installation or configuration drift before upgrade")
    llm = None
    if getattr(args, "llm_config", None) is not None:
        if not external or detach:
            raise ValueError("--llm-config requires an installed external Basic Host and --chat-external-host")
        llm = llm_overlay(paths, prior, args.llm_config)
    version = manifest["version"]
    release_dir = paths.releases_dir / args.tag
    extracted_root = release_dir / f"xa-mass-server-runtime-{version}"
    jar_path = extracted_root / manifest["serverJar"]

    previous_target = paths.current_link.resolve() if paths.current_link.is_symlink() else None
    if chat and (previous_target is None or not previous_target.is_dir()):
        raise ValueError("Chat upgrade requires an existing Runtime recovery target")

    if release_dir.exists() and not args.dry_run:
        raise RuntimeError(f"Target release directory already exists (refusing overwrite): {release_dir}")

    # Stage extraction and Nginx diff in a temporary directory first so dry-run and validation are side-effect free
    with tempfile.TemporaryDirectory(prefix=f"xa-mass-stage-{args.tag}-") as stage_str:
        stage_dir = Path(stage_str)
        with zipfile.ZipFile(args.zip) as archive:
            archive.extractall(stage_dir)
        staged_root = stage_dir / f"xa-mass-server-runtime-{version}"

        nginx_diff = ""
        staged_nginx_text: str | None = None
        if not args.skip_ingress:
            staged_nginx = stage_dir / "nginx.conf"
            ingress_file = paths.ingress_deployment_json
            if chat:
                ingress_file = stage_dir / "chat-ingress.json"
                chat_reference.write_json(ingress_file, chat.ingress)
            staged_nginx_text = render_nginx_from_archive(staged_root, ingress_file, staged_nginx)
            old_nginx_text = paths.nginx_conf.read_text(encoding="utf-8") if paths.nginx_conf.is_file() else ""
            nginx_diff = unified_diff_text(
                old_nginx_text,
                staged_nginx_text,
                str(paths.nginx_conf),
                f"{args.tag}:nginx.conf",
            )
            if not args.skip_nginx_test:
                test_proc = run_cmd(["/usr/sbin/nginx", "-t", "-c", str(staged_nginx), "-g", "user www-data;"])
                if "warn" in test_proc.stderr.lower():
                    raise RuntimeError(f"nginx -t reported warning(s):\n{test_proc.stderr}")

        start_content = paths.start_runtime.read_text(encoding="utf-8")
        new_start_content = rewrite_start_runtime_script(start_content, jar_path)

        if args.dry_run:
            result = {
                "dryRun": True,
                "tag": args.tag,
                "version": version,
                "commit": manifest["gitCommit"],
                "sha256": args.sha256.lower(),
                "targetJar": jar_path.as_posix(),
                "ingressChanged": bool(nginx_diff),
                "nginxDiffLines": len(nginx_diff.splitlines()),
            }
            if chat:
                result["chatReference"] = chat.manifest["proof"]
                result["chatImages"] = chat.manifest["images"]
            if external:
                result.update(chatMode="external", detachLocalServices=detach)
            if llm:
                result["llm"] = ({k: llm[1][k] for k in ("modelCount", "defaultModel", "modelRenames")}
                                 if "modelRenames" in llm[1] else llm[1])
            if nginx_diff:
                sys.stderr.write(nginx_diff + "\n")
            print(json.dumps(result, indent=2, ensure_ascii=False))
            return result

    stamp = utc_compact()
    op_id = f"upgrade-{version}-{stamp}"
    backup_dir = paths.backup_parent / (op_id if external else f"xa-mass-backup-{args.tag}-{stamp}")
    append_operation_log(
        paths.operations_log,
        "start",
        op_id,
        f"Retained-scope Runtime upgrade to {args.tag} ({manifest['gitCommit'][:9]}): {args.reason}",
        args.actor,
    )
    snapshots = []
    switched = False
    owns_installation = False
    try:
        # 1. Create recovery point (configs + WAL-safe SQLite backups)
        backup_host_files(paths, backup_dir, batch_config)
        if external:
            external_backup(paths, backup_dir, args.tag)
        elif previous_target and previous_target.is_dir():
            atomic_write_text(backup_dir / "switch.json", json.dumps(
                dict(tag=args.tag, previous=str(previous_target))), 0o600)
        if chat:
            snapshots = snapshot_files((*chat.files(), paths.start_runtime, paths.nginx_conf,
                                        paths.release_json, paths.deployment_json), backup_dir / "chat-rollback")

        # 2. Extract immutable archive into /opt/xa-mass/releases/<tag>/
        release_dir.mkdir(parents=True, exist_ok=False)
        owns_installation = True
        with zipfile.ZipFile(args.zip) as archive:
            archive.extractall(release_dir)

        if external:
            run_cmd(["runuser", "-u", "xa-mass", "--", "test", "-r", str(jar_path)])
        if chat:
            load_chat_images(chat, extracted_root)

        # 3. Render & validate Nginx config from the new archive before touching running services
        nginx_sha256: str | None = None
        if not args.skip_ingress:
            rendered_tmp = backup_dir / "rendered-nginx.conf"
            ingress_file = paths.ingress_deployment_json
            if chat:
                ingress_file = backup_dir / "render-input.json"
                chat_reference.write_json(ingress_file, chat.ingress)
            staged_nginx_text = render_nginx_from_archive(extracted_root, ingress_file, rendered_tmp)
            if not args.skip_nginx_test:
                test_proc = run_cmd(["/usr/sbin/nginx", "-t", "-c", str(rendered_tmp), "-g", "user www-data;"])
                if "warn" in test_proc.stderr.lower():
                    raise RuntimeError(f"nginx -t reported warning(s):\n{test_proc.stderr}")
            nginx_sha256 = sha256_file(rendered_tmp)

        # 4. Stop Runtime -> switch symlink & start-runtime -> update Nginx -> start Runtime
        switched = True
        if detach:
            detach_chat(paths)
        run_cmd(["systemctl", "stop", paths.service_name])
        if llm:
            atomic_write_text(external_files(paths)[4], llm[0], 0o600)
        if external and version == "4.20.0":
            retire_sms_permission(paths, backup_dir)
        switch_current(paths, extracted_root)
        atomic_write_text(paths.start_runtime, new_start_content, mode=0o755)
        if chat:
            install_chat_configuration(chat)

        if staged_nginx_text is not None:
            atomic_write_text(paths.nginx_conf, staged_nginx_text, mode=0o644)
            run_cmd(["/usr/sbin/nginx", "-t", "-g", "user www-data;"])
            run_cmd(["systemctl", "reload", paths.nginx_service])

        run_cmd(["systemctl", "start", paths.service_name])
        wait_for_readiness(paths.readiness_url, timeout_seconds=args.readiness_timeout)
        chat_workers = wait_for_chat(chat, args.readiness_timeout) if chat else None
        pid_proc = run_cmd(["systemctl", "show", "-p", "MainPID", "--value", paths.service_name])
        runtime_pid = pid_proc.stdout.strip()

        # 5. Persist authoritative host JSON records
        release_record = build_release_record(
            tag=args.tag,
            sha256=args.sha256,
            manifest=manifest,
            repository=args.repository,
            release_id=args.release_id,
            asset_id=args.asset_id,
        )
        release_record["jarSha256"] = sha256_file(jar_path)
        existing_deployment = (
            json.loads(paths.deployment_json.read_text(encoding="utf-8"))
            if paths.deployment_json.is_file()
            else {}
        )
        updated_deployment = update_deployment_record(
            existing_deployment,
            release_record=release_record,
            extracted_root=extracted_root,
            runtime_pid=runtime_pid,
            reason=args.reason,
            nginx_sha256=nginx_sha256,
            proof_run_id=args.proof_run_id,
            proof_attempt=args.proof_attempt,
            proof_job_count=args.proof_job_count,
        )
        if external:
            updated_deployment.pop("chatReference", None)
            updated_deployment.pop("acceptance", None)
            updated_deployment["chatExternalHost"] = {
                "authenticationMode": "basic", "publicAcceptance": "pending",
                "recoveryPoint": backup_dir.name,
            }
            if llm:
                summary = dict(llm[1])
                if summary.pop("modelRenames", None) and "sourcesByWorkerIdSha256" in retained:
                    updated_deployment["chatExternalHost"]["sourcesByWorkerIdSha256"] = retained["sourcesByWorkerIdSha256"]
                updated_deployment["chatExternalHost"]["llm"] = summary
            elif retained:
                for key in ("llm", "sourcesByWorkerIdSha256"):
                    if key in retained:
                        updated_deployment["chatExternalHost"][key] = retained[key]
            for path in (paths.start_runtime, paths.nginx_conf, *external_files(paths)[4:6]):
                updated_deployment.setdefault("configurationSha256", {})[str(path)] = sha256_file(path)
        if chat:
            updated_deployment["chatReference"] = {
                "manifestSha256": chat_reference.digest(extracted_root / "chat-reference/manifest.json"),
                "proof": chat.manifest["proof"], "images": chat.manifest["images"],
                "workers": chat_workers, "publicAcceptance": "pending",
            }
        atomic_write_text(paths.release_json, json.dumps(release_record, indent=2) + "\n")
        atomic_write_text(paths.deployment_json, json.dumps(updated_deployment, indent=2) + "\n")

        append_operation_log(
            paths.operations_log,
            "done",
            op_id,
            f"Activated Runtime {args.tag} (PID={runtime_pid}, commit={manifest['gitCommit'][:9]}, "
            f"ingressUpdated={staged_nginx_text is not None}, backup={backup_dir})",
            args.actor,
        )
        result = {
            "status": "activated",
            "operationId": op_id,
            "tag": args.tag,
            "version": version,
            "commit": manifest["gitCommit"],
            "runtimePid": runtime_pid,
            "directory": extracted_root.as_posix(),
            "backupDirectory": backup_dir.as_posix(),
            "ingressUpdated": staged_nginx_text is not None,
            "nginxConfSha256": nginx_sha256,
        }
        print(json.dumps(result, indent=2, ensure_ascii=False))
        return result
    except (Exception, KeyboardInterrupt) as exc:
        detail = f"Upgrade to {args.tag} failed (backup retained at {backup_dir}): {exc}"
        if external:
            try:
                if switched:
                    restore_external(paths, backup_dir, args.readiness_timeout)
                    detail += "; previous Runtime and configuration restored"
                if owns_installation:
                    release_dir.rename(paths.releases_dir / f".failed-{op_id}")
            except Exception as rollback_error:
                append_operation_log(paths.operations_log, "attention", op_id,
                                     detail + "; rollback needs operator recovery", args.actor)
                raise RuntimeError("Runtime rollback needs operator recovery") from rollback_error
        if chat:
            try:
                if switched:
                    run_cmd(["systemctl", "stop", paths.service_name])
                    # A partially started Compose unit may not run its ExecStop on failure.
                    providers = run_cmd(["docker", "compose", "--project-name", "xa-mass-chat-reference",
                                         "-f", str(extracted_root / "chat-reference/compose.json"), "stop"], check=False)
                    restore_files(snapshots)
                    switch_current(paths, previous_target)
                    run_cmd(["systemctl", "daemon-reload"])
                    run_cmd(["systemctl", "reload", paths.nginx_service])
                    run_cmd(["systemctl", "start", paths.service_name])
                    wait_for_readiness(paths.readiness_url, timeout_seconds=args.readiness_timeout)
                    if providers.returncode:
                        raise RuntimeError("Previous Runtime restored; Chat Provider shutdown requires verification")
                if owns_installation:
                    release_dir.rename(paths.releases_dir / f".failed-{op_id}")
                if switched:
                    detail += "; previous Runtime and configuration restored"
            except Exception as rollback_error:
                append_operation_log(paths.operations_log, "attention", op_id,
                                     f"{detail}; rollback requires operator recovery: {rollback_error}", args.actor)
                raise RuntimeError("Chat upgrade failed and rollback requires operator recovery") from rollback_error
        append_operation_log(paths.operations_log, "failed", op_id, detail, args.actor)
        raise


def cmd_accept(paths: HostPaths, args: argparse.Namespace) -> None:
    """Record operator-verified business and canary results alongside the read-only smoke."""
    deployment = chat_reference.read_json(paths.deployment_json)
    host = deployment["chatExternalHost"]
    actual = installation(paths, deployment)
    if (find_open_operations(paths.operations_log) or actual["differences"] or not actual["jarHashRecorded"]
            or actual["installedCommit"] != args.commit or not re.fullmatch("[0-9a-f]{40}", args.commit)
            or args.tag != f"v{actual['installedVersion']}" or not TAG_RE.fullmatch(args.tag)
            or not args.business_verified or args.canary_run_id <= 0 or args.verified_workers <= 0
            or ("sourcesByWorkerIdSha256" in host and len(host["sourcesByWorkerIdSha256"]) != args.verified_workers)
            or host.get("recoveryPoint") != args.backup_dir.name
            or args.backup_dir.resolve().parent != paths.backup_parent.resolve()):
        raise ValueError("Expected matching active installation, recovery point and operator evidence")
    raw = args.verify_report.read_bytes()
    report = json.loads(raw)
    evidence = dict(reportSha256=hashlib.sha256(raw).hexdigest(), canaryRunId=args.canary_run_id,
                    verifiedWorkers=args.verified_workers, businessVerified=True)
    if host.get("publicAcceptance") == "passed":
        if deployment.get("acceptance", {}).get("evidence") != evidence:
            raise ValueError("Conflicting acceptance evidence")
        return
    activation = deployment["activation"]
    if (host.get("publicAcceptance") != "pending" or checked_backup(paths, args.backup_dir)["tag"] != args.tag
            or report.get("passed") is not True or report.get("failures") != []
            or report.get("llm", {}).get("passed") is not True or (report.get("nginx") or {}).get("ok") is not True
            or report.get("target") != dict(version=actual["installedVersion"], commit=args.commit,
                                             archiveSha256=actual["archiveSha256"], activatedAt=activation["activatedAt"],
                                             recoveryPoint=args.backup_dir.name, runtimePid=actual["runtimePid"])
            or actual["runtimePid"] != activation["runtimePid"]
            or not activation["activatedAt"] <= report["verifiedAt"] <= utc_now()):
        raise ValueError("Expected successful checks for this pending activation")
    op = f"accept-{args.tag}-{utc_compact()}"
    append_operation_log(paths.operations_log, "start", op, "Confirm external Host acceptance", args.actor)
    try:
        host["publicAcceptance"] = "passed"
        deployment["updatedAt"] = utc_now()
        deployment["acceptance"] = dict(observedAt=deployment["updatedAt"], evidence=evidence)
        atomic_write_text(paths.deployment_json, json.dumps(deployment, indent=2) + "\n")
    except (Exception, KeyboardInterrupt):
        append_operation_log(paths.operations_log, "failed", op, "Review acceptance record", args.actor)
        raise
    append_operation_log(paths.operations_log, "done", op, f"Accepted {args.commit}, canary={args.canary_run_id}", args.actor)


def cmd_cleanup(paths: HostPaths, args: argparse.Namespace) -> dict:
    if (find_open_operations(paths.operations_log) or not TAG_RE.fullmatch(args.keep_tag)
            or not paths.current_link.is_symlink() or not paths.current_link.is_dir()
            or paths.current_link.resolve().parent != paths.releases_dir.resolve() / args.keep_tag):
        raise ValueError("Expected the active Runtime and no open operations")
    record = checked_backup(paths, args.backup_dir)
    deployment = chat_reference.read_json(paths.deployment_json)
    host = deployment.get("chatExternalHost", {})
    if host and installation(paths, deployment)["differences"]:
        raise ValueError("Resolve installation drift before cleanup")
    old = Path(record["previous"]).parent
    if (record["tag"] != args.keep_tag or ("files" in record and
            (host.get("publicAcceptance") != "passed" or host.get("recoveryPoint") != args.backup_dir.name))
            or not TAG_RE.fullmatch(old.name) or old.name == args.keep_tag
            or old.resolve() != paths.releases_dir.resolve() / old.name or old.is_symlink()):
        raise ValueError("Cleanup requires accepted activation and exact retired installation")
    op = f"cleanup-{args.keep_tag}-{utc_compact()}"
    append_operation_log(paths.operations_log, "start", op, f"Remove {old.name} and upgrade recovery point", args.actor)
    try:
        if old.is_dir():
            shutil.rmtree(old)
        shutil.rmtree(args.backup_dir)
    except (Exception, KeyboardInterrupt):
        append_operation_log(paths.operations_log, "failed", op, "Check cleanup state", args.actor)
        raise
    append_operation_log(paths.operations_log, "done", op, "Removed retired installation and recovery point", args.actor)
    summary = {"cleanedAt": utc_now(), "keptTag": args.keep_tag, "removedReleases": [old.name], "removedBackup": True}
    print(json.dumps(summary))
    return summary


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--etc-dir", type=Path, default=Path("/etc/xa-mass"))
    parser.add_argument("--opt-dir", type=Path, default=Path("/opt/xa-mass"))
    parser.add_argument("--var-lib-dir", type=Path, default=Path("/var/lib/xa-mass"))
    parser.add_argument("--nginx-conf", type=Path, default=Path("/etc/nginx/nginx.conf"))
    parser.add_argument("--ingress-config", type=Path, default=Path("/etc/xa-mass/ingress/deployment.json"))
    parser.add_argument("--backup-parent", type=Path, default=Path("/var/tmp"))
    parser.add_argument("--systemd-dir", type=Path, default=Path("/etc/systemd/system"))
    sub = parser.add_subparsers(dest="command", required=True)

    sub.add_parser("preflight", help="Check operations.log lock, active release, and SQLite quick_check")

    up = sub.add_parser("upgrade", help="Verify, back up, extract, re-render Nginx, and activate a Runtime Release")
    up.add_argument("--tag", required=True, help="Release tag v<major>.<minor>.<patch>")
    up.add_argument("--zip", required=True, type=Path, help="Downloaded immutable xa-mass-server-runtime-<ver>.zip")
    up.add_argument("--sha256", required=True, help="Expected 64-hex SHA256 digest of the ZIP")
    up.add_argument("--repository", default="quiaingmuarua/xa_mass_platform")
    up.add_argument("--release-id", type=int, default=None)
    up.add_argument("--asset-id", type=int, default=None)
    up.add_argument("--proof-run-id", type=int, default=None)
    up.add_argument("--proof-attempt", type=int, help="Observed attempt of the completed manual Proof CI run")
    up.add_argument("--proof-job-count", type=int, help="Observed count of successful jobs in the complete Proof CI run")
    up.add_argument("--batch-checks-config", type=Path, help="Active configuration to back up (defaults to batch-checks/configuration.json under --var-lib-dir when present)")
    up.add_argument("--actor", default="antigravity")
    up.add_argument("--reason", required=True)
    up.add_argument("--readiness-timeout", type=int, default=60)
    mode = up.add_mutually_exclusive_group()
    up.add_argument("--llm-config", type=Path, help="Migrate a verified external Basic overlay, set aliases or apply the reviewed model ID cutover")
    mode.add_argument("--chat-external-host", action="store_true", help="Retain Basic Chat with an independent Host")
    mode.add_argument("--chat-reference-bundle", type=Path, help="Verified companion directory from the release Proof")
    up.add_argument("--chat-producer-attempt", type=int, help="Original Chat Provider attempt if carried through a rerun")
    up.add_argument("--dry-run", action="store_true", help="Validate ZIP, manifest, and Nginx diff without mutating host")
    up.add_argument("--skip-ingress", action="store_true", help="Skip Nginx re-rendering (not recommended for API changes)")
    up.add_argument("--skip-nginx-test", action="store_true", help="Skip /usr/sbin/nginx -t (test harness only)")

    accept = sub.add_parser("accept", help="Confirm this external activation after public acceptance")
    accept.add_argument("--tag", required=True)
    accept.add_argument("--commit", required=True)
    accept.add_argument("--backup-dir", type=Path, required=True)
    accept.add_argument("--verify-report", type=Path, required=True)
    accept.add_argument("--canary-run-id", type=int, required=True)
    accept.add_argument("--verified-workers", type=int, required=True, help="Matched Host and Runtime identities")
    accept.add_argument("--business-verified", action="store_true", required=True,
                        help="Operator has verified business, Worker and canary receipts")
    accept.add_argument("--actor", default="codex")
    rb = sub.add_parser("rollback", help="Restore the previous Runtime while external Host acceptance is pending")
    rb.add_argument("--backup-dir", type=Path, required=True)
    rb.add_argument("--actor", default="codex")
    rb.add_argument("--readiness-timeout", type=int, default=60)
    cl = sub.add_parser("cleanup", help="Remove retired release directories and temporary upgrade backup after acceptance")
    cl.add_argument("--keep-tag", required=True, help="Active release tag to retain (e.g. v4.9.0)")
    cl.add_argument("--backup-dir", type=Path, required=True, help="Recovery point of the accepted upgrade")
    cl.add_argument("--actor", default="codex")
    return parser


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    paths = HostPaths(
        etc_dir=args.etc_dir,
        opt_dir=args.opt_dir,
        var_lib_dir=args.var_lib_dir,
        nginx_conf=args.nginx_conf,
        ingress_deployment_json=args.ingress_config,
        backup_parent=args.backup_parent,
        systemd_dir=args.systemd_dir,
    )
    if args.command == "preflight":
        cmd_preflight(paths)
    elif args.command == "upgrade":
        cmd_upgrade(paths, args)
    elif args.command == "accept":
        cmd_accept(paths, args)
    elif args.command == "rollback":
        cmd_rollback(paths, args)
    elif args.command == "cleanup":
        cmd_cleanup(paths, args)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
