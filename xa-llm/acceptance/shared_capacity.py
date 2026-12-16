"""Two candidate JVMs with overlapping capabilities, using the existing isolated Messages fixture."""
from contextlib import contextmanager, ExitStack
from dataclasses import dataclass, field
from hashlib import sha256
import json
import subprocess
from threading import Event, Lock
from time import monotonic
from uuid import uuid4

from candidate_host import CandidateHost
from messages_proof import check, upstream
from sdk_evidence import client, measure

A, B, C = "model-a", "model-b", "model-c"


@dataclass
class Call:
    model: str
    digest: bytes
    release: Event = field(default_factory=Event)
    ended: Event = field(default_factory=Event)
    outcome: str = "open"


class Origin:
    """Measure occupancy at the upstream, independently of SDK and Worker reports."""

    def __init__(self, models):
        self.models = models
        self.lock = Lock()
        self.calls = {}
        self.active = self.peak = 0
        self.unexpected = False

    @contextmanager
    def call(self, model, prompt, raw):
        with self.lock:
            if model not in self.models or prompt in self.calls:
                self.unexpected = True
                raise AssertionError("Unsupported or replayed invocation")
            slot = self.calls[prompt] = Call(model, sha256(raw).digest())
            if not prompt.endswith("-hold"):
                slot.release.set()
            self.active += 1
            self.peak = max(self.peak, self.active)
        try:
            yield slot
        finally:
            with self.lock:
                self.active -= 1
                slot.ended.set()


def exercise_capacity(candidate, work, run, api, gate, supplier, markers, proof):
    proof.update(stage="registration", turns={})
    routing = bool(run.sources)
    left, right = (Origin([A, B, C]), Origin([A, B, C])) if routing else (Origin([A, B]), Origin([B, C]))
    origins = {"left": left, "right": right}
    with ExitStack() as stack:
        hosts = {}
        for name, origin in origins.items():
            home = work / name
            home.mkdir()
            endpoint, _ = stack.enter_context(upstream(gate, markers[name], markers["input"], capacity=origin))
            host = hosts[name] = CandidateHost(home, candidate, gate, supplier, {}, {}, api, run)
            stack.callback(host.stop)
            host.aliases = {name: ("w1", "w2") if name == "left" else (("w3", "w4") if routing else ("w3",))}
            (host.dir / "upstream.key").write_text(markers[name])
            host.config.update(hostKey="capacity-" + name, providers={name: dict(endpoint=endpoint,
                    models=origin.models, maxParallel=len(host.aliases[name]), authentication="bearer",
                    apiKeyFile="upstream.key")})

            if routing:
                host.config["providers"][name]["sourceId"] = name

        def start(name):
            host = hosts[name]
            config = host.write("worker.json", host.config)
            summary = subprocess.run([*host.java, "-jar", host.jar, "--config", config, "--check"],
                                     cwd=host.dir, env=run.environment, capture_output=True, timeout=12, check=True)
            declared = json.loads(summary.stdout)
            check(declared["hostKey"] == host.config["hostKey"] and
                  declared["workers"] == len(host.aliases[name]) and
                  declared["providers"][name]["models"] == host.config["providers"][name]["models"]
                  and not host.status.exists() and all(key.encode() not in summary.stdout + summary.stderr
                  for key in (supplier, markers[name])), "Offline check failed or exposed credentials")
            if not run.chat_workers:
                check(not run.workers("chat-workers") and not any(origin.calls for origin in origins.values()),
                      "Offline validation made a registration or inference")
                proof["offlineCheck"] = True
            host.start_host(preserve=False)
            aliases = host.aliases[name]
            connected = host.connected(aliases)
            ids = [connected[a] for a in aliases]
            expected = {wid: host.config["providers"][name]["models"] for wid in ids}

            def projected():
                props = {r["workerId"]: r["workerProperties"] for r in run.workers("chat-workers")}
                for i, wid in enumerate(ids, 1):
                    fields = props.get(wid, {})
                    if (json.loads(fields.get("chat.models", "[]")) != expected[wid] or
                            fields.get("llm.hostKey") != host.config["hostKey"] or
                            (routing and fields.get("llm.source") != name) or
                            fields.get("llm.providerId") != name or fields.get("llm.replica") != str(i)):
                        return False
                    check(host.config["providers"][name]["endpoint"] not in json.dumps(fields)
                          and markers[name] not in json.dumps(fields), "Private Provider settings in properties")
                return True
            host.wait(projected, "new capacity Properties")
            return ids

        w1, w2 = start("left")
        if routing:
            ids = {"left": {w1, w2}, "right": set(start("right"))}
            check(len(set.union(*ids.values())) == len(run.workers("chat-workers")) == 4, "Source registration")
            with client(run.url, run.consumer_key) as sdk:
                exercise_sessions(sdk, stack, work, run, api, gate, markers, origins, ids, proof)
            return
        w3, = start("right")
        check(len({w1, w2, w3}) == len(run.workers("chat-workers")) == 3, "Incorrect shared supply")
        proof["sourcesVerified"] = True
        proof["modelsByWorkerId"] = {w1: [A, B], w2: [A, B], w3: [B, C]}
        proof["hosts"] = {name: dict(hostKey=h.config["hostKey"], provider=name) for name, h in hosts.items()}
        sdk = stack.enter_context(client(run.url, run.consumer_key))
        turns = proof["turns"]
        pending = {}

        def request(label, model, expected, *, hold=False):
            # Every request has an independent synthetic input. Never export raw inputs.
            prompt = markers["input"] + uuid4().hex + ("-hold" if hold else "")
            messages = [dict(role="user", content=prompt)]
            if not hold:
                row = measure(sdk, model, messages, expected, failures=() if expected else ("deadline", "execution"))
                turns[label] = row
                if not expected:
                    check(not row["workerId"] and row["outcome"] == "incomplete" and
                          all(prompt not in o.calls for o in origins.values()), "Blocked request reached a Provider")
                    return
                wid = row["workerId"]
            else:
                stream = stack.enter_context(sdk.messages.create(model=model, messages=messages,
                                                                 max_tokens=32, stream=True))
                headers = stream.response.headers
                wid = headers.get("x-xa-worker-id")
                check(wid in expected and headers.get("x-xa-message-id"), "Incorrect held Worker")
                events = iter(stream)
                first = next(events)
                check(first.type == "message_start" and first.message.model == model, "Wrong upstream model")
                check(any(e.type == "content_block_delta" and e.delta.type == "text_delta" and e.delta.text
                          for e in events), "Held stream had no prefix")
                turns[label] = dict(workerId=wid, model=model, messageId=headers["x-xa-message-id"])
            origin = right if wid == w3 else left
            slot = origin.calls.get(prompt)
            check(slot and slot.model == model and sum(prompt in o.calls for o in origins.values()) == 1,
                  "Upstream does not corroborate the Worker")
            if hold:
                check(not slot.ended.is_set(), "Upstream ended early")
                pending[label] = stream, events, slot
            else:
                check(slot.ended.wait(3) and slot.outcome == "complete", "Missing upstream completion")
            return wid

        def finish(label, close=False):
            stream, events, slot = pending.pop(label)
            if close:
                stream.close()
            else:
                slot.release.set()
                events = list(events)
                check(events and events[-1].type == "message_stop" and any(
                    e.type == "message_delta" and e.delta.stop_reason == "end_turn" for e in events),
                    "Held stream did not complete")
            expected = "closed" if close else "complete"
            check(slot.ended.wait(5) and slot.outcome == expected, "Unexpected upstream outcome")
            turns[label].update(outcome=expected, upstream=slot.outcome)

        def channel():
            tasks = api.http(run.url, "/api/v1/projects/chat/tasks")
            check(not tasks["truncated"] and len(tasks["tasks"]) == 1, "Expected one service Channel")
            return tasks["tasks"][0]["taskId"]

        proof["stage"] = "all-busy"
        request("exclusiveC", C, {w3})
        proof["channel"] = channel()
        first = request("a1", A, {w1, w2}, hold=True)
        request("a2", A, {w1, w2} - {first}, hold=True)
        request("wideOnRight", B, {w3}, hold=True)
        check((left.active, right.active) == (2, 1), "Missing overlap")
        request("blockedA", A, set())
        check((left.active, right.active) == (2, 1), "Blocked call disturbed active requests")
        finish("a1", close=True)
        check((left.active, right.active) == (1, 1), "Cancellation escaped one execution")
        request("wideOnLeft", B, {first}, hold=True)
        check((left.active, right.active) == (2, 1), "Cross-model reuse failed")
        finish("a2")
        finish("wideOnLeft")

        # A now has idle slots, but C can only run on the Worker still executing B.
        proof["stage"] = "scarcity"
        start_wait = monotonic()
        request("narrowWait", C, set())
        proof["narrowWaitMillis"] = round((monotonic() - start_wait) * 1000)
        finish("wideOnRight")
        request("narrowAfterRelease", C, {w3})

        proof["stage"] = "partial-outage"
        hosts["left"].stop_and_observe({"w1": w1, "w2": w2})
        request("rightB", B, {w3})
        request("rightC", C, {w3})
        request("offlineA", A, set())

        proof["stage"] = "change-models"
        hosts["right"].stop_and_observe({"w3": w3})
        hosts["right"].config["providers"]["right"]["models"] = [A, C]
        # Keep the origin capable of B. Only the Host and Matching can remove that eligibility.
        right.models = [A, B, C]
        check(start("right") == [w3], "Capability change altered identity")
        request("addedA", A, {w3})
        request("removedB", B, set())
        request("retainedC", C, {w3})
        check(channel() == proof["channel"], "Capability change replaced the RPC Channel")
        check(not pending and all(not o.active and not o.unexpected for o in origins.values()),
              "Unexpected invocation or active upstream after proof")
        check((left.peak, right.peak) == (2, 1), "Incorrect shared capacity peaks")
        check(sum(len(o.calls) for o in origins.values()) == sum(bool(row["workerId"]) for row in turns.values()),
              "Unaccounted upstream request")
        proof["peakByProvider"] = {name: o.peak for name, o in origins.items()}
        proof["afterRestart"] = {w3: [A, C]}
        for log in [work / "server.log", *(host.log for host in hosts.values())]:
            content = log.read_text()
            check(all(key not in content for key in (supplier, run.consumer_key, *markers.values())),
                  "Private input or credential in logs")


def exercise_sessions(sdk, stack, work, run, api, gate, markers, origins, ids, proof):
    """Use the same held-stream fixture for choice, borrowing and independent byte checks."""
    turns = proof["turns"]
    pending = {}
    all_ids = set.union(*ids.values())
    receipt_ids = set()

    def ready(*, both=False):
        wanted = all_ids - {turns[k]["workerId"] for k in pending}
        def observed():
            pool = api.http(run.url, "/api/v1/runtime-view/worker-groups/chat-workers/pools:observe",
                            {"poolName": "chat-model-target", "sampleLimit": 16})
            available = {r["workerId"] for r in pool["samples"] if r["ready"] and not r["expiredPending"]}
            return all(available & group for group in ids.values()) if both else wanted <= available
        run.wait_for(observed, 8, "ready source inventory at " + proof["stage"])

    def corroborate(label, headers, model, prompt, kind, preferred):
        wid, mid = headers["x-xa-worker-id"], headers["x-xa-message-id"]
        actual = headers["x-xa-source"]
        check(wid in ids[actual] and mid and mid not in receipt_ids, "Incorrect binding or duplicate execution")
        check(headers["x-xa-selection"] == kind and headers.get("x-xa-preferred-source") == preferred,
              f"Incorrect {kind} selection at {label}")
        if model in run.sources:
            check(actual in run.sources[model], "Outside allowed sources")
        if preferred:
            check((kind == "reused") == (preferred == actual), "Incorrect preference outcome")
        slot = origins[actual].calls[prompt]
        check(slot.model == model and sum(prompt in o.calls for o in origins.values()) == 1, "Upstream mismatch")
        receipt_ids.add(mid)
        turns[label] = dict(model=model, workerId=wid, messageId=mid, source=actual, selection=kind)
        return slot

    def finish(label, cancel=False):
        stream, events, slot = pending.pop(label)
        if cancel:
            stream.close()
        else:
            slot.release.set()
            tail = list(events)
            check(tail and tail[-1].type == "message_stop" and any(
                e.type == "message_delta" and e.delta.stop_reason == "end_turn" for e in tail), "Invalid SSE")
        check(slot.ended.wait(5) and slot.outcome == ("closed" if cancel else "complete"), "Provider exit")
        turns[label]["outcome"] = slot.outcome

    def request(label, session=None, kind="independent", preferred=None, *, model=B, hold=False, consumer=sdk):
        proof["stage"] = label
        prompt = markers["input"] + uuid4().hex + ("-hold" if hold else "")
        before = monotonic()
        stream = stack.enter_context(consumer.messages.create(
            model=model, messages=[dict(role="user", content=prompt)], max_tokens=32, stream=True,
            extra_headers={"X-XA-Session-Id": session} if session else {}))
        events = iter(stream)
        start = next(events)
        check(start.type == "message_start" and start.message.model == model and any(
            e.type == "content_block_delta" and e.delta.text == "首段" for e in events), "Wrong prefix")
        slot = corroborate(label, stream.response.headers, model, prompt, kind, preferred)
        turns[label]["firstTextMillis"] = round((monotonic() - before) * 1000)
        pending[label] = stream, events, slot
        if not hold:
            finish(label)
        return turns[label]["source"]

    def parallel(prefix, model, session=None, preferred=None):
        for i in range(3):
            if i:
                ready()
            kind = ("borrowed" if i == 2 else "reused") if preferred else "independent"
            request(prefix + str(i), session, kind, preferred, model=model, hold=True)
        check(sum(o.active for o in origins.values()) == len(pending), "Missing overlap")
        for i in range(3):
            finish(prefix + str(i))

    sid = uuid4().hex
    guard = request("anonymous", hold=True)
    ready()
    home = request("new", sid, "initial")
    ready(both=True)
    second = uuid4().hex
    other = request("second", second, "initial")
    check(home != other, "No rotation over ready sources")
    check(guard == other, "Expected rotation over available sources")
    with client(run.url, api.key) as admin:
        request("anotherCaller", sid, "initial", consumer=admin)
    # Keep one opposite-source call open for both comparisons so an idle Channel cannot park.
    ready()
    parallel("natural", C)
    ready()
    parallel("affinity", B, sid, home)
    ready()
    request("backHome", sid, "reused", home)
    ready()
    finish("anonymous")
    first = uuid4().hex
    slow = request("slowFirst", first, "initial", hold=True)
    ready(both=True)
    fast = request("firstComplete", first, "initial")
    check(slow != fast, "Expected two distinct parallel first sources")
    ready()
    finish("slowFirst")
    request("winner", first, "reused", fast)
    cancelled = uuid4().hex
    request("stop", cancelled, "initial", hold=True)
    finish("stop", cancel=True)
    request("afterStop", cancelled, "initial")
    request("onlyLeft", sid, model=A, hold=True)
    ready()
    request("shared", (sid if home == "left" else second), "reused", "left", hold=True)
    finish("shared")
    finish("onlyLeft")
    proof["stage"] = "body-boundaries"

    def boundary(size):
        label = str(size)
        prompt = markers["input"] + uuid4().hex
        body = dict(model=A, max_tokens=32, system="", tools=[dict(name="read", input_schema=dict(type="object"))],
                    messages=[dict(role="user", content="历史🙋"), dict(role="assistant", content="你好"),
                              dict(role="user", content=prompt)])
        def encode():
            return json.dumps(body, ensure_ascii=False, separators=(",", ":")).encode()
        padding = size - len(encode())
        body["system"] = '"' * (padding // 2) + "x" * (padding % 2)
        raw = encode()
        check(len(raw) == size, "Incorrect byte fixture")
        code, data, headers = gate.request("localhost", "POST", "/api/v1/llm/v1/messages", run.consumer_key,
                                           headers={"Content-Type": "application/json", "anthropic-version": "2023-06-01"},
                                           body=raw)
        headers = {k.lower(): v for k, v in headers.items()}
        if size > run.input_limit:
            check(code == 413 and "x-xa-message-id" not in headers and json.loads(data)["error"]["type"]
                  == "request_too_large", "Oversize request admitted or rejected by wrong boundary")
        else:
            check(code == 200 and json.loads(data)["stop_reason"] == "end_turn", f"HTTP {code} at {size}")
            slot = corroborate(label, headers, A, prompt, "independent", None)
            check(slot.digest == sha256(raw).digest() and slot.ended.wait(3) and slot.outcome == "complete",
                  "Long input changed in transit")
            turns[label]["outcome"] = slot.outcome
    from concurrent.futures import ThreadPoolExecutor
    with ThreadPoolExecutor(max_workers=2) as pool:
        list(pool.map(boundary, (262144, 262145, 524288, 1048576, 2097152, 2097153)))
    proof["peakByProvider"] = {k: o.peak for k, o in origins.items()}
    check(not pending and all(o.peak <= 2 and not o.active and not o.unexpected for o in origins.values())
          and sum(len(o.calls) for o in origins.values()) == len(turns), "Provider capacity or unique calls")
    logs = (work / "server.log").read_text()
    for row in turns.values():
        if row["outcome"] == "complete":
            line = "Messages verified messageId={messageId} model={model} workerId={workerId} upstreamStatus=200"
            check(logs.count(line.format(**row)) == 1, "Missing unique Runtime receipt")
    check(len(api.http(run.url, "/api/v1/projects/chat/tasks")["tasks"]) == 1, "Expected a single channel")
    proof.update(bodyLimit=run.input_limit, receipts=len(turns)-1)
