"""Shared local file and command primitives. Never include process output in a report."""

import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import time

PATH = "/usr/lib/postgresql/17/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
ENV = {"PATH": PATH, "LC_ALL": "C.UTF-8"}
SAFE = re.compile(r"/[a-zA-Z0-9_./-]+")


class Problem(Exception):
    def __init__(self, code, hint, *, expected=None, actual=None, status="blocked", retryable=False):
        super().__init__(code)
        self.fields = dict(
            code=code, nextAction=hint, expected=expected, actual=actual, status=status, retryable=retryable
        )


def need(value, code, hint, **details):
    if not value:
        raise Problem(code, hint, **details)


def execute(command, *, env=None, timeout=30, data=None, code="COMMAND_FAILED", check=True):
    try:
        result = subprocess.run(
            command, env=env or ENV, capture_output=True, timeout=timeout, cwd="/", input=data or b""
        )
    except (OSError, subprocess.TimeoutExpired):
        raise Problem(
            code, "Check the executable and reconcile the operation before retrying.", status="failed"
        ) from None
    if check and result.returncode:
        raise Problem(
            code, "Inspect the local service and protected inputs.", status="failed", actual=result.returncode
        )
    return result


def canonical(value):
    return json.dumps(
        value, sort_keys=True, separators=(",", ":"), ensure_ascii=False, allow_nan=False
    ).encode()


def digest(data):
    return hashlib.sha256(data).hexdigest()


def checksum(path):
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def absolute(value):
    need(
        isinstance(value, str)
        and SAFE.fullmatch(value)
        and ".." not in Path(value).parts
        and Path(value) != Path("/"),
        "INVALID_PATH",
        "Use an absolute local path without traversal.",
    )
    return Path(value)


def atomic(path, content, mode=0o600):
    if not isinstance(content, bytes):
        content = canonical(content) + b"\n"
    fd, name = tempfile.mkstemp(dir=path.parent)
    try:
        with os.fdopen(fd, "wb") as out:
            os.fchmod(fd, mode)
            out.write(content)
            out.flush()
            os.fsync(fd)
        os.replace(name, path)
        sync_dir(path.parent)
    finally:
        Path(name).unlink(missing_ok=True)


def sync_dir(directory):
    fd = os.open(directory, os.O_DIRECTORY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def read_json(path):
    return json.loads(path.read_text(encoding="utf-8"))


def private(path, size=None):
    need(
        path.is_file()
        and not path.is_symlink()
        and not path.stat().st_mode & 0o077
        and (path.stat().st_size == size if size else path.stat().st_size > 0),
        "PRIVATE_INPUT",
        "Check secret ownership, permissions and length for " + path.name,
    )
    return path


def secret(path):
    lines = private(path).read_text().splitlines()
    need(len(lines) == 1 and lines[0], "SECRET_FORMAT", "Supply one nonempty line.")
    return lines[0]


def wait_for(predicate, seconds):
    deadline = time.monotonic() + seconds
    while not predicate():
        if time.monotonic() >= deadline:
            return False
        time.sleep(0.35)
    return True


def keyed_files(root):
    paths = {}
    for p in root.rglob("*"):
        need(not p.is_symlink(), "PACKAGE_SYMLINK", "Extract a fresh, verified ZIP.")
        if not p.is_dir() and p != root / "payload.sha256":
            need(p.is_file(), "PACKAGE_TYPE", "Expected regular files.")
            paths[p.relative_to(root).as_posix()] = checksum(p)
    return paths


def package(root, expected=None):
    index = root / "payload.sha256"
    need(index.is_file() and not index.is_symlink(), "MISSING_INDEX", "Use the extracted target Release.")
    raw = index.read_bytes()
    rows = [line.split("  ", 1) for line in raw.decode().splitlines()]
    files = dict((name, value) for value, name in rows)
    need(
        len(rows) == len(files) and keyed_files(root) == files,
        "PAYLOAD_MISMATCH",
        "Check the Release checksum and extract into a clean directory.",
    )
    m = read_json(root / "manifest.json")
    version = "v" + m["version"]
    need(
        re.fullmatch(r"v\d+\.\d+\.\d+", version)
        and re.fullmatch("[0-9a-f]{40}", m["gitCommit"])
        and m["serverJar"] in files
        and (not expected or expected == version),
        "VERSION_MISMATCH",
        "Specify the version of the extracted package.",
        actual=version,
        expected=expected,
    )
    return dict(
        tag=version,
        commit=m["gitCommit"],
        payload=digest(raw),
        jar=m["serverJar"],
        jarSha256=files[m["serverJar"]],
    )


def install(root, target, identity):
    if not target.exists():
        if not target.parent.exists():
            target.parent.mkdir(mode=0o755)
            target.parent.chmod(0o755)
        with tempfile.TemporaryDirectory(dir=target.parent, prefix=".stage-") as stage:
            staged = Path(stage) / "payload"
            shutil.copytree(root, staged, symlinks=True)
            need(package(staged) == identity, "COPY_MISMATCH", "Verify disk and package consistency.")
            # Only public, checked release payloads belong here.
            for p in [staged, *staged.rglob("*")]:
                p.chmod(0o755 if p.is_dir() or p.name == "xa-mass" else 0o644)
            staged.rename(target)
            sync_dir(target.parent)
    need(
        not target.is_symlink() and package(target) == identity,
        "INSTALLATION_DRIFT",
        "Keep the existing version and inspect the mismatch.",
    )


def api(svc, route, body=None, *, method=None, token=None, expected=(200,), headers=None, timeout=10):
    path = "/api/v1/" + route
    auth = {"Authorization": "Bearer " + (token or secret(svc.cfg.admin)), **(headers or {})}
    code, raw = svc.request(path, headers=auth, observation=body, method=method, timeout=timeout)
    if code not in expected:
        raise Problem(
            "BUSINESS_API",
            "Check " + path.split("?")[0] + " and the current operation before retrying.",
            actual={"httpStatus": code},
            status="pending_acceptance",
            retryable=True,
        )
    if code in (204, 401, 403):
        return None
    return json.loads(raw)


def pending(reason, *, actual=None, expected=None):
    raise Problem("BUSINESS_EVIDENCE", reason, status="pending_acceptance", retryable=True,
                  actual=actual, expected=expected)


def observe(read, path, ids):
    result = {}
    for start in range(0, len(ids), 100):
        batch = ids[start : start + 100]
        states = read("/runtime-view" + path, batch)["statesByWorkerId"]
        if set(states) != set(batch):
            pending("Incomplete Worker observation. Check connectivity and scheduling.")
        result.update(states)
    return result
