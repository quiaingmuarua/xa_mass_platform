"""Read-only SSH fixture. Executed from stdin on either staging machine, never installed."""
import hashlib
import http.client
import json
from pathlib import Path
import re
import subprocess
import sys


def digest(value):
    return hashlib.sha256(value.encode()).hexdigest()


def file_hash(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def command(*args):
    return subprocess.check_output(args, timeout=10, text=True).strip()


def runtime():
    etc = Path("/etc/xa-mass")
    release = json.loads((etc / "release.json").read_text())
    deployment = json.loads((etc / "deployment.json").read_text())
    if release != deployment["release"]:
        raise ValueError("inconsistent release records")
    key = Path(deployment["credentials"]["administratorAccessKey"]["file"]).read_text().strip()

    def observe(path, body):
        connection = http.client.HTTPSConnection("staging.xamass.net", timeout=10)
        try:
            connection.request("POST", "/api/v1/runtime-view/" + path, json.dumps(body),
                               {"Authorization": "Bearer " + key, "Content-Type": "application/json"})
            reply = connection.getresponse()
            if reply.status != 200:
                raise ValueError("Runtime observation unavailable")
            return json.load(reply)
        finally:
            connection.close()

    rows = observe("worker-groups/chat-workers/workers:preview", 100)["workers"]
    if len(rows) >= 100:
        raise ValueError("Incomplete Worker sample")
    connected, sources = {}, {}
    for adapter in {row["endpointManagerId"] for row in rows}:
        if not re.fullmatch("[a-zA-Z0-9_-]+", adapter):
            raise ValueError("invalid adapter")
        peers = {row["workerId"]: json.loads(row["workerProperties"].get("chat.models", "[]"))
                 for row in rows if row["endpointManagerId"] == adapter}
        states = observe(f"endpoint-managers/{adapter}/workers:network-observe", list(peers))["statesByWorkerId"]
        connected.update({digest(w): model for w, model in peers.items() if states.get(w) == "connected"})
        for row in rows:
            worker = row["workerId"]
            if row["endpointManagerId"] == adapter and states.get(worker) == "connected":
                p = row["workerProperties"]
                sources[digest(worker)] = [p["llm.hostKey"], p["llm.providerId"], int(p["llm.replica"])]
    manifest = release["manifest"]
    return dict(version=manifest["version"], commit=manifest["gitCommit"], archiveSha256=release["sha256"],
                jarSha256=file_hash(Path("/opt/xa-mass/current") / manifest["serverJar"]), models=connected, sources=sources)


def host(reference=True):
    root = Path("/opt/xa-mass-llm-worker")
    manifest = json.loads((root / "manifest.json").read_text())
    jar = file_hash(root / "llm-worker.jar")
    if jar != manifest["sha256"]["llm-worker.jar"]:
        raise ValueError("Host fingerprint changed")
    images = {}
    for provider in (("provider-a", "provider-b") if reference else ()):
        image = command("docker", "inspect", "--format", "{{.Image}}", f"xa-mass-llm-{provider}-1")
        meta = manifest["images"][provider]
        if image not in {meta.get(k) for k in ("manifestDigest", "configDigest", "indexDigest")}:
            raise ValueError("Provider fingerprint changed")
        images[provider] = image
    pid = int(command("systemctl", "show", "xa-mass-llm-worker.service", "-p", "MainPID", "--value"))
    if pid <= 0:
        raise ValueError("Host is stopped")
    status = json.loads(Path("/run/xa-mass-llm-worker/status.json").read_text())
    if (command("systemctl", "is-active", "xa-mass-llm-worker.service") != "active" or
            status["authenticationMode"] != "basic" or
            len({r["workerId"] for r in status["replicas"]}) != len(status["replicas"])):
        raise ValueError("Unexpected Host service, authentication or duplicate Worker")
    sockets = sorted(line.split()[2] for line in command("ss", "-Htnp", "state", "established").splitlines()
                     if f"pid={pid}," in line and line.split()[3].endswith(":443"))
    return dict(version=manifest["version"], commit=manifest["gitCommit"], jarSha256=jar,
                images=images, pid=pid, socketCount=len(sockets), socketDigest=digest(str(sockets)),
                sources={digest(row["workerId"]): [status["hostKey"], row["provider"], row["ordinal"]]
                         for row in status["replicas"]},
                models={digest(row["workerId"]): row["models"] for row in status["replicas"]})


if __name__ == "__main__":
    print(json.dumps({"runtime": runtime, "host": host, "lab": lambda: host(False)}[sys.argv[1]]()))
