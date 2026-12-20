"""Own only the disposable Linux deployment and the CLI's process handoffs."""
from contextlib import ExitStack
from dataclasses import asdict
import json
import os
from pathlib import Path
import resource
import subprocess
import tempfile
import time
from types import SimpleNamespace

from archives import Platform, release_inputs, require
from candidate_host import CandidateHost
import coding_host
from redis_witness import isolated_redis
from standard_runtime import create_user, standard_runtime
from . import budget, source

REDIS = "redis:7.4.10"


def flags(heap, diagnostics):
    result = ["-XX:ActiveProcessorCount=4", "-Xmx" + heap, "-XX:+ExitOnOutOfMemoryError"]
    if diagnostics:
        result.append(f"-XX:StartFlightRecording=settings=profile,dumponexit=true,filename={diagnostics},maxsize=256m")
    return result


class Environment:
    """One private pipe per CLI, one stack per deployment, never a per-call control channel."""
    def __init__(self, stack, root):
        self.stack, self.root = stack, root
        self.sequence = 0
        self.ready = False
        self.finished = False
        self.active = None
        self.temp = None
        self.calibration = None

    def handle(self, request):
        self.sequence += 1
        require(request["sequence"] == self.sequence and not self.finished, "Stale deployment request")
        action = request["action"]
        if action == "prepare" and self.sequence == 1:
            return self.prepare(request)
        if action == "calibrated" and self.calibration:
            self.calibration.close()
            self.calibration = None
            self.ready = True
        elif action == "start" and self.ready and not self.active:
            return self.start(request)
        elif action == "unmonitor" and self.active:
            self.witness.finish()
            return dict(redis=self.proof["redis"], monitorDisabled=not any(
                "O" in item["flags"] for item in self.witness.client.client_list()))
        elif action == "budget" and self.active and self.budget:
            return self.budget.snapshot()
        elif action == "close" and self.active:
            self.run.check_businesses()
            self.active.close()
            self.active = None
            return dict(cleanup=True, budget=self.budget_record, redis=self.proof["redis"])
        elif action == "finish" and self.ready and not self.active:
            self.stack.close()
            self.finished = True
        else:
            raise ValueError("Unexpected deployment step")
        return {}

    def prepare(self, request):
        directory = Path(request["directory"]).resolve()
        work = Path(self.stack.enter_context(tempfile.TemporaryDirectory(prefix="performance-")))
        commit = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=self.root, text=True).strip()
        if request["source"]:
            self.runtime, inputs = source.verify(directory, work, commit)
            self.fixture, self.host = directory / "gateway", directory / "host"
        else:
            inputs = {}
            self.runtime, self.fixture, _ = release_inputs(directory, work, inputs, host=coding_host, platform=Platform)
            self.host = work / "llm-worker-host" / f"xa-mass-llm-worker-host-{coding_host.VERSION}"
        self.output = Path(request["output"])
        # File limits apply only to the launcher and the disposable services it starts.
        required = request["minDescriptors"]
        soft, hard = resource.getrlimit(resource.RLIMIT_NOFILE)
        if soft < required and (hard == resource.RLIM_INFINITY or hard >= required):
            resource.setrlimit(resource.RLIMIT_NOFILE, (required, hard))
        self.calibration = self.stack.enter_context(ExitStack())
        _, url = self.calibration.enter_context(isolated_redis(work, REDIS))
        library = self.root / "integrations/worker-call-performance/build/install/xa-mass-worker-call-performance/lib"
        image = subprocess.check_output(["docker", "image", "inspect", REDIS, "--format", "{{.Id}}"], text=True)
        return dict(commit=commit, inputs=inputs, redis=url, image=image.strip(), calibration=str(library),
                    scratch=str(work), affinity=sorted(os.sched_getaffinity(0)),
                    nofile=resource.getrlimit(resource.RLIMIT_NOFILE), nproc=resource.getrlimit(resource.RLIMIT_NPROC))

    def start(self, request):
        if self.temp:
            self.temp.close()
        self.temp = self.stack.enter_context(ExitStack())
        path = Path(self.temp.enter_context(tempfile.TemporaryDirectory(prefix="streaming-")))
        self.active = self.temp.enter_context(ExitStack())
        self.budget_record = {}
        self.budget = self.active.enter_context(budget.isolated(self.budget_record)) if request["mixed"] else None
        self.ingress = request["ingress"]
        self.scale, self.candidates = request["scale"], request["candidates"]
        self.runtime_flags = flags("2g", self.output / "runtime.jfr" if request["diagnostics"] else None)
        if self.scale:
            self.runtime_flags.append("-Dxa.llm.measureSessions=true")
        if self.budget:
            self.runtime_flags[0] = "-XX:ActiveProcessorCount=2"
        origins = request["origins"]
        models = sorted({model for row in origins.values() for model in row["models"]})
        args = SimpleNamespace(gateway_fixture=self.fixture, capacity_experiment=self,
                               model_targets=[(model, 1) for model in models], provider_affinity=bool(self.budget))
        markers = {"input": request["marker"], **{k: v["key"] for k, v in origins.items()}}
        local = {}
        for name, row in origins.items():
            if row["local"]:
                local[name] = provider(path, name, row)
        config = path / "builtin.json"
        if local:
            config.write_text(json.dumps(dict(hostKey="runtime-main", providers=local)))
        self.proof = {"redis": {}}
        api, run, self.witness, gate, _ = self.active.enter_context(standard_runtime(
            args, path, markers, self.proof, self.runtime, built_in=(lambda _: config) if local else None,
            collect_redis_only=True))
        self.run = run
        run.consumer_key = create_user(api, run, self.witness, "consumer", projects=["chat"])
        denied = create_user(api, run, self.witness, "denied")
        run.check_access(run.consumer_key, self.proof)
        supply = create_user(api, run, self.witness, "provider", supply=True)
        users = [run.consumer_key]
        if self.budget:
            users.append(create_user(api, run, self.witness, "peer1", projects=["chat"]))
        pids = dict(runtime=run.process.pid, nginx=gate.process.pid)
        started, progress, bound = time.monotonic(), {}, {}
        for name, row in origins.items():
            if row["local"]:
                continue
            began = time.monotonic()
            directory = path / name
            directory.mkdir()
            host = CandidateHost(directory, self.host, gate, supply, {}, {}, api, run)
            self.active.callback(host.stop)
            host.java[1:3] = flags("1g", self.output / f"host-{name}.jfr" if request["diagnostics"] else None)
            host.config.update(hostKey="capacity-" + name, providers={name: provider(host.dir, name, row)})
            aliases = [name + str(i) for i in range(1, row["seats"] + 1)]
            host.aliases = {name: aliases}
            checked = subprocess.run([*host.java[:3], "-jar", host.jar, "--config",
                                      host.write("worker.json", host.config), "--check"],
                                     cwd=host.dir, capture_output=True, env=run.environment, timeout=20, check=True)
            require(json.loads(checked.stdout)["workers"] == row["seats"], "Offline Host check")
            host.start_host(preserve=False)
            pid = pids["host-" + name] = host.processes[0].pid
            if self.budget:
                self.budget.verify("host", pid)
            deadline = min(started + 900, began + 180) if self.scale else None
            progress[name] = {}
            ids = host.connected(aliases, deadline=deadline, progress=progress[name])
            bound[name] = [ids[alias] for alias in aliases]
            progress[name].update(seconds=time.monotonic() - began, connected=len(ids))
        return dict(work=str(path), pids=pids, redisPort=self.witness.client.connection_pool.connection_kwargs["port"],
                    url=gate.admin_url, ca=str(gate.ca_file), admin=api.key, users=users, denied=denied,
                    supplier=supply, workers=bound, startup=progress, startupSeconds=time.monotonic()-started,
                    gateway={k: v for k,v in asdict(gate.config).items() if type(v) is int and "port" not in k})


def provider(path, name, spec):
    key = path / f"{name}.key"
    key.write_text(spec["key"])
    key.chmod(0o600)
    result = dict(endpoint=spec["url"] + "/v1/messages", authentication="bearer", apiKeyFile=key.name,
                  models=spec["models"], maxParallel=spec["seats"])
    if not spec["local"]:
        result["awaitHealth"] = False
    return result
