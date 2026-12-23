"""Local Basic -> qualified personal -> Basic with actual, private deployment files."""

from argparse import ArgumentParser, Namespace
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler
from pathlib import Path
import json
import os
import secrets
import subprocess
import sys
import tempfile
import threading
import uuid

import anthropic
from archives import local_receipt, verified_runtime, require
from candidate_host import stop_process
from isolated_gateway import IP, isolated_network, serve
from remote_hosts import API, HOSTS
from sdk_evidence import client
from standard_runtime import create_user, standard_runtime

CHANNELS = {
    "opencode-go": {"a": "a", "b": "b"},
    "magpie-opencode-go": {"a": "opencode/a", "b": "opencode/b"},
    "magpie-copilot": {"c": "copilot/c"},
    "magpie-google": {"d": "google/d"},
}
DIRECT, MAGPIE, COPILOT, GOOGLE = CHANNELS
SUPPLY = API + "/supply"
HOSTS_DNS = ("direct.example.com", "magpie-a.example.com", "magpie-b.example.com")


def exercise(args, root):
    isolated_network()
    args.candidate = local_receipt(args.runtime_zip, root / "candidate.json")
    runtime = verified_runtime(args, root / "runtime")
    prior = Namespace(
        runtime_zip=args.prior_runtime_zip,
        candidate=local_receipt(args.prior_runtime_zip, root / "prior.json"),
    )
    old_runtime = verified_runtime(prior, root / "prior")
    work = root / "work"
    work.mkdir()
    (work / "hosts").write_text("127.0.0.1 localhost\n" + "".join(f"{IP} {h}\n" for h in HOSTS_DNS))
    secrets_by_id = {k: secrets.token_hex(24) for k in ("input", "direct", "a1", "a2", "b1", "b2")}
    seen, release = [], threading.Event()

    class Origin(BaseHTTPRequestHandler):
        def log_message(self, *unused):
            pass

        def do_POST(self):
            body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            host = self.headers.get("Host")
            key = next(
                (k for k, v in secrets_by_id.items() if self.headers.get("Authorization") == "Bearer " + v),
                None,
            )
            model = body["model"]
            seen.append((host, key, model))
            if (
                self.path != "/v1/messages"
                or key not in ("direct", "a1", "a2", "b1", "b2")
                or body["messages"][-1]["content"] != secrets_by_id["input"]
            ):
                self.send_error(400)
                return
            usage = dict(input_tokens=1, output_tokens=1)
            answer = dict(
                id="msg_test",
                type="message",
                role="assistant",
                model="reported",
                content=[],
                stop_reason=None,
                stop_sequence=None,
                usage=usage,
            )
            self.send_response(200)
            if body.get("stream"):
                self.send_header("Content-Type", "text/event-stream")
                self.end_headers()

                def event(name, **fields):
                    self.wfile.write(
                        f"event: {name}\ndata: {json.dumps(dict(type=name, **fields))}\n\n".encode()
                    )

                event("message_start", message=answer)
                event("content_block_start", index=0, content_block=dict(type="text", text=""))
                event("content_block_delta", index=0, delta=dict(type="text_delta", text="ok"))
                if not release.wait(25):
                    return
                event("content_block_stop", index=0)
                event(
                    "message_delta",
                    delta=dict(stop_reason="end_turn", stop_sequence=None),
                    usage=dict(output_tokens=1),
                )
                event("message_stop")
            else:
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                answer.update(stop_reason="end_turn", content=[dict(type="text", text="ok")])
                self.wfile.write(json.dumps(answer).encode())

    options = Namespace(
        gateway_fixture=Path("distribution/server").resolve(),
        redis_image=None,
        channel_cutover=True,
        prior_runtime=old_runtime,
        remote_management=True,
        managed=True,
        provider_affinity=True,
    )
    catalog = {
        "enabled": True,
        "candidate-count": 16,
    }
    with ExitStack() as stack:
        api, run, witness, gate, basic = stack.enter_context(
            standard_runtime(options, work, secrets_by_id, {"redis": {}}, runtime, catalog=catalog)
        )
        stack.enter_context(serve(gate, Origin, release, *HOSTS_DNS))

        def http(path, body=None, expected=200):
            return api.http(run.url, path, body, expected=expected)

        def define(kind, name, **values):
            revision = http(SUPPLY + "/definitions")["revision"]
            http(
                SUPPLY + "/definitions/" + kind,
                dict(revision=revision, operation="create", id=name, **values),
                201,
            )

        def params(model):
            return dict(
                model=model, max_tokens=16, messages=[dict(role="user", content=secrets_by_id["input"])]
            )

        def turn(key, model, account, channel=None):
            n = len(seen)
            with client(run.url, key) as sdk:
                try:
                    r = sdk.messages.with_raw_response.create(**params(model))
                except anthropic.APIStatusError as failure:
                    mid = failure.response.headers.get("x-xa-message-id")
                    pool = http("/api/v1/runtime-view/worker-groups/chat-workers/pools:observe",
                                dict(poolName="chat-model-target", bucketLimit=50, sampleLimit=50))
                    ready = {s["workerId"] for s in pool["samples"] if s["ready"]}
                    rows = http(API + "/usage?scope=global&messageId=" + mid)["recent"] if mid else []
                    print("Turn failed",account,failure.status_code,"new origin calls",len(seen)-n,
                          "ready",len(ready),"original eligible",bool(ready & old["a"]),
                          "stage",[(r.get("reason"),bool(r.get("workerId"))) for r in rows],flush=True)
                    raise
                require(r.parse().model == "reported", "Response identity")
                mid = r.headers["x-xa-message-id"]
            recent = lambda: http(API + "/usage?scope=global&messageId=" + mid)["recent"]
            run.wait_for(recent, 5, "usage")
            (row,) = recent()
            require(
                len(seen) == n + 1
                and seen[-1][1] == account
                and row["receiptVerified"]
                and row["terminalWritten"]
                and row["model"] == model
                and row["upstreamModel"] == "reported"
                and row.get("actualApiProvider") == channel
                and row.get("requestedApiProvider") == (channel if key != api.key else None),
                "Origin, qualification or receipt mismatch",
            )
            if channel:
                require(
                    seen[-1]
                    == (
                        HOSTS_DNS[0 if account == "direct" else 1 if account.startswith("a") else 2],
                        account,
                        CHANNELS[channel][model],
                    )
                    and row["upstreamRequestModel"] == seen[-1][2],
                    "Wrong target or credential",
                )
            return row["workerId"]

        def deny(key, model, expected=(502, 503, 504)):
            n = len(seen)
            with client(run.url, key) as sdk:
                try:
                    sdk.messages.create(**params(model))
                    raise AssertionError("Unexpected accepted turn")
                except anthropic.APIStatusError as e:
                    require(e.status_code in expected, "Unexpected rejection")
            require(len(seen) == n, "Unapproved input reached an origin")

        paths, commands, children, reviews = {}, {}, {}, {}
        for i, tag in enumerate(("a", "b"), 1):
            path = paths[tag] = work / tag
            path.mkdir()
            commands[tag] = [
                "java",
                "-XX:ActiveProcessorCount=2",
                "-Xmx256m",
                f"-Djdk.net.hosts.file={work / 'hosts'}",
                f"-Djavax.net.ssl.trustStore={work / 'origins.p12'}",
                "-Djavax.net.ssl.trustStorePassword=changeit",
                "-jar",
                str(args.host_jar.resolve()),
                "--config",
            ]
            (path / "basic.json").write_text(json.dumps(dict(keyId=basic[0], secret=basic[1])))
            channels, instances, bindings = {}, {}, {}
            for num, identity in enumerate((MAGPIE, COPILOT if tag == "a" else GOOGLE), 1):
                pid = "p" + str(num)
                (path / (pid + ".key")).write_text(secrets_by_id[tag + str(num)])
                spec = dict(
                    endpoint="https://" + HOSTS_DNS[i] + "/v1/messages",
                    authentication="bearer",
                    modelMapping=CHANNELS[identity],
                )
                channels[pid] = spec
                bindings[pid] = dict(
                    **spec, apiProvider=pid, addressMode="host", definitionId=identity, definitionRevision=1
                )
                models = ["a"] if tag == "b" and num == 1 else list(CHANNELS[identity])
                instances[pid] = dict(
                    apiProvider=pid,
                    models=models,
                    maxParallel=3 - num,
                    usageType="subscription",
                    apiKeyFile=pid + ".key",
                )
            config = dict(
                hostKey="lab-" + tag,
                runtimeApiBaseUrl=gate.worker_url,
                gatewayCredentialFile="basic.json",
                statusFile="runtime.json",
                apiProviders=channels,
                providers=instances,
            )
            (path / "old.json").write_text(json.dumps(config))
            (path / "reviewed.json").write_text(
                json.dumps(
                    dict(
                        hostKey=config["hostKey"],
                        providerAccessKeyFile="runtime.key",
                        providers=bindings,
                        enableManagement=True,
                    )
                )
            )

        def start(tag, filename):
            path = paths[tag]
            (path / "runtime.json").unlink(missing_ok=True)
            with (path / "host.log").open("ab") as log:
                command = commands[tag].copy()
                if filename == "old.json":
                    command[command.index("-jar") + 1] = str(args.prior_host_jar.resolve())
                child = subprocess.Popen(command + [filename], cwd=path, stdout=log, stderr=subprocess.STDOUT)
            children[tag] = child
            stack.callback(stop_process, child)

            def ready():
                require(child.poll() is None, "Host exited")
                status = path / "runtime.json"
                if not status.exists():
                    return False
                snapshot = json.loads(status.read_text())
                if filename != "old.json":
                    return (
                        snapshot["managerWorkerId"]
                        and sum(p["socketOpen"] for p in snapshot["providers"].values()) == 3
                    )
                rows = snapshot["replicas"]
                return len(rows) == 3 and all(r["state"] == "socket_open" for r in rows)

            run.wait_for(ready, 45, "Host registration")
            snapshot = json.loads((path / "runtime.json").read_text())
            return (
                {snapshot["managerWorkerId"]}
                if filename != "old.json"
                else {r["workerId"] for r in snapshot["replicas"]}
            )

        def due(host, pid, count, exclude=()):
            def ready():
                ids = [
                    r["workerId"]
                    for r in run.workers("chat-workers", limit=100)
                    if r["workerProperties"].get("llm.hostKey") == host
                    and r["workerProperties"].get("llm.providerId") == pid
                    and r["workerId"] not in exclude
                ]
                if len(ids) != count:
                    return False
                states = run.observe("/worker-groups/chat-workers/workers:scheduling-observe", ids)
                return all(states.get(w) == "hot-score-overdue" for w in ids)

            run.wait_for(ready, 90, host + "/" + pid + " scheduling eligibility")

        old = {t: start(t, "old.json") for t in paths}
        original = turn(api.key, "c", "a2")
        require(original in old["a"], "Old Basic identity")
        for child in children.values():
            stop_process(child)
        print("Basic deployment verified", flush=True)
        run.switch_mode(True)
        require(
            http(API + "/catalog")["requireQualifiedChannels"]
            and http(API + "/catalog").get("consumptionEnabled"),
            "Unexpected personal mode",
        )
        require(not http(API + "/keys"), "Unexpected bootstrap keys")
        for maker in ("primary", "other"):
            define("model-providers", maker, displayName=maker)
        for model in "abcd":
            define("models", model, modelProvider="primary" if model in "ab" else "other")
        for identity, mapping in CHANNELS.items():
            extra = dict(endpoint="https://" + HOSTS_DNS[0] + "/v1/messages") if identity == DIRECT else {}
            define(
                "channels",
                identity,
                displayName=identity,
                addressMode="fixed" if extra else "host",
                authentication="bearer",
                modelMapping=mapping,
                **extra,
            )

        def approve(tag, pid, remove=False):
            row = reviews[tag]["apiProviders"][pid]
            auth = dict(
                providerUserId="supplier" + tag,
                hostKey="lab-" + tag,
                apiProvider=pid,
                definitionId=row["definitionId"],
                revision=http(SUPPLY + "/approvals")["revision"],
            )
            if not remove:
                auth.update(review=row)
            http(SUPPLY + "/approvals" + ("/remove" if remove else ""), auth)

        for t, path in paths.items():
            secret = create_user(api, run, witness, "supplier" + t, supply=True)
            (path / "runtime.key").write_text(secret)
            subprocess.run(
                [
                    sys.executable,
                    "-B",
                    "distribution/server/chat_reference.py",
                    "migrate-provider-bindings",
                    "--config",
                    path / "old.json",
                    "--bindings",
                    path / "reviewed.json",
                    "--output",
                    path / "candidate.json",
                ],
                check=True,
                capture_output=True,
            )

            def offline(option):
                return subprocess.check_output(
                    commands[t] + ["candidate.json", "--check", option], cwd=path, stderr=subprocess.PIPE
                )

            reviews[t] = json.loads(offline("--channel-review"))
            require(
                not any(x in json.dumps(reviews[t]) for x in [secret, *secrets_by_id.values(), *HOSTS_DNS])
                and b"fingerprint" not in offline("--supply-summary"),
                "Disclosure",
            )
            approve(t, "p1")
            if t == "b":
                approve(t, "p2")

        def policy(**values):
            path = API + "/consumption/groups"
            doc = http(path)
            data = dict(revision=doc["revision"], definitionRevision=doc["definitionRevision"], **values)
            review = http(path + "/review", data)
            http(path, dict(**data, confirmation=review["confirmation"]))

        def assign(group, maker, channel, models):
            policy(
                group=dict(
                    id=group,
                    name=group,
                    revision=0,
                    enabled=True,
                    description="",
                    recommended=False,
                    defaults={}, channels={channel: dict(scope="selected", models=models)},
                )
            )
            policy(userId="root1", groupId=group)

        assign("google", "other", GOOGLE, ["d"])
        def choose(maker, channel, create=False):
            fields = dict(name="Route check", authorization=http(API + "/consumption")["authorization"],
                          assignments={maker: channel})
            if create:
                return http(API+"/keys", fields)["token"]
            key, = http(API+"/keys")
            require(not key["assignments"], "New channel became effective without user selection")
            http(API+"/keys/"+key["keyId"]+"/configure", dict(fields, revision=key["revision"]))

        token = choose("other", GOOGLE, True)
        witness.add_credentials({"personal": token})
        deny(api.key, "d", (403,))
        http(API + "/v1/models", expected=403)
        require(
            [m["id"] for m in api.http(run.url, API + "/v1/models", key=token)["data"]] == ["d"],
            "Key discovery",
        )
        active = {t: start(t, "candidate.json") for t in paths}
        require(active["a"].isdisjoint(active["b"]), "Shared Manager")
        require(turn(token, "d", "b2", GOOGLE) not in old["b"], "Unchanged Basic registration")
        assign("copilot", "other", COPILOT, ["c"])
        choose("other", COPILOT)
        deny(token, "c")
        if args.browser:
            from operator_journey.browser import Workspace, click

            with ExitStack() as browser:
                page = Workspace(browser, gate).login(api.key)
                page.goto(run.url + "/llm/providers?tab=remote-approvals")
                page.get_by_label("Provider 用户 ID").fill("suppliera")
                page.get_by_label("接入核对摘要").set_input_files(
                    dict(
                        name="review.json",
                        mimeType="application/json",
                        buffer=json.dumps(reviews["a"]).encode(),
                    )
                )
                page.locator(".review-card select").select_option("p2")
                page.on("dialog", lambda dialog: dialog.accept())
                with page.expect_response(
                    lambda r: r.url == run.url + SUPPLY + "/approvals" and r.request.method == "POST"
                ) as resp:
                    click(page, "批准关联")
                require(resp.value.status == 200, "Browser approval")
        else:
            approve("a", "p2")
        stop_process(children["a"])
        require(start("a", "candidate.json") == active["a"], "Provider identity changed on reconnect")
        due("lab-a", "p2", 1, old["a"])
        turn(token, "c", "a2", COPILOT)
        approve("a", "p2", True)
        approve("a", "p2")
        deny(token, "c")
        print("Platform key refused, personal scope, withheld and stale approvals verified", flush=True)
        for child in children.values():
            stop_process(child)
        run.restart()
        require(http(API + "/catalog")["consumptionEnabled"], "Missing personal mode")
        for t in paths:
            require(start(t, "candidate.json") == active[t], "Unexpected Provider identity")

        run.wait_for(lambda: len(http(HOSTS)["managers"]) == 2, 45, "Manager access")
        targets = {m["hostKey"]: m for m in http(HOSTS)["managers"]}

        def managers_ready():
            ids = [m["workerId"] for m in targets.values()]
            states = run.observe("/worker-groups/llm-host-managers/workers:scheduling-observe", ids)
            return all(states.get(w) == "hot-score-overdue" for w in ids)

        run.wait_for(managers_ready, 90, "Manager recovery")

        def view(tag):
            return http(HOSTS + "/observe", dict(**targets["lab-" + tag], operation="DESCRIBE", offset=0))

        def change(tag, pid, operation, **values):
            snap = view(tag)
            body = dict(
                **targets["lab-" + tag],
                operation=operation,
                providerId=pid,
                expectedRevision=snap["revision"],
                bootId=snap["bootId"],
                operationId=str(uuid.uuid4()),
                **values,
            )
            ack = http(HOSTS + "/instances", body)
            require(http(HOSTS + "/instances", body)["revision"] == ack["revision"], "Duplicate mutation")
            if operation == "DISABLE":
                run.wait_for(lambda: view(tag)["providers"][pid]["state"] == "disabled", 20, "remote drain")

        def edit(path, **values):
            data = dict(revision=http(SUPPLY)["revision"], **values)
            return http(SUPPLY + path, data, 201 if path in ("/channels/reference", "/instances") else 200)

        for identity in (DIRECT, MAGPIE):
            policy(
                group=dict(
                    id=identity,
                    name=identity,
                    revision=0,
                    enabled=True,
                    description="",
                    recommended=False,
                    defaults={}, channels={identity: dict(scope="selected", models=["a", "b"])},
                )
            )
        policy(userId="root1", groupId=MAGPIE)
        choose("primary", MAGPIE)
        require(http(API + "/keys"), "Personal key lost on restart")
        due("lab-a", "p1", view("a")["providers"]["p1"]["maxParallel"], old["a"])
        turn(token, "b", "a1", MAGPIE)
        change("a", "p1", "DISABLE")
        change("a", "p2", "DISABLE")
        require(view("a")["providers"]["p1"]["connected"] == 0, "Manager lost after drain")
        due("lab-b", "p1", 2, old["b"])
        turn(token, "a", "b1", MAGPIE)
        if args.browser:
            from operator_journey.browser import Workspace, click
            from playwright.sync_api import expect

            with ExitStack() as browser:
                page = Workspace(browser, gate).login(api.key)
                page.goto(run.url + "/llm/providers?tab=hosts")
                page.locator(".live .headline").filter(has_text="lab-a").click()
                row = page.locator(".live .inst").filter(has=page.get_by_text("p1", exact=True))
                click(row, "调整并发")
                drawer = page.locator(".el-drawer:visible")
                expect(drawer.get_by_role("checkbox", name="b", exact=True)).to_have_count(0)
                drawer.get_by_role("spinbutton").fill("3")
                with page.expect_response(lambda r: r.url == run.url + HOSTS + "/instances") as resp:
                    click(drawer, "保存修改")
                require(resp.value.status == 200, "Resize rejected")
        else:
            change("a", "p1", "RESIZE", maxParallel=3)
        after = view("a")["providers"]["p1"]
        require(
            after["models"] == ["a", "b"]
            and after["maxParallel"] == 3
            and not after["enabled"]
            and view("b")["providers"]["p1"]["maxParallel"] == 2,
            "Resize changed identity",
        )
        change("a", "p1", "ENABLE")
        run.wait_for(lambda: view("a")["providers"]["p1"]["connected"] == 3, 45, "Resize reconnect")
        due("lab-a", "p1", view("a")["providers"]["p1"]["maxParallel"], old["a"])
        turn(token, "b", "a1", MAGPIE)
        print("Independent Host management, model scope and personal route verified", flush=True)
        edit("/channels/reference", id="direct", definitionId=DIRECT, definitionRevision=1)
        edit(
            "/instances",
            id="direct-01",
            apiProvider="direct",
            models=["a", "b"],
            apiKey=secrets_by_id["direct"],
            maxParallel=2,
        )
        base = "/instances/direct-01/"
        edit(base + "enable")
        policy(userId="root1", groupId=DIRECT)
        choose("primary", DIRECT)
        due("quota-local", "direct-01", 2)
        turn(token, "a", "direct", DIRECT)
        with client(run.url, token) as sdk, ExitStack() as streams:
            held = []
            try:
                for model in ("a", "b"):
                    response = streams.enter_context(sdk.messages.create(**params(model), stream=True))
                    held.append(iter(response))
                    require(
                        next(held[-1]).type == "message_start" and seen[-1][1] == "direct", "Shared budget"
                    )
                deny(token, "a")
            finally:
                release.set()
            for events in held:
                require(list(events)[-1].type == "message_stop", "Stream did not finish")
        print("Direct capacity held, no cross-channel fallback", flush=True)
        run.wait_for(lambda: http(SUPPLY)["providers"]["direct-01"]["activeExecutions"] == 0, 12, "idle")
        edit(base + "disable")
        if args.capacity:
            change("a", "p1", "DISABLE")
            change("a", "p1", "RESIZE", maxParallel=50)
            change("a", "p1", "ENABLE")
            run.wait_for(lambda: view("a")["providers"]["p1"]["connected"] == 50, 60, "50 Remote sockets")
            for size in (200, 1000):
                edit(base + "configure", maxParallel=size)
                edit(base + "enable")
                run.wait_for(
                    lambda: http(SUPPLY)["providers"]["direct-01"]["installedWorkers"] == size,
                    45,
                    "Built-in installation",
                )
                edit(base + "disable")
                run.wait_for(
                    lambda: http(SUPPLY)["providers"]["direct-01"]["state"] == "disabled", 45, "withdraw"
                )
                print("Installed and withdrew", size, "slots with 50 Remote replicas", flush=True)
        edit(base + "retire", confirmation="direct-01")
        # Drain the actual remote installations before withdrawing their shared Runtime.
        for tag, pid in (("a","p1"),("b","p1"),("b","p2")):
            change(tag, pid, "DISABLE")
        for child in children.values():
            stop_process(child)
        run.restart()
        require("direct-01" in http(SUPPLY)["retiredIds"], "Retirement was lost")
        run.switch_mode(False)
        for t in paths:
            require(start(t, "old.json") == old[t], "Basic Worker identities changed")
        # Registration and open sockets do not imply eligibility after restoring the old pool.
        path = "/worker-groups/chat-workers/workers:scheduling-observe"
        run.wait_for(
            lambda: run.observe(path, [original]).get(original) == "hot-score-overdue",
            90,
            "Basic rollback eligibility",
        )
        require(turn(api.key, "c", "a2") == original, "Rollback failed")
        print("Retirement, restart and original Basic rollback verified", flush=True)


if __name__ == "__main__":
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("--runtime-zip", type=Path, required=True)
    parser.add_argument("--prior-runtime-zip", type=Path, required=True)
    parser.add_argument("--prior-host-jar", type=Path, required=True)
    parser.add_argument("--host-jar", type=Path, required=True)
    parser.add_argument("--browser", action="store_true")
    parser.add_argument("--capacity", action="store_true")
    os.umask(0o077)
    with tempfile.TemporaryDirectory() as tmp:
        exercise(parser.parse_args(), Path(tmp))
