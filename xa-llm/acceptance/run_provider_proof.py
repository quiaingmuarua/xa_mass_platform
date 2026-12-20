"""Exercise scheduled Chat turns over HTTP/SSE with controlled or real Providers."""
from __future__ import annotations

import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager, ExitStack
from datetime import datetime
import hashlib
import json
import math
from pathlib import Path
import secrets
import subprocess
import sys
import tempfile
from threading import Barrier, Event
import time
import traceback
import urllib.error
import urllib.request
import uuid

from preview_runtime import preview
from adapter_relay import adapter_relay
from preview_runtime import independent_ports
from candidate_host import CandidateHost, worker_gateway, digest as file_digest
import anthropic
from sdk_evidence import client as sdk_client, measure
from redis_witness import RedisWitness, free_port, isolated_redis
from archives import runtime_inputs, verified_runtime
from standard_runtime import standard_runtime, other_business_worker

MODEL = "qwen3-0.6b"
LARGE_MODEL = "qwen3-1.7b"
PROVIDER_GAPS_MS = (0, 5500, 0, 6500, 0, 8000, 0, 11000)
MESSAGES = "/v1/messages"
HTTP = urllib.request.build_opener(urllib.request.ProxyHandler({}))
METRICS = (b"llamacpp:prompt_tokens_total", b"llamacpp:requests_processing", b"llamacpp:requests_deferred")
class ProofFailure(RuntimeError):
    """The reason may be included in the proof summary."""


def require(condition, reason):
    if not condition:
        raise ProofFailure(reason)


def docker(*args):
    return subprocess.check_output(["docker", *args], stderr=subprocess.PIPE, text=True, timeout=30).strip()


@contextmanager
def provider(image, *, slots=1, max_tokens=32):
    image_id = docker("image", "inspect", "--format", "{{.Id}}", image)
    address = f"127.0.0.1:{free_port()}"
    container = docker("create", "--publish", address + ":8080",
                       "-e", "LLAMA_ARG_CTX_SIZE=2048", "-e", f"LLAMA_ARG_N_PARALLEL={slots}",
                       "-e", "LLAMA_ARG_THREADS=2", "-e", f"LLAMA_ARG_N_PREDICT={max_tokens}", image_id)
    try:
        docker("start", container)
        require(docker("port", container, "8080/tcp") == address, "Provider must keep its assigned loopback address")
        yield "http://" + address, image_id, container
    finally:
        docker("rm", "--force", container)


def await_ready(base):
    deadline = time.monotonic() + 60
    while time.monotonic() < deadline:
        try:
            with HTTP.open(base + "/health", timeout=1) as response:
                if json.load(response).get("status") == "ok":
                    return
        except urllib.error.HTTPError as err:
            err.close()
            if err.code != 503:
                raise
        except OSError:
            pass
        time.sleep(.1)
    raise ProofFailure("Provider did not become ready")


def parse_metrics(lines):
    values = {}
    for line in lines:
        fields = line.split()
        if len(fields) >= 2 and fields[0] in METRICS:
            values[fields[0]] = float(fields[1])
    require(all(key in values and math.isfinite(values[key]) and values[key] >= 0 for key in METRICS),
            "Provider metrics are missing or invalid")
    return tuple(int(values[key]) for key in METRICS)


def provider_metrics(base):
    with HTTP.open(base + "/metrics", timeout=2) as response:
        return parse_metrics(response)


def await_idle(base):
    deadline = time.monotonic() + 10
    while time.monotonic() < deadline:
        tokens, active, queued = provider_metrics(base)
        if active == queued == 0:
            return tokens
        time.sleep(.1)
    raise ProofFailure("Provider did not return to idle")


def direct_probe(base, model, key):
    with anthropic.Anthropic(base_url=base, api_key=key, max_retries=0, timeout=45) as sdk:
        first = sdk.messages.create(model=model, messages=[user_message("请只回答蓝色")], max_tokens=16)
        require(first.content and first.model == model and first.stop_reason, "Invalid Messages JSON")
        history = [user_message("请只回答蓝色"), dict(role="assistant", content=first.content),
                   user_message("刚才是什么颜色？")]
        with sdk.messages.stream(model=model, messages=history, max_tokens=16) as stream:
            chunks = [t for t in stream.text_stream if t]
            final = stream.get_final_message()
            require(chunks and final.model == model and final.stop_reason, "Missing native Messages stream")
            return len(chunks)


def rejected(status, operation):
    try:
        operation()
    except anthropic.APIStatusError as failure:
        require(failure.status_code == status and not failure.response.headers.get("x-xa-message-id"),
                "Unexpected consumer admission status")
        return failure.status_code
    raise ProofFailure("Unauthorized operation succeeded")


def issue_key(module, run, witness, user, *, rotated=False):
    key = module.http(run.url, f"/api/v1/users/{user}/access-key", method="POST")["accessKey"]
    witness.add_credentials({user + ("Rotated" if rotated else ""): key})
    return key


def create_user(module, run, witness, user, *, supply=False, projects=()):
    module.http(run.url, "/api/v1/users", {"userId": user, "displayName": "llm-" + user, "role": "operator",
                "projectIds": list(projects), "workerProvider": supply})
    return issue_key(module, run, witness, user)


def catalog(run):
    if hasattr(run, "management"):
        return run.management.http(run.url, "/api/v1/llm/catalog", key=run.consumer_key)
    with HTTP.open(urllib.request.Request(run.url + "/api/v1/llm/catalog",
            headers={"Authorization": "Bearer " + run.consumer_key}), timeout=10) as response:
        return json.load(response)


def denied_inference(run, key, status):
    with sdk_client(run.url, key) as sdk:
        return rejected(status, lambda: sdk.messages.create(model=MODEL, max_tokens=1, messages=[user_message("denied")]))


def prepare_consumers(module, run, witness, *, check_grants=False):
    key = create_user(module, run, witness, "consumer", projects=["chat"])
    run.consumer_key = key
    if check_grants:
        run.consumer_admission = {
            "invalidKey": denied_inference(run, "invalid-" + secrets.token_hex(16), 401),
            "missingProject": denied_inference(run, create_user(module, run, witness, "denied"), 403),
            "role": "operator",
        }
    return key


def prepare_supplier(module, run, monitor):
    key = create_user(module, run, monitor, "provider", supply=True)
    denied_inference(run, key, 403)
    return key


def provider_idle_gaps(result, roots, model, worker_ids, marker, invoke, gaps=PROVIDER_GAPS_MS):
    """Observe one independent inference per gap. No model calls during the idle interval."""
    result["stage"] = "provider-idle-gaps"
    samples = []
    result.setdefault("providerIdleGaps", {})[model] = samples
    before = {name: await_idle(base) for name, base in roots.items()}
    for gap in gaps:
        sample = {"plannedGapMillis": gap}
        samples.append(sample)
        prompt = f"{uuid.uuid4().hex[:12]} {marker} 请只回答一个字：好。"
        started = time.monotonic()
        if gap:
            time.sleep(gap / 1000)
        sample["actualGapMillis"] = round((time.monotonic() - started) * 1000)
        sample.update(invoke(prompt))
        after = {name: await_idle(base) for name, base in roots.items()}
        sample["providerPromptTokens"] = after[model] - before[model]
        require(sample.get("workerId") in worker_ids,
                "Idle-gap turn lacks a model-qualified Worker binding")
        require(all(after[name] == before[name] for name in roots if name != model),
                "Idle-gap turn reached the other Provider")
        require(sample.get("reason") in (None, "deadline"), "Provider failure after idle")
        require(sample["providerPromptTokens"] > 0, "No real Provider work after idle")
        before = after


def run_proof(args, result):
    marker = "chat-proof-" + secrets.token_hex(16)
    key = "chat-provider-" + secrets.token_hex(16)
    with tempfile.TemporaryDirectory(prefix="xa-chat-provider-") as directory:
        work = Path(directory)
        with provider(args.provider_image) as (base, image_id, _):
            result.update(imageId=image_id, stage="provider-ready", authenticationMode="local")
            await_ready(base)
            result["stage"] = "provider-stream"
            result["providerChunks"] = direct_probe(base, MODEL, key)
            baseline = await_idle(base)

            config = work / "upstream.json"
            config.write_text(json.dumps({"endpoint": base + MESSAGES, "model": MODEL, "apiKey": key}),
                              encoding="utf-8")
            result["stage"] = "preview-start"
            with isolated_redis(work, args.redis_image) as (client, url):
                with RedisWitness(client, {"input": marker, "credential": key}, result["redis"]) as witness:
                    with preview(args.root.resolve(), work, url, upstream_config=config, client_proof=True) as (module, run):
                        worker_ids = set(run.chat_workers.values())
                        require(len(worker_ids) == 2 and "chat-upstream" not in run.processes,
                                "Preview did not start two Workers on the external Provider")
                        result["stage"] = "chat-turn"
                        consumer = prepare_consumers(module, run, witness)
                        declaration = module.http(run.url, "/api/v1/llm/configuration")
                        require(declaration["poolName"] == "chat-model-target"
                                and declaration["models"] == [dict(modelId=MODEL, queryFunction="worker.chat.model",
                                                               target={"model": [MODEL]}, allowed=True, restricted=False, codingOnly=False)]
                                and declaration["candidateCount"] == 32
                                and declaration["maxActiveSessions"] == 64
                                and catalog(run)["defaultModel"] == MODEL, "Unexpected single-model configuration")
                        def invoke(prompt):
                            with sdk_client(run.url, consumer) as sdk:
                                return measure(sdk, MODEL, [user_message(prompt)], worker_ids, failures=("deadline",))

                        result["chat"] = invoke(f"请用一句中文欢迎我。编号 {marker}。")
                        result["serverSha256"] = run.artifacts["server"]["sha256"]
                        prompt_tokens = await_idle(base) - baseline
                        require(prompt_tokens > 0, "No real Provider work was observed for the Chat turn")
                        require(result["chat"].get("workerId") in worker_ids,
                                "Real inference lacks its verified Worker binding")
                        result["chat"]["providerPromptTokens"] = prompt_tokens
                        result["hostJarSha256"] = run.artifacts["chatWorkerJar"]["sha256"]
                        provider_idle_gaps(result, {MODEL: base}, MODEL, worker_ids, marker, invoke, (6500,))
                        result["stage"] = "cleanup"
                require(client.dbsize() == 0, "Private Redis retained keys after Preview cleanup")
    result.update(stage="complete", passed=True)


def user_message(text):
    return {"role": "user", "content": text}


class ReferenceChat:
    def __init__(self, module, run):
        self.module, self.run = module, run
        self.recovery = None
        workers = run.chat_workers
        require(set(workers) == {"alpha", "beta", "gamma"} and len(set(workers.values())) == 3,
                "Expected three distinct reference Worker identities")
        self.worker_ids = {MODEL: {workers["alpha"], workers["beta"]}, LARGE_MODEL: {workers["gamma"]}}

    def await_properties(self):
        expected = {worker: model for model, ids in self.worker_ids.items() for worker in ids}
        route = "/api/v1/runtime-view/worker-groups/chat-workers/workers:preview"
        deadline = time.monotonic() + 15
        while time.monotonic() < deadline:
            rows = self.module.http(self.run.url, route, 16)["workers"]
            observed = {row["workerId"]: json.loads(row["workerProperties"].get("chat.models", "[]"))
                        for row in rows if row["workerId"] in expected}
            if observed == {w: [model] for w, model in expected.items()}:
                return expected
            time.sleep(.05)
        raise ProofFailure("Matching did not observe the declared properties of all three Workers")

    def candidates(self, model):
        route = "/api/v1/runtime-view/worker-groups/chat-workers/pools:observe"
        pool = self.module.http(self.run.url, route, {"poolName": "chat-model-target", "sampleLimit": 16})
        epoch = getattr(self.run, "chat_pool_epoch", None)
        matching = {b["bucketKey"] for b in pool["buckets"] if model in json.loads(b["dimensions"]["model"])}
        return {r["workerId"] for r in pool["samples"]
                if r["ready"] and not r["expiredPending"] and r["bucketKey"] in matching
                and (epoch is None or datetime.fromisoformat(r["admittedAt"]) >= datetime.fromisoformat(epoch))}

    def turn(self, model, messages, *, failures=("deadline",), on_headers=None, **options):
        def observed(row):
            if self.recovery and row["workerId"]:
                origin, times = self.recovery
                times.setdefault("firstResponseMillis", round((time.monotonic() - origin) * 1000))
            if on_headers:
                on_headers(row)
        with sdk_client(self.run.url, self.run.consumer_key) as sdk:
            return measure(sdk, model, messages, self.worker_ids.get(model, set()),
                           failures=failures, on_headers=observed, **options)

    @contextmanager
    def pause(self, worker):
        path = "/api/v1/worker-groups/chat-workers/workers/" + worker
        self.module.http(self.run.url, path + ":pause-scheduling", {})
        try:
            yield
        finally:
            self.module.http(self.run.url, path + ":resume-scheduling", {})


def prompt_hash(text):
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


class ControlledProvider:
    def __init__(self, work, process):
        self.work = work
        self.process = process

    def stop(self):
        if self.process.poll() is None:
            self.process.terminate()
        self.process.wait(timeout=8)

    def plan(self, prompt, **settings):
        (self.work / (prompt_hash(prompt) + ".json")).write_text(json.dumps(settings), encoding="utf-8")

    def receipt(self, prompt):
        path = self.work / (prompt_hash(prompt) + ".receipt.json")
        return json.loads(path.read_text(encoding="utf-8")) if path.exists() else {}

    def await_state(self, prompt, state):
        deadline = time.monotonic() + 8
        while time.monotonic() < deadline:
            receipt = self.receipt(prompt)
            if receipt.get("state") == state:
                return receipt
            time.sleep(.01)
        raise ProofFailure("Controlled Provider did not observe " + state)

    def release(self, prompt):
        (self.work / (prompt_hash(prompt) + ".release")).touch()


@contextmanager
def controlled_provider(root, work, model, key):
    work.mkdir()
    config, ready = work / "upstream.json", work / "ready.json"
    settings = {"model": model, "keys": {model: key}, "probe": str(work)}
    config.write_text(json.dumps(settings), encoding="utf-8")
    product = root / "build/preview" if (root / "build.gradle").is_file() else root
    process = subprocess.Popen([sys.executable, str(product / "chat_upstream.py"), str(config), str(ready)],
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    control = ControlledProvider(work, process)
    try:
        deadline = time.monotonic() + 10
        while not ready.is_file():
            require(process.poll() is None and time.monotonic() < deadline, "Controlled Provider did not start")
            time.sleep(.05)
        port = json.loads(ready.read_text(encoding="utf-8"))["port"]
        yield f"http://127.0.0.1:{port}", control
    finally:
        control.stop()


@contextmanager
def deployed_application(args, work, markers, result, runtime):
    with standard_runtime(args, work, markers, result, runtime,
                          built_in=getattr(args, "built_in", None)) as (api, run, witness, gate, basic):
        consumer = prepare_consumers(api, run, witness, check_grants=True)
        run.check_access(consumer, result)
        run.consumer_key = consumer
        supplier = prepare_supplier(api, run, witness)
        if run.provider_affinity and getattr(args, "long_context", False):
            run.peer_key = create_user(api, run, witness, "peer1", projects=["chat"])
        result["authenticationMode"] = "provider"
        yield api, run, gate, supplier, basic
        run.check_businesses()
        result["stage"] = "cleanup"


@contextmanager
def standard_host(args, work, roots, keys, marker, result, runtime):
    markers = {"input": marker, "credential0": keys[MODEL], "credential1": keys[LARGE_MODEL]}
    if args.messages_fixture:
        result["groupLeaseMillis"] = 60000
        markers["messagesCredential"] = secrets.token_hex(28)
    with deployed_application(args, work, markers, result, runtime) as (api, run, gate, supplier, basic), ExitStack() as stack:
        result["stage"] = "standalone-host"
        host = CandidateHost(work, args.candidate_host, gate, supplier, roots, keys, api, run)
        result["hostJarSha256"] = file_digest(host.jar)
        result["schedulingAfterConnect"] = [host.scheduling]
        if args.messages_fixture:
            from messages_proof import FIXTURE_MODEL as remote_model, upstream, exercise
            token = markers["messagesCredential"]
            endpoint, fixture = stack.enter_context(upstream(gate, token, marker))
            (host.dir / "upstream.key").write_text(token)
            host.config["providers"]["messages"] = dict(endpoint=endpoint, models=[remote_model],
                    maxParallel=1, apiKeyFile="upstream.key", authentication="bearer")
            host.aliases = dict(host.aliases, messages=("remote",))
        stack.callback(host.stop)
        if args.reference_fixture:
            stack.enter_context(other_business_worker(host, gate, basic))
        host.start_host(preserve=False)
        ids = host.connected()
        chat = ReferenceChat(api, run)
        chat.host = host
        result["modelByWorkerId"] = chat.await_properties()
        if args.reference_fixture:
            result["stage"] = "independent-restart"
            host.stop_and_observe(ids)
            run.check_businesses()
            require(catalog(run)["enabled"], "Host stop disabled the application")
            result["originalWorkerIds"] = ids
            times = result["recovery"] = {}
            start = time.monotonic()

            def observe_recovery():
                times["connectedMillis"] = round((time.monotonic() - start) * 1000)
                require(chat.await_properties() == result["modelByWorkerId"], "Restart changed model properties")
                times["propertiesMillis"] = round((time.monotonic() - start) * 1000)

            host.start_host(preserve=False)
            require(host.connected(on_connected=observe_recovery) == ids, "Restart changed identities")
            chat.recovery = (start, times)
        if args.messages_fixture:
            result["stage"] = "mixed-host"
            def verified_remote():
                row = next(r for r in json.loads(host.status.read_text())["replicas"] if r["provider"] == "messages")
                wid = row.get("workerId")
                return (wid and wid not in ids.values() and row["state"] == "socket_open"
                        and run.network_connected([wid]) and any(r["workerId"] == wid and
                        json.loads(r["workerProperties"].get("chat.models", "[]")) == [remote_model]
                        for r in run.workers("chat-workers")))
            host.wait(verified_remote, "mixed Host remote replica")
            remote_id = next(r["workerId"] for r in json.loads(host.status.read_text())["replicas"]
                             if r["provider"] == "messages")
            result["messages"] = {"stage": "registration", "live": False, "sameJvm": True}
            exercise(work, run, gate, remote_id, marker, fixture, result["messages"])
        yield chat
        if args.messages_fixture:
            require(verified_remote(), "Mixed Host lost its remote route")
            for path in (host.log, work / "server.log"):
                require(token not in path.read_text() and run.consumer_key not in path.read_text(), "Credential in logs")
        if args.reference_fixture:
            executed = {item["workerId"] for item in result["matching"].values() if isinstance(item, dict)}
            require(executed == set(ids.values()), "Wrong Worker cohort after restart")
            result["otherGroupIsolated"] = True


@contextmanager
def reference_preview(args, work, roots, keys, marker, result, *, witness_name="redis", basic_controls=None,
                      reconnect_controls=None):
    work.mkdir(exist_ok=True)
    config = work / "reference.json"
    config.write_text(json.dumps({model: {"endpoint": base + MESSAGES, "model": model, "apiKey": keys[model]}
                                  for model, base in roots.items()}), encoding="utf-8")
    result["stage"] = "preview-start"
    with isolated_redis(work, args.redis_image) as (client, url):
        markers = {"input": marker, "credential0": keys[MODEL], "credential1": keys[LARGE_MODEL]}
        basic = ("chat-proof", secrets.token_hex(24)) if basic_controls is not None else None
        if basic:
            markers["gatewayCredential"] = basic[1]
        witness = result.setdefault(witness_name, {})
        with RedisWitness(client, markers, witness) as monitor:
            with ExitStack() as processes:
                ports = independent_ports() if args.candidate_host else None
                relay = None
                if reconnect_controls:
                    relay = processes.enter_context(adapter_relay(ports[1]))
                    ports = (ports[0], relay.server_address[1])
                gateway = processes.enter_context(worker_gateway(work, ports, args.gateway_fixture,
                                                  basic=basic)) if args.candidate_host else None
                module, run = processes.enter_context(preview(args.root.resolve(), work, url,
                    reference_config=None if gateway else config, gateway=gateway, client_proof=True,
                    adapter_port=relay.adapter if relay else None))
                consumer_key = prepare_consumers(module, run, monitor,
                                                 check_grants=args.reference_fixture and witness_name == "redis")
                result["authenticationMode"] = "local"
                if gateway:
                    require(set(run.processes) == {"server"} and not run.chat_workers,
                            "Candidate Runtime must have no managed Workers")
                    credential = basic or prepare_supplier(module, run, monitor)
                    candidate = CandidateHost(work, args.candidate_host, gateway, credential, roots, keys, module, run)
                    processes.callback(candidate.stop)
                    result["authenticationMode"] = candidate.mode
                    result["hostJarSha256"] = file_digest(candidate.jar)
                    result.setdefault("schedulingAfterConnect", []).append(candidate.scheduling)
                    if basic_controls is not None:
                        candidate_lifecycle(candidate, basic_controls, marker, result)
                        result["legacyAuthenticationMode"] = candidate.mode
                    else:
                        if relay:
                            held = reconnect_controls[MODEL].work / "hold-health"
                            held.touch()
                            try:
                                candidate.start_host(preserve=False)
                                candidate.connected(("gamma",))
                                relay.select_only()
                            finally:
                                held.unlink(missing_ok=True)
                        else:
                            candidate.start_host(preserve=False)
                        candidate.connected()
                result.update(serverSha256=run.artifacts["server"]["sha256"],
                              frontendSha256=run.artifacts["frontendSha256"], stage="worker-properties")
                chat = ReferenceChat(module, run)
                chat.host = candidate if gateway else None
                chat.relay = relay
                if gateway and not basic:
                    chat.provider_access = (gateway, monitor, consumer_key, credential)
                result["modelByWorkerId"] = chat.await_properties()
                listing = catalog(run)
                require(listing["enabled"] and listing["models"] == [MODEL, LARGE_MODEL] and listing["defaultModel"] == MODEL,
                        "Preview did not expose the reference model catalog")
                yield chat
                result["stage"] = "cleanup"
        require(client.dbsize() == 0, "Private Redis retained keys after Preview cleanup")


def recovery_turn(chat, control, model, allowed, marker, observations):
    # A parked RPC Task can need a new admission to wake refill. Keep each fresh
    # turn and its actual terminal; never replay a stream or waive a missing expected execution.
    deadline = time.monotonic() + 90
    while time.monotonic() < deadline:
        available = allowed & chat.candidates(model)
        prompt = marker + " " + uuid.uuid4().hex
        turn = chat.turn(model, [user_message(prompt)], failures=() if available else ("execution", "deadline"))
        observations.append(dict(turn, readyCandidates=len(available)))
        if turn["outcome"] == "complete":
            requests = control.await_state(prompt, "completed")["requests"]
            require(turn["workerId"] in allowed and requests == 1,
                    "Recovery execution lacks its single expected upstream request or correct Worker")
            turn["providerRequests"] = requests
            return turn
        require(not turn.get("workerId") and turn["chunks"] == 0 and not control.receipt(prompt),
                "An in-flight recovery execution ended unexpectedly")
        time.sleep(.1)
    raise ProofFailure("No completed execution after Worker recovery")


def exercise_replicas(chat, controls, marker, evidence):
    small = recovery_turn(chat, controls[MODEL], MODEL, chat.worker_ids[MODEL], marker + " small", evidence)
    with chat.pause(small["workerId"]):
        other = recovery_turn(chat, controls[MODEL], MODEL, chat.worker_ids[MODEL] - {small["workerId"]},
                              marker + " other", evidence)
    large = recovery_turn(chat, controls[LARGE_MODEL], LARGE_MODEL, chat.worker_ids[LARGE_MODEL], marker + " large", evidence)
    require(len({small["workerId"], other["workerId"], large["workerId"]}) == 3, "One replica did not resume execution")
    return [small, other, large]


def candidate_lifecycle(host, controls, marker, result):
    run, module = host.run, host.module
    result["stage"] = "legacy-registration"
    old = host.legacy()
    # Exercise the real legacy route. A running Channel supplies the serviceability
    # root when a returning Worker reports new source properties.
    legacy = ReferenceChat(module, run)
    legacy.await_properties()
    prompt = marker + " legacy ready"
    result["legacyReady"] = legacy.turn(LARGE_MODEL, [user_message(prompt)], failures=())
    require(result["legacyReady"]["workerId"] == old["gamma"] and
            controls[LARGE_MODEL].await_state(prompt, "completed")["requests"] == 1,
            "Missing single verified legacy execution")
    host.stop_and_observe(old)
    result["stage"] = "independent-readiness"
    held = controls[MODEL].work / "hold-health"
    held.touch()
    try:
        host.start_host(preserve=True)
        host.connected(("gamma",))

        def reported():
            rows = module.http(run.url, "/api/v1/runtime-view/worker-groups/chat-workers/workers:preview", 16)["workers"]
            return any(row["workerId"] == old["gamma"] and
                       row["workerProperties"].get("llm.hostKey") == host.config["hostKey"] and
                       row["workerProperties"].get("llm.providerId") == "provider-b" and
                       row["workerProperties"].get("llm.replica") == "1" for row in rows)

        host.wait(reported, "migrated gamma source declaration")
        require(all(not run.network_connected([old[name]]) for name in ("alpha", "beta")),
                "A replica registered before its Provider was ready")
        result["independentReady"] = ReferenceChat(module, run).turn(LARGE_MODEL, [user_message(marker + " B ready")], failures=())
    finally:
        held.unlink(missing_ok=True)
    require(host.connected() == old, "Preview registration keys did not preserve all old Worker IDs")
    result["stage"] = "host-restart"
    host.stop_and_observe(old)
    host.start_host(preserve=True)
    require(host.connected() == old, "Deleting the status file changed a Worker ID")
    chat = ReferenceChat(module, run)
    chat.await_properties()
    observations = result["recoveryTurns"] = []
    result["restartedReplicas"] = exercise_replicas(chat, controls, marker + " restarted", observations)


def restart_provider(chat, ids):
    chat.host.start_host(preserve=False)
    require(chat.host.connected() == ids, "Provider restart changed registered Worker IDs")
    chat.await_properties()
    return {"originalWorkerIds": ids}


def provider_lifecycle(chat, controls, marker, result):
    """Probe only the throwaway users and loopback TLS gateway owned by this proof."""
    host, module, run = chat.host, chat.module, chat.run
    gateway, monitor, consumer, original = chat.provider_access
    ids = dict(run.chat_workers)
    registration = host.config["hostKey"] + "/provider-a/1"

    def prepare(key, expected, client_key=registration):
        body = json.dumps({"transportType": "WEBSOCKET", "workerProperties": {
            "clientWorkerKey": client_key, "label": client_key, "chat.models": json.dumps([MODEL])}})
        status, raw, _ = gateway.request("127.0.0.1", "POST", "/api/v1/worker-groups/chat-workers/workers:prepare",
                                         key, headers={"Content-Type": "application/json"}, body=body)
        require(status == expected, f"Unexpected Provider Prepare status {status} (expected {expected})")
        if expected == 200:
            admission = json.loads(raw)
            require(admission["status"] == "prepared" and admission["endpointUri"] == gateway.websocket_url,
                    "Unexpected Provider endpoint")
            return admission["workerId"]

    def deny(key, expected):
        prepare(key, expected)
        status, channel = gateway.websocket(key)
        if channel:
            channel.close()
        require(status == expected, f"Unexpected Provider WSS status {status} (expected {expected})")

    result["stage"] = "provider-admission"
    host.stop_and_observe(ids)
    deny(consumer, 403)
    deny("xak_" + secrets.token_urlsafe(32), 401)
    require(prepare(original, 200) == ids["alpha"], "Provider registration did not resolve the Host Worker")
    require(prepare(original, 200, "another-host/provider-a/1") not in ids.values(),
            "Distinct Host registration reused a Worker")
    peer = create_user(module, run, monitor, "supply2", supply=True)
    require(prepare(peer, 200) not in ids.values(), "Provider user namespace did not isolate registration")
    probe = Path(__file__).with_name("ProviderOwnerCheck.java").resolve()
    denied = subprocess.run([*host.java, "-cp", str(host.jar), str(probe), gateway.worker_url, gateway.websocket_url,
                             ids["alpha"]], input=peer, text=True, cwd=host.dir, capture_output=True, timeout=35)
    require(denied.returncode == 0 and not run.network_connected([ids["alpha"]]),
            "Foreign Provider identity was not rejected on WSS")
    module.http(run.url, "/api/v1/users/supply2/access-key", method="DELETE")
    deny(peer, 401)
    proof = result["providerAccess"] = {"consumerRejected": True, "supplyOnly": True, "ownerIsolated": True,
                                        "revokedRejected": True}
    result["stage"] = "provider-key-rotation"
    replacement = issue_key(module, run, monitor, "provider", rotated=True)
    require(replacement != original, "Provider key did not rotate")
    deny(original, 401)
    host.write_key(replacement)
    rotation = proof["afterRotation"] = restart_provider(chat, ids)
    history = rotation["turns"] = []
    completed = exercise_replicas(chat, controls, marker + " provider rotation", history)
    rotation["workerIds"] = [t["workerId"] for t in completed]
    for key in (consumer, original, peer, replacement):
        require(key not in host.log.read_text(errors="replace") and key not in host.status.read_text()
                and key not in json.dumps(result), "Private access key appeared in Host diagnostics")


def gateway_prepares(chat):
    gateway, *_ = chat.provider_access
    access = Path(gateway.config.state_directory) / "access.log"
    lines = access.read_bytes().splitlines()
    route = b" POST /api/v1/worker-groups/chat-workers/workers:prepare"
    require(not any(route + b" " in line for line in lines), "Unexpected per-replica Prepare")
    return sum(route + b"-batch " in line for line in lines)


def route_lost(chat, worker_id):
    rows = json.loads(chat.host.status.read_text())["replicas"]
    return any(r["workerId"] == worker_id and r["state"] == "disconnected" for r in rows) \
        and not chat.run.network_connected([worker_id])


def check_silent_loss(observation):
    """A timeout in the relay, an explicit shutdown or an Adapter close cannot prove detection."""
    require(observation.get("firstEndFrom") == "gateway" and observation["firstEnd"] in ("eof", "read-error"),
            "The gateway side did not end the original tunnel")
    received, dropped = observation["receivedBytes"], observation["droppedBytes"]
    require(received["upstream"] > 0, "No Worker traffic during silent loss")
    if observation["mode"] == "drop-downstream":
        require(dropped["upstream"] == 0 and dropped["downstream"] == received["downstream"] > 0,
                "No isolated downstream loss observed")
    else:
        # No Pong is expected if the Ping itself was swallowed.
        require(observation["mode"] == "blackhole" and dropped == received,
                "The original tunnel forwarded traffic during the blackhole")


def connection_liveness(chat, controls, marker, mode, evidence, order=()):
    host, run, relay = chat.host, chat.run, chat.relay
    child, = host.processes
    original = dict(run.chat_workers)
    before = gateway_prepares(chat)
    require(before == 2 and relay.connections == 3, "Expected two Provider batches and three physical routes")
    evidence.update(originalWorkerIds=original, preparesBefore=before, connectionsBefore=relay.connections)
    started = relay.observe(mode)

    def elapsed():
        return round(1000 * (time.monotonic() - started))

    def turn(model, together=None, ordinal=0):
        prompt = f"{marker} {mode} {ordinal} {model}"
        if together is not None:
            together.wait(timeout=5)
        outcome = chat.turn(model, [user_message(prompt)])
        control = controls[model]
        requests = (control.await_state(prompt, "completed")["requests"] if outcome["outcome"] == "complete"
                    else control.receipt(prompt).get("requests", 0))
        return dict(outcome, model=model, providerRequests=requests, observedAtMillis=elapsed())

    try:
        if mode == "idle":
            # No Chat, management or readiness traffic during this window.
            require(not relay.ended.wait(65), "Healthy idle tunnel disconnected")
            evidence["idleMillis"] = elapsed()
            evidence["relay"] = relay.evidence()
            require(min(evidence["relay"]["receivedBytes"].values()) > 0,
                    "No bidirectional traffic on the idle route")
            require(relay.connections == 3 and run.network_connected(list(original.values())),
                    "A healthy connection was replaced during idle")
            if order:
                evidence["submission"] = "serial"
                evidence["turns"] = {}
                for i, model in enumerate(order, 1):
                    evidence["turns"][str(i)] = turn(model, ordinal=i)
            else:
                evidence["submission"] = "parallel-first-turns"
                together = Barrier(2)
                with ThreadPoolExecutor(max_workers=2) as pool:
                    pending = {model: pool.submit(turn, model, together) for model in (MODEL, LARGE_MODEL)}
                    evidence["turns"] = {model: future.result() for model, future in pending.items()}
            require(all(t["outcome"] == "complete" and t["providerRequests"] == 1
                        for t in evidence["turns"].values()), "Each post-idle turn must complete once")
        else:
            # Never submit a request to the affected Worker to trigger detection.
            evidence["peer"] = turn(MODEL)
            require(evidence["peer"]["outcome"] == "complete" and evidence["peer"]["providerRequests"] == 1,
                    "The unaffected model must complete once during silent loss")
            require(not relay.ended.is_set(), "Peer execution did not overlap the fault window")
            require(relay.ended.wait(max(0, 60 - (time.monotonic() - started))),
                    "Silent connection remained open for 60 seconds")
            check_silent_loss(relay.evidence())
            run.wait_for(lambda: route_lost(chat, original["gamma"]), max(0, 60 - (time.monotonic() - started)),
                         "SDK disconnect and loss of original verified route")
            evidence["lossObservedMillis"] = elapsed()
            require(evidence["lossObservedMillis"] <= 60_000, "Silent disconnect exceeded detection budget")
            run.chat_pool_epoch = chat.module.http(run.url, "/api/v1/runtime-view/worker-groups/chat-workers/pools:observe",
                                                   {"poolName": "chat-model-target"})["observedAt"]
            resumed = time.monotonic()
            evidence["resumeMillis"] = elapsed()
            relay.resume.set()

            def verified():
                evidence["verifiedMillis"] = elapsed()
                require(time.monotonic() - resumed <= 30, "Replacement route verification exceeded 30 seconds")

            require(host.connected(on_connected=verified) == original, "Recovery changed registered Worker IDs")
            require(chat.await_properties() == evidence["modelByWorkerId"], "Recovery changed model attributes")
            evidence["propertiesObservedMillis"] = elapsed()
            evidence["recovered"] = recovery_turn(chat, controls[LARGE_MODEL], LARGE_MODEL, {original["gamma"]},
                                                   marker + " " + mode, evidence.setdefault("recoveryTurns", []))
            evidence["completedMillis"] = elapsed()
            require(evidence["completedMillis"] - evidence["verifiedMillis"] <= 90_000,
                    "No successful new execution within the recovery budget")
    finally:
        relay.resume.set()
        evidence.setdefault("relay", relay.evidence())

    after = gateway_prepares(chat)
    evidence.update(preparesAfter=after, connectionsAfter=relay.connections,
                    sameProcess=host.processes == [child] and child.poll() is None)
    require(evidence["sameProcess"] and after == before, "Host restarted or submitted another Prepare")
    require(relay.connections == (3 if mode == "idle" else 4) and relay.original_peers_intact(),
            "Unexpected physical connection churn")
    require(run.network_connected(list(original.values())), "Missing verified Worker after liveness case")
    evidence["finalWorkerIds"] = dict(run.chat_workers)


def liveness_cases(args, work, roots, keys, controls, marker, result):
    identity = json.loads((args.candidate_host / "manifest.json").read_text(encoding="utf-8"))
    summary = result["connectionLiveness"] = {"pingIntervalMillis": 20_000}
    # Locally built Hosts can have an independent SDK receipt and no Preview producer.
    for key in ("previewSha256", "gitCommit", "producerAttempt", "sdkArchiveSha256", "sdkProducerAttempt"):
        if key in identity:
            summary[key] = identity[key]
    for case, mode, order in (("healthyIdleConcurrent", "idle", ()),
                              ("healthyIdleSmallFirst", "idle", (MODEL, LARGE_MODEL) * 2),
                              ("healthyIdleLargeFirst", "idle", (LARGE_MODEL, MODEL) * 2),
                              ("downstreamLoss", "drop-downstream", ()),
                              ("bidirectionalLoss", "blackhole", ())):
        result["stage"] = "liveness-" + case
        row = summary[case] = {"cleanup": False}
        with reference_preview(args, work / case, roots, keys, marker, row, reconnect_controls=controls) as chat:
            require(row["hostJarSha256"] == result["hostJarSha256"] and row["serverSha256"] == result["serverSha256"],
                    "Liveness fixture changed the candidate")
            connection_liveness(chat, controls, marker + " " + case, mode, row, order)
        row.update(stage="complete", cleanup=True)


def transparent_reconnect(chat, controls, marker, result):
    """Cut one physical route without touching the process, identity or Runtime connection control."""
    host, run, relay = chat.host, chat.run, chat.relay
    result["stage"] = "transparent-reconnect"
    evidence = result["transparentReconnect"] = {}
    current = dict(run.chat_workers)
    child, = host.processes
    require(gateway_prepares(chat) == 2, "Expected one Prepare batch per Provider")
    large, small = controls[LARGE_MODEL], controls[MODEL]
    prompt, peer = marker + " cut", marker + " peer"
    large.plan(prompt, holdAfterFirst=True)
    small.plan(peer, holdAfterFirst=True)
    visible, unaffected = Event(), Event()
    with ThreadPoolExecutor(max_workers=2) as pool:
        cut = pool.submit(chat.turn, LARGE_MODEL, [user_message(prompt)], first_data=visible,
                          failures=("worker-disconnected", "execution", "upstream_failed"))
        other = pool.submit(chat.turn, MODEL, [user_message(peer)], first_data=unaffected, failures=())
        try:
            require(visible.wait(3) and unaffected.wait(3) and not cut.done() and not other.done(),
                    "Expected two live streams with visible prefixes")
            relay.disconnect()
            large.await_state(prompt, "cancelled")
            require(small.receipt(peer)["state"] == "first", "Peer stopped with gamma")
            small.release(peer)
            evidence["peer"] = other.result()
            evidence["interrupted"] = interrupted = cut.result()
            require(interrupted["outcome"] == "incomplete" and interrupted["chunks"] > 0 and
                    interrupted["workerId"] == current["gamma"],
                    "The interrupted turn was not bound to gamma")
            run.wait_for(lambda: route_lost(chat, current["gamma"]), 5, "local disconnect and loss of the verified route")
            evidence["observedDisconnect"] = True
        finally:
            relay.resume.set()
            small.release(peer)
            large.release(prompt)
    run.chat_pool_epoch = chat.module.http(run.url, "/api/v1/runtime-view/worker-groups/chat-workers/pools:observe",
                                           {"poolName": "chat-model-target"})["observedAt"]
    require(host.connected() == current, "WebSocket recovery changed Worker identity")
    chat.await_properties()
    evidence["recovered"] = recovery_turn(chat, large, LARGE_MODEL, {current["gamma"]},
                                          marker + " new", evidence.setdefault("turns", []))
    require(host.processes == [child] and child.poll() is None, "Host process changed during reconnect")
    require(large.receipt(prompt)["requests"] == 1, "Interrupted model request was replayed")
    def settled():
        providers = json.loads(host.status.read_text())["providers"]
        for name, slots, completed, cancelled in (("provider-a", 2, 1, 0), ("provider-b", 1, 1, 1)):
            counts = providers[name]
            if not (counts["socketOpen"] == counts["maxParallel"] == slots
                    and counts["activeCalls"] == counts["failedCalls"] == counts["upstream429"] == 0
                    and counts["peakActiveCalls"] == 1 and counts["completedCalls"] == completed
                    and counts["cancelledCalls"] == cancelled and counts["startedCalls"] == completed + cancelled):
                return False
        evidence["providers"] = providers
        return True

    run.wait_for(settled, 5, "local call accounting after peer completion, cancellation and reuse")
    evidence.update(sameProcess=True, prepares=gateway_prepares(chat), connections=relay.connections, originalRequests=1)
    require(evidence["prepares"] == 2 and relay.connections == 4, "Expected one replacement without another Prepare")


def candidate_disconnect(chat, controls, marker, result):
    host, run, module = chat.host, chat.run, chat.module
    current = dict(run.chat_workers)
    result["stage"] = "replica-disconnect"
    prompt, peer = marker + " disconnected", marker + " uninterrupted"
    large, small = controls[LARGE_MODEL], controls[MODEL]
    large.plan(prompt, holdAfterFirst=True)
    small.plan(peer, holdAfterFirst=True)
    with ThreadPoolExecutor() as pool:
        turn = pool.submit(chat.turn, LARGE_MODEL, [user_message(prompt)], failures=("worker-disconnected", "execution", "upstream_failed"))
        unaffected = pool.submit(chat.turn, MODEL, [user_message(peer)], failures=())
        small.await_state(peer, "first")
        large.await_state(prompt, "first")
        path = "/api/v1/worker-groups/chat-workers/workers/" + current["gamma"] + "/connection-control"
        revision = module.http(run.url, path)["revision"]
        module.http(run.url, path, {"requestId": str(uuid.uuid4()), "expectedRevision": revision,
                    "cooldownUntilMillis": int(time.time() * 1000) + 4000, "reason": "reference proof"}, method="PUT")
        run.wait_for(lambda: not run.network_connected([current["gamma"]]), 5, "controlled replica disconnect")
        require(small.receipt(peer).get("state") == "first", "Disconnect disrupted the concurrent upstream")
        small.release(peer)
        result["unaffectedReplica"] = unaffected.result()
        result["disconnectedTurn"] = turn.result()
        require(result["disconnectedTurn"]["chunks"] > 0 and
                result["disconnectedTurn"]["workerId"] == current["gamma"],
                "Disconnect did not terminate the bound stream with a visible prefix")
    large.await_state(prompt, "cancelled")
    run.chat_pool_epoch = module.http(run.url, "/api/v1/runtime-view/worker-groups/chat-workers/pools:observe",
                                      {"poolName": "chat-model-target"})["observedAt"]
    require(host.connected() == current, "Re-Prepare after cooldown changed a Worker ID")
    result["reconnectedReplica"] = recovery_turn(chat, large, LARGE_MODEL, {current["gamma"]},
                                                 marker + " after disconnect", result["recoveryTurns"])
    require(large.receipt(prompt).get("requests") == 1, "Disconnected upstream request was replayed")


def fixture_contention(chat, small, large, marker, result):
    result["stage"] = "competing-turns-and-stop"
    held, other, waiting, independent = (marker + " " + label for label in ("held", "other", "waiting", "independent"))
    small.plan(other, holdAfterFirst=True, reply="正在生成。")
    small.plan(held, holdAfterFirst=True, continueWriting=True, reply="正在生成。")
    submitted, independent_data, visible, stop = Event(), Event(), Event(), Event()
    with ThreadPoolExecutor(max_workers=4) as pool:
        a = pool.submit(chat.turn, MODEL, [user_message(held)], failures=(), first_data=visible, stop=lambda: stop.wait(4))
        b = pool.submit(chat.turn, MODEL, [user_message(other)], failures=())
        try:
            small.await_state(held, "first")
            small.await_state(other, "first")
            require(visible.wait(3) and not a.done(), "No prefix while held")
            c = pool.submit(chat.turn, MODEL, [user_message(waiting)], submitted=submitted, failures=())
            require(submitted.wait(3), "No contending request")
            d = pool.submit(chat.turn, LARGE_MODEL, [user_message(independent)], first_data=independent_data, failures=())
            require(independent_data.wait(3) and not c.done() and not small.receipt(waiting)
                    and not large.receipt(waiting) and not a.done() and not b.done(),
                    "Waiting request escaped the saturated model")
            stop.set()
            stopped = a.result()
            small.await_state(held, "cancelled")
            require(stopped["outcome"] == "closed" and stopped["chunks"] > 0
                    and small.receipt(other)["state"] == "first", "Reader departure affected the peer")
            waiting_result = c.result()
            require(waiting_result["workerId"] == stopped["workerId"] and not large.receipt(waiting),
                    "Waiting request did not use released capacity")
        finally:
            stop.set()
            small.release(other)
            small.release(held)
        unaffected, separate = b.result(), d.result()
        require(small.receipt(other).get("state") == "completed", "Stop affected the other stream")
    result["contention"] = {"prefixBeforeStop": True, "waiting": waiting_result, "stopped": stopped, "unaffected": unaffected,
                            "independent": separate, "independentDataDuringContention": True}


def host_connections(chat):
    """Only the candidate process. Prepare may still have idle HTTPS connections at this origin."""
    if not chat.host:
        return None
    import psutil
    from urllib.parse import urlsplit
    origin = urlsplit(chat.host.config["runtimeApiBaseUrl"])
    process, = chat.host.processes
    ports = {c.laddr.port for c in psutil.Process(process.pid).net_connections(kind="tcp")
             if c.status == psutil.CONN_ESTABLISHED and c.raddr.port == origin.port}
    require(len(ports) >= 3, "Missing original Host connections")
    return process.pid, ports


def recovery_pair(chat, marker, case, row, *, control=None, roots=None):
    """One original call and one independent call on the sole eligible replica."""
    real = control is None
    gamma, = chat.worker_ids[LARGE_MODEL]
    row["workerId"] = gamma
    prompt = f"{marker} {case} 请逐行列举一百个城市。"
    following = f"{uuid.uuid4().hex[:12]} {marker} {case} 请只回答一个字：好。"
    if real:
        tokens = {m: await_idle(endpoint) for m, endpoint in roots.items()}
    else:
        small, large = control
        large.plan(prompt, reply=marker + " 原轮前缀", holdAfterFirst=case in ("stop", "disconnect"),
                   continueWriting=case in ("stop", "disconnect"), truncate=case == "truncated",
                   **({"error": marker} if case == "http503" else {}))
        large.plan(following, reply="新的执行。")

    start = time.monotonic()
    def elapsed():
        return round((time.monotonic() - start) * 1000)

    closing = case in ("stop", "disconnect")
    first = chat.turn(LARGE_MODEL, [user_message(prompt)], stop=(lambda: True) if closing else None,
                      max_tokens=256, failures=("deadline", "upstream_failed"))
    row.update(firstDataMillis=first["firstDataMillis"], terminal=first.get("reason", first["outcome"]))
    if closing:
        row["readerClosedMillis"] = first.get("closedMillis")
    require(first.get("workerId") == gamma, "Original request missed gamma")
    if real:
        row.update(original=first, stopOutcome=row["terminal"])
    else:
        expected = {"normal": "complete", "stop": "closed", "disconnect": "closed"}.get(case, "upstream_failed")
        require(first["httpStatus"] == (503 if case == "http503" else 200)
                and row["terminal"] == expected and bool(first["chunks"]) == (case != "http503"),
                "Unexpected controlled terminal or prefix")

    if real:
        after = await_idle(roots[LARGE_MODEL])
        row.update(providerIdleMillis=elapsed(), providerPromptTokens=after - tokens[LARGE_MODEL])
        require(row["providerPromptTokens"] > 0, "No real inference on the stop turn")
    def bound(response):
        if response["workerId"] == gamma:
            row["nextResponseMillis"] = elapsed()
    with ThreadPoolExecutor(max_workers=2) as pool:
        future = pool.submit(chat.turn, LARGE_MODEL, [user_message(following)], on_headers=bound,
                             failures=("deadline",) if real else ())
        if not real:
            state = {"normal": "completed", "http503": "error", "truncated": "truncated"}.get(case, "cancelled")
            receipt = large.await_state(prompt, state)
            row["originalRequests"] = receipt["requests"]
            if state == "cancelled":
                row["upstreamClosedMillis"] = elapsed()
            if case == "stop":
                row["peerTerminal"] = chat.turn(MODEL, [user_message(marker + " peer")], failures=())["outcome"]
        second = future.result()
    row["nextTerminal"] = second.get("reason", second["outcome"])
    row["sameWorker"] = second.get("workerId") == gamma
    require(row["sameWorker"] and "nextResponseMillis" in row, "Follow-up turn missed gamma")
    if real:
        row["next"] = second
        row["nextPromptTokens"] = await_idle(roots[LARGE_MODEL]) - after
        require(row["nextPromptTokens"] > 0 and await_idle(roots[MODEL]) == tokens[MODEL],
                "Missing or misrouted real inference after Stop")
    else:
        require(row["nextResponseMillis"] < 4000, "Single replica did not rebind within four seconds")
        fresh = large.await_state(following, "completed")
        require(large.receipt(prompt)["requests"] == fresh["requests"] == 1
                and receipt["streamId"] != fresh["streamId"] and first["messageId"] != second["messageId"]
                and second["outcome"] == "complete" and second["textSha256"] == prompt_hash("新的执行。")
                and not small.receipt(prompt) and not small.receipt(following),
                "Misrouted, repeated or contaminated execution after recovery")
    return first


def fixture_recovery(chat, small, large, marker, result, cases):
    result["stage"] = "single-replica-recovery"
    original = host_connections(chat)
    recovery = result["executionRecovery"] = {}
    originals = {}
    for case in cases:
        recovery[case] = {}
        originals[case] = recovery_pair(chat, marker, case, recovery[case], control=(small, large))
    current = host_connections(chat)
    require(chat.run.network_connected(list(chat.run.chat_workers.values()))
            and (not original or (current[0] == original[0] and current[1] <= original[1])),
            "Single-replica recovery replaced a connection")
    return originals


def fixture_history(chat, small, large, marker, result):
    result["stage"] = "exact-model-and-history"
    initial, follow, switched = (marker + " " + label for label in ("first", "follow", "switch"))
    answer = "已记下蓝色。"
    small.plan(initial, reply=answer)
    first = chat.turn(MODEL, [user_message(initial)], failures=())
    history = [user_message(initial), {"role": "assistant", "content": answer}]
    with chat.pause(first["workerId"]):
        second = chat.turn(MODEL, [*history, user_message(follow)], failures=())
    require(second["workerId"] != first["workerId"], "Continuation did not use the other 0.6B Worker")
    require(small.receipt(follow).get("hashes") == list(map(prompt_hash, (initial, answer, follow))),
            "Cross-Worker continuation lost its conversation history")
    third = chat.turn(LARGE_MODEL, [*history, user_message(switched)], failures=())
    require(all(turn["httpStatus"] == 200 for turn in (first, second, third)),
            "A successful controlled turn lacked its Provider HTTP evidence")
    require(large.receipt(switched).get("hashes") == list(map(prompt_hash, (initial, answer, switched))),
            "Model switch lost its conversation history")
    require(not any((large.receipt(initial), large.receipt(follow), small.receipt(switched))),
            "Provider observed a request for the other model")
    status = rejected(400, lambda: chat.turn("unknown-model", [user_message(marker + " unknown")]))
    result["matching"] = {"initial": first, "followUp": second, "modelSwitch": third, "unknownModelStatus": status}


def preview_errors(chat, small, marker):
    http_error, truncated = marker + " 503", marker + " truncated"
    small.plan(http_error, error=marker + " synthetic error body")
    small.plan(truncated, truncate=True, reply="保留这段输出。")
    failed = chat.turn(MODEL, [user_message(http_error)], failures=("upstream_failed",))
    require(failed["httpStatus"] == 503 and failed["chunks"] == 0 and small.receipt(http_error)["state"] == "error",
            "Lost upstream rejection")
    partial = chat.turn(MODEL, [user_message(truncated)], failures=("upstream_failed",))
    require(partial["httpStatus"] == 200 and partial["chunks"] > 0 and small.receipt(truncated)["state"] == "truncated",
            "Lost stream error after visible prefix")
    return {"http503": failed, "truncated": partial}


def fixture_cases(chat, small, large, marker, result, *, standard):
    result["authorization"] = chat.run.consumer_admission
    # Contention needs live stock before history deliberately pauses a replica.
    fixture_contention(chat, small, large, marker, result)
    cases = ("stop", "normal", "http503", "truncated") if standard else ("stop",)
    originals = fixture_recovery(chat, small, large, marker, result, cases)
    fixture_history(chat, small, large, marker, result)
    result["stage"] = "failure-semantics"
    # Standard already checked these HTTP and origin outcomes on the sole eligible replica.
    diagnostics = result["failures"] = (
        {case: originals[case] for case in ("http503", "truncated")} if standard else preview_errors(chat, small, marker)
    )
    blocked = marker + " paused"
    with ExitStack() as paused:
        for worker in sorted(chat.worker_ids[MODEL]):
            paused.enter_context(chat.pause(worker))
        unbound = chat.turn(MODEL, [user_message(blocked)], failures=("deadline", "execution"))
        diagnostics["unbound"] = unbound
        require(not unbound.get("workerId") and not small.receipt(blocked) and not large.receipt(blocked),
                "A turn with both selected Workers paused showed evidence of execution")
    small.stop()
    refused = chat.turn(MODEL, [user_message(marker + " Provider stopped")], failures=("upstream_failed",))
    diagnostics["connectFailed"] = refused
    require(refused["httpStatus"] == 502 and refused["workerId"] in chat.worker_ids[MODEL],
            "Expected failed upstream connection")
    diagnostics["healthy"] = chat.turn(LARGE_MODEL, [user_message(marker + " healthy Provider")], failures=())


def live_cases(chat, roots, containers, marker, result):
    # Preserve the original connections across an idle interval.
    result["stage"] = "real-model-idle"
    original = dict(chat.run.chat_workers)
    started = time.monotonic()
    time.sleep(65)
    result["idleMillis"] = round((time.monotonic() - started) * 1000)
    require(chat.run.network_connected(list(original.values())), "Missing original Worker after real-model idle")
    result["stage"] = "real-model-turns"
    result["turns"] = {}
    for model, base in roots.items():
        tokens = {name: await_idle(endpoint) for name, endpoint in roots.items()}
        outcome = chat.turn(model, [user_message(f"请用一句中文欢迎我。编号 {marker} {model}。")])
        outcome["providerPromptTokens"] = await_idle(base) - tokens[model]
        require(outcome["providerPromptTokens"] > 0, "No real work was observed on the selected Provider")
        require(outcome.get("workerId") in chat.worker_ids[model],
                "Real inference lacks its model-qualified Worker binding")
        require(all(await_idle(endpoint) == tokens[name] for name, endpoint in roots.items() if name != model),
                "The other model's Provider unexpectedly received work")
        result["turns"][model] = outcome

    for model in roots:
        provider_idle_gaps(result, roots, model, chat.worker_ids[model], marker,
                           lambda prompt: chat.turn(model, [user_message(prompt)]))

    result["stage"] = "real-cross-worker"
    prompt = user_message("请只回答蓝色。 " + marker)
    answer = []
    baseline = {name: await_idle(endpoint) for name, endpoint in roots.items()}
    first = chat.turn(MODEL, [prompt], on_text=answer.append, failures=(), max_tokens=16)
    first["providerPromptTokens"] = await_idle(roots[MODEL]) - baseline[MODEL]
    with chat.pause(first["workerId"]):
        follow = chat.turn(MODEL, [prompt, {"role": "assistant", "content": "".join(answer)},
                                  user_message("刚才的颜色是什么？只回答颜色。")], failures=(), max_tokens=16)
    follow["providerPromptTokens"] = await_idle(roots[MODEL]) - baseline[MODEL] - first["providerPromptTokens"]
    require(first["workerId"] != follow["workerId"] and first["providerPromptTokens"] > 0
            and follow["providerPromptTokens"] > 0 and await_idle(roots[LARGE_MODEL]) == baseline[LARGE_MODEL],
            "Follow-up lacks independent work on the other matching Worker")
    result["crossWorker"] = {"initial": first, "followUp": follow}
    result["stage"] = "real-single-replica-recovery"
    result["executionRecovery"] = {"stop": {}}
    recovery_pair(chat, marker, "stop", result["executionRecovery"]["stop"], roots=roots)
    result["stage"] = "provider-outage"
    docker("stop", "--time", "2", containers[MODEL])
    require(chat.run.network_connected(list(chat.run.chat_workers.values())),
            "A Worker disconnected during the Provider outage")
    baseline = await_idle(roots[LARGE_MODEL])
    with ThreadPoolExecutor(max_workers=2) as pool:
        unavailable = pool.submit(chat.turn, MODEL, [user_message(marker + " stopped Provider")],
                                  failures=("upstream_failed",))
        unaffected = chat.turn(LARGE_MODEL, [user_message(f"只回复你好。{marker}。")])
        failed = unavailable.result()
    unaffected["providerPromptTokens"] = await_idle(roots[LARGE_MODEL]) - baseline
    result["outage"] = {"stopped": failed, "unaffected": unaffected}
    require(failed.get("reason") == "upstream_failed" and unaffected["providerPromptTokens"] > 0,
            "Stopped Provider did not fail independently of the healthy Provider")

    result["stage"] = "real-provider-concurrency"
    docker("start", containers[MODEL])
    await_ready(roots[MODEL])
    peak = 0
    with ThreadPoolExecutor(max_workers=2) as pool:
        streams = [pool.submit(chat.turn, MODEL, [user_message(f"请逐行列举城市名称。{marker} {i}。")])
                   for i in range(2)]
        while not all(stream.done() for stream in streams):
            _, active, _ = provider_metrics(roots[MODEL])
            peak = max(peak, active)
            time.sleep(.02)
        active_turns = [stream.result() for stream in streams]
    await_idle(roots[MODEL])
    result["realConcurrency"] = {"outcome": "observed" if peak == 2 else "not_observed",
                                 "peakProcessing": peak, "turns": active_turns}


def java_gateway_only(args, work, result, runtime):
    from gateway_process import run_gateway
    from messages_proof import FIXTURE_MODEL
    selected = argparse.Namespace(**vars(args), model_targets=[(FIXTURE_MODEL, 1)])
    run_gateway(selected, work, result, runtime, create_user)


def gateway_only(args, work, result, runtime):
    """Independent Release Consumer control. Its release receipt pins the Python SDK."""
    from messages_proof import FIXTURE_MODEL, messages_proof
    work.mkdir()
    markers = {"input": secrets.token_hex(24), "messagesCredential": secrets.token_hex(28)}
    with deployed_application(argparse.Namespace(**vars(args), model_targets=[(FIXTURE_MODEL, 1)]), work, markers, result, runtime) as (
            api, run, gate, supplier, _):
        host = CandidateHost(work, args.candidate_host, gate, supplier, {}, {}, api, run)
        result["hostJarSha256"] = file_digest(host.jar)
        with messages_proof(work, run, host, gate, markers, result):
            require(len(run.workers("chat-workers")) == 1, "Unexpected supply in Gateway Only")
            def settled():
                page = api.http(run.url, "/api/v1/llm/usage?scope=global")
                return page if page["summary"]["active"] == 0 else None

            run.wait_for(settled, 10, "Messages accounting")
            rows = settled()["recent"]
            require(len(rows) == 10 and all("provider" not in r and "preferredProvider" not in r for r in rows),
                    "Unexpected Gateway Only records or inferred Provider")
            require(any(r["outcome"] == "upstream_error" and r["upstreamStatus"] == 429 for r in rows)
                    and any(r["outcome"] == "rejected" and not r.get("model") for r in rows),
                    "Upstream failure and local rejection conflated")
            require(any(r.get("upstreamModel") == "origin-reported-name" and r["model"] == FIXTURE_MODEL
                        for r in rows), "Lost reported model")
            tool, = [r for r in rows if r.get("stopReason") == "tool_use"]
            require(tool["tokens"] == dict(input=2, output=1, cacheRead=128, cacheCreation=32)
                    and tool.get("firstTextMs") is None, "Incorrect native tool usage or time to first text")
            require(all(marker not in json.dumps(rows) for marker in (*markers.values(), run.consumer_key,
                    "signed_fixture", "fixture thought")), "Private Messages data in usage")
    result.update(stage="complete", passed=True)


def shared_hosts(args, work, result, runtime, routing=False):
    from shared_capacity import A, B, C, exercise_capacity
    result["stage"] = "shared-capacity"
    proof = {"redis": {}}
    shared = work / ("routing" if routing else "shared")
    shared.mkdir()
    markers = {name: secrets.token_hex(24) for name in ("input", "left", "right")}
    shared_args = argparse.Namespace(**vars(args), model_targets=[(A, 2), (B, 3), (C, 1)])
    if routing:
        markers.update(extra=secrets.token_hex(24), session=secrets.token_hex(16))
        shared_args.model_targets = [(A, 2), (B, 6)]
        shared_args.provider_affinity = True
        shared_args.model_aliases = {B: ["claude-sonnet-5"]}
        shared_args.long_context = True
    with deployed_application(shared_args, shared, markers, proof, runtime) as (api, run, gate, supplier, _):
        exercise_capacity(args.candidate_host, shared, run, api, gate, supplier, markers, proof)
    proof.update(stage="complete", passed=True)
    return proof


def run_reference(args, result):
    marker = "chat-reference-" + secrets.token_hex(16)
    keys = {model: "chat-provider-" + secrets.token_hex(16) for model in (MODEL, LARGE_MODEL)}
    with tempfile.TemporaryDirectory(prefix="xa-chat-reference-") as directory, ExitStack() as stack:
        # Managed definitions require a canonical directory (macOS /var and /tmp are symlinks).
        work = Path(directory).resolve()
        runtime = None
        if args.runtime_zip:
            result["stage"] = "verify-runtime"
            runtime = verified_runtime(args, work / "runtime")
            if args.messages_fixture:
                result["stage"] = "gateway-only"
                result["gatewayOnly"] = {"redis": {}}
                if args.reference_fixture:
                    java_gateway_only(args, work / "gateway-only", result["gatewayOnly"], runtime)
                else:
                    gateway_only(args, work / "gateway-only", result["gatewayOnly"], runtime)
                if args.reference_fixture:
                    if getattr(args, "built_in_fixture", False):
                        from builtin_proof import prove
                        result["stage"] = "built-in"
                        result["builtIn"] = {}
                        prove(args, work, runtime, prepare_consumers, prepare_supplier, result["builtIn"])
                        from model_identity_proof import prove as prove_identity
                        result["stage"] = "model-identity"
                        result["modelIdentity"] = {}
                        prove_identity(args, work, runtime, create_user, result["modelIdentity"])
                    if getattr(args, "rotation_fixture", False):
                        from rotation_proof import exercise_rotation
                        result["stage"] = "service-task-rotation"
                        result["taskRotation"] = exercise_rotation(args, work / "rotation", runtime, prepare_supplier)
                    result["sharedCapacity"] = shared_hosts(args, work, result, runtime)
                    result["providerAffinity"] = shared_hosts(args, work, result, runtime, routing=True)
                    if (runtime[0] / "frontend/dist/llm/index.html").is_file():
                        from member_proof import exercise_members
                        result["stage"] = "members"
                        result["members"] = exercise_members(args, work / "members", runtime, prepare_supplier)
        root = args.root.resolve() if args.root else Path(__file__).resolve().parents[1] / "providers"
        if args.reference_fixture:
            roots, controls = {}, {}
            for model in keys:
                roots[model], controls[model] = stack.enter_context(controlled_provider(root, work / model, model, keys[model]))
            if runtime:
                with standard_host(args, work, roots, keys, marker, result, runtime) as chat:
                    fixture_cases(chat, controls[MODEL], controls[LARGE_MODEL], marker, result, standard=True)
                    require("firstResponseMillis" in result["recovery"], "No post-restart response")
                result.update(stage="complete", passed=True)
                return
            if args.candidate_host:
                # Identity migration exercises a persistent set of three old registrations.
                # The independently installed Host starts in a fresh scope with its own keys.
                with reference_preview(args, work / "lifecycle", roots, keys, marker, result, basic_controls=controls,
                                       witness_name="lifecycleRedis"):
                    pass
                with reference_preview(args, work / "disconnect", roots, keys, marker, result,
                                       witness_name="disconnectRedis") as chat:
                    provider_lifecycle(chat, controls, marker, result)
                    candidate_disconnect(chat, controls, marker, result)
                with reference_preview(args, work / "reconnect", roots, keys, marker, result,
                                       witness_name="reconnectRedis", reconnect_controls=controls) as chat:
                    transparent_reconnect(chat, controls, marker, result)
                liveness_cases(args, work, roots, keys, controls, marker, result)
            with reference_preview(args, work / "steady", roots, keys, marker, result) as chat:
                # One transition per scope, before the first request primes the model pools.
                if args.candidate_host:
                    result["stage"] = "provider-restart"
                    original = dict(chat.run.chat_workers)
                    chat.host.stop_and_observe(original)
                    restart = result["providerAccess"]["afterRestart"] = restart_provider(chat, original)
                result["independentWorkerIds"] = dict(chat.run.chat_workers)
                fixture_cases(chat, controls[MODEL], controls[LARGE_MODEL], marker, result, standard=False)
                if args.candidate_host:
                    executed = [result["matching"][k]["workerId"] for k in ("initial", "followUp", "modelSwitch")]
                    require(set(executed) == set(original.values()), "Restart did not exercise all original Workers")
                    restart["workerIds"] = executed
        else:
            roots, containers = {}, {}
            result["providers"] = {}
            for model, image, slots in ((MODEL, args.provider_image, 2), (LARGE_MODEL, args.secondary_provider_image, 1)):
                result["stage"] = "provider-ready"
                started = time.monotonic()
                base, image_id, container = stack.enter_context(
                    provider(image, slots=slots, max_tokens=128 if model == MODEL else 32))
                roots[model], containers[model] = base, container
                await_ready(base)
                cold_start = round((time.monotonic() - started) * 1000)
                result["stage"] = "provider-stream"
                chunks = direct_probe(base, model, keys[model])
                await_idle(base)
                memory = docker("stats", "--no-stream", "--format", "{{.MemUsage}}", container).split(" / ", 1)[0]
                result["providers"][model] = {"imageId": image_id, "coldStartMillis": cold_start,
                                              "warmupChunks": chunks, "idleMemory": memory, "slots": slots}
            assembly = (standard_host(args, work, roots, keys, marker, result, runtime) if runtime else
                        reference_preview(args, work, roots, keys, marker, result))
            with assembly as chat:
                live_cases(chat, roots, containers, marker, result)
    result.update(stage="complete", passed=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, help="Source staging product or verified extracted Preview")
    runtime_inputs(parser, required=False)
    parser.add_argument("--commit")
    parser.add_argument("--version")
    parser.add_argument("--candidate-host", type=Path, help="Exercise the extracted Host kit through the local trusted gateway")
    parser.add_argument("--gateway-fixture", type=Path, default=Path(__file__).resolve().parents[2] / "distribution/server",
                        help="Directory containing staging_ingress (defaults to the source Preview fixture)")
    parser.add_argument("--provider-image", help="Locally built 0.6B Chat Provider image")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--reference-fixture", action="store_true", help="Run deterministic double-model HTTP/SSE checks")
    mode.add_argument("--secondary-provider-image", help="Run the reference workload with this 1.7B Provider image")
    parser.add_argument("--messages-fixture", action="store_true")
    parser.add_argument("--gateway-cli", type=Path, help="Installed Java xa-llm-check launcher for standard Messages")
    parser.add_argument("--built-in-fixture", action="store_true")
    parser.add_argument("--rotation-fixture", action="store_true", help="Run three physical Task generations on real timers")
    parser.add_argument("--redis-image", default="redis:7.4.10")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if args.rotation_fixture and not (args.messages_fixture and args.reference_fixture):
        parser.error("--rotation-fixture requires the standard Messages reference proof")
    if args.built_in_fixture and not (args.messages_fixture and args.reference_fixture):
        parser.error("--built-in-fixture requires the standard Messages reference proof")
    if args.messages_fixture and not args.runtime_zip:
        parser.error("Use the standard Runtime and exactly one remote origin")
    if args.reference_fixture and args.messages_fixture and not args.gateway_cli:
        parser.error("Standard Messages proof requires --gateway-cli")
    if bool(args.root) == bool(args.runtime_zip) or bool(args.candidate) != bool(args.runtime_zip):
        parser.error("Specify a Preview --root or a --runtime-zip and --candidate pair")
    if args.runtime_zip and not args.candidate_host:
        parser.error("Standard Runtime requires the independent Host")
    if args.reference_fixture == bool(args.provider_image):
        parser.error("Specify --provider-image or --reference-fixture")
    if args.candidate_host and not (args.reference_fixture or args.secondary_provider_image):
        parser.error("Require a two-model reference workload for the standalone candidate")
    args.output.mkdir(parents=True, exist_ok=True)
    result = {"stage": "setup", "passed": False, "redis": {}}
    try:
        result["anthropicSdk"] = anthropic.__version__
        if args.reference_fixture or args.secondary_provider_image:
            run_reference(args, result)
        else:
            run_proof(args, result)
    except Exception as error:
        # Exceptions from HTTP, Docker and Preview may contain request details.
        result["failure"] = str(error) if isinstance(error, ProofFailure) else type(error).__name__
        result["failureFrames"] = [
            f"{Path(frame.filename).name}:{frame.lineno}" for frame in traceback.extract_tb(error.__traceback__)
            if Path(frame.filename).parent == Path(__file__).parent
        ][-5:]
    finally:
        (args.output / "summary.json").write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
    if not result["passed"]:
        raise SystemExit(f"Chat Provider proof failed at {result['stage']}: {result['failure']}")
    if "chat" in result:
        chat = result["chat"]
        print(f"Chat Provider proof passed: {chat['outcome']}, {chat['chunks']} Chat chunks, "
              f"{chat['providerPromptTokens']} prompt tokens checked in the real Provider")
    else:
        print("Chat reference proof passed. See summary.json for observed outcomes.")


if __name__ == "__main__":
    main()
