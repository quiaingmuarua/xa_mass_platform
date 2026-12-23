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
import re
import shutil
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


def preflight(paths: HostPaths, deployment: dict, open_ops: list[str]) -> dict:
    """Use the same eligibility decision for the read-only report and activation."""
    summary = installation(paths, deployment)
    host = deployment.get("chatExternalHost", {})
    llm = host.get("llm", {})
    state, name = host.get("publicAcceptance"), host.get("recoveryPoint")
    recovery = "none"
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
    if has_llm(paths, deployment):
        try:
            summary["llmChecks"] = external_plan(paths, deployment)
        except ValueError as error:
            summary["llmUpgradeBlocker"] = str(error)
    ready = not host or (state == "passed" and recovery in ("cleaned", "none"))
    summary.update(checkedAt=utc_now(), openOperations=open_ops, lockClear=not open_ops,
                   sqliteQuickCheck=databases, authenticationMode=host.get("authenticationMode"),
                   llm={k: llm[k] for k in ("modelCount", "aliasCount", "providerAffinity", "channelId",
                                            "candidateCount", "executionLeaseSeconds") if k in llm},
                   publicAcceptance=state, recoveryPoint=name, recoveryStatus=recovery,
                   canUpgrade=clear and ready and "llmUpgradeBlocker" not in summary,
                   canRollback=clear and state == "pending" and recovery == "matched",
                   canCleanup=clear and state == "passed" and recovery == "matched")
    return summary


def cmd_preflight(paths: HostPaths) -> dict:
    deployment = chat_reference.read_json(paths.deployment_json) if paths.deployment_json.is_file() else {}
    summary = preflight(paths, deployment, find_open_operations(paths.operations_log))
    print(json.dumps(summary, indent=2, ensure_ascii=False))
    if (not summary["lockClear"] or summary["differences"] or summary["recoveryStatus"] in ("invalid", "missing")
            or any(v != "ok" for v in summary["sqliteQuickCheck"].values())):
        raise RuntimeError("Resolve open operations, installation drift or missing recovery point before proceeding")
    return summary


def external_files(paths: HostPaths) -> tuple[Path, ...]:
    drop_ins = paths.systemd_dir / f"{paths.service_name}.d"
    return (paths.start_runtime, paths.nginx_conf, paths.release_json, paths.deployment_json,
            paths.etc_dir / "chat-external.env", drop_ins / "60-chat-external.conf")


def has_llm(paths: HostPaths, deployment: dict) -> bool:
    # A missing inventory entry must not bypass LLM acceptance on an installed site.
    return ("chatExternalHost" in deployment or "chatReference" in deployment
            or any(p.exists() or p.is_symlink() for p in external_files(paths)[4:]))


def provider_groups(settings: dict, single: str, multiple: str) -> set[str]:
    """The ingress and Runtime both support one group or a list."""
    if single in settings and multiple in settings:
        raise ValueError
    groups = [settings[single]] if single in settings else settings.get(multiple, [])
    if (not isinstance(groups, list) or any(not isinstance(g, str) or not g for g in groups)
            or len(groups) != len(set(groups))):
        raise ValueError
    return set(groups)


def provider_contract(paths: HostPaths, prior: dict) -> list[str]:
    """Derive independent acceptance checks from the retained, fingerprinted deployment."""
    env, unit = external_files(paths)[4:]
    hashes = prior.get("configurationSha256", {})
    site = prior.get("chatExternalHost")
    if (not isinstance(site, dict) or site.get("authenticationMode") not in (None, "provider")
            or any(not p.is_file() or hashes.get(str(p)) != sha256_file(p) for p in (env, unit))
            or unit.read_text().strip() != f"[Service]\nEnvironmentFile={env}"):
        raise ValueError("Expected a fingerprinted LLM deployment. Migrate external Workers to Provider access first")
    check = "chat-external.env Spring JSON"
    try:
        raw = env.read_text(encoding="utf-8").strip()
        prefix = "SPRING_APPLICATION_JSON='"
        if not raw.startswith(prefix) or not raw.endswith("'"):
            raise ValueError
        mass = chat_reference.strict_json(raw[len(prefix):-1])["xa"]["mass"]
        llm = mass["scenarios"]["llm"]
        check = "chat-model-target"
        pool = mass["worker-assembly"]["target-pools"]["pools"]["chat-model-target"]
        check = "Provider groups in ingress, Runtime and worker-groups.json"
        ingress = chat_reference.read_json(paths.ingress_deployment_json)
        groups = chat_reference.read_json(paths.etc_dir / "worker-groups.json")
        public = provider_groups(ingress, "provider_group", "provider_groups")
        runtime = provider_groups(mass.get("worker-provider", {}), "group-id", "group-ids")
        llm_groups = {chat_reference.GROUP, "llm-host-managers"}
        if ((public & llm_groups) != (runtime & llm_groups) or not isinstance(ingress["worker_groups"], list)
                or not llm_groups.isdisjoint(ingress["worker_groups"])):
            raise ValueError
        if "extension.worker.chat.turn" not in groups[chat_reference.GROUP]["eventCodes"]:
            raise ValueError
        remote = site.get("authenticationMode") == "provider"
        if remote != (chat_reference.GROUP in public):
            raise ValueError
        management = llm.get("remote-management-enabled", False)
        if type(management) is not bool or management and (
                "llm-host-managers" not in public
                or "extension.worker.llm.host.manage" not in groups["llm-host-managers"]["eventCodes"]):
            raise ValueError
        check = "llm managed supply or built-in Host file"
        managed = llm.get("managed-supply", {}).get("enabled", False)
        builtin = llm.get("built-in-host-file")
        if type(managed) is not bool or builtin is not None and (managed or not Path(builtin).is_absolute()):
            raise ValueError
        if not (remote or managed or builtin):
            raise ValueError
        stores = ["definitions", "consumption"]
        if managed:
            stores.append("managed-supply")
        for feature in stores:
            check = f"llm.{feature}.enabled and absolute storage directory"
            if llm[feature]["enabled"] is not True or not Path(llm[feature]["directory"]).is_absolute():
                raise ValueError
        for flag in ("enabled", "usage-enabled"):
            check = "llm." + flag
            if llm.get(flag, flag == "usage-enabled") is not True:
                raise ValueError
        check = "XA LLM dynamic catalog migration (remove static models only after an offline review)"
        if {"models", "default-model", "preview-models"} & llm.keys() or "retire-legacy-access" in llm["consumption"]:
            raise ValueError
        # Never initialize empty stores over a previously active installation.
        for feature in ("definitions", "consumption"):
            directory = Path(llm[feature]["directory"])
            check = "migrated XA LLM " + feature + " store"
            if directory.resolve() != directory:
                raise ValueError
            for suffix in (".key", ".enc", ".lock"):
                file = directory / (feature + suffix)
                if file.is_symlink() or not file.is_file() or suffix != ".lock" and not file.stat().st_size:
                    raise ValueError
        for name, prop, multi in (("model", "chat.models", True), ("apiProvider", "llm.qualifiedApiProvider", False)):
            check = f"required TARGET {name} dimension from {prop}"
            dim, = (d for d in pool["dimensions"] if d["name"] == name)
            if (dim["source"] != "worker" or dim["property-key"] != prop
                    or dim["required"] is not True or dim.get("multi-value", False) is not multi):
                raise ValueError
        return [name for name, enabled in (("managed-supply", managed), ("built-in-file", builtin),
                                            ("remote-supply", remote), ("remote-management", management)) if enabled]
    except (ValueError, OSError, TypeError, KeyError, AttributeError):
        raise ValueError(f"Check {check} before upgrading XA LLM") from None


def external_plan(paths: HostPaths, prior: dict) -> list[str]:
    if (not paths.current_link.is_symlink() or not paths.current_link.is_dir()
            or paths.current_link.resolve().parent.parent != paths.releases_dir.resolve()
            or not TAG_RE.fullmatch(paths.current_link.resolve().parent.name)):
        raise ValueError("External Host upgrade needs a recoverable current Runtime")
    if "chatReference" in prior:
        raise ValueError("Retire the legacy co-located installation separately before upgrade")
    return provider_contract(paths, prior)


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
    prior = chat_reference.read_json(paths.deployment_json) if paths.deployment_json.is_file() else {}
    external = has_llm(paths, prior)
    if external:
        if args.skip_ingress:
            raise ValueError("Provider deployment requires checked ingress")
        status = preflight(paths, prior, open_ops)
        if not status["canUpgrade"]:
            raise ValueError(status.get("llmUpgradeBlocker",
                             "Resolve pending acceptance, recovery point or installation drift before upgrade"))
        llm_checks = status["llmChecks"]
    version = manifest["version"]
    release_dir = paths.releases_dir / args.tag
    extracted_root = release_dir / f"xa-mass-server-runtime-{version}"
    jar_path = extracted_root / manifest["serverJar"]

    previous_target = paths.current_link.resolve() if paths.current_link.is_symlink() else None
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
            if external:
                result.update(llmChecks=llm_checks, personalConsumption=True,
                              authenticationMode=status["authenticationMode"])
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

        # 2. Extract immutable archive into /opt/xa-mass/releases/<tag>/
        release_dir.mkdir(parents=True, exist_ok=False)
        owns_installation = True
        with zipfile.ZipFile(args.zip) as archive:
            archive.extractall(release_dir)

        if external:
            run_cmd(["runuser", "-u", "xa-mass", "--", "test", "-r", str(jar_path)])

        # 3. Render & validate Nginx config from the new archive before touching running services
        nginx_sha256: str | None = None
        if not args.skip_ingress:
            rendered_tmp = backup_dir / "rendered-nginx.conf"
            ingress_file = paths.ingress_deployment_json
            staged_nginx_text = render_nginx_from_archive(extracted_root, ingress_file, rendered_tmp)
            if not args.skip_nginx_test:
                test_proc = run_cmd(["/usr/sbin/nginx", "-t", "-c", str(rendered_tmp), "-g", "user www-data;"])
                if "warn" in test_proc.stderr.lower():
                    raise RuntimeError(f"nginx -t reported warning(s):\n{test_proc.stderr}")
            nginx_sha256 = sha256_file(rendered_tmp)

        # 4. Stop Runtime -> switch symlink & start-runtime -> update Nginx -> start Runtime
        switched = True
        run_cmd(["systemctl", "stop", paths.service_name])
        switch_current(paths, extracted_root)
        atomic_write_text(paths.start_runtime, new_start_content, mode=0o755)

        if staged_nginx_text is not None:
            atomic_write_text(paths.nginx_conf, staged_nginx_text, mode=0o644)
            run_cmd(["/usr/sbin/nginx", "-t", "-g", "user www-data;"])
            run_cmd(["systemctl", "reload", paths.nginx_service])

        run_cmd(["systemctl", "start", paths.service_name])
        wait_for_readiness(paths.readiness_url, timeout_seconds=args.readiness_timeout)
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
            updated_deployment.pop("acceptance", None)
            updated_deployment["activation"]["llmChecks"] = llm_checks
            updated_deployment["chatExternalHost"].update(publicAcceptance="pending", recoveryPoint=backup_dir.name)
            for path in (paths.start_runtime, paths.nginx_conf):
                updated_deployment.setdefault("configurationSha256", {})[str(path)] = sha256_file(path)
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
    report = chat_reference.strict_json(raw.decode("utf-8"))
    llm = report.get("llm", {})
    checks = provider_contract(paths, deployment)
    if (not isinstance(llm, dict) or checks != deployment["activation"].get("llmChecks")
            or llm.get("llmChecks") != checks
            or llm.get("platformDiscoveryDenied") is not True
            or llm.get("verifiedCalls") != ["native", "playground"]
            or ("remote-management" in checks and
                (type(llm.get("registeredManagers")) is not int or llm["registeredManagers"] < 1))
            or ("remote-supply" in checks and llm.get("reviewedSupply") is not True)
            or not isinstance(llm.get("journeySha256"), str) or not SHA256_RE.fullmatch(llm["journeySha256"])):
        raise ValueError("Expected configured XA LLM checks and verified member calls")
    evidence = dict(journeySha256=llm["journeySha256"], reportSha256=hashlib.sha256(raw).hexdigest(),
                    canaryRunId=args.canary_run_id, verifiedWorkers=args.verified_workers, businessVerified=True)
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
                        help="Attest admin grouping, member UI key issue/discovery/revocation, configured Manager reads, Workers and canary")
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
