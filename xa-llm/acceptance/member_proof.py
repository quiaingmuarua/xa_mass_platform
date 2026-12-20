"""Delegated creation through the packaged site ingress and controlled Messages origins."""
from contextlib import ExitStack, contextmanager
import json
import secrets
import time
from types import SimpleNamespace

from candidate_host import CandidateHost
from messages_proof import check, upstream
from sdk_evidence import client
from shared_capacity import A, B, C, Origin
from standard_runtime import standard_runtime

MEMBERS = "/api/v1/llm/members"
USAGE = "/api/v1/llm/usage"


@contextmanager
def member_world(args, work, runtime, supplier, proof):
    work.mkdir()
    markers = {name: secrets.token_hex(24) for name in ("input", A, B, C)}
    settings = SimpleNamespace(gateway_fixture=args.gateway_fixture, redis_image=args.redis_image, members_fixture=True,
                               model_targets=[(A, 2), (B, 1), (C, 1)], model_aliases={C: ["private-alias"]})
    with standard_runtime(settings, work, markers, proof, runtime) as (api, run, witness, gate, _), ExitStack() as stack:
        host = CandidateHost(work, args.candidate_host, gate, supplier(api, run, witness), {}, {}, api, run)
        host.aliases = {A: ("a1", "a2"), B: ("b1",), C: ("c1",)}
        host.config["providers"] = {}
        origins = {}
        for model, names in host.aliases.items():
            origins[model] = Origin([model])
            url, _ = stack.enter_context(upstream(gate, markers[model], markers["input"], capacity=origins[model]))
            filename = model + ".key"
            (host.dir / filename).write_text(markers[model])
            host.config["providers"][model] = dict(endpoint=url, models=[model], maxParallel=len(names),
                                                   authentication="bearer", apiKeyFile=filename)
        stack.callback(host.stop)
        host.start_host(preserve=False)
        host.connected(("a1", "a2", "b1", "c1"))
        check(len(set(run.chat_workers.values())) == 4, "Expected four verified channels")
        yield api, run, witness, gate, origins
        run.check_businesses()


def exercise_members(args, work, runtime, supplier):
    proof = {"redis": {}}
    with member_world(args, work, runtime, supplier, proof) as (api, run, witness, gate, origins):
        def http(key, path, body=None, expected=200, method=None):
            # Exercise authorization, not the shared ingress burst limit. Never replay a write.
            time.sleep(1 / gate.config.admin_requests_per_second)
            return api.http(run.url, path, body, key=key, expected=expected, method=method)

        http(api.key, "/api/v1/users", dict(userId="owner", displayName="Manager", role="llm-admin",
                                           projectIds=["chat"]))
        manager = http(api.key, "/api/v1/users/owner/access-key", method="POST")["accessKey"]
        witness.add_credentials({"manager": manager})

        def custom(user, role, grants):
            definition = dict(id=role, label=role, permissions=grants)
            created = http(api.key, "/api/v1/roles", definition, 201)
            check("platform.use" not in created["permissions"], "Custom role acquired platform access")
            http(api.key, "/api/v1/roles", definition, 409)
            http(api.key, "/api/v1/users", dict(userId=user, displayName=user, role=role,
                                              projectIds=["chat"] if "chat.use" in grants else []))
            key = http(api.key, f"/api/v1/users/{user}/access-key", method="POST")["accessKey"]
            witness.add_credentials({user: key})
            check(http(key, "/api/v1/me")["role"] == created, "Role publication differed")
            return key

        lead = custom("lead1", "team-lead", ["chat.use", "chat.members.create"])
        observer = custom("view1", "runtime-observer", ["runtime.view"])
        reviewer = custom("both1", "model-reviewer", ["chat.use", "runtime.view"])
        reader = custom("read1", "model-reader", ["chat.use"])
        for key in (manager, lead):
            catalog = http(key, "/api/v1/llm/catalog")
            check(catalog["canCreateMembers"] and set(catalog["memberModels"]) == {A, B}
                  and catalog["memberCodingOnlyModels"] == [], "Member access differs")
        for key in (reader, reviewer):
            catalog = http(key, "/api/v1/llm/catalog")
            check("memberModels" not in catalog and "canCreateMembers" not in catalog, "Unpermitted delegation")
            http(key, MEMBERS, dict(userId="nope1", displayName="Denied"), 403)
        http(observer, "/api/v1/llm/catalog", expected=403)
        http(reviewer, "/api/v1/llm/configuration")
        for key in (observer, reviewer):
            http(key, "/api/v1/runtime-view/worker-pools/summary")
            sample = http(key, "/api/v1/runtime-view/worker-groups/chat-workers/workers:preview", 100)
            check(len(sample["workers"]) == 4 and all(not w["platformProperties"]
                  and set(w["workerProperties"]) == {"llm.hostKey", "llm.providerId", "llm.replica", "chat.models"}
                  for w in sample["workers"]), "Worker capability projection")
        for key in (reader, lead, observer, reviewer):
            for path in ("users", "roles", "storage/tasks", "llm/usage?scope=global"):
                http(key, "/api/v1/" + path, expected=403)
            for path in ("roles", "tasks", "tasks/rpc", "runtime-view/tasks:preview"):
                http(key, "/api/v1/" + path, {}, 403)

        def create(user, issuer):
            body = json.dumps(dict(userId=user, displayName=user.title()))
            status, data, headers = gate.request("localhost", "POST", MEMBERS, issuer,
                                                  headers={"Content-Type": "application/json"}, body=body)
            check(status == 201 and any(k.lower() == "cache-control" and v == "no-store"
                                        for k, v in headers.items()), f"Member creation HTTP {status}")
            key = json.loads(data)["accessKey"]
            witness.add_credentials({user: key})
            me = http(key, "/api/v1/me")
            check(me["userId"] == user and me["role"]["id"] == "llm-member" and
                  me["projectIds"] == ["chat"] and not me["workerProvider"], "Incorrect grants")
            return key

        alice, bob = create("alice", manager), create("bob1", lead)
        for key in (manager, alice):
            for path in ("users", "roles", "projects", "worker-groups", "llm/configuration", "llm/usage?scope=global",
                         "llm/usage?scope=global&view=users", "users/alice/credits"):
                http(key, "/api/v1/" + path, expected=403)
            for path in ("users", "tasks", "tasks/rpc", "users/alice/access-key", "projects"):
                http(key, "/api/v1/" + path, {}, 403)
            http(key, "/api/v1/users/alice", {}, 403, method="PUT")
            http(key, "/api/v1/users/alice/access-key", expected=403, method="DELETE")
        body = dict(userId="someone", displayName="Member")
        http(alice, MEMBERS, body, 403)
        for field in (dict(role="admin"), dict(role="llm-admin"), dict(projectIds=["messages"]),
                      dict(workerProvider=True), dict(accessKey="foreign"), dict(permissions=["users.manage"])):
            http(manager, MEMBERS, dict(body, **field), 400)
        for user in ("alice", "root1", "reserved"):
            denied = http(manager, MEMBERS, dict(body, userId=user), 409)
            check("private-alias" not in json.dumps(denied) and C not in json.dumps(denied), "Reserved model disclosure")
        http(api.key, "/api/v1/users/alice", dict(displayName="Alice", projectIds=["chat"], role="llm-admin"),
             expected=400, method="PUT")
        for model in (C, "private-alias"):
            http(alice, "/api/v1/llm/v1/messages", dict(model=model, max_tokens=4, messages=[]), 403)
        check(not http(api.key, "/api/v1/projects/chat/tasks")["tasks"], "Provisioning created a task")

        def ask(prompt):
            return dict(role="user", content=prompt)

        with client(run.url, alice) as a, client(run.url, bob) as b, ExitStack() as stack:
            check([m.id for m in a.models.list().data] == [A, B], "Member discovered an unauthorized model")
            first = a.messages.with_raw_response.create(model=B, max_tokens=32, messages=[ask("first")])
            reply = first.parse()
            check(reply.stop_reason == "end_turn" and reply.content[0].text == "OK", "Invalid member JSON")
            pending = []
            for sdk, label, history in ((a, "alice-hold", [ask("first"), dict(role="assistant", content=reply.content)]),
                                         (b, "bob-hold", [])):
                stream = stack.enter_context(sdk.messages.stream(model=A, max_tokens=32,
                                                                 messages=[*history, ask(label)]))
                check(next(stream.text_stream) == "首段", "Missing member stream prefix")
                pending.append((stream, label))
            check(origins[A].active == 2, "No overlap between members")
            for stream, label in pending:
                origins[A].calls[label].release.set()
                check(stream.get_final_message().stop_reason == "end_turn", "Incomplete member stream")
            expected = [(alice, first.headers, B), (alice, pending[0][0].response.headers, A),
                        (bob, pending[1][0].response.headers, A)]
        run.wait_for(lambda: http(api.key, USAGE + "?scope=global")["summary"]["active"] == 0, 10, "Member drain")
        check(http(manager, USAGE)["summary"]["started"] == 0, "Manager inherited member usage")
        log = (work / "server.log").read_text()
        check(not any(k in log for k in (manager, lead, observer, reviewer, reader, alice, bob)), "Member secret logged")
        for key, headers, model in expected:
            mid, worker = headers["x-xa-message-id"], headers["x-xa-worker-id"]
            row, = http(key, USAGE + "?messageId=" + mid)["recent"]
            check(row["outcome"] == "completed" and row["receiptVerified"] and row["terminalWritten"]
                  and row["model"] == model and row["workerId"] == worker and row["tokens"]["input"] == 2
                  and worker in {run.chat_workers[a] for a in (("a1", "a2") if model == A else ("b1",))}
                  and log.count(f"Messages verified messageId={mid} model={model} workerId={worker} ") == 1,
                  "Member evidence mismatch")
            for other in (manager, lead, reviewer, bob if key == alice else alice):
                check(not http(other, USAGE + "?messageId=" + mid)["recent"], "Cross-user usage search")
        check([len(origins[m].calls) for m in (A, B, C)] == [2, 1, 0] and
              all(not o.unexpected and not o.active for o in origins.values()), "Unexpected inference or replay")
    proof.update(passed=True, users=2, receipts=3, concurrent=2, customRoles=4)
    return proof
