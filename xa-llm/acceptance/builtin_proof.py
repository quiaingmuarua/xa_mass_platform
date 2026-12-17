"""Static XA LLM supply on the standard Runtime. Only isolated, owned fixtures."""
from argparse import Namespace
from contextlib import ExitStack, contextmanager
from hashlib import sha256
import json
import secrets
from uuid import uuid4

from candidate_host import CandidateHost
from messages_proof import FIXTURE_MODEL, check, exercise, upstream
from sdk_evidence import client
from shared_capacity import A, B, C, Origin
from standard_runtime import standard_runtime


def prove(args, work, runtime, consumers, supplier):
    return {name: scenario(args, work / name, runtime, consumers, supplier, name == "mixed")
            for name in ("local", "mixed")}


def scenario(args, work, runtime, consumers, supplier, mixed, inspect=None):
    work.mkdir(mode=0o700)
    proof = {"redis": {}, "stage": "setup"}
    keys = {k: secrets.token_hex(24) for k in ("left", "right", "input", "native", "session")}
    targets = [(A, 2), (B, 3)] if mixed else [(A, 4), (B, 6), (C, 2), (FIXTURE_MODEL, 1)]
    settings = Namespace(**vars(args), model_targets=targets, provider_affinity=mixed, long_context=True,
                         local_only=not mixed, model_aliases={A: ["claude-sonnet-5"]})
    origins = {"left": Origin([A, B]), "right": Origin([B] if mixed else [B, C])}
    host_key = "runtime-main"
    fixtures = {}

    with ExitStack() as stack:
        def configure(gate):
            providers = {}
            for name, count in (("left", 2 if mixed else 4), ("right", 2), ("native", 1)):
                if mixed and name != "left":
                    continue
                origin = origins.get(name)
                if name == "right":
                    endpoint, fixtures[name] = stack.enter_context(upstream(None, None, keys["input"], capacity=origin))
                    providers[name] = dict(endpoint=endpoint, models=origin.models, maxParallel=count)
                    continue
                endpoint, fixtures[name] = stack.enter_context(upstream(gate, keys[name], keys["input"], capacity=origin))
                path = work / (name + ".key")
                path.write_text(keys[name])
                path.chmod(0o600)
                providers[name] = dict(endpoint=endpoint, authentication="bearer", apiKeyFile=path.name,
                                       models=origin.models if origin else [FIXTURE_MODEL], maxParallel=count)
            file = work / "builtin.json"
            file.write_text(json.dumps(dict(hostKey=host_key, providers=providers)))
            return file

        api, run, witness, gate, _ = stack.enter_context(
            standard_runtime(settings, work, keys, proof, runtime, built_in=configure))
        user = consumers(api, run, witness)
        run.check_access(user, proof)
        check(not api.http(run.url, "/api/v1/projects/chat/tasks")["tasks"]
              and not any(f[0] for f in fixtures.values()), "Startup issued an inference")
        proof["stage"] = "identity"
        expected = {("left", str(n)) for n in range(1, 3 if mixed else 5)}
        if not mixed:
            expected.update({("right", "1"), ("right", "2"), ("native", "1")})

        def inventory():
            rows = [w for w in run.workers("chat-workers") if w["endpointManagerId"] == "system-builtin"]
            found = {}
            for row in rows:
                p = row["workerProperties"]
                if p.get("llm.hostKey") != host_key:
                    continue
                name = p["llm.providerId"]
                models = origins[name].models if name in origins else [FIXTURE_MODEL]
                check(json.loads(p["chat.models"]) == models, "Unexpected local capability")
                found[(name, p["llm.replica"])] = row["workerId"]
            return found if set(found) == expected and len(set(found.values())) == len(rows) == len(expected) else {}

        run.wait_for(inventory, 15, "complete built-in roster")
        roster = inventory()
        ids = {key: [roster[pair] for pair in sorted(roster) if pair[0] == key] for key in origins}
        local = list(roster.values())
        check(set(run.observe("/endpoint-managers/system-builtin/workers:network-observe", local).values()) ==
              {"unknown"}, "Local routes reported a network connection")
        if mixed:
            token = supplier(api, run, witness)
            host = CandidateHost(work, args.candidate_host, gate, token, {}, {}, api, run)
            stack.callback(host.stop)
            endpoint, _ = stack.enter_context(upstream(gate, keys["right"], keys["input"], capacity=origins["right"]))
            (host.dir / "remote.key").write_text(keys["right"])
            host.config.update(hostKey="external", providers={"left": dict(endpoint=endpoint, authentication="bearer",
                               apiKeyFile="remote.key", models=[B], maxParallel=1)})
            host.aliases = {"left": ("remote",)}
            host.start_host(preserve=False)
            ids["right"] = [host.connected(("remote",))["remote"]]
            proof["hostJarSha256"] = json.loads((args.candidate_host / "manifest.json").read_text())["sha256"]["llm-worker.jar"]
        else:
            proof["native"] = {}
            exercise(work, run, gate, roster[("native", "1")], keys["input"], fixtures["native"], proof["native"])
        sdk = stack.enter_context(client(run.url, api.key))
        check([m.id for m in sdk.models.list(limit=1000).data] ==
              [A, "claude-sonnet-5", *(k for k, _ in targets[1:])], "Model discovery")
        check_capacity(run, api, sdk, keys, ids, origins, mixed, proof)
        if not mixed:
            proof["stage"] = "private-body"
            verify_input_limit(run, gate, keys["input"], origins["left"], ids["left"])
            proof["inputLimit"] = run.input_limit
            path = work / "builtin.json"
            config = json.loads(path.read_text())
            for count in (2, 4):
                proof["stage"] = f"stopped-resize-{count}"
                check(all(o.active == 0 for o in origins.values()), "Origin still active")
                config["providers"]["left"]["maxParallel"] = count
                run.replace_stopped_config(lambda: path.write_text(json.dumps(config)))
                check(not api.http(run.url, "/api/v1/llm/usage")["recent"], "Usage survived restart")
                check(roster == inventory(), "Lost stable registrations")
                expected_ids = set(ids["left"][:count])
                def eligible():
                    states = run.observe("/worker-groups/chat-workers/workers:scheduling-observe", local)
                    return ({i for i in ids["left"] if states.get(i) == "hot-score-overdue"} == expected_ids
                            and all(states.get(i) in ("cold", "recovery") for i in ids["left"][count:])
                            and all(states.get(i) == "hot-score-overdue" for i in ids["right"]))
                run.wait_for(eligible, 25, "eligibility of the current deployment only")
                with client(run.url, api.key) as fresh:
                    saturate(fresh, keys, origins, A, expected_ids)
                    saturate(fresh, keys, origins, C, set(ids["right"]))
            proof["deploymentCapacity"] = [4, 2, 4]
        if inspect:
            inspect(api, run, gate)
        if mixed:
            host.stop_and_observe({"remote": ids["right"][0]})
            with client(run.url, user) as fresh:
                saturate(fresh, keys, origins, A, set(ids["left"]))
            proof["independentExit"] = True
        check(roster == inventory(), "Maintenance changed the installed Worker roster")
        check(len(api.http(run.url, "/api/v1/projects/chat/tasks")["tasks"]) == 1, "Multiple inference channels")
        check(not any(value in (work / "server.log").read_text() for value in (*keys.values(), user, api.key)),
              "Runtime disclosed private inputs")
    proof.update(passed=True, stage="complete")
    return proof


def verify_input_limit(run, gate, marker, origin, workers):
    prompt = marker + uuid4().hex
    body = dict(model=A, messages=[dict(role="user", content=prompt)], max_tokens=32, system="")
    raw = json.dumps(body, separators=(",", ":")).encode()
    raw = raw[:-2] + b"x" * (run.input_limit - len(raw)) + raw[-2:]
    for payload, expected in [(raw, 200), (raw + b" ", 413)]:
        code, _, headers = gate.request("localhost", "POST", "/api/v1/llm/v1/messages", run.consumer_key,
                                       headers={"Content-Type": "application/json", "anthropic-version": "2023-06-01"},
                                       body=payload)
        check(code == expected, "Input budget changed")
        if expected == 200:
            check({k.lower(): v for k, v in headers.items()}["x-xa-worker-id"] in workers
                  and origin.calls[prompt].digest == sha256(raw).digest(), "Large input changed in transit")
    check(not origin.unexpected, "Oversized input reached origin")


@contextmanager
def hold(sdk, keys, origins, model, expected, *, session=None, kind="independent"):
    prompt = keys["input"] + uuid4().hex + "-hold"
    with sdk.messages.create(model=model, messages=[dict(role="user", content=prompt)], max_tokens=32,
                             stream=True, extra_headers={"X-XA-Session-Id": session} if session else {}) as stream:
        headers = stream.response.headers
        worker = headers["x-xa-worker-id"]
        check(worker in expected and headers["x-xa-selection"] == kind, f"Unexpected {kind} binding")
        events = iter(stream)
        check(next(events).type == "message_start" and any(
            e.type == "content_block_delta" and e.delta.text == "首段" for e in events), "Missing early prefix")
        slot, = [origin.calls[prompt] for origin in origins.values() if prompt in origin.calls]
        check(not slot.ended.is_set() and slot.model == model, "Wrong or completed upstream")
        try:
            yield worker, headers["x-xa-message-id"], kind
        finally:
            slot.release.set()
            tail = list(events)
            check(tail and tail[-1].type == "message_stop" and slot.ended.wait(5)
                  and slot.outcome == "complete", "Missing native terminal")


def saturate(sdk, keys, origins, model, expected):
    with ExitStack() as stack:
        live = [stack.enter_context(hold(sdk, keys, origins, model, expected)) for _ in expected]
        check({w for w, _, _ in live} == expected, "Concurrent work missed or repeated a Worker")
        return live


def check_capacity(run, api, sdk, keys, ids, origins, mixed, proof):
    left, right = set(ids["left"]), set(ids["right"])
    proof["stage"] = "overlap"
    turns = saturate(sdk, keys, origins, B, left | right)
    turns.extend(saturate(sdk, keys, origins, A, left))
    if mixed:
        # Hold real requests to force the first choice. Keep one call active while the pool refills.
        sid, other = keys["session"], uuid4().hex

        def ready(expected):
            def observed():
                pool = api.http(run.url, "/api/v1/runtime-view/worker-groups/chat-workers/pools:observe",
                                {"poolName": "chat-model-target", "sampleLimit": 16})
                return expected <= {r["workerId"] for r in pool["samples"] if r["ready"] and not r["expiredPending"]}
            run.wait_for(observed, 10, "ready supply before affinity check")

        @contextmanager
        def turn(allowed, session=None, kind="independent", model=B):
            with hold(sdk, keys, origins, model, allowed, session=session, kind=kind) as row:
                turns.append(row)
                yield row[0]

        proof["stage"] = "bidirectional-borrow"
        with turn(left, model=A), turn(left, model=A):
            with turn(right, sid, "initial"):
                pass
        with turn(left, model=A) as anchor:
            ready(right | (left - {anchor}))
            with turn(right, sid, "reused"):
                with turn(left, other, "initial"):
                    pass
                ready(left - {anchor})
                with turn(left, sid, "borrowed"):
                    pass
        with turn(left, model=A), turn(left, model=A):
            ready(right)
            with turn(right, other, "borrowed"):
                pass
        with turn(left, model=A) as anchor:
            ready(right | (left - {anchor}))
            with turn(right, sid, "reused"), turn(left, other, "reused"):
                pass
    else:
        turns.extend(saturate(sdk, keys, origins, C, right))
    check(all(o.peak == len(ids[k]) and o.active == 0 and not o.unexpected for k, o in origins.items())
          and sum(len(o.calls) for o in origins.values()) == len(turns), "Capacity or replay mismatch")
    path = "/api/v1/llm/usage"
    run.wait_for(lambda: api.http(run.url, path)["summary"]["active"] == 0, 10, "Usage settlement")
    rows = {r["messageId"]: r for r in api.http(run.url, path)["recent"] if r.get("messageId")}
    for wid, mid, kind in turns:
        row = rows[mid]
        check(row["workerId"] == wid and row["selection"] == kind and row["receiptVerified"]
              and row["terminalWritten"] and row["outcome"] == "completed"
              and row["tokens"]["output"] == 1 and row["tokens"]["input"] == 2, "Incomplete Usage")
        if mixed:
            check(row["provider"] == ("runtime-main/left" if wid in left else "external/left"), "Host identity")
    proof.update(usageReceipts=len(turns), peakByProvider={k: o.peak for k, o in origins.items()},
                 borrowed=sum(k == "borrowed" for _, _, k in turns))
