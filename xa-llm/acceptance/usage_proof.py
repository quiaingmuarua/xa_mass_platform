"""Durable valuation proof on the packaged console, two Java Hosts and a synthetic origin."""
from argparse import ArgumentParser, Namespace
from contextlib import ExitStack
import os
from pathlib import Path
import tempfile
import json
from decimal import Decimal
from collections import Counter

from archives import local_receipt, require, verified_runtime
from operator_journey.browser import Workspace, click
from candidate_host import stop_process
from remote_hosts import API, HOSTS, install
from sdk_evidence import client
from simulator_proof import Simulator
from standard_runtime import standard_runtime

REFERENCE = API + "/supply/model-reference"
HISTORY = API + "/usage/history"
STATS = API + "/usage/statistics"


def verify(args, root):
    args.candidate = local_receipt(args.runtime_zip, root / "candidate.json")
    runtime = verified_runtime(args, root / "runtime")
    work = root / "work"
    work.mkdir()
    (work / "hosts").write_text("127.0.0.1 localhost\n")
    options = Namespace(gateway_fixture=Path("distribution/server").resolve(), redis_image=None,
                        remote_management=True, managed=True, provider_affinity=True)
    if args.import_from:
        prior = Namespace(runtime_zip=args.import_from.resolve(),
                          candidate=local_receipt(args.import_from,root/"previous.json"))
        _, options.import_from, identity = verified_runtime(prior,root/"prior-runtime")
        require(identity["serverJarSha256"] == "1254c756776ab2ca95f55db17cb90ad3875c829af2b7e22a973fc1c3e42ee06f",
                "Expected the verified #345 merge candidate")
        options.importer = args.importer or runtime[0] / "tools/xa-mass-import.jar"
    reference = work / "models.catalog"
    def publish(day, rate):
        offer = dict(provider="general", upstream="flash", conditional=False,
                     rates=dict(input=str(rate),output="5"))
        reference.write_text(json.dumps(dict(format=1, date=day, labs=[], providers={},
                                             models={"general/flash":dict(name="Flash",context=65536,
                                                                         images=True,prices=[offer])})))
    publish("2026-12-23",1)
    catalog = {"enabled": True, "candidate-count": 16, "member-creation-enabled": True,
               "reference-file": str(reference.resolve())}
    markers = {name: "sk-fake-" + name for name in ("pro-a", "pro-b", "max")}
    with ExitStack() as stack:
        sim = Simulator(stack, work)
        api, run, witness, gate, _ = stack.enter_context(standard_runtime(
            options, work, markers, {"redis": {}}, runtime, catalog=catalog))
        children, _ = install(api, run, witness, gate, sim, work, args.host_jar.resolve(), stack, 12)

        def http(path, body=None, **kw):
            return api.http(run.url, path, body, **kw)

        def ready():
            managers = http(HOSTS)["managers"]
            return len(managers) == 2 and all(
                sum(p["connected"] for p in http(HOSTS + "/observe", dict(
                    **m, operation="DESCRIBE", offset=0))["providers"].values()) == (
                        12 if m["hostKey"] == "remote-a" else 4) for m in managers)

        run.wait_for(ready, 60, "two qualified Hosts")

        def create(user):
            login = http(API + "/members", dict(userId=user, displayName=user.title()), expected=201)["accessKey"]
            witness.add_credentials({user: login})
            groups = http(API + "/consumption/groups")
            body = dict(revision=groups["revision"], definitionRevision=groups["definitionRevision"],
                        userId=user, groupId="lab")
            confirmation = http(API + "/consumption/groups/review", body)["confirmation"]
            http(API + "/consumption/groups", dict(**body, confirmation=confirmation))
            auth = http(API + "/consumption", key=login)["authorization"]
            token = http(API + "/keys", dict(name="Usage proof", assignments={"general": "remote-a",
                         "reason": "remote-b"}, authorization=auth), key=login)["token"]
            witness.add_credentials({user + "Personal": token})
            return login, token

        def history(key=None, **query):
            return http(HISTORY + "?" + "&".join(k+"="+v for k, v in query.items()), key=key)["rows"]

        alice, secret = create("alice")
        bob, other = create("bobb")
        http(REFERENCE, key=alice, expected=403)
        http(STATS+"?scope=global", key=bob, expected=403)
        http(HISTORY+"?host=remote-a", key=alice, expected=403)
        require(http(API + "/usage/storage")["status"] == "ready", "usage storage unavailable")

        def turn(key, model="flash"):
            with client(run.url, key) as sdk:
                with sdk.messages.create(model=model, stream=True, max_tokens=32,
                        messages=[dict(role="user", content="xa-usage-private-marker")]) as stream:
                    mid = stream.response.headers["x-xa-message-id"]
                    require(list(stream)[-1].type == "message_stop", "Missing terminal")
            run.wait_for(lambda: history(scope="global", messageId=mid), 8, "usage commit")
            (row,) = history(scope="global", messageId=mid)
            call = row["call"]
            require(call["model"] == model and call["receiptVerified"] and call["terminalWritten"]
                    and call["nativeStop"] and call["workerId"], "Incomplete receipt")
            return row

        def verify_value(row, rate):
            tokens = row["call"]["tokens"]
            expected = (rate * tokens["input"] + 5 * tokens["output"]) / Decimal(1000000)
            require(row["pricing"] == "estimated" and expected == Decimal(row["valueUsd"]), "Incorrect valuation")
            return expected

        unpriced = turn(other,"pro")
        require(unpriced["pricing"] == "unpriced" and not unpriced.get("valueUsd"), "Unpriced call")
        ui = Workspace(stack, gate)
        page = ui.login(api.key, console=True)
        page.goto(run.url + "/llm/providers?tab=actual-models")
        page.locator(".model-row a").filter(has_text="flash").first.click()
        facts = page.locator(".facts")
        facts.get_by_text("文本、图片",exact=True).wait_for()
        require("$1" in facts.inner_text() and "2026-12-23" in facts.inner_text(), "Browser model reference")
        first = turn(secret)
        amount = verify_value(first, 1)
        mid = first["call"]["messageId"]
        require(not history(bob,messageId=mid), "Cross-user exposure")
        (personal,) = history(alice,messageId=mid)
        require(all(not personal["call"].get(k) for k in ("taskId","workerId","provider","apiProvider")), "Technical leak")
        authorization = http(API+"/consumption", key=alice)["authorization"]
        publish("2026-12-24",2)
        require(http(REFERENCE)["date"]=="2026-12-23", "Running snapshot changed")
        second = turn(secret)
        amount += verify_value(second, 1)
        require(turn(other, "reasoning")["call"]["actualApiProvider"] == "remote-b", "Wrong second Host")
        print("PASS two Hosts, two members, fixed reference and SDK calls", flush=True)

        rev = http(API+"/supply/definitions")["revision"]
        http(API+"/supply/definitions/desktop/general", dict(revision=rev,enabled=True,models={"desktop-flash":"flash"}))
        request = dict(model="desktop-flash",messages=[dict(role="user",content="xa-usage-private-marker")],max_tokens=8)
        http(API+"/desktop/general/v1/messages",request,key=secret)
        run.wait_for(lambda: history(alice, entrypoint="desktop"), 5, "desktop record")
        (desktop,) = history(alice, entrypoint="desktop")
        require(desktop["call"]["model"] == "flash", "Desktop alias")
        amount += verify_value(desktop, 1)
        request.update(model="flash",stream=True)
        status, _, _ = gate.request("localhost","POST", API+"/playground/messages",alice,
            headers={"Content-Type":"application/json","X-XA-Expected-Channel":"remote-a",
                     "X-XA-Consumption-Key-Id":personal["call"]["consumptionKeyId"]},
            body=json.dumps(request))
        require(status == 200, f"Playground returned {status}")
        run.wait_for(lambda: history(alice,entrypoint="playground"), 5, "playground record")
        (play,) = history(alice, entrypoint="playground")
        amount += verify_value(play, 1)
        require(Decimal(http(STATS, key=alice)["totals"]["valueUsd"]) == amount, "Member totals")
        member = ui.login(alice)
        def safe_status(response):
            if response.status >= 400 and "/usage/" in response.url:
                print("Usage HTTP status", response.status, flush=True)
        member.on("response",safe_status)
        page.on("response",safe_status)
        member.goto(run.url+"/llm/usage?messageId="+mid)
        member.locator(".usage-detail, .usage [role=alert]").first.wait_for()
        require(member.locator(".usage-detail").count() and mid in member.locator(".usage-detail").inner_text(),
                "Missing personal detail or response schema mismatch")
        require("简化估值" in member.locator(".usage-detail").inner_text(), "Browser price details")
        page.goto(run.url+"/llm/usage")
        click(page,"全局使用")
        page.locator(".rank").get_by_text("alice",exact=True).click()
        page.locator(".calls tbody tr").first.wait_for()
        print("PASS Native, Desktop, Playground, browser drilldown and historical detail", flush=True)

        def totals():
            return http(STATS+"?scope=global")["totals"]

        persisted = history(scope="global")
        require(len(persisted) == 6, "Missing persisted call")
        upstream = sim.control()["recent"]
        require(len(upstream) == 6 and Counter((r["input"], r["output"]) for r in upstream)
                == Counter((r["call"]["tokens"]["input"], r["call"]["tokens"]["output"]) for r in persisted),
                "Token evidence differs from independent origins")
        sim.control("behavior",account="max",firstMs=10,intervalMs=300,chunks=24)
        with client(run.url,other) as sdk:
            with sdk.messages.create(model="reasoning",stream=True,max_tokens=32,
                    messages=[dict(role="user",content="xa-usage-private-marker")]) as stream:
                stopped = stream.response.headers["x-xa-message-id"]
                for event in stream:
                    if event.type=="content_block_delta":
                        break
        run.wait_for(lambda: history(bob,messageId=stopped),15,"cancelled stream")
        require(history(bob,messageId=stopped)[0]["call"]["outcome"] != "completed", "Cancellation counted as success")
        sim.control("behavior",account="pro-a",fault="before_error")
        sim.control("behavior",account="pro-b",fault="before_error")
        status, _, _ = gate.request("localhost","POST", API+"/v1/messages",secret,
                                    headers={"Content-Type":"application/json"},body=json.dumps(request))
        require(status >= 400, "Expected failure from controlled origin")
        run.wait_for(lambda: totals()["requests"] == 8, 5, "failed request")
        expected = totals()
        require(expected["completed"] == 6 and Decimal(expected["valueUsd"]) == amount, "Failed call entered main value")
        # Stop owned suppliers before restarting the Runtime. Reuse the exact local
        # files and credentials, then check the previous registered execution ID.
        for _, child in children.values():
            stop_process(child)
        run.restart()
        for start, _ in children.values():
            start()
        require(totals() == expected, "History changed across restart")
        require(http(REFERENCE)["date"]=="2026-12-24", "New reference not loaded")
        require(authorization == http(API+"/consumption",key=alice)["authorization"], "Reference changed authorization")
        require(history(alice,messageId=mid) == [personal], "Earlier price not frozen")
        require(history(bob,messageId=unpriced["call"]["messageId"])[0]["pricing"] == "unpriced", "Unexpected backfill")
        page.goto(run.url+"/llm/scheduling?tab=traces")
        click(page,"全局调用")
        page.get_by_label("Message ID",exact=True).fill(mid)
        click(page,"应用筛选")
        page.locator(".calls tbody tr").filter(has_text=mid).first.click()
        page.locator(".usage-detail.trace").get_by_text("首字前后耗时").wait_for()
        raw = run.postgres.sql("COPY llm.usage_calls TO STDOUT")
        for marker in (alice,bob,secret,other,"xa-usage-private-marker",*markers.values()):
            require(marker not in raw, "Private marker in Usage")
        print("PASS cancellation, controlled failure, successful totals, restart, trace and privacy", flush=True)
        ids = [r["call"]["workerId"] for r in persisted if r["call"]["model"] == "reasoning"]
        run.wait_for(lambda: run.network_connected(ids), 45, "supplier reconnected")
        # A connected Worker may still be under the previous lease's recovery deadline.
        run.wait_for(lambda: all(run.observe("/worker-groups/chat-workers/workers:scheduling-observe",
                   ids).get(i) == "hot-score-overdue" for i in ids), 90, "eligible reconnected supplier")
        sim.control("behavior",account="max",firstMs=20,intervalMs=10,chunks=3)
        with run.postgres.lock_usage():
            with client(run.url,other) as sdk:
                with sdk.messages.create(model="reasoning",stream=True,max_tokens=32,
                        messages=[dict(role="user",content="xa-usage-private-marker")]) as stream:
                    delayed = stream.response.headers["x-xa-message-id"]
                    require(list(stream)[-1].type == "message_stop", "DB lock blocked inference")
            live = lambda: http(API+"/usage?scope=global&messageId="+delayed)["recent"]
            run.wait_for(live,5,"live receipt")
            require(live()[0]["receiptVerified"] and live()[0]["terminalWritten"], "Missing live evidence")
            run.wait_for(lambda: http(API+"/usage/storage")["dropped"] >= 1,6,"storage failure reporting")
        require(totals() == expected and http(STATS,key=bob)["gap"], "Lost write not disclosed")
        print("PASS PostgreSQL locked, real terminal delivered and coverage gap reported",flush=True)


if __name__ == "__main__":
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("--runtime-zip", required=True, type=Path)
    parser.add_argument("--import-from", type=Path)
    parser.add_argument("--importer", type=Path)
    parser.add_argument("--host-jar", required=True, type=Path)
    os.umask(0o077)
    with tempfile.TemporaryDirectory() as directory:
        verify(parser.parse_args(), Path(directory))
