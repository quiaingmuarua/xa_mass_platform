"""Exercise the two real Qwen Providers for local Host verification and Release."""
from __future__ import annotations

import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager, ExitStack
import json
import math
from pathlib import Path
import secrets
import subprocess
import tempfile
import time
import traceback
import urllib.error
import urllib.request
import uuid

from preview_runtime import preview
from preview_runtime import independent_ports
from candidate_host import CandidateHost, worker_gateway, digest as file_digest
import anthropic
from sdk_evidence import client as sdk_client, measure
from redis_witness import RedisWitness, free_port, isolated_redis
from archives import runtime_inputs, verified_runtime
from standard_runtime import standard_runtime, create_user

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


def user_message(text):
    return {"role": "user", "content": text}


class ReferenceChat:
    def __init__(self, module, run):
        self.module, self.run = module, run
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

    def turn(self, model, messages, *, failures=("deadline",), **options):
        with sdk_client(self.run.url, self.run.consumer_key) as sdk:
            return measure(sdk, model, messages, self.worker_ids.get(model, set()), failures=failures, **options)

    @contextmanager
    def pause(self, worker):
        path = "/api/v1/worker-groups/chat-workers/workers/" + worker
        self.module.http(self.run.url, path + ":pause-scheduling", {})
        try:
            yield
        finally:
            self.module.http(self.run.url, path + ":resume-scheduling", {})


@contextmanager
def deployed_application(args, work, markers, result, runtime):
    with standard_runtime(args, work, markers, result, runtime,
                          built_in=getattr(args, "built_in", None)) as (api, run, witness, gate, basic):
        consumer = prepare_consumers(api, run, witness, check_grants=True)
        run.check_access(consumer, result)
        run.consumer_key = consumer
        supplier = prepare_supplier(api, run, witness)
        result["authenticationMode"] = "provider"
        yield api, run, gate, supplier, basic
        run.check_businesses()
        result["stage"] = "cleanup"


@contextmanager
def installed_host(args, work, roots, keys, marker, result, runtime):
    markers = {"input": marker, "credential0": keys[MODEL], "credential1": keys[LARGE_MODEL]}
    with deployed_application(args, work, markers, result, runtime) as (api, run, gate, supplier, _), ExitStack() as stack:
        host = CandidateHost(work, args.candidate_host, gate, supplier, roots, keys, api, run)
        result["hostJarSha256"] = file_digest(host.jar)
        stack.callback(host.stop)
        host.start_host()
        host.connected()
        chat = ReferenceChat(api, run)
        result["modelByWorkerId"] = chat.await_properties()
        yield chat


@contextmanager
def reference_preview(args, work, roots, keys, marker, result):
    markers = {"input": marker, "credential0": keys[MODEL], "credential1": keys[LARGE_MODEL]}
    with isolated_redis(work, args.redis_image) as (client, url):
        with RedisWitness(client, markers, result["redis"]) as monitor, ExitStack() as stack:
            gateway = None
            if args.candidate_host:
                ports = independent_ports()
                gateway = stack.enter_context(worker_gateway(work, ports, args.gateway_fixture))
            config = work / "reference.json"
            config.write_text(json.dumps({m: {"endpoint": base + MESSAGES, "model": m, "apiKey": keys[m]}
                                          for m, base in roots.items()}))
            module, run = stack.enter_context(preview(args.root.resolve(), work, url,
                reference_config=None if gateway else config, gateway=gateway, client_proof=True))
            prepare_consumers(module, run, monitor)
            result["authenticationMode"] = "local"
            if gateway:
                require(set(run.processes) == {"server"} and not run.chat_workers, "Unexpected managed supply")
                supplier = prepare_supplier(module, run, monitor)
                host = CandidateHost(work, args.candidate_host, gateway, supplier, roots, keys, module, run)
                stack.callback(host.stop)
                host.start_host()
                host.connected()
                result.update(authenticationMode="provider", hostJarSha256=file_digest(host.jar))
            chat = ReferenceChat(module, run)
            result.update(serverSha256=run.artifacts["server"]["sha256"], frontendSha256=run.artifacts["frontendSha256"],
                          modelByWorkerId=chat.await_properties())
            listing = catalog(run)
            require(listing["enabled"] and listing["models"] == [MODEL, LARGE_MODEL] and listing["defaultModel"] == MODEL,
                    "Preview did not expose the reference model catalog")
            yield chat
        require(client.dbsize() == 0, "Private Redis retained keys after Preview cleanup")


def recovery_pair(chat, marker, row, roots):
    """Require independent real inference on the same singleton Worker after reader closure."""
    gamma, = chat.worker_ids[LARGE_MODEL]
    tokens = {m: await_idle(endpoint) for m, endpoint in roots.items()}
    start = time.monotonic()
    first = chat.turn(LARGE_MODEL, [user_message(f"{marker} stop 请逐行列举一百个城市。")],
                      stop=lambda: True, max_tokens=256, failures=("deadline", "upstream_failed"))
    require(first.get("workerId") == gamma, "Original request missed gamma")
    terminal = first.get("reason", first["outcome"])
    row.update(workerId=gamma, firstDataMillis=first["firstDataMillis"], terminal=terminal,
               readerClosedMillis=first.get("closedMillis"), original=first, stopOutcome=terminal)
    after = await_idle(roots[LARGE_MODEL])
    row.update(providerIdleMillis=round((time.monotonic() - start) * 1000), providerPromptTokens=after - tokens[LARGE_MODEL])
    require(row["providerPromptTokens"] > 0, "No real inference on the stop turn")

    def bound(response):
        if response["workerId"] == gamma:
            row["nextResponseMillis"] = round((time.monotonic() - start) * 1000)

    following = f"{uuid.uuid4().hex[:12]} {marker} stop 请只回答一个字：好。"
    second = chat.turn(LARGE_MODEL, [user_message(following)], on_headers=bound)
    row.update(nextTerminal=second.get("reason", second["outcome"]), sameWorker=second.get("workerId") == gamma,
               next=second, nextPromptTokens=await_idle(roots[LARGE_MODEL]) - after)
    require(row["sameWorker"] and "nextResponseMillis" in row, "Follow-up turn missed gamma")
    require(row["nextPromptTokens"] > 0 and await_idle(roots[MODEL]) == tokens[MODEL],
            "Missing or misrouted real inference after Stop")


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
    recovery_pair(chat, marker, result["executionRecovery"]["stop"], roots)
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
        # Managed definitions require a canonical directory (macOS /var and /tmp are symlinks).
        work = Path(directory).resolve()
        runtime = None
        if args.runtime_zip:
            result["stage"] = "verify-runtime"
            runtime = verified_runtime(args, work / "runtime")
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
        assembly = (installed_host(args, work, roots, keys, marker, result, runtime) if runtime else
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
    parser.add_argument("--provider-image", required=True)
    parser.add_argument("--secondary-provider-image", required=True)
    parser.add_argument("--redis-image", default="redis:7.4.10")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if bool(args.root) == bool(args.runtime_zip) or bool(args.candidate) != bool(args.runtime_zip):
        parser.error("Specify a Preview --root or a --runtime-zip and --candidate pair")
    if args.runtime_zip and not args.candidate_host:
        parser.error("Standard Runtime requires the independent Host")
    args.output.mkdir(parents=True, exist_ok=True)
    result = {"stage": "setup", "passed": False, "redis": {}}
    try:
        result["anthropicSdk"] = anthropic.__version__
        run_reference(args, result)
    except Exception as error:
        result["passed"] = False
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
    print("Chat reference proof passed. See summary.json for observed outcomes.")


if __name__ == "__main__":
    main()
