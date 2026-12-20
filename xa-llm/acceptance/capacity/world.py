"""Only verified archives and disposable loopback services participate in a world."""

from contextlib import contextmanager, ExitStack
from dataclasses import asdict
import hashlib
import json
import multiprocessing
from pathlib import Path
import secrets
import subprocess
import tempfile
import time
from types import SimpleNamespace

from candidate_host import CandidateHost
from coding_host import check
from run_provider_proof import deployed_application

from . import measurement, provider, workload
from .provider import CONFIG, clock

A, B, C = "model-a", "model-b", "model-c"


def flags(heap, diagnostics):
    args = ["-XX:ActiveProcessorCount=4", "-Xmx" + heap, "-XX:+ExitOnOutOfMemoryError"]
    if diagnostics:
        args.append(
            f"-XX:StartFlightRecording=settings=profile,dumponexit=true,filename={diagnostics},maxsize=256m"
        )
    return args


def receive(pipe, timeout):
    if not pipe.poll(max(0, timeout)):
        raise TimeoutError("Fixture process timeout")
    result = pipe.recv()
    if isinstance(result, dict) and "error" in result:
        raise RuntimeError(result["error"])
    return result


@contextmanager
def child(fn, *args, delivery=False):
    ctx = multiprocessing.get_context("spawn")
    parent, link = ctx.Pipe()
    if delivery:
        from .journey import start_helper
        p = ctx.Process(target=start_helper, args=(link, fn, *args))
    else:
        p = ctx.Process(target=fn, args=(link, *args))
    p.start()
    link.close()
    try:
        yield p.pid, parent, receive(parent, 40)
    finally:
        try:
            if p.is_alive():
                parent.send("stop")
        except OSError:
            pass
        parent.close()
        p.join(5)
        if p.is_alive():
            p.terminate()
            p.join(5)
        if p.is_alive():
            p.kill()
            p.join(3)
        check(not p.is_alive(), "Fixture survived termination")
        if p.exitcode != 0:
            import sys

            if sys.exception() is None:
                raise RuntimeError("Unclean fixture shutdown")
            sys.exception().add_note("Fixture required termination after the primary failure")


class World:
    def __init__(self, stack, path, baseline, kit, output, topology, diagnostics, default, identity):
        self.pids, self.providers, self.workers = {}, {}, {}
        self.identity = identity
        self.log = path / "server.log"
        self.topology = topology
        self.diagnostics = diagnostics
        self.stack, self.output = stack, output
        self.ingress = {} if default else CONFIG["ingress"]
        self.candidates = getattr(kit, "candidates", None)
        self.budget = getattr(kit, "budget", None)
        self.scale = getattr(kit, "scale", None)
        if self.scale:
            self.ingress = self.scale["ingress"]
        if self.candidates is not None and default:
            self.ingress = {k: v for k, v in CONFIG["ingress"].items() if k.startswith("worker_")}
        self.runtime_flags = self.java("runtime", "2g")
        if self.scale:
            self.runtime_flags.append("-Dxa.llm.measureSessions=true")
        models = sorted(set(model for _, group in topology.values() for model in group))
        args = SimpleNamespace(
            gateway_fixture=kit.gateway, capacity_experiment=self, model_targets=[(model, 1) for model in models]
        )
        self.marker = secrets.token_hex(8)
        tokens = {name: secrets.token_hex(24) for name in topology}
        if self.budget:
            from .mixed import configure
            configure(self, args, path, tokens)
        identity["redis"] = {}
        api, run, gateway, supplier, _ = stack.enter_context(
            deployed_application(args, path, dict(input=self.marker, **tokens), identity, baseline)
        )
        self.run, self.gate = run, gateway
        self.pids.update(runtime=run.process.pid, nginx=gateway.process.pid)
        identity["gateway"] = {
            k: v for k, v in asdict(gateway.config).items() if type(v) is int and "port" not in k
        }
        identity["topology"] = topology
        start = clock()
        identity["startup"] = {}
        for name, (parallel, capabilities) in topology.items():
            if name in self.providers:
                continue  # Installed at Runtime startup.
            began = clock()
            progress = identity["startup"][name] = {}
            deadline = min(start + 900, began + 180) if self.scale else None
            pid, pipe, url = stack.enter_context(child(provider.start, capabilities, tokens[name], delivery=bool(self.budget)))
            self.pids["origin-" + name] = pid
            self.providers[name] = pipe, url, tokens[name]
            home = path / name
            home.mkdir()
            host = CandidateHost(home, kit.host, gateway, supplier, {}, {}, api, run)
            stack.callback(host.stop)
            host.java[1:3] = self.java("host-" + name, "1g")
            host.config.update(
                hostKey="capacity-" + name,
                providers={
                    name: dict(
                        models=capabilities,
                        maxParallel=parallel,
                        endpoint=url + "/v1/messages",
                        apiKeyFile="origin.key",
                        authentication="bearer",
                        awaitHealth=False,
                    )
                },
            )
            (host.dir / "origin.key").write_text(tokens[name])
            aliases = [name + str(i) for i in range(1, parallel + 1)]
            host.aliases = {name: aliases}
            checked = subprocess.run(
                [*host.java[:3], "-jar", host.jar, "--config", host.write("worker.json", host.config), "--check"],
                cwd=host.dir,
                capture_output=True,
                env=run.environment,
                timeout=20,
            )
            check(
                checked.returncode == 0 and json.loads(checked.stdout)["workers"] == parallel, "Offline Host check"
            )
            host.start_host(preserve=False)
            self.pids["host-" + name] = host.processes[0].pid
            if self.budget:
                self.budget.verify("host", host.processes[0].pid)
            try:
                bound = host.connected(aliases, deadline=deadline, progress=progress)
            except TimeoutError:
                if self.scale:
                    from .scale import startup_failure
                    startup_failure(host, progress, began)
                raise
            check(set(bound) == set(aliases) and not set(bound.values()).intersection(self.workers),
                  "Unexpected or repeated Host identity")
            for n, alias in enumerate(aliases, 1):
                self.workers[bound[alias]] = (name, n, capabilities)
            progress.update(seconds=clock()-began, connected=len(bound),
                            resources=measurement.perf.process_sample(self.pids["host-" + name]))
            if self.scale:
                check(clock() <= deadline, "Host startup deadline")
                print("connected", name, len(bound), round(clock()-began, 2), flush=True)
        identity["startupSeconds"] = clock() - start
        if not self.budget:
            check(len(self.workers) == sum(v[0] for v in topology.values()), "Duplicate registration")
        self.seen = set()
        run.wait_for(self.qualified, 60 if self.scale else 40, "Expected properties and physical routes")
        identity["workerDigests"] = {hashlib.sha256(k.encode()).hexdigest(): v for k, v in self.workers.items()}
        self.redis = self.witness.client
        self.supply = supplier
        if self.budget:
            from .mixed import start_clients
            import psutil
            check(not psutil.Process(gateway.process.pid).children(), "Unaccounted ingress subprocess")
            self.receipts = 0
            self.message_ids = set()
            start_clients(self, api, gateway)
            return
        self.clients = self.pool(gateway.admin_url + "/api/v1/llm", run.consumer_key, str(gateway.ca_file))
        if self.candidates is not None:
            from . import stream_load
            import psutil
            children = psutil.Process(gateway.process.pid).children(recursive=True)
            # The SDK gateway currently uses master_process off. Include children
            # as separate roles if a future packaged fixture enables a master.
            identity["nginxProcesses"] = 1 + len(children)
            for i, p in enumerate(children):
                self.pids[f"nginx-child-{i}"] = p.pid
            self.fast = self.pool(gateway.admin_url + "/api/v1/llm", run.consumer_key, str(gateway.ca_file),
                                  stream_load.start, "load", 8 if self.scale else 4, 256 if self.scale else 128)

    def java(self, role, size):
        return flags(size, self.output / f"{role}.jfr" if self.diagnostics else None)

    def qualified(self):
        if self.budget:
            from .mixed import qualified
            return qualified(self)
        if self.scale:
            from .scale import verify_properties
            rows = self.run.workers("chat-workers", min(1000, len(self.workers)))
            verify_properties(rows, self.workers, self.seen)
            self.identity["properties"] = len(self.seen)
            return len(self.seen) == len(self.workers) and self.run.network_connected(list(self.workers))
        workers = self.run.workers("chat-workers", 100)
        if len(workers) != len(self.workers) or not self.run.network_connected(list(self.workers)):
            return False
        for row in workers:
            name, ordinal, models = self.workers[row["workerId"]]
            props = row["workerProperties"]
            if (
                json.loads(props.get("chat.models", "[]")) != models
                or props.get("llm.providerId") != name
                or props.get("llm.hostKey") != "capacity-" + name
                or props.get("llm.replica") != str(ordinal)
            ):
                return False
        return True

    def pool(self, base, key, ca, start=workload.start, role=None, processes=4, *options):
        clients = []
        for index in range(processes):
            pid, pipe, ready = self.stack.enter_context(child(start, base, key, ca, *options, delivery=bool(self.budget)))
            check(ready == "ready", "Generator startup")
            self.pids[(role or ("client" if ca else "directClient")) + str(index)] = pid
            clients.append(pipe)
        return clients

    def measure(self):
        self.witness.finish()
        self.identity["monitorDisabled"] = self.redis.info("clients")["connected_clients"] > 0 and not any(
            "O" in item["flags"] for item in self.redis.client_list()
        )
        check(self.identity["monitorDisabled"], "Redis observer remained active")
        self.monitor = measurement.Monitor(self.output / "resources.jsonl", self.redis, self.pids)
        for role, pid in self.pids.items():
            if role == "runtime" or role.startswith("host-"):
                self.stack.enter_context(measurement.heap(pid, role, self.monitor.jvm))
        self.stack.enter_context(self.monitor)

    def batch(self, loads, warm, seconds, direct=False, *, fast=False):
        start = clock() + 0.3
        end = start + warm + seconds
        job = dict(loads=loads, start=start, end=end, nonce=self.marker + secrets.token_hex(6))
        pool = self.fast if fast else self.direct if direct else self.clients
        if fast:
            job.update(processes=len(pool), inFlight=256 if self.scale else 128)
        if fast and direct:
            job["direct"] = {}
            for name, (_, models) in self.topology.items():
                job["direct"].setdefault(models[0], []).append(self.providers[name][1:])
        return self.collect(pool, job, start + warm)

    def collect(self, pool, job, measured_start):
        offset = self.log.stat().st_size
        access_offset = self.access.stat().st_size if self.candidates is not None else None
        end = job["end"]
        for index, pipe in enumerate(pool):
            pipe.send(dict(job, index=index))
        rows = []
        deadline = end + CONFIG["defaults"]["drain"]
        for pipe in pool:
            rows.extend(receive(pipe, deadline - clock()))
        origins = {}
        for name, (pipe, _, _) in self.providers.items():
            while True:
                check(clock() < deadline, "Provider did not drain")
                pipe.send("collect")
                result = receive(pipe, deadline - clock())
                if not isinstance(result, int):
                    break
                time.sleep(0.1)
            calls, errors = result
            check(not errors and not calls.keys() & origins.keys(), "Origin error or duplicate")
            for call in calls.values():
                call["provider"] = name
            origins.update(calls)
        if self.budget:
            from .scale import quiescent
            self.identity["drained"] = quiescent(self)
        with self.log.open("rb") as reader:
            reader.seek(offset)
            log = reader.read().decode(errors="replace")
        private = [self.marker, self.run.consumer_key, self.supply, *getattr(self, "keys", ())]
        private.extend(key for _, _, key in self.providers.values())
        check(all(s not in log for s in private), "Log disclosure")
        if access_offset is not None:
            with self.access.open("rb") as reader:
                reader.seek(access_offset)
                self.probes = reader.read().decode("ascii")
        return rows, origins, log, measured_start, end

    def direct_pool(self):
        _, url, token = next(iter(self.providers.values()))
        self.direct = self.pool(url, token, None)


@contextmanager
def world(kit, output, topology, identity, default=False, diagnostics=False):
    with tempfile.TemporaryDirectory(prefix="xa-capacity-") as directory:
        with ExitStack() as stack:
            instance = World(
                stack, Path(directory), kit.runtime, kit, output, topology, diagnostics, default, identity
            )
            yield instance
            check(instance.qualified(), "Lost qualified connections")
            instance.monitor.validate()
        if instance.budget:
            from .mixed import verify_final_log
            verify_final_log(instance)
    identity["cleanup"] = True
