"""Native video through a standard ZIP. Default proof runs entirely inside an isolated network."""

from argparse import ArgumentParser, Namespace
from contextlib import ExitStack
from pathlib import Path
import json
import os
import secrets
import ssl
import tempfile
import threading
import time
import uuid
from decimal import Decimal
from urllib.parse import parse_qs, urlsplit

from volcenginesdkarkruntime import Ark

from archives import local_receipt, require, runtime_inputs, verified_runtime
from isolated_gateway import IP, isolated_network, serve
from operator_journey.client import BASE, SUPPLY, ManagementClient, SupplyChanges
from standard_runtime import standard_runtime

PATH = "/contents/generations/tasks"
NATIVE = BASE + "/ark/v3"
HOST = "video.example.com"
ARK = "ark.cn-beijing.volces.com"
DOUBAO = "/doubao/api/v3" + PATH
MODEL = "doubao-seedance-2-0-fast-260128"
NEXT = "doubao-seedance-2-5-260628"
ARK_MODEL = MODEL
TEXT = "lab-text"
VIDEO = "lab-video"
STUDIO = {
    "studio-fast": MODEL,
    "studio-mini": "doubao-seedance-2-0-mini-260615",
    "studio-multi": "doubao-seedance-2-0-260128",
    "studio-preview": NEXT,
    "studio-flash": "doubao-seedance-2-5-flash-261115",
}
PROMPT = "An original abstract kinetic sculpture. A cobalt cube rotates slowly on a yellow plain. Silent."


class Origin:
    """TLS fixture for the same simulator. Only the fault and observation hooks are proof-specific."""

    def __init__(self):
        import sys

        sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "provider-simulator"))
        from simulator.video import Videos

        self.hold = threading.Event()
        self.video = Videos(lambda: 60 if self.hold.is_set() else 0)
        self.creates = []
        self.frame_roles = []
        self.catalog_reads = 0
        self.doubao_lookups = 0
        self.media_missing = False
        self.chats = []
        self.batches = []
        self.singles = []
        self.deletes = []
        self.secrets = {name: secrets.token_hex(24) for name in ("primary", "second", "chat", "relay", "doubao")}
        self.bad_route = False
        self.partial = False
        self.next_failure = None
        self.throttle_batch = False

    def handler(self, scale):
        from simulator.server import Handler as SimulatorHandler
        from simulator.accounts import Problem
        from simulator.video import PATH as native

        state = self
        messages = "/v1/messages" if scale else "/api/compatible/v1/messages"

        class Handler(SimulatorHandler):
            def account(self):
                # Inspect the wire independently of the configured routes. Reject a second
                # header even if one of the supplied credentials would have worked.
                auth = self.headers.get_all("Authorization", [])
                keys = self.headers.get_all("x-api-key", [])
                if not scale and self.path == messages:
                    account = "chat" if not auth and keys == [state.secrets["chat"]] else None
                else:
                    account = None if keys else next(
                        (name for name, key in state.secrets.items() if auth == ["Bearer " + key]), None
                    )
                host = HOST if scale or account in ("relay", "doubao") else ARK
                if not account or self.headers.get_all("Host") != [host]:
                    state.bad_route = True
                    raise Problem(403, "wrong_origin_or_credentials")
                return account

            def dispatch(self):
                account = self.account()
                body = self.read(8 * 1024 * 1024)[0] if self.command == "POST" else None
                if not scale and self.path == "/api/v3/responses" and account == "chat" and body:
                    state.chats.append(("responses", body["model"]))
                    events = (
                        b'data: {"type":"response.created","sequence_number":0,"response":{"id":"r","status":"in_progress"}}\n\n'
                        b'data: {"type":"response.completed","sequence_number":1,"response":{"id":"r","status":"completed",'
                        b'"model":"native-r","output":[],"usage":{"input_tokens":5,"output_tokens":1}}}\n\n'
                        b'data: [DONE]\n\n'
                    )
                    self.start_response(200, "text/event-stream", len(events))
                    return self.wfile.write(events)
                if self.path == messages and account == "chat" and body:
                    state.chats.append(("native", body["model"]))
                    return self.json(
                        200,
                        dict(
                            type="message",
                            id="msg-one",
                            role="assistant",
                            model=body["model"],
                            content=[dict(type="text", text="OK")],
                            stop_reason="end_turn",
                            usage=dict(input_tokens=5, output_tokens=1),
                        ),
                    )
                parsed = urlsplit(self.path)
                if account == "doubao":
                    if self.command == "GET" and self.path == "/v1/models":
                        state.catalog_reads += 1
                        return self.json(200, {"data": [{"id": name} for name in STUDIO.values()]})
                    if self.command == "POST" and self.path == DOUBAO:
                        state.creates.append((account, body.get("model")))
                        parts = body.get("content", [])
                        # Omitted SDK fields arrive as null. A relay can reject callback_url even when it is null.
                        if not (body.get("model") in STUDIO.values() and None not in body.values()
                                and "metadata" not in body and "prompt" not in body
                                and parts and parts[0]["type"] == "text" and parts[0].get("text")
                                and body.get("ratio") == "16:9" and body.get("duration") == 4
                                and body.get("generate_audio") is (body.get("model") == STUDIO["studio-multi"])
                                and body.get("watermark") is False and body.get("resolution") in ("480p", "720p")):
                            state.bad_route = True
                            raise Problem(400, "wrong_native_request")
                        state.frame_roles.append([p.get("role") for p in parts[1:]])
                    elif self.command == "GET" and self.path.startswith(DOUBAO + "/") and not parsed.query:
                        state.doubao_lookups += 1
                    else:
                        state.bad_route = True
                        raise Problem(400, "wrong_video_operation")
                    result = state.video.request(account, self.command, self.path, body, "https://media.example.com")
                    if self.command == "GET":
                        result["prompt"] = "private-supplier-echo"
                        if "content" in result:
                            if state.media_missing:
                                result.pop("content")
                            else:
                                result["content"]["video_url"] += "?signed=temporary"
                                if result.get("return_last_frame"):
                                    result["content"]["last_frame_url"] = "https://media.example.com/tail.jpg?signed=temporary"
                    elif state.next_failure == "disconnect":
                        state.next_failure = None
                        self.close_connection = True
                        return
                    return self.json(200, result)
                if account == "chat" or not (parsed.path == native or parsed.path.startswith(native + "/")):
                    state.bad_route = True
                    raise Problem(403, "wrong_route")
                fault = None
                if body is not None:
                    state.creates.append((account, body.get("model")))
                    fault, state.next_failure = state.next_failure, None
                    if isinstance(fault, int):
                        return self.json(
                            fault,
                            dict(
                                error={
                                    "code": "ModelNotOpen" if fault == 403 else "Busy",
                                    "message": "private vendor detail",
                                }
                            ),
                        )
                ids = parse_qs(parsed.query).get("filter.task_ids", [])
                if ids:
                    state.batches.append((account, ids))
                    if len(ids) == 2 and state.throttle_batch:
                        state.throttle_batch = False
                        self.send_response(429)
                        self.send_header("Retry-After", "60")
                        self.send_header("Content-Length", "0")
                        self.end_headers()
                        return
                elif parsed.path != native:
                    (state.deletes if self.command == "DELETE" else state.singles).append(
                        (account, parsed.path.split("/")[-1])
                    )
                try:
                    reply = state.video.request(
                        account, self.command, self.path, body, "https://media.example.com"
                    )
                except Problem as error:
                    if error.status == 404:
                        state.bad_route = True
                    raise
                if fault == "disconnect":
                    # The simulator has actually accepted it. Only the HTTP response is lost.
                    self.close_connection = True
                    return
                if ids:
                    items = reply["items"]
                    if len(items) != len(ids):
                        state.bad_route = True
                    items.reverse()
                    if state.partial and len(items) > 1:
                        items.pop()
                        state.partial = False
                        items.append(
                            dict(
                                id="cgt-unrelated",
                                status="succeeded",
                                content=dict(video_url="https://unrelated.example.com/secret"),
                            )
                        )
                for item in reply.get("items", [reply]):
                    if "content" in item:
                        item["content"]["video_url"] += "?signed=temporary"
                self.json(200, reply)

        return Handler


def denied(status, action):
    try:
        action()
    except Exception as error:
        actual = getattr(error, "status_code", None)
        require(actual == status, f"Expected {status} from video API, got {actual} ({type(error).__name__})")
        return
    raise AssertionError("Video API unexpectedly allowed a request")


def client(url, token, stack, live=False):
    # The isolated proof also exercises the server's no-retry response with SDK defaults.
    sdk = Ark(base_url=url + NATIVE, api_key=token, **({"max_retries": 0} if live else {}))
    stack.callback(sdk.close)
    return sdk.content_generation.tasks


def submit(tasks, model=MODEL, content=None, duration=5, resolution="480p", request=None):
    return tasks.create(
        model=model,
        content=content or [{"type": "text", "text": PROMPT}],
        extra_headers={"Idempotency-Key": request} if request else None,
        resolution=resolution,
        ratio="16:9",
        duration=duration,
        generate_audio=False,
        watermark=False,
    ).id


def exercise(args, root, runtime, live=None):
    work = root / "work"
    work.mkdir(mode=0o700)
    # Only the ordinary isolated case combines all three protocols.
    combined = not live and not args.scale
    if combined:
        name, video_mapping = ARK, {MODEL: MODEL, VIDEO: NEXT}
    elif args.live_ark:
        name, video_mapping = ARK, {ARK_MODEL: ARK_MODEL}
    elif args.live_cheapi:
        name, video_mapping = "cheapi.cc", {MODEL: MODEL}
    else:
        name = "api.kbsfdxc.net" if live else HOST
        video_mapping = {MODEL: MODEL, NEXT: NEXT}
    models = list(video_mapping)
    ip = public_ipv4(name, args.public_dns) if live else IP
    names = [name] if live else [ARK, HOST]
    (work / "hosts").write_text("127.0.0.1 localhost\n" + "".join(f"{ip} {host}\n" for host in names))
    settings = Namespace(
        gateway_fixture=args.gateway_fixture,
        redis_image=None,
        managed=True,
        provider_affinity=True,
        verify_credits=True,
        public_video=bool(live),
    )
    settings.frontend_dist = args.frontend_dist
    catalog = {
        "enabled": True,
        "member-creation-enabled": True,
        "candidate-count": 32,
        "video": {"users": ["alice", "bobby"], "max-pending": 32},
    }
    origin = None if live else Origin()
    # The ingress allows 8 MiB. Exercise the application boundary just under it so that HTTP 413
    # and the valid near-limit private transfer are both checked through the regular SDK.
    if not live and not args.scale:
        catalog["video"]["max-request-bytes"] = 8 * 1024 * 1024 - 1024
    if args.scale:
        import video_mixed

        catalog["video"]["max-pending"] = args.scale + 1
        for i in range(1, args.accounts):
            origin.secrets["seat" + str(i)] = secrets.token_hex(24)
    proof = {"redis": {}}
    markers = {"upstream": live or origin.secrets["primary"], "private": PROMPT, "signed": "signed=temporary"}
    with ExitStack() as stack:
        api, run, witness, gate, _ = stack.enter_context(
            standard_runtime(settings, work, markers, proof, runtime, catalog=catalog)
        )
        if not live:
            stack.enter_context(serve(gate, origin.handler(args.scale), origin.hold, *names))
        admin = ManagementClient(gate, api.key, requests_per_second=8)
        change = SupplyChanges(admin.request)
        print("Runtime ready", runtime[2]["gitCommit"][:10], flush=True)
        change.define("model-providers", "byte", displayName="ByteDance")
        for model in models:
            change.define("models", model, modelProvider="byte", kind="video", aliases=[])
        routes = {"seedance": dict(
            addressMode="fixed", authentication="bearer",
            endpoint="https://" + name + (DOUBAO if args.live_cheapi else "/api/v3" + PATH),
            modelMapping=video_mapping,
        )}
        if combined:
            change.define("models", TEXT, modelProvider="byte", defaultModel=True)
            routes["anthropic_messages"] = dict(
                addressMode="fixed", authentication="x-api-key",
                endpoint=f"https://{ARK}/api/compatible/v1/messages", modelMapping={TEXT: "native-m"},
            )
            routes["openai_responses"] = dict(
                addressMode="fixed", authentication="bearer",
                endpoint=f"https://{ARK}/api/v3/responses", modelMapping={TEXT: "native-r"},
            )
        definition = change.define("channels", "film", displayName="Video", protocols=routes)
        change.edit(
            "/channels/reference",
            id="film",
            definitionId="film",
            definitionRevision=definition["apiProviders"]["film"]["definitionRevision"],
        )
        change.edit(
            "/instances",
            id="primary",
            apiProvider="film",
            modelsByProtocol={"seedance": models},
            maxParallel=2,
            apiKey=markers["upstream"],
        )
        verified = change.edit("/instances/primary/verify", model=models[0])
        require(verified["passed"], "Video probe failed: " + str(verified["result"]))
        require(live or not origin.creates, "The credential check must not create a video")
        change.edit("/instances/primary/enable")
        print("Video account verified and enabled", flush=True)

        if combined:
            witness.add_credentials({"text": origin.secrets["chat"]})
            change.edit("/instances", id="text", apiProvider="film", apiKey=origin.secrets["chat"], maxParallel=1,
                        modelsByProtocol={"anthropic_messages": [TEXT], "openai_responses": [TEXT]})
            change.edit("/instances/text/enable")
        if args.scale:
            video_mixed.prepare(change, admin, origin, HOST, models, args.accounts, args.stock)

        def save(**payload):
            change.apply(*change.review(**payload))

        save(
            group=dict(
                id="pilot",
                name="Pilot",
                userConcurrency=args.scale + 1 if args.scale else 4,
                chargeCredits=args.scale_mode != "observe",
                description="",
                enabled=True,
                revision=0,
                recommended=False,
                channels={
                    "film": dict(scope="selected", models=models + ([TEXT] if combined else []), multiplier="0" if args.scale_mode=="free" else "1"),
                    **({"text": dict(scope="selected", models=[video_mixed.CHAT],
                                     multiplier="1" if args.scale_mode=="observe" else "0")} if args.scale else {}),
                },
                defaults={},
            )
        )
        logins = {}

        def join(user):
            login = admin.member(user)
            logins[user] = login
            witness.add_credentials({user: login})
            save(userId=user, groupId="pilot")
            return ManagementClient(gate, login, requests_per_second=8)

        alice = join("alice")

        def issue(owner, label):
            issued = owner.request(
                BASE + "/keys",
                dict(
                    name=label,
                    assignments={"byte": "film", **({"words": "text"} if args.scale else {})},
                    authorization=owner.request(BASE + "/consumption")["authorization"],
                ),
            )
            witness.add_credentials({label: issued["token"]})
            return issued, client(run.url, issued["token"], stack, live)

        def configure(group_id, enabled, paid=False, multiplier="1"):
            groups = admin.request(BASE + "/consumption/groups")["groups"]
            group = next(g for g in groups if g["id"] == group_id)
            group.pop("groupIdentity", None)
            group.update(recommended=False, chargeCredits=paid)
            group["channels"]["film"].update(videoEnabled=enabled, multiplier=multiplier)
            save(group=group)

        pending = alice.request(BASE + "/consumption")["channels"].get("film")
        require((pending and set(pending["models"]) == {TEXT}) if combined else not pending,
                "An unconfirmed video grant was activated or masked the text grant")
        prices = admin.request(BASE + "/usage/videos/prices")
        if models[0] == MODEL:
            require(prices["channels"]["film"][MODEL]["standard"] == dict(base="37", reference="22"),
                    "Operator tariff missing")
        configure("pilot", True, args.scale_mode!="observe", "0" if args.scale_mode=="free" else "1")
        key, tasks = issue(alice, "First")
        if combined:
            access = alice.request(BASE + "/consumption")
            offered = access["channels"]["film"]["modelsByProtocol"]
            require({p: set(ids) for p, ids in offered.items()} == {
                "anthropic_messages": {TEXT}, "openai_responses": {TEXT}, "seedance": {MODEL, VIDEO},
            } and set(access["prices"]) == {TEXT},
                    "Mixed template lost a model or confused text prices with video quotes")
        require(
            models[0] not in alice.request(BASE + "/catalog")["playgroundModels"],
            "Video in Messages Playground",
        )
        print("Member and personal Key ready", flush=True)
        if live:
            return live_proof(args, tasks, alice, run, admin)
        if args.scale:
            return video_mixed.measure(args, tasks, run, admin, alice, key, origin, submit, MODEL)
        other, second = issue(alice, "Second")
        _, bob = issue(join("bobby"), "Other")
        # The inherited profile contains no entry for this user. Group access alone controls generation.
        member = join("outsider")
        outside_key, outside = issue(member, "Outside")
        configure("pilot", False)
        # One Key, one channel. Stopping generation preserves the text Worker.
        for path, payload in (("/v1/messages", dict(max_tokens=8, messages=[dict(role="user", content="ok")])),
                              ("/v1/responses", dict(input="ok", stream=True, store=False))):
            status, delivered, _ = gate.request("localhost", "POST", BASE + path, key["token"],
                                         headers={"Content-Type": "application/json"},
                                         body=json.dumps(dict(model=TEXT, **payload)))
            require(status == 200, "Text on a paused video grant was rejected")
            if path == "/v1/responses":
                require(delivered.count(b'"response.completed"') == 1 and b"[DONE]" not in delivered
                        and b"event: error" not in delivered, "Missing completion or leaked transport trailer")
        rows = admin.request(BASE + "/usage?scope=global&limit=2")["recent"]
        expected = [("native", "native-m"), ("responses", "native-r")]
        require(not origin.bad_route and origin.chats == expected, "Wrong Ark endpoint, credential or text mapping")
        require(len(rows) == 2 and sorted((r["entrypoint"], r["upstreamRequestModel"]) for r in rows) == expected
                and len({r["workerId"] for r in rows}) == 1 and all(
                    r["model"] == TEXT and r["upstreamRequestModel"] == r["upstreamModel"]
                    and r["consumptionKeyId"] == key["key"]["keyId"] and r["actualApiProvider"] == "film"
                    and r["provider"].endswith("/text") and r["workerId"] and r["outcome"] == "completed"
                    and r["receiptVerified"] and r["terminalWritten"] for r in rows),
                "Wrong template, account, protocol, Worker or text receipt")
        text_ledger = "0|0|2"
        run.wait_for(lambda: balances(run) == text_ledger, 5, "two settled text receipts without debit")
        print("PASS Ark Messages x-api-key and Responses Bearer, mapped models, same Key and Worker, video paused",
              flush=True)
        denied(403, lambda: submit(outside))
        denied(403, lambda: submit(tasks))
        configure("pilot", True)
        require("film" in member.request(BASE + "/consumption")["channels"], "Failed to re-enable the group")
        denied(
            400,
            lambda: tasks.create(
                model=MODEL,
                content=[dict(type="text", text=PROMPT)],
                callback_url="https://untrusted.example.com/callback",
            ),
        )
        require(not origin.creates, "Rejected create reached upstream")
        ticket = submit(tasks)
        print("First accepted native create", flush=True)
        first, = origin.video.observe()["recent"]
        require(ticket != first["id"] and ticket.startswith("cgt-"), "Upstream identity leaked")
        denied(404, lambda: second.get(task_id=ticket))
        denied(404, lambda: second.delete(task_id=ticket))
        denied(404, lambda: bob.get(task_id=ticket))
        require(not second.list().total, "Another Key saw a video")
        require(tasks.get(task_id=ticket).status in ("queued", "running"), "Missing active state")

        def with_frame(size):
            return submit(
                tasks,
                content=[
                    {"type": "text", "text": PROMPT},
                    {"type": "image_url", "image_url": {"url": "data:image/jpeg;base64," + "A" * size}},
                ],
            )

        origin.throttle_batch = True
        supplier_count = len(origin.creates)
        denied(413, lambda: with_frame(8 * 1024 * 1024 - 512))
        require(len(origin.creates) == supplier_count, "Oversized video reached supplier")
        ticket2 = with_frame(8 * 1024 * 1024 - 2048)
        require(not origin.singles, "Client status query contacted supplier")
        run.wait_for(
            lambda: any(len(ids) == 2 for _, ids in origin.batches), 40, "a multi-ID video lookup batch"
        )
        print("Two active videos, one account batch", flush=True)
        change.edit("/instances/primary/configure", stopVideo=True)
        denied(503, lambda: submit(tasks))
        require(origin.creates == [("primary", MODEL)] * 2, "Wrong primary account, model or stopped create")
        stopped = admin.request(SUPPLY)["providers"]["primary"]["video"]
        require(stopped["stopped"] and stopped["queued"] == 2, "Stopping new submissions hid active tasks")
        require(
            not origin.throttle_batch and not origin.singles, "Throttled batch triggered individual reads"
        )
        change.edit("/instances/primary/disable", draining=True)
        disabled = admin.request(SUPPLY)["providers"]["primary"]["video"]
        require(disabled["uncertain"] == 2 and not disabled["queued"], "Disabled account still appears live")
        admin.request(
            SUPPLY + "/instances/primary/retire",
            dict(confirmation="primary", revision=admin.request(SUPPLY)["revision"]),
            expected=409,
        )
        change.edit(
            "/instances",
            id="second",
            apiProvider="film",
            modelsByProtocol={"seedance": models},
            maxParallel=2,
            apiKey=origin.secrets["second"],
        )
        change.edit("/instances/second/enable")
        witness.add_credentials({"secondary": origin.secrets["second"]})
        extra = submit(second, model=VIDEO)
        require(origin.creates[-1] == ("second", NEXT), "Seedance used the wrong account or upstream model")
        require(second.get(task_id=extra).model == VIDEO, "The supplier model replaced the local video model")
        alice.request(
            BASE + "/keys/" + other["key"]["keyId"] + "/revoke",
            dict(revision=other["key"]["revision"]),
            expected=204,
        )
        denied(401, lambda: second.get(task_id=extra))
        change.edit("/instances/primary/enable")
        # All three supplier tasks still exist. Compare actual lookup credentials
        # with creator identities, including the exact read after a partial batch.
        owners = {(t["account"], t["id"]) for t in origin.video.observe()["recent"]}
        prior_batches, prior_singles = len(origin.batches), len(origin.singles)
        origin.partial = True
        run.restart()
        origin.hold.set()
        run.wait_for(
            lambda: tasks.get(task_id=ticket).status == "succeeded", 45, "video completion after restart"
        )
        run.wait_for(
            lambda: run.postgres.sql("SELECT count(*) FROM llm.video_tasks WHERE state='succeeded'").strip()
            == "3",
            40,
            "background confirmation despite revocation",
        )
        singles = origin.singles[prior_singles:]
        lookups = {(account, task) for account, ids in origin.batches[prior_batches:] for task in ids}
        require(singles and not origin.partial, "Missing item was not reconciled")
        require(len(owners) == 3 and lookups.union(singles) == owners,
                "Recovered task IDs or lookup credentials differed from the original accounts")
        stats = admin.request(SUPPLY)["providers"]["primary"]["video"]
        require(stats["ignoredResults"] == 1 and not stats["uncertain"], "Unexpected task was not isolated")
        require(balances(run) == text_ledger, "Video contaminated the wallet, Key debits or chat usage")
        done = tasks.get(task_id=ticket)
        require(
            done.usage.completion_tokens == 821
            and done.content.video_url.startswith("https://media.example.com/"),
            "Usage or signed media mismatch",
        )
        result = tasks.list(task_ids=[ticket, ticket2], model=MODEL, status="succeeded")
        require(result.total == 2 and {r.id for r in result.items} == {ticket, ticket2}, "Wrong scoped list")
        usage = alice.request(BASE + "/usage/videos")
        require(
            usage["total"] == 3 and all(r["completionTokens"] == 821 for r in usage["items"]),
            "Usage mismatch",
        )
        require("signed=" not in json.dumps(usage), "Media leaked to workspace listing")
        require(
            alice.request(BASE + "/usage/videos/" + ticket + "/media")["video_url"] == done.content.video_url,
            "Owner media",
        )
        # Service availability is independent of membership. Foreign media and unknown IDs are indistinguishable.
        admin.request(BASE + "/usage/videos/" + ticket + "/media", expected=404)
        admin.request(BASE + "/usage/videos/cgt-" + "f" * 32 + "/media", expected=404)
        if args.browser:
            ui = browser_proof(stack, gate, api.key, logins["alice"], ticket, key["key"]["keyId"], args)
        reset = alice.request(
            BASE + "/keys/" + key["key"]["keyId"] + "/reset", dict(revision=key["key"]["revision"])
        )
        witness.add_credentials({"reset": reset["token"]})
        denied(401, lambda: tasks.get(task_id=ticket))
        rotated = client(run.url, reset["token"], stack)
        require(rotated.get(task_id=ticket).id == ticket, "Secret reset lost video history")
        denied(401, lambda: second.delete(task_id=ticket))
        rotated.delete(task_id=ticket)
        denied(404, lambda: rotated.get(task_id=ticket))
        require(not origin.bad_route and origin.deletes == [("primary", first["id"])],
                "Terminal delete escaped the original video account after restart")
        denied(404, lambda: rotated.get(task_id=extra))
        failures = [(403, 502), (429, 429), (503, 502), ("disconnect", 502)]
        for result, expected in failures:
            before = len(origin.creates)
            origin.next_failure = result
            denied(expected, lambda: submit(rotated))
            require(len(origin.creates) == before + 1, "Replayed an upstream create")
        history = alice.request(BASE + "/usage/videos")
        reasons = [r.get("error") for r in history["items"]]
        require(
            "video_model_unavailable" in reasons
            and "video_rate_limited" in reasons
            and reasons.count("video_submission_unknown") == 2,
            f"Unexpected refusal or uncertainty classifications: {reasons}",
        )
        require("private vendor detail" not in json.dumps(history), "Vendor message leaked")
        require(balances(run) == text_ledger, "Rejected video charged")
        # The official origin supports cancelling a queued task. Both DELETEs must
        # address the same original task, first cancelling and then removing it.
        queued = submit(rotated)
        upstream = origin.video.observe()["recent"][0]["id"]
        rotated.delete(task_id=queued)
        require(rotated.get(task_id=queued).status == "cancelled", "Cancelled record is no longer visible")
        rotated.delete(task_id=queued)
        denied(404, lambda: rotated.get(task_id=queued))
        require(origin.deletes[1:] == [("second", upstream)] * 2 and origin.creates[-1] == ("second", MODEL),
                "Ark cancel and delete lost their account or task identity")
        print("PASS Ark Seedance Bearer, mapped model, original accounts across restart, cancel and delete", flush=True)
        # A compatible relay with the same path must not inherit Ark queue cancellation.
        definition = change.define(
            "channels",
            "relay",
            displayName="Relay",
            addressMode="fixed",
            protocol="seedance",
            authentication="bearer",
            endpoint=f"https://{HOST}/api/v3" + PATH,
            modelMapping={MODEL: MODEL},
        )
        change.edit(
            "/channels/reference",
            id="relay",
            definitionId="relay",
            definitionRevision=definition["apiProviders"]["relay"]["definitionRevision"],
        )
        witness.add_credentials({"relay": origin.secrets["relay"]})
        change.edit(
            "/instances",
            id="relay",
            apiProvider="relay",
            models=[MODEL],
            maxParallel=2,
            apiKey=origin.secrets["relay"],
        )
        change.edit("/instances/relay/enable")
        save(
            group=dict(
                id="cancel",
                name="Cancel",
                description="",
                enabled=True,
                revision=0,
                recommended=False,
                channels={"relay": dict(scope="selected", models=[MODEL], videoEnabled=True)},
                defaults={},
            )
        )
        save(userId="bobby", groupId="cancel")
        buyer = ManagementClient(gate, logins["bobby"])
        account = buyer.request(
            BASE + "/keys",
            dict(
                name="Relay",
                assignments={"byte": "relay"},
                authorization=buyer.request(BASE + "/consumption")["authorization"],
            ),
        )
        witness.add_credentials({"cancel": account["token"]})
        relay = client(run.url, account["token"], stack)
        queued = submit(relay)
        denied(400, lambda: relay.delete(task_id=queued))
        require(origin.creates[-1] == ("relay", MODEL) and len(origin.deletes) == 3 and not origin.bad_route,
                "Relay shared an Ark credential or received an unsupported cancellation")
        origin.video.configure("relay", "succeeded")
        print(
            "PASS Official Ark SDK, isolated video identities, batch, restart, media and deletion", flush=True
        )
        doubao_proof(change, origin, buyer, save, stack, run, witness, relay)
        points_proof(gate, logins["outsider"], admin, member, outside, outside_key["key"],
                     origin, run, save, configure, witness, ui if args.browser else None, api.key, args.screenshots)
        require(not origin.bad_route, "Unexpected supplier route or credential during video settlement")
        if args.browser:
            from playwright.sync_api import expect

            page = ui.login(logins["bobby"])
            page.goto(run.url + "/llm/guide?model=studio-fast")
            expect(page.get_by_text("渠道 · CheAPI", exact=True)).to_be_visible()
            expect(page.locator("pre").first).to_contain_text("duration=4")
            expect(page.locator("pre").first).to_contain_text('resolution="480p"')
            expect(page.get_by_text("当前渠道暂不支持取消或删除", exact=False)).to_be_visible()
            page.get_by_role("link", name="查看视频任务").click()
            expect(page.get_by_role("row").filter(has_text="480p").first).to_contain_text("关闭声音")
            page.goto(run.url + "/llm/guide?model=studio-preview")
            page.get_by_role("checkbox", name="示例使用 480p 样片").check()
            expect(page.locator("pre").first).to_contain_text("draft=True")
            page.get_by_role("link", name="查看视频任务").click()
            expect(page.get_by_role("row").filter(has_text="样片")).to_have_count(1)
            page.context.close()


def doubao_proof(change, origin, buyer, save, stack, run, witness, relay):
    """Native relay with mapped model discovery and no upstream task list or deletion."""
    local = "studio-fast"
    alias = "studio-video"
    for name in STUDIO:
        change.define("models", name, modelProvider="byte", kind="video",
                      aliases=[alias] if name == local else [])
    before = len(origin.creates)
    directory = change.define(
        "channels", "studio", displayName="CheAPI", addressMode="fixed", protocol="seedance",
        authentication="bearer", endpoint="https://" + HOST + DOUBAO, modelMapping=STUDIO,
    )
    change.edit("/channels/reference", id="studio", definitionId="studio",
                definitionRevision=directory["apiProviders"]["studio"]["definitionRevision"])
    witness.add_credentials({"doubao": origin.secrets["doubao"]})
    change.edit("/instances", id="studio", apiProvider="studio", models=list(STUDIO), maxParallel=2,
                apiKey=origin.secrets["doubao"])
    probe = change.edit("/instances/studio/verify", model=local)
    require(probe["passed"] and origin.catalog_reads == 1, "Expected one mapped model discovery")
    change.edit("/instances/studio/enable")
    save(group=dict(id="studio", name="Studio", description="", enabled=True, userConcurrency=8, revision=0,
                    recommended=False, channels={"studio": dict(scope="all", models=[], videoEnabled=True)}, defaults={}))
    save(userId="bobby", groupId="studio")
    access = buyer.request(BASE + "/consumption")
    require(access["channels"]["studio"]["videoDeleteSupported"] is False, "Guide offered unsupported deletion")
    require(access["channels"]["studio"]["videoDraftModels"] == ["studio-preview"], "Wrong mapped draft access")
    cred = buyer.request(BASE + "/keys", dict(name="Studio", assignments={"byte":"studio"},
                                            authorization=access["authorization"]))
    witness.add_credentials({"studio": cred["token"]})
    tasks = client(run.url, cred["token"], stack)
    prompt = [dict(type="text", text=PROMPT)]
    for wrong, resolution in ((alias, "480p"), ("studio-flash", "480p"), ("studio-preview", "720p")):
        denied(400, lambda: tasks.create(model=wrong, content=prompt, resolution=resolution, draft=True))
    denied(400, lambda: tasks.create(model="studio-preview", resolution="1080p",
                                    content=[dict(type="draft_task", draft_task={"id": "untrusted"})]))
    require(len(origin.creates) == before, "Model check or rejected draft reached supply")
    origin.video.configure("doubao", "running")
    tickets = {
        "text": submit_doubao(tasks, "480p", alias),
        "first": submit_doubao(tasks, "first", "studio-mini"),
        "ends": submit_doubao(tasks, "ends", alias),
        "multi": tasks.create(model="studio-multi", duration=4, resolution="480p", ratio="16:9",
                              generate_audio=True, watermark=False, content=prompt + [
                                  dict(type="image_url", role="reference_image", image_url={"url": "https://media.example.com/a.jpg"}),
                                  dict(type="video_url", role="reference_video", video_url={"url": "https://media.example.com/m.mp4"}),
                                  dict(type="audio_url", role="reference_audio", audio_url={"url": "data:audio/wav;base64,YQ=="}),
                              ]).id,
        "preview": tasks.create(model="studio-preview", duration=4, resolution="480p", ratio="16:9",
                                generate_audio=False, watermark=False, draft=True, content=prompt).id,
        "flash": submit_doubao(tasks, "480p", "studio-flash"),
    }
    require(origin.frame_roles == [[], ["first_frame"], ["first_frame", "last_frame"],
                                   ["reference_image", "reference_video", "reference_audio"], [], []],
            "Lost native media roles")
    denied(404, lambda: relay.get(task_id=tickets["preview"]))
    denied(409, lambda: tasks.delete(task_id=tickets["text"]))
    change.edit("/instances/studio/configure", stopVideo=True)
    denied(503, lambda: submit_doubao(tasks, "480p", alias))
    run.wait_for(lambda: tasks.get(task_id=tickets["text"]).status == "running", 45, "premature completion")
    run.restart()
    origin.media_missing = True
    origin.video.configure("doubao", "succeeded")

    def confirmed():
        result = tasks.list()
        return result.total == len(tickets) and all(t.status == "succeeded" for t in result.items)

    run.wait_for(confirmed, 50, "recovered video status")
    require(all(not item.content for item in tasks.list().items), "Unexpected media before the original account supplied a link")
    origin.media_missing = False
    for case, ticket in tickets.items():
        result = tasks.get(task_id=ticket)
        expected = alias if case in ("text", "ends") else "studio-mini" if case == "first" else "studio-" + case
        require(result.id == ticket and result.model == expected and result.usage.total_tokens == 884,
                "Original model or task was lost")
        require(result.duration == 4 and result.generate_audio is (case == "multi") and
                result.resolution == ("720p" if case == "ends" else "480p"), "Wrong effective parameters")
        require(result.draft is (case == "preview"), "Lost draft status after restart")
        require(result.content.video_url == "https://media.example.com/demo.mp4?signed=temporary",
                "Expected direct result link")
        if case in ("first", "ends"):
            require(result.content.last_frame_url == "https://media.example.com/tail.jpg?signed=temporary",
                    "Missing temporary last frame")
    denied(409, lambda: tasks.delete(task_id=tickets["text"]))
    require(not origin.bad_route and origin.doubao_lookups >= len(tickets), "Unexpected batch, deletion or missing lookup")
    history = buyer.request(BASE + "/usage/videos?model=studio-preview")
    require(history["total"] == 1 and history["items"][0]["details"]["draft"] is True,
            "Wrong draft history")
    history = buyer.request(BASE + "/usage/videos?model=" + local)
    require(history["total"] == 2 and all(v not in json.dumps(history) for v in ("signed=", "private-supplier-echo")),
            "CheAPI history leaked private media or metadata")
    change.edit("/instances/studio/configure", stopVideo=False)
    origin.next_failure = "disconnect"
    denied(502, lambda: submit_doubao(tasks, "480p", alias))
    require(len(origin.creates) == before + len(tickets) + 1, "Replayed billable video creation")
    require(balances(run, "bobby") == "0|0|0", "CheAPI charged wallet or Key")
    print("PASS CheAPI native: model probe, unset fields, references, returned frame, 480p draft, recovery", flush=True)


def points_proof(gate, login, admin, member, tasks, key, origin, run, save, configure, witness, ui, operator, screenshots):
    """An existing key outside the old deployment list. This function is isolated-only."""
    user = "outsider"
    wallet = "/api/v1/credits/accounts/" + user
    videos = BASE + "/usage/videos"
    key_path = BASE + "/keys/" + key["keyId"]
    before = len(origin.creates)
    save(group=dict(id="video-paid", name="Video paid", description="", enabled=True, revision=0,
                    recommended=False, chargeCredits=True, userConcurrency=2,
                    channels={"film":dict(scope="selected", models=[MODEL], multiplier="0.9", videoEnabled=True)},
                    defaults={}))
    save(userId=user, groupId="video-paid")
    member.request(key_path + "/configure", dict(revision=key["revision"], dailyLimitPoints="1"))
    status, raw, _ = gate.request(
        "localhost", "POST", videos + "/quote", login,
        headers={"X-XA-Consumption-Key-Id":key["keyId"], "Content-Type":"application/json"},
        body=json.dumps(dict(model=MODEL, duration=4, ratio="16:9", resolution="480p",
                             content=[dict(type="text", text=PROMPT)])))
    require(status == 200, f"Video quote returned {status}")
    offer = json.loads(raw)
    # 864 x 496, four 24fps seconds and the conservative end frame.
    held = Decimal(40595 * 37 * 9) / 10000000
    require(Decimal(offer["reservedPoints"]) == held and offer["mode"] == "paid",
            "Quote did not use the selected group price")
    require(len(origin.creates) == before and member.request(videos)["total"] == 0,
            "Quote created a task")
    denied(402, lambda: submit(tasks, duration=4))
    require(len(origin.creates) == before, "Unfunded video reached the provider")
    admin.request(wallet + "/adjustments", dict(requestId=str(uuid.uuid4()), kind="topup",
                  reason="isolated video fixture", reference="video", amountPoints="10"))
    for account in ("primary", "second"):
        origin.video.configure(account, "queued")
    request = str(uuid.uuid4())
    task = submit(tasks, duration=4, request=request)
    require(submit(tasks, duration=4, request=request) == task, "Retry returned a different task")
    denied(409, lambda: submit(tasks, duration=5, request=request))
    denied(402, lambda: submit(tasks, duration=4))
    require(len(origin.creates) == before + 1, "Idempotency or soft limit failure")

    def pending():
        balance = admin.request(wallet)
        spend = member.request(BASE + "/keys")[0]["spend"]
        require(Decimal(balance["heldPoints"]) == held and Decimal(balance["availablePoints"]) == 10 - held
                and balance["settledPoints"] == "10" and Decimal(spend["reservedPoints"]) == held
                and spend["totalPoints"] == "0", "Hold counted incorrectly")

    pending()
    configure("video-paid", False, True, "0.5")
    require(submit(tasks, duration=4, request=request) == task, "Withdrawal lost a retained receipt")
    denied(403, lambda: submit(tasks))
    run.restart()
    pending()
    require(tasks.get(task_id=task).id == task, "Withdrawal hid an accepted task")
    for account in ("primary", "second"):
        origin.video.configure(account, "succeeded")
    run.wait_for(lambda: tasks.get(task_id=task).status == "succeeded", 45, "paid completion")
    detail = member.request(videos + "/" + task)
    receipt = detail["receipt"]
    debit = Decimal(821 * 37 * 9) / 10000000
    require(detail["billing"] == "settled" and receipt["postingDay"] and
            Decimal(receipt["valuePoints"]) == Decimal("0.030377") and
            Decimal(receipt["consumptionPoints"]) == debit == Decimal(receipt["debitedPoints"]),
            "Accepted video was repriced, omitted or counted twice")
    spend = member.request(BASE + "/keys")[0]["spend"]
    balance = admin.request(wallet)
    require(Decimal(spend["totalPoints"]) == debit and spend["reservedPoints"] == "0" and
            Decimal(balance["settledPoints"]) == 10 - debit and balance["heldPoints"] == "0", "Bad debit")
    report = "/api/v1/credits/reconciliation/" + user
    row, = admin.request(report + "/receipts?source=video&day=" + receipt["postingDay"])["rows"]
    require(row["id"] == task and Decimal(row["amountPoints"]) == -debit, "Wrong video voucher")
    require(not admin.request(report)["account"]["amounts"]["discrepancyDays"], "Independent balance mismatch")
    if ui:
        from operator_journey.browser import click
        from playwright.sync_api import expect

        # With generation still paused, the buyer must be able to read the original
        # tariff and debit. A projection using the current 0.5 multiplier fails here.
        buyer = ui.login(login)
        buyer.goto(run.url + "/llm/usage?kind=video")
        line = buyer.get_by_role("row").filter(has_text=task)
        click(line, "已结算")
        panel = buyer.get_by_role("dialog").filter(has_text=task)
        for label in (f"创建时预留 {held} 积分", "实际生成 821 Token", "倍率 0.9",
                      "标准价值 0.030377", f"消费计价 {debit}", f"钱包实扣 {debit} 积分",
                      "记账日 " + receipt["postingDay"]):
            expect(panel).to_contain_text(label)
        if screenshots:
            buyer.screenshot(path=str(screenshots / "video-receipt.png"), animations="disabled")
        buyer.context.close()
        page = ui.login(operator)
        page.goto(run.url + "/llm/providers?tab=model-groups")
        card = page.locator(".group-panel article").filter(has_text="Video paid")
        expect(card).to_contain_text("视频未开放")
        click(card, "编辑")
        editor = page.locator(".access-group-editor:visible")
        expect(editor).to_contain_text("37 / 22")
        editor.get_by_role("checkbox", name="允许本组提交视频任务").check()
        click(editor, "核对变更")
        expect(editor).to_contain_text("需重新配置 0 把 Key")
        expect(editor).to_contain_text("1 位成员")
        click(editor, "确认编辑分组")
        expect(card).not_to_contain_text("视频未开放")
        day = receipt["postingDay"]
        page.goto(run.url + f"/?view=reconciliation&userId={user}&from={day}&to={day}")
        report = page.get_by_role("region", name="钱包对账")
        daily = report.get_by_role("table", name="按日核对")
        click(daily.get_by_role("row").filter(has_text=day), "凭证")
        report.get_by_label("凭证来源").select_option("video")
        vouchers = report.get_by_role("table", name="原始凭证").locator("tbody tr")
        expect(vouchers).to_have_count(1)
        for label in ("XA LLM · 视频", task, str(-debit), day):
            expect(vouchers).to_contain_text(label)
        if screenshots:
            vouchers.scroll_into_view_if_needed()
            page.screenshot(path=str(screenshots / "wallet-video.png"))
        page.context.close()
        print("PASS buyer receipt while paused and Console video posting by the same task ID", flush=True)
    else:
        configure("video-paid", True, True, "0.5")
    require(submit(tasks, duration=4, request=request) == task, "Restart lost a task identity")
    origin.next_failure = "disconnect"
    denied(502, lambda: submit(tasks, duration=4, request=str(uuid.uuid4())))
    pending_task, = admin.request(videos + "?scope=global&billing=review")["items"]
    require(pending_task["billing"] == "review" and pending_task["review"] == "submission_unknown",
            "An uncertain response silently released the reservation")
    item = videos + "/" + pending_task["id"]
    waiver = dict(requestId=str(uuid.uuid4()), reason="No upstream identifier after original account check")
    member.request(videos + "?scope=global", expected=403)
    member.request(videos + "/prices", expected=403)
    member.request(item + "/waive", waiver, expected=403)
    admin.request("/api/v1/users", dict(userId="chief", displayName="Project lead", role="admin",
                  projectIds=["chat"], allProjects=False))
    project_key = admin.request("/api/v1/users/chief/access-key", {})["accessKey"]
    witness.add_credentials({"projectManager": project_key})
    manager = ManagementClient(gate, project_key)
    require(manager.request(videos + "?scope=global")["canWaive"] is False, "Project scope leaked wallet authority")
    manager.request(item + "/waive", waiver, expected=403)
    member.request(item + "/recheck", {}, expected=403)
    admin.request(item + "/waive", waiver, expected=409)
    manager.request(item + "/recheck", {})
    manager.request(item + "/waive", waiver, expected=403)
    admin.request(item + "/waive", dict(waiver, amountPoints="123"), expected=400)
    waived = admin.request(item + "/waive", waiver)
    require(waived["billing"] == "waived" and waived["receipt"]["requestId"] == waiver["requestId"],
            "Missing waiver evidence")
    require(admin.request(item + "/waive", waiver) == waived, "Repeated waiver changed the receipt")
    require(admin.request(wallet) == balance and len(origin.creates) == before + 2,
            "Uncertain video was charged or resubmitted")
    require(not member.request(item)["receipt"].get("reason") and
            not member.request(item)["quote"].get("groupIdentity") and
            not manager.request(item + "?scope=global")["receipt"].get("reason"), "Private settlement evidence exposed")
    tasks.delete(task_id=task)
    denied(404, lambda: tasks.get(task_id=task))
    retained = member.request(videos + "/" + task)
    require(retained["deleted"] and retained["receipt"] == receipt, "Deletion erased a paid receipt")
    print("PASS video quote, soft limit, held points, restart, original price, wallet, idempotency and waiver", flush=True)


def submit_doubao(tasks, case, model):
    frames = []
    if case in ("first", "ends"):
        # Exercise the SDK's inline JPEG path as well as remote frame URLs. Only the wire shape is simulated.
        urls = ("data:image/jpeg;base64,/9j/2Q==", "https://media.example.com/b.png")
        for i, role in enumerate(("first_frame", "last_frame")[:1 if case == "first" else 2]):
            frames.append(dict(type="image_url", role=role, image_url=dict(url=urls[i])))
    text = "A smooth transition of the background and circle colours. Fixed camera. Silent." if frames else PROMPT
    return tasks.create(model=model, content=[dict(type="text", text=text), *frames], duration=4,
                        resolution="720p" if case == "ends" else "480p", ratio="16:9",
                        watermark=False, generate_audio=False, return_last_frame=bool(frames)).id


def browser_proof(stack, gate, admin, member, ticket, key_id, args):
    from operator_journey.browser import Workspace, click
    import re
    from playwright.sync_api import expect

    ui = Workspace(stack, gate)
    page = ui.login(member)
    page.goto(ui.url + "/llm/")
    page.get_by_role("button", name=re.compile(r"^视频\s*\d+$")).click()
    page.get_by_role("link", name="视频接入指南", exact=True).first.click()
    expect(page.get_by_role("heading", name="Seedance 视频 API")).to_be_visible()
    expect(page.get_by_text(ui.url + NATIVE, exact=True)).to_be_visible()
    expect(page.get_by_text("渠道 · Video", exact=True)).to_be_visible()
    page.get_by_text("预估视频积分", exact=True).click()
    click(page, "查询预留")
    expect(page.get_by_text("预计占用 0 积分", exact=True)).to_be_visible()
    click(page, "cURL")
    expect(page.get_by_text(re.compile(r"curl -sS")).first).to_be_visible()
    click(page, "Python SDK")
    if args.screenshots:
        page.screenshot(path=str(args.screenshots / "guide.png"))
    page.get_by_role("link", name="查看视频任务").click()
    row = page.get_by_role("row").filter(has_text=ticket)
    expect(row).to_contain_text("821")
    expect(row).to_contain_text("First")
    expect(page.get_by_role("combobox", name="个人 Key", exact=True)).to_have_value(key_id)
    click(row, "仅统计")
    panel = page.get_by_role("dialog").filter(has_text=ticket)
    expect(panel).to_contain_text("钱包实扣 0 积分")
    page.keyboard.press("Escape")
    click(row, "获取下载链接")
    expect(row.get_by_role("link", name="下载视频 ↗")).to_be_visible()
    if args.screenshots:
        page.screenshot(path=str(args.screenshots / "videos.png"))
    page.get_by_role("combobox", name="任务状态", exact=True).select_option("failed")
    expect(page.get_by_text("当前范围没有视频任务。")).to_be_visible()
    page.go_back()
    expect(row).to_be_visible()
    page.get_by_role("link", name="个人 API Key", exact=True).first.click()
    page.get_by_role("article").filter(has_text="First").get_by_role("link", name="视频任务").click()
    expect(row).to_be_visible()
    page.context.close()

    page = ui.login(admin)
    page.get_by_role("link", name="模型服务", exact=True).click()
    click(page, re.compile("账号和执行情况"))
    click(page, "查看视频任务 quota-local / primary")
    expect(page.get_by_role("heading", name="应用视频任务")).to_be_visible()
    admin_row = page.get_by_role("row").filter(has_text=ticket)
    expect(admin_row).to_contain_text("primary")
    expect(admin_row.get_by_role("button", name="获取下载链接")).to_have_count(0)
    page.get_by_role("link", name="模型服务", exact=True).click()
    click(page, "接入服务")
    click(page, re.compile("自定义服务"))
    page.get_by_label("接口协议", exact=True).select_option("seedance")
    page.get_by_label("渠道名称", exact=True).fill("Video test")
    page.get_by_label("Base URL", exact=True).fill("https://video.example.com/api/v3")
    expect(
        page.get_by_text("实际请求地址 · https://video.example.com/api/v3" + PATH, exact=True)
    ).to_be_visible()
    page.get_by_label("Base URL", exact=True).fill("https://cheapi.cc/doubao/api/v3")
    expect(page.get_by_text("实际请求地址 · https://cheapi.cc" + DOUBAO, exact=True)).to_be_visible()
    page.context.close()
    print("PASS member and administrator video workspaces", flush=True)
    return ui


def balances(run, user="alice"):
    assert user in ("alice", "bobby")
    return run.postgres.sql(
        f"""
        SELECT coalesce((SELECT balance FROM platform.credit_accounts WHERE user_id='{user}'),0),
               coalesce((SELECT sum(total_debited) FROM llm.key_spend WHERE user_id='{user}'),0),
               (SELECT count(*) FROM llm.usage_calls WHERE user_id='{user}')
    """
    ).strip()


def frame(role, x):
    # Only for the explicit live test. No external media or real people.
    import base64
    import io
    from PIL import Image, ImageDraw

    picture = Image.new("RGB", (960, 540), (249, 211, 114))
    draw = ImageDraw.Draw(picture)
    draw.ellipse((x - 95, 155, x + 95, 345), fill=(22, 75, 191))
    draw.ellipse((x - 110, 373, x + 110, 390), fill=(218, 159, 70))
    buffer = io.BytesIO()
    picture.save(buffer, format="JPEG", quality=90)
    return dict(
        type="image_url",
        role=role,
        image_url=dict(url="data:image/jpeg;base64," + base64.b64encode(buffer.getvalue()).decode("ascii")),
    )


def public_ipv4(host, resolve):
    # Optional local-lab workaround for DNS clients that only return a synthetic proxy address.
    # Never change system DNS or the Runtime public-address check. The TLS peer is still the named host.
    import ipaddress
    import socket

    if resolve:
        import httpx

        context = ssl.create_default_context(cafile="/etc/ssl/certs/ca-certificates.crt")
        with httpx.Client(verify=context, trust_env=False, timeout=10) as dns:
            data = (
                dns.get("https://dns.google/resolve", params={"name": host, "type": "A"})
                .raise_for_status()
                .json()
            )
            ips = [r["data"] for r in data.get("Answer", []) if r["type"] == 1]
    else:
        ips = [r[4][0] for r in socket.getaddrinfo(host, 443, socket.AF_INET)]
    require(ips and all(ipaddress.IPv4Address(ip).is_global for ip in ips), "Public IPv4 address required")
    return ips[0]


def download(url, target, resolve):
    # Media gets neither the application bearer nor the upstream credential.
    import hashlib
    import httpx

    parsed = urlsplit(url)
    require(
        parsed.scheme == "https" and parsed.hostname and not parsed.username and parsed.port in (443, None),
        "Invalid media address",
    )
    ip = public_ipv4(parsed.hostname, resolve)
    context = ssl.create_default_context(cafile="/etc/ssl/certs/ca-certificates.crt")
    digest = hashlib.sha256()
    size = 0
    prefix = bytearray()
    with httpx.Client(verify=context, trust_env=False, follow_redirects=False, timeout=90) as http:
        with http.stream(
            "GET",
            httpx.URL(url).copy_with(host=ip),
            headers={"Host": parsed.hostname},
            extensions={"sni_hostname": parsed.hostname},
        ) as response:
            require(response.status_code == 200, f"Media HTTP {response.status_code}")
            with target.open("xb") as file:
                for chunk in response.iter_bytes():
                    size += len(chunk)
                    require(size < 128 * 1024 * 1024, "Media exceeds proof budget")
                    prefix.extend(chunk[: max(0, 64 - len(prefix))])
                    file.write(chunk)
                    digest.update(chunk)
    require(size > 1024 and b"ftyp" in prefix, "No ISO video")
    return dict(bytes=size, sha256=digest.hexdigest())


def check_media(path, record):
    # Opt-in CheAPI only. A task response cannot establish the actual file dimensions or audio stream.
    import av

    with av.open(str(path), format="mp4", options={"protocol_whitelist": "file"}) as video:
        require(len(video.streams.video) == 1 and not video.streams.audio, "Expected one silent video")
        stream = video.streams.video[0]
        width, height = stream.codec_context.width, stream.codec_context.height
        fps = float(stream.average_rate)
        count = sum(1 for _ in video.decode(video=0))
        record(stage="decoded", width=width, height=height, frames=count, fps=fps)
        require(fps > 0 and abs(count / fps - 4) < 0.1, "Unexpected video duration")
        require(832 <= width <= 896 and 464 <= height <= 512 and abs(width / height - 16 / 9) < 0.06,
                "Unexpected 480p dimensions")


def live_proof(args, tasks, alice, run, admin):
    # Explicit operator command, never a CI or deployment dependency. Keep a receipt before any possible charge.
    receipt = args.evidence / "receipt.jsonl"

    def record(**event):
        with receipt.open("a", encoding="utf-8") as file:
            print(json.dumps(event, sort_keys=True), file=file, flush=True)
            os.fsync(file.fileno())
        print(json.dumps(event, sort_keys=True), flush=True)

    opening = balances(run)
    require(opening == "0|0|0", "Unexpected pilot balance")
    cases = [(args.live_krill, MODEL, None)]
    if args.live_ark:
        cases = [("ark", ARK_MODEL, None)]
    if args.live_cheapi:
        cases = [("cheapi", MODEL, None)]
    if args.live_krill == "multimodal":
        text = dict(
            type="text",
            text="The blue circle gently glides from left to right above a golden surface. Silent.",
        )
        cases = [
            ("text25", NEXT, None),
            ("first", MODEL, [text, frame("first_frame", 240)]),
            ("ends", MODEL, [text, frame("first_frame", 240), frame("last_frame", 720)]),
        ]
    accepted = {}
    for label, model, content in cases:
        record(case=label, model=model, stage="intent")
        try:
            if args.live_cheapi:
                ticket = submit(tasks, model, duration=4)
            elif args.live_ark:
                ticket = tasks.create(
                    model=model,
                    content=[dict(type="text", text=PROMPT)],
                    resolution="480p",
                    ratio="16:9",
                    duration=4,
                    generate_audio=False,
                    watermark=True,
                ).id
            else:
                ticket = submit(tasks, model, content)
        except Exception as error:
            response = getattr(error, "response", None)
            reason = response.headers.get("X-XA-Access-Reason") if response is not None else None
            record(
                case=label,
                stage=(
                    "rejected"
                    if reason and reason not in ("video_submission_unknown", "video_storage_unavailable")
                    else "create_unconfirmed"
                ),
                http=getattr(error, "status_code", None),
                reason=reason if reason and reason.startswith("video_") else None,
            )
            break
        accepted[ticket] = label
        record(case=label, stage="ack", id=ticket)
        instance = admin.request(SUPPLY)["providers"]["primary"]
        require(instance["activeExecutions"] == 0, "Worker held after creation")
    if args.live_krill == "multimodal" and accepted:
        run.restart()
        record(stage="restarted")
    pending = set(accepted)
    ok = 0
    end = time.monotonic() + 1500
    prior = {}
    while pending and time.monotonic() < end:
        for ticket in sorted(pending):
            result = tasks.get(task_id=ticket)
            require(result.id == ticket, "Task binding changed")
            if prior.get(ticket) != result.status:
                record(id=ticket, stage="status", status=result.status)
                prior[ticket] = result.status
            if result.status in ("queued", "running"):
                continue
            pending.remove(ticket)
            if result.status != "succeeded":
                record(id=ticket, stage="terminal_error", reason=result.error.code if result.error else None)
                continue
            require(result.usage is not None and result.usage.completion_tokens > 0, "No reported usage")
            proof = download(
                result.content.video_url, args.evidence / (accepted[ticket] + ".mp4"), args.public_dns
            )
            if args.live_cheapi:
                record(case="cheapi", stage="spec", duration=result.duration,
                       resolution=result.resolution, ratio=result.ratio, audio=result.generate_audio)
                require(result.duration == 4 and result.resolution == "480p" and result.ratio == "16:9"
                        and result.generate_audio is False, "Confirmed output does not match the requested video")
                check_media(args.evidence / "cheapi.mp4", record)
            ok += 1
            record(
                id=ticket,
                stage="download",
                completionTokens=result.usage.completion_tokens,
                totalTokens=result.usage.total_tokens,
                **proof,
            )
        if pending:
            time.sleep(10)
    history = alice.request(BASE + "/usage/videos")
    require(
        {v["id"] for v in history["items"] if v["status"] == "succeeded"}
        == {k for k, s in prior.items() if s == "succeeded"},
        "History and SDK disagree",
    )
    require(balances(run) == opening, "Video changed chat usage or XA wallet")
    matched = admin.request(SUPPLY)["providers"]["primary"]["video"]["largestBatch"]
    record(
        stage="verified",
        successes=ok,
        accepted=len(accepted),
        xaDebited="0",
        keyDebited="0",
        largestBatch=matched,
    )
    require(ok == len(cases), "Incomplete live video acceptance")


def main():
    parser = ArgumentParser()
    parser.add_argument("--gateway-fixture", type=Path, default=Path("distribution/server").resolve())
    runtime_inputs(parser, required=False)
    group = parser.add_mutually_exclusive_group()
    parser.add_argument(
        "--browser", action="store_true", help="Use installed Playwright with the controlled origin only"
    )
    parser.add_argument("--frontend-dist", type=Path)
    parser.add_argument("--screenshots", type=Path)
    group.add_argument(
        "--scale", type=int, choices=(100, 1000), help="Optional isolated mixed supply workload"
    )
    parser.add_argument("--scale-mode", choices=("observe", "paid", "free"), default="observe",
                        help="Isolated --scale only. Compare funded and zero-multiplier video with free Messages.")
    parser.add_argument("--submitters", type=int, choices=(1, 2, 4), default=4)
    parser.add_argument("--rate", type=int, choices=(2, 4, 8, 16), default=16)
    parser.add_argument("--stock", type=int, choices=(1, 8, 32, 112), default=32)
    parser.add_argument("--accounts", type=int, choices=(1, 10), default=1)
    group.add_argument(
        "--live-ark",
        action="store_true",
        help="Explicitly run ONE paid low-resolution official generation with ARK_API_KEY",
    )
    group.add_argument(
        "--live-krill",
        choices=("fast", "multimodal"),
        help="Explicitly run PAID Krill calls with KRILL_API_KEY",
    )
    group.add_argument(
        "--live-cheapi", action="store_true",
        help="Explicitly run ONE paid 480p Fast generation on cheapi.cc with CHE_API_KEY",
    )
    parser.add_argument("--evidence", type=Path)
    parser.add_argument(
        "--public-dns", action="store_true", help="Use DNS over HTTPS for live test hostnames only"
    )
    parser.add_argument("--commit")
    parser.add_argument("--version")
    args = parser.parse_args()
    if args.scale_mode != "observe" and not args.scale:
        parser.error("--scale-mode requires isolated --scale")
    if not args.runtime_zip:
        parser.error("--runtime-zip is required")
    official = os.environ.pop("ARK_API_KEY", "").strip()
    krill = os.environ.pop("KRILL_API_KEY", "").strip()
    cheapi = os.environ.pop("CHE_API_KEY", "").strip()
    live = cheapi if args.live_cheapi else official if args.live_ark else krill
    if args.live_cheapi:
        import av  # Check the optional local decoder before spending.

    if args.live_krill or args.live_ark or args.live_cheapi:
        require(
            not os.environ.get("CI") and not os.environ.get("GITHUB_ACTIONS"),
            "Live video proof is manual only",
        )
        require(
            not args.browser and not args.frontend_dist and not args.screenshots,
            "Live operations use the packaged API only",
        )
        require(
            live and args.evidence and not args.evidence.exists(),
            "Provide a credential and new evidence directory",
        )
        args.evidence.mkdir(mode=0o700)
    else:
        live = None
        isolated_network()
        if args.screenshots:
            args.screenshots.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="xa-llm-video-") as tmp:
        root = Path(tmp)
        if not args.candidate:
            args.candidate = local_receipt(args.runtime_zip, root / "candidate.json")
        runtime = verified_runtime(args, root / "runtime")
        try:
            exercise(args, root, runtime, live)
        except Exception as error:
            if not live:
                raise
            # Do not echo SDK errors (which can contain URLs or request details) from a live session.
            import traceback

            frames = traceback.extract_tb(error.__traceback__)
            print(
                "Live video check stopped:", type(error).__name__, [(f.name, f.lineno) for f in frames[-6:]]
            )
            if isinstance(error, ValueError) and str(error).startswith("Video probe failed:"):
                print(str(error))
            raise SystemExit(1) from None


if __name__ == "__main__":
    main()
