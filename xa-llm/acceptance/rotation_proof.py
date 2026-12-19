"""Real-time, three-generation rotation control for the packaged Runtime."""
from argparse import Namespace
from contextlib import ExitStack
import json
import secrets
import time
from uuid import uuid4

from builtin_proof import hold
from candidate_host import CandidateHost
from messages_proof import check, upstream
from sdk_evidence import client, measure
from shared_capacity import Origin
from standard_runtime import standard_runtime


def exercise_rotation(args, work, runtime, supplier):
    work.mkdir(mode=0o700)
    proof = {"redis": {}, "rounds": []}
    settings = Namespace(gateway_fixture=args.gateway_fixture, redis_image=args.redis_image,
                         rotate_service=True, provider_affinity=True, model_targets=[("local", 1), ("remote", 1)])
    keys = {k: secrets.token_hex(24) for k in ("local", "remote", "input")}
    origins = {k: Origin([k]) for k in ("local", "remote")}
    with ExitStack() as stack:
        def provider(gate, directory, model):
            url, _ = stack.enter_context(upstream(gate, keys[model], keys["input"], capacity=origins[model]))
            path = directory / (model + ".key")
            path.write_text(keys[model])
            path.chmod(0o600)
            return dict(endpoint=url, authentication="bearer", apiKeyFile=path.name, models=[model], maxParallel=1)

        def builtin(gate):
            path = work / "builtin.json"
            path.write_text(json.dumps(dict(hostKey="builtin", providers={"local": provider(gate, work, "local")})))
            return path

        api, run, witness, gate, _ = stack.enter_context(standard_runtime(
            settings, work, keys, proof, runtime, built_in=builtin))
        token = supplier(api, run, witness)
        host = CandidateHost(work, args.candidate_host, gate, token, {}, {}, api, run)
        stack.callback(host.stop)
        host.config.update(providers={"remote": provider(gate, host.dir, "remote")})
        host.aliases = {"remote": ("remote",)}
        host.start_host(preserve=False)
        remote = host.connected(("remote",))["remote"]
        sdk = stack.enter_context(client(run.url, api.key))

        def roster():
            return {w["workerProperties"]["llm.providerId"]: w["workerId"] for w in run.workers("chat-workers")}

        ids = roster()
        check(set(ids) == set(origins) and ids["remote"] == remote, "Unexpected rotation supply")

        def life():
            return api.http(run.url, "/api/v1/llm/configuration?include=lifecycle")["lifecycle"]

        def tasks():
            page = api.http(run.url, "/api/v1/projects/chat/tasks")
            check(not page["truncated"] and len(page["tasks"]) <= 2, "Unbounded physical Tasks")
            return {t["taskId"] for t in page["tasks"]}

        def until(predicate, limit):
            end = time.monotonic() + limit
            while time.monotonic() < end:
                state = life()
                if predicate(state):
                    return state
                check(state["state"] not in ("BLOCKED", "UNAVAILABLE"), "Rotation blocked")
                time.sleep(1)
            raise TimeoutError("Rotation failed to converge from " + state["state"])

        def turn(model):
            return measure(sdk, model, [dict(role="user", content=uuid4().hex)], {ids[model]}, max_tokens=32)

        def verify(message, expected):
            rows = api.http(run.url, "/api/v1/llm/usage?scope=global&messageId=" + message)["recent"]
            check(len(rows) == 1 and rows[0]["taskId"] == expected and rows[0]["terminalWritten"]
                  and rows[0]["receiptVerified"], "Physical Task and Usage differ")

        def memory():
            info = witness.client.info("memory")
            return {k: info[k] for k in ("used_memory", "used_memory_rss", "lazyfree_pending_objects")}

        def batch(task):
            started = time.monotonic()
            before = memory()
            for i in range(100):
                row = turn("local" if i % 2 else "remote")
            verify(row["messageId"], task)
            check(roster() == ids and life()["currentTaskId"] == task, "Task changed inside a short batch")
            proof["rounds"].append(dict(calls=100, elapsedMillis=round(1000 * (time.monotonic() - started)),
                                        before=before, after=memory()))
            print("Verified rotation batch", len(proof["rounds"]), flush=True)

        check(life()["state"] == "NOT_CREATED" and not tasks(), "Read created a Task")
        turn("remote")
        first = life()
        a = first["currentTaskId"]
        batch(a)
        # Observe one real maintenance tick, then hold an origin across the next. No clocks or Scores are rewritten.
        tick = until(lambda s: s["observedAt"] > first["observedAt"], 75)
        check(tick["currentTaskId"] == a, "First rotation was premature")
        time.sleep(max(0, tick["observedAt"] / 1000 + 48 - time.time()))
        with hold(sdk, keys, origins, "local", {ids["local"]}) as (_, message, _):
            second = until(lambda s: s["currentTaskId"] != a, 35)
            b = second["currentTaskId"]
            check(second["otherTaskId"] == a and second["otherUses"] == 1 and tasks() == {a, b},
                  "Lost in-flight generation")
            verify(turn("remote")["messageId"], b)
        verify(message, a)
        batch(b)
        check(not api.http(run.url, "/api/v1/llm/usage?messageId=" + message)["recent"],
              "Personal retention exceeded 100 calls")
        until(lambda s: not s.get("otherTaskId"), 140)
        check(tasks() == {b}, "First generation retained")
        verify(message, a)
        proof["firstPurge"] = memory()
        third = until(lambda s: s["currentTaskId"] != b, 135)
        c = third["currentTaskId"]
        check(len({a, b, c}) == 3, "Reused physical identity")
        batch(c)
        until(lambda s: not s.get("otherTaskId"), 140)
        check(tasks() == {c} and roster() == ids, "Second generation retained or Workers changed")
        calls = sum(len(o.calls) for o in origins.values())
        check(calls == 303 and all(not o.unexpected and not o.active for o in origins.values()), "Unexpected calls")
        proof.update(secondPurge=memory(), passed=True, generations=3, workers=len(ids), upstreamCalls=calls, crossedStream=True)
    return proof
