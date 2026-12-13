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
import urllib.error
import urllib.request
import uuid

from preview_runtime import preview
from adapter_relay import adapter_relay
from preview_runtime import independent_ports
from candidate_host import CandidateHost, worker_gateway, digest as file_digest
from client_install import cli, installed_client
from redis_witness import RedisWitness, free_port, isolated_redis
from archives import runtime_inputs, verified_runtime
from standard_runtime import standard_runtime, other_business_worker

MODEL = "qwen3-0.6b"
LARGE_MODEL = "qwen3-1.7b"
PROVIDER_GAPS_MS = (0, 5500, 0, 6500, 0, 8000, 0, 11000)
COMPLETIONS = "/v1/chat/completions"
HTTP = urllib.request.build_opener(urllib.request.ProxyHandler({}))
METRICS = (b"llamacpp:prompt_tokens_total", b"llamacpp:requests_processing", b"llamacpp:requests_deferred")
MAX_STREAM_BYTES = 256 * 1024
TRACE_FIELDS = {
    "admitted": {"stage", "atMs"},
    "worker_bound": {"stage", "atMs", "workerId"},
    "upstream_started": {"stage", "atMs", "workerId", "provider"},
    "upstream_response": {"stage", "atMs", "workerId", "provider", "status"},
    "worker_failure": {"stage", "atMs", "workerId", "provider", "cause"},
}
TRACE_CAUSES = {"connect_failed", "http_status", "invalid_sse", "upstream_eof", "upstream_timeout",
                "upstream_io", "worker_cancelled", "execution_deadline", "worker_delivery", "worker_execution"}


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


def request(url, payload, key, timeout):
    req = urllib.request.Request(url, data=json.dumps(payload, ensure_ascii=False).encode("utf-8"),
                                 headers={"Content-Type": "application/json", "Accept": "text/event-stream",
                                          "Authorization": "Bearer " + key})
    return HTTP.open(req, timeout=timeout)


def frames(response):
    require(response.status == 200 and response.headers.get_content_type() == "text/event-stream",
            "Expected an HTTP event stream")
    event = "message"
    data = []
    remaining = MAX_STREAM_BYTES
    while raw := response.readline(remaining + 1):
        remaining -= len(raw)
        require(remaining >= 0, "Event stream exceeded the proof byte budget")
        line = raw.decode("utf-8").rstrip("\r\n")
        if not line:
            if data:
                yield event, "\n".join(data)
            event, data = "message", []
        elif line.startswith("event:"):
            event = line[6:].removeprefix(" ")
        elif line.startswith("data:"):
            data.append(line[5:].removeprefix(" "))
    require(not data, "Event stream ended inside a frame")


def check_provider_stream(response):
    done = False
    chunks = 0
    for _, frame in frames(response):
        require(not done, "Provider sent data after DONE")
        if frame == "[DONE]":
            done = True
            continue
        value = json.loads(frame)
        require(isinstance(value, dict), "Provider event body must be an object")
        choices = value.get("choices")
        require(isinstance(choices, list) and len(choices) == 1 and isinstance(choices[0], dict),
                "Provider returned unexpected completion choices")
        delta = choices[0].get("delta")
        require(isinstance(delta, dict), "Provider completion has no delta object")
        content = delta.get("content")
        require(content is None or isinstance(content, str), "Provider delta content must be text")
        if content:
            chunks += 1
    require(done and chunks > 0, "Provider did not stream text and DONE")
    return chunks


def check_trace(value, trace, worker_ids, provider_id):
    stage, at_ms = value.get("stage"), value.get("atMs")
    require(isinstance(stage, str) and stage in TRACE_FIELDS and set(value) == TRACE_FIELDS[stage]
            and type(at_ms) is int and at_ms >= 0 and stage not in trace,
            "Chat returned a malformed or duplicate trace stage")
    if trace:
        previous = next(reversed(trace))
        order = tuple(TRACE_FIELDS)
        require(order.index(previous) < order.index(stage) and trace[previous]["atMs"] <= at_ms,
                "Chat trace stages are out of order")
    if stage == "worker_bound":
        require(isinstance(value["workerId"], str) and value["workerId"] in worker_ids,
                "Chat bound an unexpected Worker")
    elif stage != "admitted":
        require("worker_bound" in trace and value["workerId"] == trace["worker_bound"]["workerId"]
                and value["provider"] == provider_id, "Chat trace reported a different Worker or Provider")
    if stage == "upstream_response":
        require(type(value["status"]) is int and 100 <= value["status"] <= 599, "Invalid Provider HTTP status")
    if stage == "worker_failure":
        require(isinstance(value["cause"], str) and value["cause"] in TRACE_CAUSES, "Unexpected Worker failure cause")
    trace[stage] = value


def check_chat_events(events, worker_ids, started, *, provider_id, first_data=None,
                      failure_reasons=("deadline", "upstream_failed")):
    # Recompute the digest and compare actual assignments to independently observed supply.
    chunks, size = 0, 0
    first_data_ms = None
    digest = hashlib.sha256()
    terminal = None
    trace = {}
    for event, value in events:
        require(terminal is None, "Chat sent an event after its terminal frame")
        require(isinstance(value, dict), "Chat event body must be an object")
        if event == "trace":
            check_trace(value, trace, worker_ids, provider_id)
        elif event == "data":
            seq, content = value.get("seq"), value.get("data")
            require(type(seq) is int and seq == chunks + 1 and isinstance(content, str) and bool(content),
                    "Chat data frame is out of sequence or empty")
            if first_data_ms is None:
                first_data_ms = round((time.monotonic() - started) * 1000)
                if first_data is not None:
                    first_data.set()
            chunk = content.encode("utf-8")
            chunks += 1
            size += len(chunk)
            digest.update(chunk)
        elif event == "complete":
            worker = value.get("workerId")
            require(chunks > 0 and type(value.get("lastSeq")) is int and value["lastSeq"] == chunks
                    and type(value.get("bytes")) is int and value["bytes"] == size
                    and value.get("sha256") == digest.hexdigest() and isinstance(worker, str) and worker in worker_ids
                    and worker == trace.get("worker_bound", {}).get("workerId"),
                    "Chat completion receipt disagrees with its data or Worker")
            terminal = {"outcome": "complete", "workerId": worker}
        elif event == "error" and value.get("reason") in failure_reasons:
            # The current lease can end an observed real turn. Keep the actual reason.
            terminal = {"outcome": "incomplete", "reason": value["reason"]}
        elif event == "error":
            reason = value.get("reason")
            if reason not in ("worker-disconnected", "deadline", "upstream_failed", "execution", "cancelled", "shutdown"):
                reason = "other"
            cause = trace.get("worker_failure", {}).get("cause")
            raise ProofFailure(f"Unexpected Chat terminal {reason} after stages {','.join(trace)}, cause {cause}, {chunks} chunks")
        else:
            raise ProofFailure("Chat returned an unexpected event or failure")
    require(terminal is not None, "Chat disconnected without a terminal event")
    require("admitted" in trace, "Chat did not report admission")
    require(not chunks or "worker_bound" in trace, "Chat data arrived without a verified Worker binding")
    return dict(terminal, chunks=chunks, bytes=size, firstDataMillis=first_data_ms,
                elapsedMillis=round((time.monotonic() - started) * 1000), trace=trace)


def rejected(status, operation):
    from xa_llm import AdmissionError
    try:
        operation()
    except AdmissionError as failure:
        require(failure.status == status and not failure.message_id_present, "Unexpected consumer admission status")
        return
    raise ProofFailure("Unauthorized consumer operation succeeded")


def issue_key(module, run, witness, user, *, rotated=False):
    key = module.http(run.url, f"/api/v1/users/{user}/access-key", method="POST")["accessKey"]
    witness.add_credentials({user + ("Rotated" if rotated else ""): key})
    return key


def create_user(module, run, witness, user, *, supply=False, projects=()):
    module.http(run.url, "/api/v1/users", {"userId": user, "displayName": "llm-" + user, "role": "operator",
                "projectIds": list(projects), "workerProvider": supply})
    return issue_key(module, run, witness, user)


def prepare_consumers(module, run, witness, *, check_grants=False):
    from xa_llm import Client
    key = create_user(module, run, witness, "consumer", projects=["chat"])
    run.consumer = Client(run.url, key)
    if check_grants:
        run.peer = Client(run.url, create_user(module, run, witness, "peer", projects=["chat"]))
        rejected(401, Client(run.url, "invalid-" + secrets.token_hex(16)).models)
        rejected(403, Client(run.url, create_user(module, run, witness, "denied")).models)
        require(run.peer.models().enabled, "Peer cannot access Chat")
    return key


def prepare_supplier(module, run, monitor):
    from xa_llm import Client
    key = create_user(module, run, monitor, "provider", supply=True)
    supplier = Client(run.url, key)
    rejected(403, supplier.models)
    def forbidden_turn():
        with supplier.infer([user_message("denied")], MODEL):
            raise ProofFailure("Supply-only user submitted a turn")
    rejected(403, forbidden_turn)
    return key


def cli_turn(scripts, url, consumer, worker_ids, prompt):
    started = time.monotonic()
    reply = cli(scripts, url, consumer, "infer", "--json", prompt=prompt)
    rows = [json.loads(row) for row in reply.stdout.splitlines()]
    require(rows and len({row["messageId"] for row in rows}) == 1 and rows[0]["messageId"]
            and len({row["turnId"] for row in rows}) == 1 and rows[0]["turnId"], "CLI lost turn correlation")
    times = {k: rows[-1][k] for k in ("elapsedMillis", "firstDataMillis")}

    def records():
        for row in rows:
            for field in ("turnId", "messageId", "elapsedMillis", "firstDataMillis"):
                row.pop(field, None)
            yield row.pop("type"), row

    outcome = check_chat_events(records(), worker_ids, started, provider_id="preview-local")
    # The subprocess has already exited. Only the CLI measured first data live.
    outcome.update(times)
    require(reply.returncode == (0 if outcome["outcome"] == "complete" else 3),
            "CLI exit status disagrees with the original stream")
    return outcome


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
        trace = sample["trace"]
        require(trace.get("worker_bound", {}).get("workerId") in worker_ids,
                "Idle-gap turn lacks a model-qualified Worker binding")
        require(all(after[name] == before[name] for name in roots if name != model),
                "Idle-gap turn reached the other Provider")
        cause = trace.get("worker_failure", {}).get("cause")
        require(cause not in ("upstream_io", "upstream_eof", "connect_failed", "invalid_sse", "http_status"),
                "Provider transport or response failure after idle")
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
            warmup = [{"role": "user", "content": "用一句中文打招呼。"}]
            with request(base + COMPLETIONS, {"model": MODEL, "stream": True, "messages": warmup}, key, 45) as response:
                result["providerChunks"] = check_provider_stream(response)
            baseline = await_idle(base)

            config = work / "upstream.json"
            config.write_text(json.dumps({"endpoint": base + COMPLETIONS, "model": MODEL, "apiKey": key}),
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
                        declaration = module.http(run.url, "/api/v1/chat/configuration")
                        require(declaration["mode"] == "single" and declaration["poolName"] == "any" and
                                declaration["models"] == [dict(modelId="preview-chat", queryFunction="worker.any",
                                                               target={}, refillCount=16)],
                                "Single-model Preview declaration differs from the Any Pool contract")
                        listing = cli(args.scripts, run.url, consumer, "models")
                        require(listing.returncode == 0 and "preview-chat (default)" in listing.stdout,
                                "Installed CLI did not discover the default model")

                        def invoke(prompt):
                            return cli_turn(args.scripts, run.url, consumer, worker_ids, prompt)

                        result["chat"] = invoke(f"请用一句中文欢迎我。编号 {marker}。")
                        result["serverSha256"] = run.artifacts["server"]["sha256"]
                        prompt_tokens = await_idle(base) - baseline
                        require(prompt_tokens > 0, "No real Provider work was observed for the Chat turn")
                        require(result["chat"]["trace"].get("worker_bound", {}).get("workerId") in worker_ids,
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
        self.client = run.consumer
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
            observed = {row["workerId"]: row["workerProperties"].get("chat.model")
                        for row in rows if row["workerId"] in expected}
            if observed == expected:
                return observed
            time.sleep(.05)
        raise ProofFailure("Matching did not observe the declared properties of all three Workers")

    def candidates(self, model):
        route = "/api/v1/runtime-view/worker-groups/chat-workers/pools:observe"
        pool = self.module.http(self.run.url, route, {"poolName": "chat-model-target", "sampleLimit": 16})
        epoch = getattr(self.run, "chat_pool_epoch", None)
        return {r["workerId"] for r in pool["samples"]
                if r["ready"] and not r["expiredPending"] and r["bucketKey"] == json.dumps([model])
                and (epoch is None or datetime.fromisoformat(r["admittedAt"]) >= datetime.fromisoformat(epoch))}

    def turn(self, model, messages, **options):
        return self.consume(model, self.client.infer(messages, model), **options)

    def consume(self, model, turn, *, admitted=None, first_data=None, observe=None,
                failures=("deadline", "upstream_failed", "execution")):
        started = time.monotonic()
        with turn:
            require(bool(turn.message_id), "Pending turn was not admitted")
            if admitted is not None:
                admitted.set()
            provider_id = "provider-a" if model == MODEL else "provider-b"

            def events():
                for e in turn:
                    if observe is not None:
                        observe(e)
                    if self.recovery and e.type == "trace" and e.payload["stage"] == "worker_bound":
                        origin, times = self.recovery
                        times.setdefault("firstBindingMillis", round((time.monotonic() - origin) * 1000))
                    yield e.type, e.payload

            checked = check_chat_events(events(), self.worker_ids[model], started,
                                        provider_id=provider_id, first_data=first_data, failure_reasons=failures)
            require(checked["outcome"] == turn.result.outcome and checked.get("reason") == turn.result.reason,
                    "Consumer verdict disagrees with checked events")
            return checked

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
    with standard_runtime(args, work, markers, result, runtime) as (api, run, witness, gate, basic):
        consumer = prepare_consumers(api, run, witness, check_grants=True)
        run.check_access(consumer, result)
        run.consumer_key = consumer
        supplier = prepare_supplier(api, run, witness)
        result["authenticationMode"] = "provider"
        yield api, run, gate, supplier, basic
        run.check_businesses()
        result["stage"] = "cleanup"


@contextmanager
def standard_host(args, work, roots, keys, marker, result, runtime):
    markers = {"input": marker, "credential0": keys[MODEL], "credential1": keys[LARGE_MODEL]}
    if args.messages_fixture or args.messages_go_key_file:
        from messages_proof import messages_proof
        result["groupLeaseMillis"] = 60000
        markers["messagesCredential"] = (args.messages_go_key_file.read_text().strip()
                                         if args.messages_go_key_file else secrets.token_hex(28))
    with deployed_application(args, work, markers, result, runtime) as (api, run, gate, supplier, basic), ExitStack() as stack:
        result["stage"] = "standalone-host"
        host = CandidateHost(work, args.candidate_host, gate, supplier, roots, keys, api, run)
        result["hostJarSha256"] = file_digest(host.jar)
        result["schedulingAfterConnect"] = [host.scheduling]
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
            require(chat.client.models().enabled, "Host stop disabled the application")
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
        if args.messages_go_key_file:
            result["stage"] = "messages-go"
            messages_proof(work, run, host, gate, markers, result, args.messages_go_key_file)
        yield chat
        if args.messages_fixture:
            result["stage"] = "messages-fixture"
            messages_proof(work, run, host, gate, markers, result, None)
        if args.reference_fixture:
            executed = {item["workerId"] for item in result["matching"].values() if isinstance(item, dict)}
            require(executed == set(ids.values()), "Wrong Worker cohort after restart")
            result["otherGroupIsolated"] = True


@contextmanager
def reference_preview(args, work, roots, keys, marker, result, *, witness_name="redis", basic_controls=None,
                      reconnect_controls=None):
    work.mkdir(exist_ok=True)
    config = work / "reference.json"
    config.write_text(json.dumps({model: {"endpoint": base + COMPLETIONS, "model": model, "apiKey": keys[model]}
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
                catalog = chat.client.models()
                require(catalog.enabled and catalog.models == (MODEL, LARGE_MODEL) and catalog.default_model == MODEL,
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
        observations.append(dict(model=model, readyCandidates=len(available), **turn))
        if turn["outcome"] == "complete":
            requests = control.await_state(prompt, "completed")["requests"]
            require(turn["workerId"] in allowed and requests == 1,
                    "Recovery execution lacks its single expected upstream request or correct Worker")
            turn["providerRequests"] = requests
            return turn
        require(set(turn["trace"]) == {"admitted"} and turn["chunks"] == 0 and not control.receipt(prompt),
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
    host.stop_and_observe(old)
    result["stage"] = "independent-readiness"
    held = controls[MODEL].work / "hold-health"
    held.touch()
    try:
        host.start_host(preserve=True)
        host.connected(("gamma",))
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
            "clientWorkerKey": client_key, "label": client_key, "chat.model": MODEL}})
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
    return sum(b" POST /api/v1/worker-groups/chat-workers/workers:prepare " in line
               for line in access.read_bytes().splitlines())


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
    require(before == 3 and relay.connections == 3, "Expected three original physical routes and Prepares")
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
    require(gateway_prepares(chat) == 3, "Expected one Prepare per replica")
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
                    interrupted["trace"]["worker_bound"]["workerId"] == current["gamma"],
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
    evidence.update(sameProcess=True, prepares=gateway_prepares(chat), connections=relay.connections, originalRequests=1)
    require(evidence["prepares"] == 3 and relay.connections == 4, "Expected one replacement without another Prepare")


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
                result["disconnectedTurn"]["trace"]["worker_bound"]["workerId"] == current["gamma"],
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
    for prompt in (held, other):
        small.plan(prompt, holdAfterFirst=True, reply="正在生成。")
    active = chat.client.infer([user_message(held)], MODEL)
    pending = chat.client.infer([user_message(waiting)], MODEL)
    admitted, independent_data, visible = Event(), Event(), Event()
    with ThreadPoolExecutor(max_workers=4) as pool:
        a = pool.submit(chat.consume, MODEL, active, failures=("cancelled",), first_data=visible)
        b = pool.submit(chat.turn, MODEL, [user_message(other)], failures=())
        small.await_state(held, "first")
        small.await_state(other, "first")
        require(visible.wait(timeout=3) and not a.done() and small.receipt(held).get("state") == "first",
                "The client did not receive streamed text while the upstream was held")
        c = pool.submit(chat.consume, MODEL, pending, admitted=admitted,
                        failures=("cancelled",))
        require(admitted.wait(timeout=3), "Contending turn did not enter Chat")
        d = pool.submit(chat.turn, LARGE_MODEL, [user_message(independent)], first_data=independent_data, failures=())
        require(independent_data.wait(timeout=8) and all(small.receipt(prompt).get("state") == "first"
                for prompt in (held, other)), "The independent 1.7B turn did not stream during 0.6B contention")
        rejected(403, lambda: chat.run.peer.cancel(active.turn_id))
        result["authorization"] = {"invalidKey": 401, "missingProject": 403, "peerStop": 403, "role": "operator"}
        chat.client.cancel(pending.turn_id)
        waiting_result = c.result()
        require(waiting_result.get("reason") == "cancelled" and waiting_result["chunks"] == 0
                and set(waiting_result["trace"]) == {"admitted"}
                and not small.receipt(waiting) and not large.receipt(waiting),
                "Contending 0.6B turn ran before a 0.6B Worker became available")
        active.cancel()
        small.await_state(held, "cancelled")
        small.release(other)
        stopped, unaffected, separate = a.result(), b.result(), d.result()
        require(stopped.get("reason") == "cancelled" and stopped["chunks"] > 0,
                "Stop did not terminate the exact in-flight stream")
        require(small.receipt(other).get("state") == "completed", "Stop affected the other 0.6B stream")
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
                   continueWriting=case == "disconnect", truncate=case == "truncated",
                   **({"error": marker} if case == "http503" else {}))
        large.plan(following, reply="新的执行。")

    turn = chat.client.infer([user_message(prompt)], LARGE_MODEL)
    start = time.monotonic()

    def elapsed():
        return round((time.monotonic() - start) * 1000)

    def observe(event):
        if event.type == "data" and "firstDataMillis" not in row:
            row["firstDataMillis"] = elapsed()
            if case == "stop":
                row["cancelRequestedMillis"] = elapsed()
                turn.cancel()
        if event.type in ("error", "complete"):
            row["consumerTerminalMillis"] = elapsed()

    def bound(event):
        if event.type == "trace" and event.payload["stage"] == "worker_bound":
            row["nextBindingMillis"] = elapsed()

    if case == "disconnect":
        # Closing the installed client's response does not send DELETE.
        with turn:
            for event in turn:
                observe(event)
                if event.type == "trace" and event.payload["stage"] == "worker_bound":
                    row["bound"] = event.payload["workerId"] == gamma
                if event.type == "data":
                    break
        row["clientDisconnectMillis"] = elapsed()
        require(row.get("bound") and "firstDataMillis" in row and "consumerTerminalMillis" not in row,
                "Client did not disconnect after a bound prefix")
    else:
        first = chat.consume(LARGE_MODEL, turn, observe=observe, failures=("cancelled", "deadline", "upstream_failed"))
        row["terminal"] = first.get("reason", first["outcome"])
        require(first["trace"].get("worker_bound", {}).get("workerId") == gamma, "Original turn missed gamma")
        if real:
            row["original"] = first
            row["stopOutcome"] = ("completion_won" if first["outcome"] == "complete" else first["reason"])
        else:
            expected = {"normal": "complete", "stop": "cancelled"}.get(case, "upstream_failed")
            require(row["terminal"] == expected and bool(first["chunks"]) == (case != "http503"),
                    "Unexpected controlled terminal or prefix")

    if real:
        after = await_idle(roots[LARGE_MODEL])
        row.update(providerIdleMillis=elapsed(), providerPromptTokens=after - tokens[LARGE_MODEL])
        require(row["providerPromptTokens"] > 0, "No real inference on the stop turn")
    next_turn = chat.client.infer([user_message(following)], LARGE_MODEL)
    with ThreadPoolExecutor(max_workers=2) as pool:
        future = pool.submit(chat.consume, LARGE_MODEL, next_turn, observe=bound,
                             failures=("deadline", "upstream_failed") if real else ())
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
    row["sameWorker"] = second["trace"].get("worker_bound", {}).get("workerId") == gamma
    require(row["sameWorker"] and "nextBindingMillis" in row, "Follow-up turn missed gamma")
    if real:
        row["next"] = second
        row["nextPromptTokens"] = await_idle(roots[LARGE_MODEL]) - after
        require(row["nextPromptTokens"] > 0 and await_idle(roots[MODEL]) == tokens[MODEL],
                "Missing or misrouted real inference after Stop")
    else:
        require(row["nextBindingMillis"] < 4000, "Single replica did not rebind within four seconds")
        fresh = large.await_state(following, "completed")
        require(large.receipt(prompt)["requests"] == fresh["requests"] == 1
                and receipt["streamId"] != fresh["streamId"] and next_turn.result.text == "新的执行。"
                and not small.receipt(prompt) and not small.receipt(following),
                "Misrouted, repeated or contaminated execution after recovery")


def fixture_cases(chat, small, large, marker, result):
    # Establish contention before the deliberate pause/resume operations in the Matching cases.
    fixture_contention(chat, small, large, marker, result)
    result["stage"] = "single-replica-recovery"
    original = host_connections(chat)
    recovery = result["executionRecovery"] = {}
    for case in ("stop", "disconnect", "normal", "http503", "truncated"):
        recovery[case] = {}
        recovery_pair(chat, marker, case, recovery[case], control=(small, large))
    current = host_connections(chat)
    require(chat.run.network_connected(list(chat.run.chat_workers.values()))
            and (not original or (current[0] == original[0] and current[1] <= original[1])),
            "Single-replica recovery replaced a connection")
    if result.get("groupLeaseMillis"):
        # Contention deliberately cancels an admitted, still-unbound Item. Dispatch can
        # claim it after capacity returns. Without a delivered Command there is no
        # terminal receipt. Wait for that hold before requiring BOTH small replicas.
        workers = sorted(chat.worker_ids[MODEL])
        wait = result["afterContention"] = {}
        start = time.monotonic()
        def both_due():
            states = chat.module.http(chat.run.url,
                "/api/v1/runtime-view/worker-groups/chat-workers/workers:scheduling-observe",
                workers)["statesByWorkerId"]
            wait.setdefault("firstStates", states)
            return all(states.get(w) == "hot-score-overdue" for w in workers)
        chat.run.wait_for(both_due, 70, "both reference slots after unbound cancellation")
        wait["elapsedMillis"] = round(1000 * (time.monotonic() - start))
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
    require(all(turn["trace"].get("upstream_response", {}).get("status") == 200 for turn in (first, second, third)),
            "A successful controlled turn lacked its Provider HTTP evidence")
    require(large.receipt(switched).get("hashes") == list(map(prompt_hash, (initial, answer, switched))),
            "Model switch lost its conversation history")
    require(not any((large.receipt(initial), large.receipt(follow), small.receipt(switched))),
            "Provider observed a request for the other model")
    rejected(400, lambda: chat.turn("unknown-model", [user_message(marker + " unknown")]))
    result["matching"] = {"initial": first, "followUp": second, "modelSwitch": third, "unknownModelStatus": 400}

    result["stage"] = "failure-trace"
    diagnostics = result["failureTrace"] = {}
    http_error, truncated, blocked = (marker + " " + label for label in ("503", "truncated", "paused"))
    small.plan(http_error, error=marker + " synthetic error body")
    small.plan(truncated, truncate=True, reply="保留这段输出。")
    failed = chat.turn(MODEL, [user_message(http_error)], failures=("upstream_failed",))
    diagnostics["http503"] = failed
    require(failed["trace"].get("upstream_response", {}).get("status") == 503
            and failed["trace"].get("worker_failure", {}).get("cause") == "http_status" and failed["chunks"] == 0,
            "Chat lost the Provider HTTP 503 evidence")
    partial = chat.turn(MODEL, [user_message(truncated)], failures=("upstream_failed",))
    diagnostics["truncated"] = partial
    require(partial["trace"].get("upstream_response", {}).get("status") == 200
            and partial["trace"].get("worker_failure", {}).get("cause") == "upstream_eof" and partial["chunks"] > 0,
            "Chat lost the truncated Provider stream or its visible prefix")
    with ExitStack() as paused:
        for worker in sorted(chat.worker_ids[MODEL]):
            paused.enter_context(chat.pause(worker))
        unbound = chat.turn(MODEL, [user_message(blocked)], failures=("deadline", "execution"))
        diagnostics["unbound"] = unbound
        require(set(unbound["trace"]) == {"admitted"} and not small.receipt(blocked) and not large.receipt(blocked),
                "A turn with both selected Workers paused showed evidence of execution")
    small.stop()
    refused = chat.turn(MODEL, [user_message(marker + " Provider stopped")], failures=("upstream_failed",))
    diagnostics["connectFailed"] = refused
    require(refused["trace"].get("worker_failure", {}).get("cause") == "connect_failed"
            and "upstream_response" not in refused["trace"], "Chat did not distinguish connection failure from an HTTP response")
    diagnostics["healthy"] = chat.turn(LARGE_MODEL, [user_message(marker + " healthy Provider")], failures=())


def live_cases(chat, roots, containers, marker, result):
    # Use this Host's original connections for both real models, without warming the RPC channel.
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
        require(outcome["trace"].get("worker_bound", {}).get("workerId") in chat.worker_ids[model],
                "Real inference lacks its model-qualified Worker binding")
        require(all(await_idle(endpoint) == tokens[name] for name, endpoint in roots.items() if name != model),
                "The other model's Provider unexpectedly received work")
        result["turns"][model] = outcome

    for model in roots:
        provider_idle_gaps(result, roots, model, chat.worker_ids[model], marker,
                           lambda prompt: chat.turn(model, [user_message(prompt)]))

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


def run_reference(args, result):
    marker = "chat-reference-" + secrets.token_hex(16)
    keys = {model: "chat-provider-" + secrets.token_hex(16) for model in (MODEL, LARGE_MODEL)}
    with tempfile.TemporaryDirectory(prefix="xa-chat-reference-") as directory, ExitStack() as stack:
        work = Path(directory)
        runtime = None
        if args.runtime_zip:
            result["stage"] = "verify-runtime"
            runtime = verified_runtime(args, work / "runtime")
        root = args.root.resolve() if args.root else Path(__file__).resolve().parents[1] / "providers"
        if args.reference_fixture:
            roots, controls = {}, {}
            for model in keys:
                roots[model], controls[model] = stack.enter_context(controlled_provider(root, work / model, model, keys[model]))
            if runtime:
                with standard_host(args, work, roots, keys, marker, result, runtime) as chat:
                    fixture_cases(chat, controls[MODEL], controls[LARGE_MODEL], marker, result)
                    require("firstBindingMillis" in result["recovery"], "No post-restart binding")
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
                fixture_cases(chat, controls[MODEL], controls[LARGE_MODEL], marker, result)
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
                warmup = {"model": model, "stream": True, "messages": [user_message("请用一句中文打招呼。")],
                          "max_tokens": 16}
                with request(base + COMPLETIONS, warmup, keys[model], 45) as response:
                    chunks = check_provider_stream(response)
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
    parser.add_argument("--client-wheel", type=Path, help="Install a prebuilt XA LLM wheel (default: build locally)")
    parser.add_argument("--candidate-host", type=Path, help="Exercise the extracted Host kit through the local trusted gateway")
    parser.add_argument("--gateway-fixture", type=Path, default=Path(__file__).resolve().parents[2] / "distribution/server",
                        help="Directory containing staging_ingress (defaults to the source Preview fixture)")
    parser.add_argument("--provider-image", help="Locally built 0.6B Chat Provider image")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--reference-fixture", action="store_true", help="Run deterministic double-model HTTP/SSE checks")
    mode.add_argument("--secondary-provider-image", help="Run the reference workload with this 1.7B Provider image")
    parser.add_argument("--messages-fixture", action="store_true")
    parser.add_argument("--messages-go-key-file", type=Path, help="Personal Go only, requires Use balance off")
    parser.add_argument("--go-balance-off", action="store_true", help="Confirm Go Use balance is disabled")
    parser.add_argument("--redis-image", default="redis:7.4.10")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if args.messages_fixture and not (args.runtime_zip and args.reference_fixture):
        parser.error("Messages fixture requires controlled standard Runtime")
    if args.messages_go_key_file and not (args.runtime_zip and args.secondary_provider_image and args.go_balance_off):
        parser.error("Live Go requires standard Runtime, both images and confirmed --go-balance-off")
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
        result["stage"] = "install-client"
        with installed_client(args.client_wheel, result) as args.scripts:
            if args.reference_fixture or args.secondary_provider_image:
                run_reference(args, result)
            else:
                run_proof(args, result)
    except Exception as error:
        # Exceptions from HTTP, Docker and Preview may contain request details.
        result["failure"] = str(error) if isinstance(error, ProofFailure) else type(error).__name__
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
