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
    routing = run.provider_affinity
    left = Origin([A, B])
    right = Origin([B] if routing else [B, C])
    origins = {"left": left, "right": right}
    if routing:
        origins["extra"] = Origin([B])
    with ExitStack() as stack:
        hosts = {}
        for name in ("left", "right"):
            home = work / name
            home.mkdir()
            host = hosts[name] = CandidateHost(home, candidate, gate, supplier, {}, {}, api, run)
            stack.callback(host.stop)
            host.aliases = {}
            host.config.update(hostKey="capacity-" + name, providers={})
        coordinates = {}

        def add(name, origin, provider, aliases):
            host = hosts[name]
            endpoint, _ = stack.enter_context(upstream(gate, markers[origin], markers["input"],
                                                      capacity=origins[origin]))
            host.aliases[provider] = aliases
            filename = provider + ".key"
            (host.dir / filename).write_text(markers[origin])
            host.config["providers"][provider] = dict(endpoint=endpoint, models=origins[origin].models,
                    maxParallel=len(aliases), authentication="bearer", apiKeyFile=filename)
            coordinates[origin] = host.config["hostKey"] + "/" + provider

        add("left", "left", "p1" if routing else "left", ("w1", "w2"))
        add("right", "right", "p1" if routing else "right", ("w3", "w4") if routing else ("w3",))
        if routing:
            add("left", "extra", "p2", ("w5", "w6"))

        def start(name):
            host = hosts[name]
            config = host.write("worker.json", host.config)
            summary = subprocess.run([*host.java, "-jar", host.jar, "--config", config, "--check"],
                                     cwd=host.dir, env=run.environment, capture_output=True, timeout=12, check=True)
            declared = json.loads(summary.stdout)
            providers = host.config["providers"]
            aliases = {alias: (p, i) for p, names in host.aliases.items() for i, alias in enumerate(names, 1)}
            check(declared["hostKey"] == host.config["hostKey"] and
                  declared["workers"] == len(aliases) and
                  all(declared["providers"][p]["models"] == row["models"] for p, row in providers.items())
                  and not host.status.exists() and all(key.encode() not in summary.stdout + summary.stderr
                  for key in (supplier, *markers.values())), "Offline check failed or exposed credentials")
            if not run.chat_workers:
                check(not run.workers("chat-workers") and not any(origin.calls for origin in origins.values()),
                      "Offline validation made a registration or inference")
                proof["offlineCheck"] = True
            host.start_host(preserve=False)
            connected = host.connected(tuple(aliases))

            def projected():
                props = {r["workerId"]: r["workerProperties"] for r in run.workers("chat-workers")}
                for alias, (p, ordinal) in aliases.items():
                    fields = props.get(connected[alias], {})
                    if (json.loads(fields.get("chat.models", "[]")) != providers[p]["models"] or
                            fields.get("llm.hostKey") != host.config["hostKey"] or
                            fields.get("llm.providerId") != p or fields.get("llm.replica") != str(ordinal)):
                        return False
                    check(providers[p]["endpoint"] not in json.dumps(fields)
                          and not any(k in json.dumps(fields) for k in markers.values()), "Private Provider settings")
                return True
            host.wait(projected, "new capacity Properties")
            return [connected[a] for a in aliases]

        if routing:
            w1, w2, w5, w6 = start("left")
            ids = {"left": {w1, w2}, "extra": {w5, w6}}

            def join(expand=False):
                if expand:
                    right_host = hosts["right"]
                    right_host.stop_and_observe({alias: run.chat_workers[alias] for alias in ("w3", "w4")})
                    right_host.config["providers"]["p1"]["maxParallel"] = 3
                    right_host.aliases["p1"] = ("w3", "w4", "w7")
                added = set(start("right"))
                check(ids.get("right", set()) <= added, "Reconnection changed identities")
                ids["right"] = added
                count = 7 if expand else 6
                check(len(set.union(*ids.values())) == len(run.workers("chat-workers")) == count, "Provider identity")
                return count

            with client(run.url, run.consumer_key) as sdk, client(run.url, api.key) as admin:
                exercise_sessions(sdk, admin, stack, work, run, api, gate, markers, origins, ids, coordinates, join, proof)
            for host in hosts.values():
                check(all(k not in host.log.read_text() for k in (supplier, *markers.values())), "Host log exposure")
            return
        w1, w2 = start("left")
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


def exercise_sessions(sdk, admin, stack, work, run, api, gate, markers, origins, ids, coordinates, join, proof):
    """One channel, two Hosts and three separately authenticated origins."""
    turns = proof["turns"]
    pending = {}
    receipt_ids = set()
    owner = {coordinate: name for name, coordinate in coordinates.items()}

    def ready():
        wanted = set.union(*ids.values()) - {turns[k]["workerId"] for k in pending}

        def observed():
            pool = api.http(run.url, "/api/v1/runtime-view/worker-groups/chat-workers/pools:observe",
                            {"poolName": "chat-model-target", "sampleLimit": 16})
            available = {r["workerId"] for r in pool["samples"] if r["ready"] and not r["expiredPending"]}
            return wanted <= available
        run.wait_for(observed, 10, "ready Provider inventory at " + proof["stage"])

    def corroborate(label, headers, model, prompt, kind, preferred, privileged=False):
        wid, mid = headers["x-xa-worker-id"], headers["x-xa-message-id"]
        actual, = [name for name, workers in ids.items() if wid in workers]
        check(mid and mid not in receipt_ids, "Duplicate execution")
        check(headers["x-xa-selection"] == kind, f"Incorrect {kind} selection at {label}")
        check(headers.get("x-xa-provider") == (coordinates[actual] if privileged else None) and
              headers.get("x-xa-preferred-provider") == (coordinates.get(preferred) if privileged else None),
              "Missing, disclosed or incorrect Provider details")
        if preferred:
            check((kind == "reused") == (preferred == actual), "Incorrect preference outcome")
        slot = origins[actual].calls[prompt]
        check(slot.model == model and sum(prompt in o.calls for o in origins.values()) == 1, "Upstream mismatch")
        receipt_ids.add(mid)
        turns[label] = dict(model=model, workerId=wid, messageId=mid, provider=coordinates[actual], selection=kind)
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

    def request(label, session=None, kind="independent", preferred=None, *, model=B, hold=False, consumer=None,
                alias=None):
        proof["stage"] = label
        consumer = consumer or admin
        prompt = markers["input"] + uuid4().hex + ("-hold" if hold else "")
        before = monotonic()
        stream = stack.enter_context(consumer.messages.create(
            model=alias or model, messages=[dict(role="user", content=prompt)], max_tokens=32, stream=True,
            extra_headers={"X-XA-Session-Id": session} if session else {}))
        headers = stream.response.headers
        check(headers.get("x-xa-requested-model") == alias and
              headers.get("x-xa-resolved-model") == (model if alias else None), "Incorrect alias diagnostics")
        events = iter(stream)
        start = next(events)
        check(start.type == "message_start" and start.message.model == model and any(
            e.type == "content_block_delta" and e.delta.text == "首段" for e in events), "Wrong prefix")
        slot = corroborate(label, stream.response.headers, model, prompt, kind, preferred, consumer is admin)
        turns[label]["firstTextMillis"] = round((monotonic() - before) * 1000)
        pending[label] = stream, events, slot
        if not hold:
            finish(label)
        return owner[turns[label]["provider"]]

    def channel():
        tasks = api.http(run.url, "/api/v1/projects/chat/tasks")
        check(len(tasks["tasks"]) == 1 and not tasks["truncated"], "Expected one inference Task")
        return tasks["tasks"][0]["taskId"]

    alias, = run.aliases[B]
    path = "/api/v1/llm/usage"
    peer = stack.enter_context(client(run.url, run.peer_key))
    check(api.http(run.url, path)["summary"]["started"] == 0, "Usage read or access denial counted as inference")
    check(gate.request("localhost", "POST", path, run.consumer_key, body="{}")[0] == 404
          and gate.request("localhost", "GET", path + "/other", run.consumer_key)[0] == 404,
          "Usage ingress widened")
    listing = sdk.models.list(limit=1000)
    check([m.id for m in listing.data] == [A, B, alias] and B in listing.data[-1].display_name
          and not listing.has_more, "Incorrect gateway discovery")
    check(not api.http(run.url, "/api/v1/projects/chat/tasks")["tasks"], "Discovery activated inference")
    proof["discovery"] = [m.id for m in listing.data]
    # Keep one ordinary Pro call active so the inference Channel cannot park between observations.
    check(request("anchor", model=A, hold=True, consumer=sdk) == "left", "Pro qualification")
    proof["channel"] = channel()
    ready()
    # Occupy the entire first Host without session headers, regardless of random draw order.
    for i in range(3):
        request(f"fill{i}", hold=True, consumer=peer if i == 0 else sdk)
    check((origins["left"].active, origins["extra"].active) == (2, 2), "Missing shared model occupancy")
    proof["workers"] = join()
    ready()
    sid, race = markers["session"], uuid4().hex
    check(request("initial", sid, "initial", alias=alias) == "right", "Newly joined Provider was not used")
    ready()
    check(request("slow", race, "initial", hold=True) == "right", "Wrong first binding")
    request("peer", sid, "reused", "right", hold=True)
    finish("fill0")
    ready()
    winner = request("fast", race, "initial")
    check(winner != "right", "Concurrent first calls need distinct origins")
    for label in ("slow", "peer", "fill1", "fill2"):
        finish(label)
    ready()
    request("raceWinner", race, "reused", winner)
    for i in range(10):
        ready()
        request(f"repeat{i}", sid, "reused", "right")
    ready()
    second = request("isolated", sid, "initial", consumer=sdk)
    request("switch", sid, "initial", model=A)
    ready()
    request("return", sid, "reused", "right", hold=True)
    request("otherUser", sid, "reused", second, hold=True, consumer=sdk)
    finish("return")
    finish("otherUser")
    ready()
    for i in range(4):
        request(f"parallel{i}", sid, "reused" if i < 2 else "borrowed", "right", hold=True)
    check(len({turns[f"parallel{i}"]["workerId"] for i in range(4)}) == 4 and
          sum(o.active for o in origins.values()) == 5, "Missing independent parallel work")
    for i in range(4):
        finish(f"parallel{i}")
    ready()
    request("backHome", sid, "reused", "right")
    cancelled = uuid4().hex
    request("stop", cancelled, "initial", hold=True)
    finish("stop", cancel=True)
    request("afterStop", cancelled, "initial")
    finish("anchor")
    proof["stage"] = "scale-and-reconnect"
    proof["expandedWorkers"] = join(expand=True)
    request("afterReconnect", model=A, hold=True, consumer=sdk)
    ready()
    for i in range(3):
        request(f"expanded{i}", sid, "reused", "right", hold=True)
    check(origins["right"].active == 3, "Expanded replica not used by the existing session")
    for i in range(3):
        finish(f"expanded{i}")
    finish("afterReconnect")
    check(channel() == proof["channel"], "Provider change replaced the Task")
    proof["stage"] = "body-boundaries"

    def boundary(size):
        label = str(size)
        prompt = markers["input"] + uuid4().hex
        name = alias if size == 1048576 else A
        body = dict(model=name, max_tokens=32, system="", tools=[dict(name="read", input_schema=dict(type="object"))],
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
            resolved = B if name == alias else A
            slot = corroborate(label, headers, resolved, prompt, "independent", None)
            body["model"] = resolved
            check(slot.digest == sha256(encode()).digest() and slot.ended.wait(3) and slot.outcome == "complete",
                  "Long input changed in transit")
            turns[label]["outcome"] = slot.outcome
    from concurrent.futures import ThreadPoolExecutor
    with ThreadPoolExecutor(max_workers=2) as pool:
        list(pool.map(boundary, (262144, 262145, 524288, 1048576, 2097152, 2097153)))
    proof["peakByProvider"] = {k: o.peak for k, o in origins.items()}
    check(not pending and proof["peakByProvider"] == {"left": 2, "extra": 2, "right": 3}
          and all(not o.active and not o.unexpected for o in origins.values())
          and sum(len(o.calls) for o in origins.values()) == len(turns), "Provider capacity or unique calls")
    logs = (work / "server.log").read_text()
    check(not any(token in logs for token in (sid, race, cancelled, *markers.values())), "Runtime log exposure")
    for row in turns.values():
        if row["outcome"] == "complete":
            line = "Messages verified messageId={messageId} model={model} workerId={workerId} upstreamStatus=200"
            check(logs.count(line.format(**row)) == 1, "Missing unique Runtime receipt")
    check(len(api.http(run.url, "/api/v1/projects/chat/tasks")["tasks"]) == 1, "Expected a single channel")
    def usage(query="", key=None):
        code, raw, headers = gate.request("localhost", "GET", path + query, key or api.key)
        check(code == 200 and "no-store" in {v for k, v in headers.items() if k.lower() == "cache-control"},
              f"Usage read HTTP {code} or cacheable")
        check(not any(secret.encode() in raw for secret in
                      (sid, race, cancelled, *markers.values(), run.consumer_key, run.peer_key, api.key)),
              "Private request data in usage")
        return json.loads(raw)

    run.wait_for(lambda: usage("?scope=global")["summary"]["active"] == 0, 10, "Usage drain")
    report = usage("?scope=global")
    rows = {r["messageId"]: r for r in report["recent"] if r.get("messageId")}
    check(set(rows) == receipt_ids and report["summary"]["outcomes"]["rejected"] == 1
          and report["summary"]["finished"] == len(turns) + 1, "Usage count or identity mismatch")
    for label, turn in turns.items():
        row = rows[turn["messageId"]]
        check(all(row[k] == turn[k] for k in ("model", "workerId", "selection", "provider")), "Wrong usage binding")
        if turn["outcome"] == "complete":
            check(row["outcome"] == "completed" and row["submitted"] and row["receiptVerified"]
                  and row["terminalWritten"] and row["tokens"]["input"] == 2
                  and row["tokens"]["output"] == int(row["streaming"])
                  and (row.get("firstTextMs") is not None) == row["streaming"], "Incomplete usage evidence")
        else:
            check(row["outcome"] != "completed", "Cancellation counted as success")
    mine = usage(key=run.consumer_key)["recent"]
    other = usage(key=run.peer_key)["recent"]
    check(len(other) == 1 and other[0]["messageId"] == turns["fill0"]["messageId"]
          and all(r["userId"] == "consumer" for r in mine)
          and not any("provider" in r or "preferredProvider" in r for r in mine + other),
          "Cross-user or Provider disclosure")
    check(not usage("?messageId=" + other[0]["messageId"], run.consumer_key)["recent"], "Search escaped caller")
    api.http(run.url, path + "?scope=global", key=run.consumer_key, expected=403)
    api.http(run.url, path + "?userId=peer1", key=run.consumer_key, expected=400)
    by_model = usage("?scope=global&model=" + B)
    check(by_model["summary"]["finished"] == sum(t["model"] == B for t in turns.values())
          and rows[turns["initial"]["messageId"]]["requestedModel"] == alias, "Alias split totals")
    totals = usage("?scope=global&view=users")["users"]
    check({r["userId"] for r in totals} == {"root1", "consumer", "peer1"}
          and sum(r["summary"]["finished"] for r in totals) == len(turns) + 1
          and sum(len(o.calls) for o in origins.values()) == len(turns), "Usage read changed workload")
    proof.update(bodyLimit=run.input_limit, receipts=len(turns)-1,
                 usage=dict(finished=report["summary"]["finished"], users=len(totals), correlated=len(rows)))
