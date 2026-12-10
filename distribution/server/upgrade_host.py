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
    src_uri = f"file:{source.resolve().as_posix()}?mode=ro"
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
    src_uri = f"file:{path.resolve().as_posix()}?mode=ro"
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
    ingress_dir = extracted_root / "examples" / "staging-ingress"
    if not ingress_dir.is_dir():
        raise FileNotFoundError(f"Archive missing staging-ingress renderer: {ingress_dir}")
    env = dict(os.environ)
    env["PYTHONPATH"] = str(ingress_dir) + (os.pathsep + env["PYTHONPATH"] if env.get("PYTHONPATH") else "")
    proc = subprocess.run(
        [sys.executable, "-m", "staging_ingress", "render", "--config", str(ingress_config), "--output", str(output_path)],
        env=env,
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


def cmd_preflight(paths: HostPaths) -> dict:
    open_ops = find_open_operations(paths.operations_log)
    release = json.loads(paths.release_json.read_text(encoding="utf-8")) if paths.release_json.is_file() else None
    current_target = str(paths.current_link.resolve()) if paths.current_link.exists() else None
    sqlite_checks = {}
    for db_name in ("control-plane.sqlite", "task-history-4.4.sqlite"):
        db_path = paths.var_lib_dir / db_name
        if db_path.is_file():
            sqlite_checks[db_name] = quick_check_sqlite(db_path)
    summary = {
        "checkedAt": utc_now(),
        "openOperations": open_ops,
        "lockClear": len(open_ops) == 0,
        "installedVersion": release.get("manifest", {}).get("version") if release else None,
        "installedCommit": release.get("manifest", {}).get("gitCommit") if release else None,
        "currentSymlink": current_target,
        "sqliteQuickCheck": sqlite_checks,
    }
    print(json.dumps(summary, indent=2, ensure_ascii=False))
    if open_ops:
        raise RuntimeError(f"Unclosed operation(s) in {paths.operations_log}: {open_ops}")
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


def plan_chat(paths: HostPaths, args: argparse.Namespace, runtime_manifest: dict) -> ChatInstallation | None:
    prior = chat_reference.read_json(paths.deployment_json) if paths.deployment_json.is_file() else {}
    already_active = bool(prior.get("chatReference"))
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
        shutil.chown(path, owner="root", group="xa-mass")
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
            "endpoint": f"http://127.0.0.1:{port}/v1/chat/completions", "model": model,
            "providerId": provider, "apiKey": "local", "gatewayCredentialFile": "gateway.json",
        }) + "\n", mode=0o640)
    shutil.chown(config, owner="root", group="xa-mass")
    for path in (gateway, config / "host.json", *(config / f"{alias}.json" for alias in chat_reference.ALIASES)):
        shutil.chown(path, owner="root", group="xa-mass")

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
            if nginx_diff:
                sys.stderr.write(nginx_diff + "\n")
            print(json.dumps(result, indent=2, ensure_ascii=False))
            return result

    op_id = f"upgrade-{version}-{utc_compact()}"
    backup_dir = paths.backup_parent / f"xa-mass-backup-{args.tag}-{utc_compact()}"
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
        if chat:
            snapshots = snapshot_files((*chat.files(), paths.start_runtime, paths.nginx_conf,
                                        paths.release_json, paths.deployment_json), backup_dir / "chat-rollback")

        # 2. Extract immutable archive into /opt/xa-mass/releases/<tag>/
        release_dir.mkdir(parents=True, exist_ok=False)
        owns_installation = True
        with zipfile.ZipFile(args.zip) as archive:
            archive.extractall(release_dir)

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
        run_cmd(["systemctl", "stop", paths.service_name])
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


def cmd_cleanup(paths: HostPaths, args: argparse.Namespace) -> dict:
    active_dir = paths.current_link.resolve()
    removed_releases: list[str] = []
    if paths.releases_dir.is_dir():
        for child in sorted(paths.releases_dir.iterdir()):
            if not child.is_dir():
                continue
            if child.name == args.keep_tag or active_dir.is_relative_to(child.resolve()):
                continue
            shutil.rmtree(child)
            removed_releases.append(child.name)
    removed_backup = False
    if args.backup_dir is not None and args.backup_dir.is_dir():
        resolved_backup = args.backup_dir.resolve()
        if not resolved_backup.is_relative_to(paths.backup_parent.resolve()):
            raise ValueError(f"Refusing to remove backup outside {paths.backup_parent}: {resolved_backup}")
        shutil.rmtree(resolved_backup)
        removed_backup = True
    summary = {
        "cleanedAt": utc_now(),
        "keptTag": args.keep_tag,
        "removedReleases": removed_releases,
        "removedBackup": removed_backup,
    }
    print(json.dumps(summary, indent=2, ensure_ascii=False))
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
    up.add_argument("--chat-reference-bundle", type=Path, help="Verified companion directory from the release Proof")
    up.add_argument("--chat-producer-attempt", type=int, help="Original Chat Provider attempt if carried through a rerun")
    up.add_argument("--dry-run", action="store_true", help="Validate ZIP, manifest, and Nginx diff without mutating host")
    up.add_argument("--skip-ingress", action="store_true", help="Skip Nginx re-rendering (not recommended for API changes)")
    up.add_argument("--skip-nginx-test", action="store_true", help="Skip /usr/sbin/nginx -t (test harness only)")

    cl = sub.add_parser("cleanup", help="Remove retired release directories and temporary upgrade backup after acceptance")
    cl.add_argument("--keep-tag", required=True, help="Active release tag to retain (e.g. v4.9.0)")
    cl.add_argument("--backup-dir", type=Path, default=None, help="Temporary backup directory under /var/tmp to delete")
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
    elif args.command == "cleanup":
        cmd_cleanup(paths, args)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
