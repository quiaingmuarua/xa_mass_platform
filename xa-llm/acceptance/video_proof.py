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
from urllib.parse import parse_qs, urlsplit

from volcenginesdkarkruntime import Ark

from archives import local_receipt, require, runtime_inputs, verified_runtime
from isolated_gateway import IP, isolated_network, serve
from operator_journey.client import BASE, SUPPLY, ManagementClient, SupplyChanges
from standard_runtime import standard_runtime

PATH = "/contents/generations/tasks"
NATIVE = BASE + "/ark/v3"
HOST = "video.example.com"
DOUBAO = "/doubao/api/v3" + PATH
MODEL = "doubao-seedance-2-0-fast-260128"
NEXT = "doubao-seedance-2-5-260628"
ARK_MODEL = MODEL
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
        self.secrets = {name: secrets.token_hex(24) for name in ("primary", "second", "chat", "doubao")}
        self.bad_route = False
        self.partial = False
        self.next_failure = None
        self.throttle_batch = False

    def handler(self):
        from simulator.server import Handler as SimulatorHandler
        from simulator.accounts import Problem
        from simulator.video import PATH as native

        state = self

        class Handler(SimulatorHandler):
            def dispatch(self):
                auth = self.headers.get("Authorization")
                account = next((k for k, v in state.secrets.items() if auth == "Bearer " + v), None)
                body = self.read(8 * 1024 * 1024)[0] if self.command == "POST" else None
                if self.path == "/v1/messages" and account == "chat" and body:
                    state.chats.append(body["model"])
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
                        state.creates.append(account)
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
                if not account or account == "chat" or not parsed.path.startswith(native):
                    state.bad_route = True
                    raise Problem(403, "wrong_route")
                fault = None
                if body is not None:
                    state.creates.append(account)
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
                        parsed.path.split("/")[-1]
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
    # Only connection values differ for the normal SDK path. Disable transport retries for paid live proof.
    sdk = Ark(base_url=url + NATIVE, api_key=token, **({"max_retries": 0} if live else {}))
    stack.callback(sdk.close)
    return sdk.content_generation.tasks


def submit(tasks, model=MODEL, content=None, duration=5, resolution="480p"):
    return tasks.create(
        model=model,
        content=content or [{"type": "text", "text": PROMPT}],
        resolution=resolution,
        ratio="16:9",
        duration=duration,
        generate_audio=False,
        watermark=False,
    ).id


def exercise(args, root, runtime, live=None):
    work = root / "work"
    work.mkdir(mode=0o700)
    name = ("ark.cn-beijing.volces.com" if args.live_ark else "api.kbsfdxc.net") if live else HOST
    if args.live_cheapi:
        name = "cheapi.cc"
    models = [MODEL] if args.live_cheapi else [ARK_MODEL] if args.live_ark else [MODEL, NEXT]
    ip = public_ipv4(name, args.public_dns) if live else IP
    (work / "hosts").write_text(f"127.0.0.1 localhost\n{ip} {name}\n")
    if not live:
        with (work / "hosts").open("a") as hosts:
            hosts.write(f"{IP} ark.cn-beijing.volces.com\n")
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
            stack.enter_context(serve(gate, origin.handler(), origin.hold, HOST, "ark.cn-beijing.volces.com"))
        admin = ManagementClient(gate, api.key, requests_per_second=8)
        change = SupplyChanges(admin.request)
        print("Runtime ready", runtime[2]["gitCommit"][:10], flush=True)
        change.define("model-providers", "byte", displayName="ByteDance")
        for model in models:
            change.define("models", model, modelProvider="byte", kind="video", codingOnly=False, aliases=[])
        definition = change.define(
            "channels",
            "film",
            displayName="Video",
            addressMode="fixed",
            protocol="seedance",
            authentication="bearer",
            endpoint="https://" + name + (DOUBAO if args.live_cheapi else "/api/v3" + PATH),
            modelMapping={m: m for m in models},
        )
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
            models=models,
            maxParallel=2,
            apiKey=markers["upstream"],
        )
        verified = change.edit("/instances/primary/verify", model=models[0])
        require(verified["passed"], "Video probe failed: " + str(verified["result"]))
        require(live or not origin.creates, "The credential check must not create a video")
        change.edit("/instances/primary/enable")
        print("Video account verified and enabled", flush=True)

        if args.scale:
            video_mixed.prepare(change, admin, origin, HOST, models, args.accounts, args.stock)

        def save(**payload):
            change.apply(*change.review(**payload))

        save(
            group=dict(
                id="pilot",
                name="Pilot",
                description="",
                enabled=True,
                revision=0,
                recommended=False,
                channels={
                    "film": dict(scope="selected", models=models),
                    **({"text": dict(scope="selected", models=[video_mixed.CHAT])} if args.scale else {}),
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

        key, tasks = issue(alice, "First")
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
        _, outside = issue(join("outsider"), "Outside")
        denied(403, lambda: submit(outside))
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
        require(ticket not in origin.video.tasks and ticket.startswith("cgt-"), "Upstream identity leaked")
        denied(404, lambda: second.get(task_id=ticket))
        denied(404, lambda: second.delete(task_id=ticket))
        denied(404, lambda: bob.get(task_id=ticket))
        require(not second.list().total, "Another Key saw a video")
        require(tasks.get(task_id=ticket).status in ("queued", "running"), "Missing active state")
        denied(400, lambda: tasks.delete(task_id=ticket))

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
        require(len(origin.creates) == 2, "Stopped account received create")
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
            models=models,
            maxParallel=2,
            apiKey=origin.secrets["second"],
        )
        change.edit("/instances/second/enable")
        witness.add_credentials({"secondary": origin.secrets["second"]})
        extra = submit(second, model=NEXT)
        require(origin.creates[-1] == "second", "Stopped account received a new create")
        alice.request(
            BASE + "/keys/" + other["key"]["keyId"] + "/revoke",
            dict(revision=other["key"]["revision"]),
            expected=204,
        )
        denied(401, lambda: second.get(task_id=extra))
        change.edit("/instances/primary/enable")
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
        require(origin.singles and not origin.partial, "Missing item was not reconciled")
        stats = admin.request(SUPPLY)["providers"]["primary"]["video"]
        require(stats["ignoredResults"] == 1 and not stats["uncertain"], "Unexpected task was not isolated")
        require(balances(run) == "0|0|0", "Video contaminated the wallet, Key debits or chat usage")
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
        admin.request(BASE + "/usage/videos/" + ticket + "/media", expected=403)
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
        require(not origin.bad_route and len(origin.deletes) == 1, "Wrong provider")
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
        require(balances(run) == "0|0|0", "Rejected video charged")
        # Same API on the managed, synthetic Ark origin. Its queue cancellation contract differs from Krill.
        definition = change.define(
            "channels",
            "official",
            displayName="Official",
            addressMode="fixed",
            protocol="seedance",
            authentication="bearer",
            endpoint="https://ark.cn-beijing.volces.com/api/v3" + PATH,
            modelMapping={MODEL: MODEL},
        )
        change.edit(
            "/channels/reference",
            id="official",
            definitionId="official",
            definitionRevision=definition["apiProviders"]["official"]["definitionRevision"],
        )
        change.edit(
            "/instances",
            id="beijing",
            apiProvider="official",
            models=[MODEL],
            maxParallel=2,
            apiKey=origin.secrets["primary"],
        )
        change.edit("/instances/beijing/enable")
        save(
            group=dict(
                id="cancel",
                name="Cancel",
                description="",
                enabled=True,
                revision=0,
                recommended=False,
                channels={"official": dict(scope="selected", models=[MODEL])},
                defaults={},
            )
        )
        save(userId="bobby", groupId="cancel")
        buyer = ManagementClient(gate, logins["bobby"])
        account = buyer.request(
            BASE + "/keys",
            dict(
                name="Ark",
                assignments={"byte": "official"},
                authorization=buyer.request(BASE + "/consumption")["authorization"],
            ),
        )
        witness.add_credentials({"cancel": account["token"]})
        official = client(run.url, account["token"], stack)
        queued = submit(official)
        official.delete(task_id=queued)
        require(official.get(task_id=queued).status == "cancelled", "Cancelled record is no longer visible")
        official.delete(task_id=queued)
        denied(404, lambda: official.get(task_id=queued))
        print(
            "PASS Official Ark SDK, isolated video identities, batch, restart, media and deletion", flush=True
        )
        doubao_proof(change, origin, buyer, save, stack, run, witness, official)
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


def doubao_proof(change, origin, buyer, save, stack, run, witness, official):
    """Native relay with mapped model discovery and no upstream task list or deletion."""
    local = "studio-fast"
    alias = "studio-video"
    for name in STUDIO:
        change.define("models", name, modelProvider="byte", kind="video", codingOnly=False,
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
    save(group=dict(id="studio", name="Studio", description="", enabled=True, revision=0,
                    recommended=False, channels={"studio": dict(scope="all", models=[])}, defaults={}))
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
    denied(404, lambda: official.get(task_id=tickets["preview"]))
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
