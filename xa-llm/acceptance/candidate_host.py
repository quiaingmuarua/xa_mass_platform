"""Consume exact Preview bytes and exercise a standalone JVM on the fixture's trusted ingress."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time
import zipfile


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def stage(archive, receipt, dest):
    verified = json.loads(receipt.read_text(encoding="utf-8"))
    if verified["passed"] is not True or digest(archive) != verified["archiveSha256"]:
        raise ValueError("Candidate requires verified Preview identity")
    root = "xa-mass-scenario-preview-0.1.0-preview/"
    with zipfile.ZipFile(archive) as bundle:
        manifest = json.loads(bundle.read(root + "preview-manifest.json"))
        if verified["gitCommit"] != manifest["gitCommit"]:
            raise ValueError("Candidate commit differs from verified Preview")
        files = {name: bundle.read(root + "chat-worker/" + name) for name in ("llm-worker.jar", "worker.example.json")}
    hashes = {name: hashlib.sha256(data).hexdigest() for name, data in files.items()}
    if any(h != manifest["sha256"]["chat-worker/" + name] for name, h in hashes.items()):
        raise ValueError("Candidate differs from verified Preview")
    dest.mkdir(parents=True, exist_ok=False)
    for name, data in files.items():
        (dest / name).write_bytes(data)
    (dest / "SHA256SUMS").write_text("".join(f"{h}  {name}\n" for name, h in hashes.items()), encoding="ascii")
    identity = {"gitCommit": manifest["gitCommit"], "previewSha256": verified["archiveSha256"],
                "producerAttempt": verified.get("producerAttempt"), "sha256": hashes}
    if "hostBuild" in verified:
        origin = verified["hostBuild"]
        if origin["sha256"] != hashes or origin["sdk"]["gitCommit"] != manifest["gitCommit"]:
            raise ValueError("SDK build differs from the verified Preview Host")
        identity["sdkArchiveSha256"] = origin["sdk"]["archiveSha256"]
        identity["sdkProducerAttempt"] = origin["sdkProducerAttempt"]
    (dest / "manifest.json").write_text(json.dumps(identity, indent=2) + "\n", encoding="utf-8")


def worker_gateway(work, ports, fixture, *, basic=None, trusted_group="demo-sim", trusted_credentials=()):
    if not (fixture / "staging_ingress/gateway.py").is_file():
        raise ValueError("Missing staging ingress fixture")
    sys.path.insert(0, str(fixture.resolve()))
    from staging_ingress.gateway import Gateway
    if Path(sys.modules[Gateway.__module__].__file__).resolve() != (fixture / "staging_ingress/gateway.py").resolve():
        raise ValueError("Gateway was not loaded from the selected fixture")
    if basic is not None:
        return Gateway(work / "gateway", *ports, worker_groups=("chat-workers",), legacy_credentials=(basic,))
    return Gateway(work / "gateway", *ports, worker_groups=(trusted_group,), provider_group="chat-workers",
                   legacy_credentials=trusted_credentials)


def stop_process(process):
    if process.poll() is None:
        process.terminate()
        try:
            process.wait(timeout=10)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(timeout=5)


class CandidateHost:
    aliases = {"provider-a": ("alpha", "beta"), "provider-b": ("gamma",)}

    def __init__(self, work, candidate, gateway, credential, roots, secrets, module, run, *, heap_mib=128):
        self.dir = work / "installed-host"
        self.dir.mkdir(mode=0o700)
        self.run, self.module = run, module
        self.jar = self.dir / "llm-worker.jar"
        identity = json.loads((candidate / "manifest.json").read_text())
        for name in ("llm-worker.jar", "worker.example.json"):
            shutil.copyfile(candidate / name, self.dir / name)
            if digest(self.dir / name) != identity["sha256"][name]:
                raise ValueError("Installed Host differs from candidate")
        self.config = json.loads((self.dir / "worker.example.json").read_text())
        self.config.update(hostKey="standalone-proof", runtimeApiBaseUrl=gateway.worker_url)
        self.status = self.dir / self.config["statusFile"]
        if gateway.config.provider_group:
            self.mode = "provider"
            self.config["providerAccessKeyFile"] = "provider.key"
            self.write_key(credential)
        else:
            self.mode = "basic"
            self.config["gatewayCredentialFile"] = "gateway.json"
            self.write("gateway.json", {"keyId": credential[0], "secret": credential[1]})
        for id_, p in self.config["providers"].items() if roots else ():
            model, = p["models"]
            p.update(endpoint=roots[model] + "/v1/messages", apiKeys=secrets[model])
        trust = self.dir / "fixture.p12"
        subprocess.run(["keytool", "-importcert", "-noprompt", "-alias", "fixture", "-file", str(gateway.ca_file),
                        "-keystore", str(trust), "-storepass", "changeit"], check=True, capture_output=True)
        self.java = [shutil.which("java"), "-XX:ActiveProcessorCount=2", f"-Xmx{heap_mib}m",
                     f"-Djavax.net.ssl.trustStore={trust}", "-Djavax.net.ssl.trustStorePassword=changeit"]
        self.processes = []
        self.scheduling = []
        self.log = self.dir / "host.log"

    def write_key(self, key):
        path = self.dir / "provider.key"
        with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "w", encoding="utf-8") as file:
            file.write(key + "\n")

    def write(self, name, data):
        path = self.dir / name
        with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "w", encoding="utf-8") as file:
            json.dump(data, file)
        return path

    def start(self, *args):
        with self.log.open("ab") as log:
            child = subprocess.Popen([*self.java, *map(str, args)], cwd=self.dir, env=self.run.environment,
                                     stdout=log, stderr=subprocess.STDOUT)
        self.processes.append(child)

    def stop(self):
        failures = []
        for child in self.processes:
            try:
                stop_process(child)
            except (OSError, subprocess.TimeoutExpired) as error:
                failures.append(type(error).__name__)
        self.processes = [p for p in self.processes if p.poll() is None]
        if failures or self.processes:
            raise RuntimeError("Could not stop all owned Chat processes")

    def wait(self, predicate, description, deadline=None):
        def alive():
            if any(p.poll() is not None for p in self.processes):
                raise RuntimeError("Candidate exited while waiting for " + description)
            return predicate()
        self.run.wait_for(alive, 30 if deadline is None else deadline - time.monotonic(), description)

    def legacy(self):
        ready = {}
        lib = self.dir.parent / "legacy-attachment/worker/lib"
        lib.mkdir(parents=True)
        deployed = lib / "xa-mass-chat-worker.jar"
        shutil.copyfile(self.jar, deployed)
        if digest(deployed) != digest(self.jar):
            raise RuntimeError("Legacy attachment did not retain the candidate JAR")
        for id_, names in self.aliases.items():
            p = self.config["providers"][id_]
            for alias in names:
                path = self.write(alias + ".json", dict(endpoint=p["endpoint"], model=p["models"][0], apiKey=p["apiKeys"],
                                  providerId=id_, gatewayCredentialFile="gateway.json"))
                ready[alias] = self.dir / (alias + "-ready.json")
                self.start("-cp", lib / "*", "com.xa.mass.worker.javase.ChatWorker", self.config["runtimeApiBaseUrl"],
                           "preview-chat-" + alias, path, ready[alias])
        def connected():
            ids = {k: json.loads(v.read_text())["workerId"] for k, v in ready.items()}
            if len(set(ids.values())) == 3 and self.run.network_connected(list(ids.values())):
                self.run.chat_workers = ids
                return True
        self.wait(connected, "old four-argument Worker connections")
        return dict(self.run.chat_workers)

    def start_host(self, *, preserve):
        for id_, names in self.aliases.items():
            p = self.config["providers"][id_]
            if preserve:
                p["clientWorkerKeys"] = ["preview-chat-" + alias for alias in names]
            else:
                p.pop("clientWorkerKeys", None)
        self.start("-jar", self.jar, "--config", self.write("worker.json", self.config))

    def connected(self, aliases=("alpha", "beta", "gamma"), *, on_connected=None, deadline=None, progress=None):
        def observed():
            snapshot = json.loads(self.status.read_text())
            if snapshot.get("authenticationMode") != self.mode or snapshot["hostKey"] != self.config["hostKey"]:
                raise RuntimeError("Candidate reported unexpected Host identity")
            rows = snapshot["replicas"]
            ids = {}
            seen = set()
            for r in rows:
                if not 1 <= r["ordinal"] <= len(self.aliases[r["provider"]]):
                    raise RuntimeError("Unexpected replica ordinal")
                alias = self.aliases[r["provider"]][r["ordinal"] - 1]
                if alias in seen:
                    raise RuntimeError("Duplicate replica coordinate")
                seen.add(alias)
                p = self.config["providers"][r["provider"]]
                expected = p["clientWorkerKeys"][r["ordinal"] - 1] if "clientWorkerKeys" in p else (
                    f"{self.config['hostKey']}/{r['provider']}/{r['ordinal']}")
                if r["clientWorkerKey"] != expected or r["models"] != p["models"]:
                    raise RuntimeError("Candidate reported unexpected replica identity")
                if alias in aliases and r["state"] == "socket_open" and r["workerId"]:
                    ids[alias] = r["workerId"]
            if progress is not None:
                progress.update(registered=len({r["workerId"] for r in rows if r.get("workerId")}),
                                sockets=len(ids))
            if (set(ids) == set(aliases) and len(set(ids.values())) == len(aliases)
                    and self.run.network_connected(list(ids.values()))):
                self.run.chat_workers.update(ids)
                return True
        self.wait(observed, "verified candidate Worker routes", deadline)
        if on_connected:
            on_connected()
        # Connection and Matching Properties can arrive before a preserved recovery
        # hold becomes due. Observe the Owner projection before sending a new proof turn.
        wanted = [self.run.chat_workers[a] for a in aliases]
        observation = {"workers": wanted}
        self.scheduling.append(observation)
        began = time.monotonic()
        def due():
            states = {}
            for offset in range(0, len(wanted), 100):
                states.update(self.module.http(self.run.url, "/api/v1/runtime-view/worker-groups/chat-workers/workers:scheduling-observe",
                                               wanted[offset:offset+100])["statesByWorkerId"])
            observation.setdefault("firstStates", states)
            observation["elapsedMillis"] = round((time.monotonic() - began) * 1000)
            return all(states.get(worker) == "hot-score-overdue" for worker in wanted)
        self.wait(due, "reconnected Workers to become due for new execution", deadline)
        return {alias: self.run.chat_workers[alias] for alias in aliases}

    def stop_and_observe(self, ids):
        self.stop()
        self.run.wait_for(lambda: all(not self.run.network_connected([w]) for w in ids.values()), 20,
                          "every previous Worker route to close")
        # Same Server clock as pool sample admittedAt; an old sample cannot prove new supply.
        self.run.chat_pool_epoch = self.module.http(self.run.url, "/api/v1/runtime-view/worker-groups/chat-workers/pools:observe",
                                                    {"poolName": "chat-model-target"})["observedAt"]
        self.status.unlink(missing_ok=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("archive", "receipt", "output"):
        parser.add_argument("--" + name, type=Path, required=True)
    args = parser.parse_args()
    stage(args.archive, args.receipt, args.output)
