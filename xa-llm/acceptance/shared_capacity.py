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
from fixture_channels import approve_host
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
    left, right = Origin([A, B]), Origin([B, C])
    origins = {"left": left, "right": right}
    with ExitStack() as stack:
        hosts = {}
        for name in ("left", "right"):
            home = work / name
            home.mkdir()
            host = hosts[name] = CandidateHost(home, candidate, gate, supplier, {}, {}, api, run)
            stack.callback(host.stop)
            host.aliases = {}
            host.config.update(hostKey="capacity-" + name, providers={})

            aliases = ("w1", "w2") if name == "left" else ("w3",)
            origin = origins[name]
            endpoint, _ = stack.enter_context(upstream(gate, markers[name], capacity=origin))
            host.aliases[name] = aliases
            filename = name + ".key"
            (host.dir / filename).write_text(markers[name])
            host.config.update(requireQualifiedChannels=True, apiProviders=dict(origin=dict(
                    definitionId="metered", definitionRevision=1, addressMode="host", endpoint=endpoint,
                    authentication="bearer", modelMapping={m: m for m in (A, B, C)})))
            host.config["providers"][name] = dict(apiProvider="origin", models=list(origin.models),
                    maxParallel=len(aliases), apiKeyFile=filename)
            approve_host(host, "provider")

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
            host.start_host()
            connected = host.connected(tuple(aliases))

            def projected():
                props = {r["workerId"]: r["workerProperties"] for r in run.workers("chat-workers")}
                for alias, (p, ordinal) in aliases.items():
                    fields = props.get(connected[alias], {})
                    if (json.loads(fields.get("chat.models", "[]")) != providers[p]["models"] or
                            fields.get("llm.hostKey") != host.config["hostKey"] or
                            fields.get("llm.providerId") != p or fields.get("llm.replica") != str(ordinal)):
                        return False
                    check(host.config["apiProviders"]["origin"]["endpoint"] not in json.dumps(fields)
                          and not any(k in json.dumps(fields) for k in markers.values()), "Private Provider settings")
                return True
            host.wait(projected, "new capacity Properties")
            return [connected[a] for a in aliases]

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
            origin = left if wid in (w1, w2) else right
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

        proof["stage"] = "restart"
        hosts["right"].stop_and_observe({"w3": w3})
        check(start("right") == [w3], "Unchanged instance lost its Worker identity")
        proof["afterRestart"] = {w3: [B, C]}
        request("restartedB", B, {w3})

        proof["stage"] = "replace-instance"
        hosts["right"].stop_and_observe({"w3": w3})
        replacement = hosts["right"]
        previous = replacement.config["providers"].pop("right")
        replacement.config["providers"]["replacement"] = dict(previous, models=[A, C])
        replacement.aliases = {"replacement": ("w4",)}
        # Keep the origin capable of B. Only the Host and Matching can remove that eligibility.
        right.models = [A, B, C]
        w4, = start("right")
        check(w4 not in (w1, w2, w3), "Replacement reused a previous Worker")
        request("addedA", A, {w4})
        request("removedB", B, set())
        request("retainedC", C, {w4})
        check(channel() == proof["channel"], "Capability change replaced the RPC Channel")
        check(not pending and all(not o.active and not o.unexpected for o in origins.values()),
              "Unexpected invocation or active upstream after proof")
        check((left.peak, right.peak) == (2, 1), "Incorrect shared capacity peaks")
        check(sum(len(o.calls) for o in origins.values()) == sum(bool(row["workerId"]) for row in turns.values()),
              "Unaccounted upstream request")
        proof["peakByProvider"] = {name: o.peak for name, o in origins.items()}
        proof["afterReplacement"] = {w4: [A, C]}
        for log in [work / "server.log", *(host.log for host in hosts.values())]:
            content = log.read_text()
            check(all(key not in content for key in (supplier, run.login_key, run.consumer_key, *markers.values())),
                  "Private input or credential in logs")
