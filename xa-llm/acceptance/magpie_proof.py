"""Private Magpie directory, managed Host, two group-scoped SDK consumers and restart."""

from argparse import ArgumentParser, Namespace
from contextlib import ExitStack, contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from datetime import datetime, timedelta, timezone
from pathlib import Path
import secrets
import subprocess
import tempfile
import threading

import anthropic
import yaml
from archives import runtime_inputs, verified_runtime
from isolated_gateway import IP, isolated_network, serve
from messages_proof import check
from operator_journey.client import SupplyChanges
from sdk_evidence import client, verified_worker, verify_unbound
from standard_runtime import standard_runtime

BASE = "/api/v1/llm"
SUPPLY = BASE + "/supply"
HOST = "magpie.example.com"
URL = "https://" + HOST
MODEL = "gemini-example"
CHANNELS = ("copilot", "gemini")
LAN = "10.37.41.5"


def exercise(args, root, runtime):
    work = root / "work"
    work.mkdir(mode=0o700)
    (work / "hosts").write_text(f"127.0.0.1 localhost\n{IP} {HOST}\n{LAN} lab.private.test\n")
    proof = {"redis": {}}
    keys = {k: secrets.token_hex(24) for k in ("gateway", "input", "session")}
    calls, directories, invalid = [], [], []
    release = threading.Event()
    quota_gets = []
    roster_path = "/v1/magpie/accounts?models=1"
    quota_path = "/v1/magpie/quotas?kept=1&holds=0"

    def sample():
        return datetime.now(timezone.utc).isoformat()

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def valid(self, path):
            if (
                self.path != path
                or self.headers["Host"] != HOST
                or self.headers["x-api-key"]
                or self.headers["X-Magpie-Account"]
                or self.headers["Authorization"] != "Bearer " + keys["gateway"]
            ):
                invalid.append(True)
                self.send_error(403)
                return False
            return True

        def send_json(self, data):
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(json.dumps(data).encode())

        def do_GET(self):
            if self.path in (roster_path, quota_path):
                if not self.valid(self.path):
                    return
                quota_gets.append(self.path)
                if self.path == roster_path:
                    accounts = [
                        dict(provider=p, id="one", on=True, pin=p + "/one", models=[MODEL, "second"])
                        for p in CHANNELS
                    ]
                    accounts.append(dict(accounts[1], id="two", pin="gemini/two"))
                    self.send_json(dict(data=accounts))
                else:
                    reset = (datetime.now(timezone.utc) + timedelta(hours=3)).isoformat()
                    self.send_json(
                        dict(
                            data=[
                                dict(
                                    provider=p,
                                    pin=p + "/one",
                                    readAt=sample(),
                                    windows=[dict(name="5 hours", used=85, remaining=15, resetsAt=reset)],
                                )
                                for p in CHANNELS
                            ]
                        )
                    )
                return
            if not self.valid("/v1/models"):
                return
            directories.append(True)
            rows = [dict(id=f"{p}/{MODEL}", owned_by=p) for p in CHANNELS]
            rows.extend(
                [
                    dict(id="auto/shared"),
                    dict(id="group/example"),
                    dict(id="copilot/not-chat", kind="image"),
                    dict(id="plain"),
                    dict(id="copilot/wrong", owned_by="gemini"),
                    dict(id="copilot/second"),
                ]
            )
            self.send_json(dict(data=rows))

        def do_POST(self):
            if not self.valid("/v1/messages"):
                return
            body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            model = body["model"]
            text = body["messages"][-1]["content"]
            calls.append(model)
            usage = dict(input_tokens=2, output_tokens=1)
            message = dict(
                id="msg_demo",
                type="message",
                role="assistant",
                model=model,
                content=[],
                stop_reason=None,
                stop_sequence=None,
                usage=usage,
            )
            if not body.get("stream"):
                if body.get("tools"):
                    message.update(
                        stop_reason="tool_use",
                        content=[dict(type="tool_use", id="toolu_test", name="probe", input={"text": "ok"})],
                    )
                else:
                    message.update(stop_reason="end_turn", content=[dict(type="text", text="ok")])
                self.send_json(message)
                return
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.end_headers()

            def event(name, **data):
                self.wfile.write(f"event: {name}\ndata: {json.dumps(dict(type=name,**data))}\n\n".encode())

            event("message_start", message=message)
            event("content_block_start", index=0, content_block=dict(type="text", text=""))
            event("content_block_delta", index=0, delta=dict(type="text_delta", text="ok"))
            if text.endswith("-hold") and not release.wait(18):
                invalid.append(True)
            event("content_block_stop", index=0)
            event(
                "message_delta",
                delta=dict(stop_reason="end_turn", stop_sequence=None),
                usage=dict(output_tokens=1),
            )
            if not text.endswith("-truncated"):
                event("message_stop")
                if text.endswith("-extra"):
                    event("content_block_delta", index=0, delta=dict(type="text_delta", text="unexpected"))
                elif model == "copilot/" + MODEL:
                    self.wfile.write(b"data: [DONE]\n\n")
                else:
                    self.wfile.write(b": keepalive\r\n\r\n")

    catalog = {
        "enabled": True,
        "channel-id": "project-rpc-llm-magpie",
        "member-creation-enabled": True,
        # Declare once for this scope, including the two private and two loopback seats added later.
        "candidate-count": 7,
    }
    settings = Namespace(
        gateway_fixture=args.gateway_fixture,
        redis_image=None,
        magpie=True,
        magpie_origin=URL,
        provider_affinity=True,
    )
    with ExitStack() as stack:
        api, run, witness, gate, _ = stack.enter_context(
            standard_runtime(settings, work, keys, proof, runtime, catalog=catalog)
        )
        stack.enter_context(serve(gate, Handler, release, HOST))

        def http(path, body=None, **kwargs):
            result = api.http(run.url, path, body, **kwargs)
            check(keys["gateway"] not in json.dumps(result), "Gateway credential disclosed")
            return result

        users = {}
        for p in CHANNELS:
            users[p] = http(BASE + "/members", dict(userId=p, displayName=p), expected=201)["accessKey"]
        witness.add_credentials(users)
        request = dict(gatewayUrl=URL, apiKey=keys["gateway"])
        path = SUPPLY + "/magpie/discover"
        http(path, request, key=users["copilot"], expected=403)
        http(path, dict(request, gatewayUrl="https://127.0.0.1"), expected=400)
        snapshot = http(SUPPLY)
        definitions = SUPPLY + "/definitions"
        revision = http(definitions)["revision"]
        found = http(path, request)
        check(found["endpoint"] == URL + "/v1/messages" and found["excluded"] == 5, "Unexpected directory")
        mappings = {p["id"]: {m["id"].split("/", 1)[1]: m["id"] for m in p["models"]} for p in found["providers"]}
        check(
            set(mappings) == set(CHANNELS) and len(directories) == 1 and not calls and not invalid,
            "Discovery effects",
        )
        check(
            http(SUPPLY) == snapshot
            and http(definitions)["revision"] == revision
            and not http("/api/v1/projects/chat/tasks")["tasks"],
            "Discovery persisted state",
        )

        changes = SupplyChanges(http)
        define, edit = changes.define, changes.edit

        def save(**data):
            changes.apply(*changes.review(**data))

        define("model-providers", "google", displayName="Google")
        for m in (MODEL, "second"):
            define("models", m, modelProvider="google")
        clients = {}
        for p, mapping in mappings.items():
            info = define(
                "channels",
                p,
                displayName="Lab " + p,
                addressMode="fixed",
                authentication="bearer",
                endpoint=found["endpoint"],
                modelMapping=mapping,
            )
            edit(
                "/channels/reference",
                id=p,
                definitionId=p,
                definitionRevision=info["apiProviders"][p]["definitionRevision"],
            )
            made = edit(
                "/instances",
                id=p,
                apiProvider=p,
                models=list(mapping),
                apiKey=keys["gateway"],
                maxParallel=len(mapping),
            )
            check(not made["providers"][p]["enabled"], "Unexpected activation")
            edit(f"/instances/{p}/enable")
            save(
                group=dict(
                    id=p,
                    name=p,
                    revision=0,
                    description="",
                    enabled=True,
                    recommended=False,
                    defaults={}, channels={p: dict(scope="selected", models=list(mapping))},
                )
            )
            save(userId=p, groupId=p)
            token = http(BASE + "/keys", dict(name=p, assignments={"google": p},
                         authorization=http(BASE + "/consumption", key=users[p])["authorization"]), key=users[p])["token"]
            witness.add_credentials({"key-" + p: token})
            sdk = stack.enter_context(client(run.url, token))
            check({m.id for m in sdk.models.list()} == set(mapping), "Wrong model grant")
            clients[p] = sdk
        check(not calls and len(directories) == 1, "Implicit verification")

        def roster():
            return {w["workerId"]: w["workerProperties"]["llm.providerId"] for w in run.workers("chat-workers")}

        run.wait_for(lambda: len(roster()) == 3, 20, "managed replicas")
        before = roster()

        def params(model=MODEL, hold=False):
            return dict(
                model=model,
                max_tokens=20,
                extra_headers={"X-Magpie-Account": "ignored", "x-xa-session-id": keys["session"]},
                messages=[dict(role="user", content=keys["input"] + ("-hold" if hold else ""))],
            )

        def verify(p, mid, model, choice=None):
            def usage():
                return http(BASE + "/usage?messageId=" + mid, key=users[p])["recent"]

            run.wait_for(usage, 5, "Usage")
            row = usage()[0]
            worker = verified_worker(http, BASE, row)
            check(
                row["receiptVerified"]
                and row["terminalWritten"]
                and row["outcome"] == "completed"
                and (not row["streaming"] or row["nativeStop"])
                and row["model"] == model
                and row["actualApiProvider"] == row["requestedApiProvider"] == p
                and row["requestedApiProviderName"] == "Lab " + p
                and row["upstreamRequestModel"] == p + "/" + model
                and before[worker] == p
                and (not choice or row["selection"] == choice),
                "Usage mismatch",
            )
            other = CHANNELS[1] if p == CHANNELS[0] else CHANNELS[0]
            check(not http(BASE + "/usage?messageId=" + mid, key=users[other])["recent"], "Cross-user receipt")
            return worker

        @contextmanager
        def stream(p, model=MODEL, choice=None, hold=False):
            with clients[p].messages.create(stream=True, **params(model, hold)) as events:
                it = iter(events)
                check(any(e.type == "content_block_delta" for e in it), "No SSE text")
                yield
                rest = [item.type for item in it]
                check(rest[-1] == "message_stop" and rest.count("message_stop") == 1, "Wrong terminal count")
                verify(p, events.response.headers["x-xa-message-id"], model, choice)

        def plain(p):
            response = clients[p].messages.with_raw_response.create(**params())
            check(response.parse().content[0].text == "ok", "Missing JSON result")
            verify(p, response.headers["x-xa-message-id"], MODEL)

        def unbound(p):
            try:
                plain(p)
                raise RuntimeError("Request unexpectedly succeeded")
            except anthropic.APIStatusError as failure:
                verify_unbound(run, lambda mid: http(BASE + "/usage?messageId=" + mid, key=users[p])["recent"], failure)

        with stream("copilot", choice="initial"):
            pass
        with stream("copilot", choice="reused", hold=True), stream("copilot", "second", hold=True), stream(
            "gemini", hold=True
        ):
            check(
                calls == ["copilot/" + MODEL, "copilot/" + MODEL, "copilot/second", "gemini/" + MODEL],
                "Wrong routing",
            )
            release.set()
        plain("gemini")
        # Withdrawal is asynchronous. Verify no-supply only once the workers have left active scheduling.
        edit("/instances/copilot/disable")
        scheduling = "/api/v1/runtime-view/worker-groups/chat-workers/workers:scheduling-observe"
        disabled = [worker for worker, provider in before.items() if provider == "copilot"]

        def withdrawn():
            states = http(scheduling, disabled)["statesByWorkerId"]
            return all(states.get(worker) in ("cold", "paused", "recovery", "missing") for worker in disabled)

        run.wait_for(withdrawn, 12, "disabled scheduling")
        unbound("copilot")
        check(len(calls) == 5, "Unexpected retry or fallback")
        plain("gemini")
        edit("/instances/copilot/enable")

        # Restored identities can still be under the previous recovery hold.
        def ready(workers):
            states = http(scheduling, list(workers))["statesByWorkerId"]
            return all(states.get(w) == "hot-score-overdue" for w in workers)

        def due():
            return roster() == before and ready(before)

        run.wait_for(due, 90, "re-enabled scheduling")
        check(not quota_gets, "Off mode requested a quota")
        for c in CHANNELS:
            edit("/instances/" + c + "/configure", quota=dict(mode="observe", source="magpie"))

        def reading(channel):
            return http(
                SUPPLY + "/cooldowns/observe", dict(hostKey="quota-local", providerId=channel, builtIn=True)
            )

        def observed():
            return (
                (reading("copilot").get("protection") or {}).get("queryStatus") == "ok"
                and (reading("gemini").get("protection") or {}).get("queryStatus") == "account_ambiguous"
            )

        # Staggered enables share the next deadline. On restart both are due at once.
        run.wait_for(lambda: (reading("copilot").get("protection") or {}).get("queryStatus") == "ok", 30, "First poll")
        quota_gets.clear()
        run.restart()
        run.wait_for(observed, 30, "Restored quota observations")
        check(quota_gets == [roster_path, quota_path], "Expected one shared poll on restart")
        run.wait_for(due, 90, "restored scheduling")
        healthy = reading("copilot")
        check(healthy["cooling"] == 0 and healthy["protection"]["targetCapacity"] == 1, "Observe changed capacity")
        other = reading("gemini")
        check(
            other["protection"]["queryStatus"] == "account_ambiguous" and other["cooling"] == 0, "Ambiguous seat"
        )
        check(quota_gets[-2:] == [roster_path, quota_path], "Gateway poll")
        plain("copilot")
        plain("gemini")
        tool = clients["copilot"].messages.with_raw_response.create(
            **params(), tools=[dict(name="probe", input_schema=dict(type="object"))]
        )
        check(
            tool.parse().stop_reason == "tool_use" and tool.parse().content[0].input == {"text": "ok"},
            "Missing tool response",
        )
        verify("copilot", tool.headers["x-xa-message-id"], MODEL)
        check(len(calls) == 9 and len(directories) == 1 and not invalid, "Unexpected network effects")
        for fault, reason, received in [("truncated", "sse_missing_stop", False), ("extra", "sse_after_stop", True)]:
            request = params()
            request["messages"][0]["content"] += "-" + fault
            prior = len(calls)
            with clients["copilot"].messages.create(stream=True, **request) as events:
                mid = events.response.headers["x-xa-message-id"]
                seen = []
                try:
                    for item in events:
                        seen.append(item.type)
                except anthropic.APIError:
                    pass
                else:
                    raise RuntimeError("Client accepted incomplete turn")
            check("message_delta" in seen and "message_stop" not in seen, "Unexpected business terminal")
            path = BASE + "/usage?messageId=" + mid
            run.wait_for(lambda: http(path, key=users["copilot"])["recent"], 5, "incomplete Usage")
            row = http(path, key=users["copilot"])["recent"][0]
            check(
                row["outcome"] == "execution_error" and row["reason"] == reason
                and row["stopReason"] == "end_turn" and row["nativeStop"] == received
                and not row["terminalWritten"] and row["tokens"]["output"] == 1
                and len(calls) == prior + 1 and not invalid,
                "Incomplete turn lost evidence or triggered a replay",
            )
        # All services below live inside the same route-free namespace as the public control.
        # No test address or resolver exception exists in the installed application.
        subprocess.run(["ip", "addr", "add", LAN + "/32", "dev", "lo"], check=True)
        local_calls = []
        secret = secrets.token_hex(24)
        witness.add_credentials({"internal": secret})

        class Internal(Handler):
            def valid(self, path):
                address = self.server.server_address[0]
                anonymous = address == "127.0.0.1"
                local_calls.append((address, path))
                if (
                    self.path != path or self.headers["x-api-key"] or self.headers["X-Magpie-Account"]
                    or self.headers["Authorization"] != (None if anonymous else "Bearer " + secret)
                ):
                    invalid.append(True)
                    self.send_error(403)
                    return False
                return True

        stack.enter_context(serve(gate, Internal, release, "lab.private.test", bind=LAN))
        loopback = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Internal))
        thread = threading.Thread(target=loopback.serve_forever, daemon=True)
        thread.start()
        stack.callback(thread.join, 5)
        stack.callback(loopback.shutdown)
        private_url = "https://lab.private.test"
        probe = dict(gatewayUrl=private_url, apiKey=secret, addressMode="host")
        path = SUPPLY + "/magpie/discover"
        check(http(path, probe, expected=400)["code"] == "private_disabled",
              "Public-only deployment accepted a private discovery")
        check(not local_calls, "Blocked discovery reached upstream")

        def policy(value):
            config = work / "inputs/llm.yaml"
            overlay = yaml.safe_load(config.read_text())
            overlay["xa"]["mass"]["scenarios"]["llm"]["managed-supply"] = {"upstream-access": value}
            config.write_text(yaml.safe_dump(overlay))
            run.restart()
            check(http(SUPPLY)["upstreamAccess"] == value, "Network policy not applied")

        policy("private")
        found = http(path, probe)
        check(found["endpoint"] == private_url + "/v1/messages" and len(local_calls) == 1,
              "Wrong private discovery origin")
        for p, url, auth in [("internal", private_url, "bearer"),
                             ("local", f"http://127.0.0.1:{loopback.server_port}", "none")]:
            users[p] = http(BASE + "/members", dict(userId=p, displayName=p), expected=201)["accessKey"]
            witness.add_credentials({p + "-user": users[p]})
            define("channels", p, displayName="Lab " + p, addressMode="host", authentication=auth,
                   modelMapping={MODEL: p + "/" + MODEL})
            edit("/channels/reference", id=p, definitionId=p, definitionRevision=1, endpoint=url + "/v1/messages")
            made = edit("/instances", id=p, apiProvider=p, models=[MODEL], maxParallel=2,
                        **({"apiKey": secret} if auth == "bearer" else {}))
            check(not made["providers"][p]["enabled"] and made["providers"][p]["credentialConfigured"]
                  == (auth == "bearer"), "Wrong managed credential or initial intent")
            edit(f"/instances/{p}/enable")
            save(group=dict(id=p, name=p, revision=0, description="", enabled=True, recommended=False,
                            defaults={}, channels={p: dict(scope="selected", models=[MODEL])}))
            save(userId=p, groupId=p)
            token = http(BASE + "/keys", dict(name=p, assignments={"google": p},
                         authorization=http(BASE + "/consumption", key=users[p])["authorization"]), key=users[p])["token"]
            witness.add_credentials({"key-" + p: token})
            clients[p] = stack.enter_context(client(run.url, token))
        run.wait_for(lambda: len(roster()) == 7, 30, "mixed replicas")
        mixed = roster()
        check(all(mixed.get(w) == p for w, p in before.items()), "Public Worker identity changed")
        before.update(mixed)
        run.wait_for(due, 90, "mixed scheduling")
        for p in ("copilot", "internal", "local"):
            with stream(p):
                pass
        check(local_calls == [(LAN, "/v1/models"), (LAN, "/v1/messages"), ("127.0.0.1", "/v1/messages")],
              "Unexpected credential, quota, verification or network effect")
        policy("public-only")
        current = http(SUPPLY)
        for p in ("local", "internal"):
            instance = current["providers"][p]
            check(instance["enabled"] and instance["installedWorkers"] == 0 and
                  instance["restriction"] == "private_disabled", "Failed to preserve blocked intent")
        check(current["providers"]["copilot"]["installedWorkers"] == 2, "Unrelated public route lost")
        public = [worker for worker, channel in before.items() if channel in CHANNELS]
        run.wait_for(lambda: ready(public), 90, "public scheduling under network restriction")
        with stream("copilot"):
            pass
        # The private group must not borrow a public seat serving the same model.
        unbound("internal")
        check(len(calls) == 15 and len(local_calls) == 3, "Network restriction changed upstream routing")
        policy("private")
        run.wait_for(due, 90, "restored mixed identities")
        plain("local")
        check(len(calls) == 16 and len(directories) == 2 and len(local_calls) == 4 and not invalid,
              "Unexpected additional calls or lost identity")
    check(
        proof["redis"]["complete"]
        and proof["redis"]["positiveControl"]
        and not any(proof["redis"]["hitCounts"].values()),
        "Incomplete Redis privacy evidence",
    )
    check(keys["gateway"].encode() not in (work / "server.log").read_bytes(), "Credential in Runtime log")
    print(
        json.dumps(
            dict(
                discovery=len(directories),
                channels=[*CHANNELS, "local", "internal"],
                workers=len(before),
                messages=len(calls),
                restart=True,
                noFallback=True,
                redis=proof["redis"]["complete"],
            )
        ),
        flush=True,
    )


if __name__ == "__main__":
    parser = ArgumentParser(description=__doc__)
    runtime_inputs(parser)
    parser.add_argument("--version")
    parser.add_argument("--commit")
    parser.add_argument("--gateway-fixture", type=Path, required=True)
    args = parser.parse_args()
    isolated_network()
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        exercise(args, root, verified_runtime(args, root / "runtime"))
