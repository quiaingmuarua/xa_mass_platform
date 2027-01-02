"""Durable valuation proof on the packaged console, two Java Hosts and a synthetic origin."""
from argparse import ArgumentParser, Namespace
from contextlib import ExitStack
from datetime import date, timedelta
import os
import subprocess
from pathlib import Path
import tempfile
import time
import json
import uuid
from decimal import Decimal
from collections import Counter

from invitation_proof import verify_invitations
from external_login import IdentityFixture, verify_browser, verify_existing_login
from archives import local_receipt, require, verified_runtime
from operator_journey.browser import Workspace, click
from operator_journey.customers import onboard, verify_scope
from candidate_host import stop_process
from remote_hosts import API, HOSTS, install, managers_ready
from sdk_evidence import client
from simulator_proof import Simulator
from standard_runtime import standard_runtime

REFERENCE = API + "/supply/model-reference"
HISTORY = API + "/usage/history"
STATS = API + "/usage/statistics"
ACTUAL = {"pro-a": "remote-a/p1", "pro-b": "remote-a/p2", "max": "remote-b/p1"}


def verify_wallet(console, wallet, run, http):
    """Fault injection is confined to the disposable acceptance database."""
    path = "/api/v1/credits/reconciliation"
    topup = http("/api/v1/credits/accounts/alice/adjustments")["rows"][0]
    wallet.get_by_role("link", name="期间对账").click()
    report = console.get_by_role("region", name="钱包对账")
    report.get_by_role("table", name="按日核对").wait_for()
    data = http(path + "/alice")
    day = next(d["day"] for d in data["days"] if d["amounts"]["sourcesPoints"].get("topup") == "10")
    require(data["account"]["amounts"]["discrepancyDays"] == 0, "Incorrect wallet opening")
    click(report, "全平台")
    report.get_by_role("table", name="按用户核对").wait_for()
    # Missing equal gross flows must remain visible even though closing and net differences are zero.
    fault = "UPDATE platform.credit_accounts SET incoming=incoming%s1,outgoing=outgoing%s1 WHERE user_id='alice'"
    run.postgres.sql(fault % ("+", "+"))
    try:
        report.get_by_label("开始日期").fill(day)
        report.get_by_label("结束日期").fill(day)
        report.get_by_label("核对状态").select_option("difference")
        row = report.get_by_role("row").filter(has_text="alice")
        row.get_by_text("存在差异", exact=True).wait_for()
        click(row, "按日查看")
        daily = report.get_by_role("table", name="按日核对")
        daily.wait_for()
        record = dict(zip(daily.get_by_role("columnheader").all_inner_texts(),
                          daily.get_by_role("cell").all_inner_texts(), strict=True))
        require(record["流入差异"] == record["流出差异"] == "0.0000000000000001"
                and record["余额差异"] == "0" and record["流出"] == "0.0000000000000001",
                "Gross differences or the net amount changed")
        print("PASS independent incoming and outgoing differences with unchanged closing balance", flush=True)
        click(daily, "凭证")
        original = report.get_by_role("table", name="原始凭证")
        original.get_by_text(topup["requestId"],exact=True).wait_for()
        require(original.get_by_text("10",exact=True).count()==1,"Missing original top-up")
        console.set_viewport_size({"width":390,"height":844})
        require(console.evaluate("document.documentElement.scrollWidth <= window.innerWidth"), "Wallet page overflows")
    finally:
        run.postgres.sql(fault % ("-", "-"))
    click(report, "刷新")
    report.get_by_text("收支相符", exact=True).first.wait_for()
    print("PASS Console wallet period, offsetting gaps, user day and raw receipt", flush=True)


def verify_business(ui, run, http, admin, member, agent, calls, upstream):
    endpoint = API + "/usage/reconciliation"
    for key in (member, agent):
        http(endpoint, key=key, expected=403)
    first = http(endpoint + "?limit=1")
    totals = first["global"]
    require(first["nextCursor"] and len(first["rows"]) == 1 and not first["differences"]
            and totals == first["users"] == first["agents"] == first["instances"]
            and totals["requests"] == len(calls) == len(upstream), "Incomplete three-view reconciliation")
    require(Decimal(totals["valuePoints"]) == sum(Decimal(r.get("valuePoints") or 0) for r in calls)
            and Decimal(totals["consumptionPoints"]) == sum(Decimal(r.get("consumptionPoints") or 0) for r in calls)
            and Decimal(totals["debitedPoints"]) == sum(Decimal(r["debitedPoints"]) for r in calls),
            "Business values differ from immutable receipts")
    expected = Counter((ACTUAL[r["account"]], r["input"], r["output"], r["stream"]) for r in upstream)
    observed = Counter((c["provider"], c["tokens"]["input"], c["tokens"]["output"], c["streaming"])
                       for c in (r["call"] for r in calls))
    require(observed == expected, "Actual instance or meter differs from controlled origin")
    period = first["period"]
    second = http(endpoint + "?limit=1&cursor=" + first["nextCursor"] + "&from=" + period["from"]
                  + "&to=" + period["to"])
    require(second["global"] == totals and second["rows"][0]["subject"] != first["rows"][0]["subject"],
            "Explicit dates changed a default month's cursor")
    instances = http(endpoint + "?groupBy=instance&snapshot=" + first["snapshot"])
    require({r["subject"]["host"] + "/" + r["subject"]["instance"]: r["totals"]["completed"]
             for r in instances["rows"]} == Counter(ACTUAL[r["account"]] for r in upstream), "Wrong instance totals")
    page = ui.login(admin)
    page.goto(run.url + "/llm/usage")
    click(page, "业务对账")
    report = page.get_by_role("region", name="业务对账")
    report.get_by_text("已保存记录的合计一致", exact=True).wait_for()
    table = report.get_by_role("table", name="业务贡献")
    click(report, "实际实例")
    table.get_by_text("remote-b / p1", exact=True).wait_for()
    click(table, "remote-b / p1")
    report.get_by_role("heading", name="remote-b / p1", exact=False).wait_for()
    click(report, "代理商")
    table.get_by_role("button").filter(has_text="agenta").click()
    report.get_by_text("名下客户", exact=False).wait_for()
    table.get_by_role("button").filter(has_text="alice").click()
    report.get_by_text("实扣期间核对", exact=False).wait_for()
    click(report, "查看原始调用")
    # Choose an actual paid delivery by identity. An arbitrary first row or a
    # different call from the same agent must not satisfy this witness.
    paid = next(row for row in reversed(calls) if row["call"]["userId"] == "alice"
                and row["debitStatus"] == "charged" and row["call"].get("messageId"))
    call = paid["call"]
    detail = http(HISTORY + "?reconciliation=" + first["snapshot"] + "&user=alice")
    voucher, = (row for row in detail["rows"] if row["callId"] == paid["callId"])
    day = voucher["postingDay"]
    raw = http("/api/v1/credits/reconciliation/alice/receipts?source=llm&day=" + day)
    debit, = (row for row in raw["rows"] if row["id"] == paid["callId"])
    require(Decimal(debit["amountPoints"]) == -Decimal(paid["debitedPoints"]), "Wrong wallet receipt")
    report.get_by_role("row").filter(has_text=call["messageId"]).click()
    panel = page.get_by_role("dialog").filter(has_text=paid["callId"])
    panel.wait_for()
    shown = panel.inner_text()
    require(all(v in shown for v in (call["messageId"], "alice", "agenta", call["provider"], day)),
            "Opened a different delivery, instance or posting day")
    require(any("已扣款" in line and line.rstrip().endswith(paid["debitedPoints"]+" 积分")
                for line in shown.splitlines()), "Displayed debit differs from the receipt")
    page.keyboard.press("Escape")
    panel.wait_for(state="hidden")
    page.set_viewport_size({"width": 390, "height": 844})
    require(page.evaluate("document.documentElement.scrollWidth <= window.innerWidth"), "Business report overflows")
    require(table.evaluate("t => t.parentElement.scrollWidth <= t.parentElement.clientWidth"),
            "Business amounts require horizontal scrolling on mobile")
    toolbar = page.locator(".gateway-bar")
    for width in (320, 375, 390):
        page.set_viewport_size({"width": width, "height": 844})
        for button in (toolbar.get_by_role("button", name="登录方式"), toolbar.locator(".credit-badge")):
            require(button.evaluate("b => b.scrollWidth <= b.clientWidth && b.getBoundingClientRect().right <= innerWidth"),
                    f"Account tools obscure wallet balance at {width}px")
    click(report, "进入钱包对账")
    wallet = page.get_by_role("region", name="钱包对账")
    wallet.get_by_role("table", name="按日核对").wait_for()
    wallet.get_by_role("heading").filter(has_text="alice").wait_for()
    require(wallet.get_by_label("开始日期").input_value() == period["from"]
            and wallet.get_by_label("结束日期").input_value() == str(date.fromisoformat(period["to"]) - timedelta(days=1)),
            "The wallet lost the selected business period")
    page.context.close()
    print("PASS business periods, independently attributed instances, agent roster, user and wallet handoff", flush=True)


def restore_pricing(run, package, work):
    """Compare immutable group identities and every price snapshot after real pg_dump / pg_restore."""
    pg = run.postgres
    run.wait_for(lambda: pg.sql("SELECT applied=(SELECT max(seq) FROM llm.usage_calls) "
                                "FROM llm.usage_rollup_state").strip()=="t", 10, "durable reporting boundary")
    scope = pg.sql("SELECT redis_scope FROM platform.deployment").strip()
    target = pg.name + "_restore"
    env = {**os.environ, **pg.environment(scope, "migrator")}
    command = ["python3", "-B", str(package / "tools/xa_mass_db.py")]
    backup = str(work / "recovery")
    subprocess.run([*command, "backup", backup], env=env, check=True, stdout=subprocess.DEVNULL, timeout=60)
    pg.sql("CREATE DATABASE " + target + " OWNER xa_mass_owner", "postgres")
    env["XA_MASS_DATABASE_URL"] += "_restore"
    subprocess.run([*command, "restore", backup], env=env, check=True, stdout=subprocess.DEVNULL, timeout=90)
    for query in ("SELECT id,group_identity,revision,charge_credits,user_concurrency FROM llm.user_groups ORDER BY id",
                  "SELECT * FROM llm.invitations ORDER BY invitation_id",
                  "SELECT * FROM llm.invitation_enrollments ORDER BY request_id",
                  "SELECT * FROM platform.credit_accounts ORDER BY user_id",
                  "SELECT * FROM platform.credit_calendar",
                  "SELECT * FROM platform.credit_days ORDER BY user_id,posting_day",
                  "SELECT * FROM llm.credit_dates ORDER BY posting_day",
                  "SELECT * FROM llm.credit_totals ORDER BY posting_day,user_id,finished_day",
                  "SELECT * FROM llm.credit_progress",
                  "SELECT * FROM llm.personal_keys ORDER BY id",
                  "SELECT * FROM llm.key_spend ORDER BY key_id",
                  "SELECT * FROM platform.credit_adjustments ORDER BY request_id",
                  "SELECT group_id,provider,multiplier_units FROM llm.group_channels ORDER BY 1,2",
                  "SELECT * FROM llm.customer_agents ORDER BY customer_user_id",
                  "SELECT * FROM platform.external_identities ORDER BY user_id,provider",
                  "SELECT user_id,role_id,enabled,access_key_sha256 FROM platform.users ORDER BY user_id",
                  "SELECT * FROM llm.usage_calls ORDER BY seq",
                  "SELECT * FROM llm.usage_user_day ORDER BY report_day,user_id",
                  "SELECT * FROM llm.usage_instance_day ORDER BY report_day,host,instance",
                  "SELECT * FROM llm.usage_rollup_state"):
        require(pg.sql(query) == pg.sql(query, target), "Restored pricing or call snapshot differs")
    print("PASS restored group identities, multipliers and immutable call facts",flush=True)


def verify(args, root):
    args.candidate = local_receipt(args.runtime_zip, root / "candidate.json")
    runtime = verified_runtime(args, root / "runtime")
    work = root / "work"
    work.mkdir()
    (work / "hosts").write_text("127.0.0.1 localhost\n")
    options = Namespace(gateway_fixture=Path("distribution/server").resolve(), redis_image=None,
                        remote_management=True, managed=True, provider_affinity=True, verify_credits=not args.import_from)
    if args.import_from:
        prior = Namespace(runtime_zip=args.import_from.resolve(),
                          candidate=local_receipt(args.import_from,root/"previous.json"))
        options.previous_package, options.import_from, identity = verified_runtime(prior,root/"prior-runtime")
        require(identity["serverJarSha256"] == "1254c756776ab2ca95f55db17cb90ad3875c829af2b7e22a973fc1c3e42ee06f",
                "Expected the verified #345 merge candidate")
        options.importer = args.importer or runtime[0] / "tools/xa-mass-import.jar"
    reference = work / "models.catalog"
    def publish(day, rate):
        offer = dict(provider="general", upstream="flash", conditional=False,
                     rates=dict(input=str(rate),output="100000" if args.invitations_only else "5"))
        reference.write_text(json.dumps(dict(format=1, date=day, labs=[], providers={},
                                             models={"general/flash-1214":dict(name="Flash",context=65536,
                                                                         images=True,prices=[offer])})))
    publish("2026-12-23",0 if args.invitations_only else 1)
    catalog = {"enabled": True, "candidate-count": 16, "member-creation-enabled": True,
               "reference-file": str(reference.resolve())}
    markers = {name: "sk-fake-" + name for name in ("pro-a", "pro-b", "max")}
    with ExitStack() as stack:
        if not args.import_from:
            fixture = options.identity_fixture = IdentityFixture(work, stack)
        sim = Simulator(stack, work)
        api, run, witness, gate, _ = stack.enter_context(standard_runtime(
            options, work, markers, {"redis": {}}, runtime, catalog=catalog))
        children, original = install(api, run, witness, gate, sim, work, args.host_jar.resolve(), stack, 12,
                                     legacy_supplier=bool(args.import_from))

        def http(path, body=None, **kw):
            # Browser profiles, SDKs and management share the same loopback ingress budget.
            # Pace only the synthetic control traffic. Never retry a rejected operation.
            time.sleep(3 / gate.config.admin_requests_per_second)
            return api.http(run.url, path, body, **kw)

        def ready():
            return managers_ready(api, run, 12)

        run.wait_for(ready, 60, "two qualified Hosts")

        def policy(**change):
            groups = http(API + "/consumption/groups")
            body = dict(revision=groups["revision"], definitionRevision=groups["definitionRevision"],
                        **change)
            review = http(API + "/consumption/groups/review", body)
            return http(API + "/consumption/groups", dict(**body, confirmation=review["confirmation"]))

        def enroll(user, group, agent=None):
            options = next(g for g in http(API + "/members/groups") if g["id"] == group)
            data = dict(userId=user, displayName=user.title(), groupId=group, authorization=options["authorization"])
            if agent:
                data["agentId"] = agent
            login = http(API + "/members", data, expected=201)["accessKey"]
            witness.add_credentials({user: login})
            return login

        def create(user, group, agent):
            login = enroll(user, group, agent)
            auth = http(API + "/consumption", key=login)["authorization"]
            token = http(API + "/keys", dict(name="Usage proof", assignments={"general": "remote-a",
                         "reason": "remote-b"}, authorization=auth), key=login)["token"]
            witness.add_credentials({user + "Personal": token})
            return login, token

        def history(key=None, **query):
            return http(HISTORY + "?" + "&".join(k+"="+v for k, v in query.items()), key=key)["rows"]

        def turn(key, model="flash"):
            with client(run.url, key) as sdk:
                with sdk.messages.create(model=model, stream=True, max_tokens=32,
                        messages=[dict(role="user", content="xa-usage-private-marker")]) as stream:
                    mid = stream.response.headers["x-xa-message-id"]
                    events = list(stream)
                    require(events[0].type == "message_start" and events[-1].type == "message_stop", "Missing receipt")
                    origin_id = events[0].message.id
            run.wait_for(lambda: history(scope="global", messageId=mid), 8, "usage commit")
            (row,) = history(scope="global", messageId=mid)
            call = row["call"]
            require(call["model"] == model and call["receiptVerified"] and call["terminalWritten"]
                    and call["nativeStop"] and call["workerId"], "Incomplete receipt")
            if not args.import_from:
                # The SDK response ties the platform message ID to this exact upstream execution.
                (origin,) = (v for v in sim.control()["recent"] if v["id"] == origin_id)
                require(call["messageId"] == mid and call["provider"] == ACTUAL[origin["account"]]
                        and origin["stream"] and call["tokens"]["input"] == origin["input"]
                        and (not row["finalOutput"] or call["tokens"]["output"] == origin["output"]),
                        "Delivery and durable usage disagree with the executed request")
            return row

        def verify_value(row, rate, multiplier):
            tokens = row["call"]["tokens"]
            original = (rate * tokens["input"] + 5 * tokens["output"]) / Decimal(1000000)
            require(row["price"]["currency"]=="USD"
                    and Decimal(row["originalValue"])==original,"Lost original reference")
            expected = original
            require(row["pricing"] == "estimated" and expected == Decimal(row["valuePoints"]), "Incorrect valuation")
            require(row["consumptionPricing"] == "estimated" and Decimal(row["multiplier"]) == Decimal(multiplier)
                    and Decimal(row["consumptionPoints"]) == expected * Decimal(multiplier), "Incorrect consumption")
            return expected

        if args.import_from:
            values = [turn(original)]
            prices = API+"/supply/model-prices"
            for revision in range(2):
                http(prices,dict(modelId="flash",revision=revision,rates=dict(input=str(revision+1),output="5")))
                for _ in range(3):
                    row = turn(original)
                    tokens = row["call"]["tokens"]
                    require(Decimal(row["valueUsd"]) == ((revision+1)*tokens["input"] + 5*tokens["output"])/Decimal(1000000),
                            "Unexpected amount on prior Runtime")
                    values.append(row)
            values.append(turn(original,"reasoning"))
            require(values[0]["pricing"]=="unpriced" and values[-1]["pricing"]=="unpriced","Missing old unpriced samples")
            for _, child in children.values():
                stop_process(child)
            run.restart()
            for start, _ in children.values():
                start()
            run.wait_for(ready,60,"restored suppliers after SQLite import")
            rows = history(scope="global",consumptionPricing="legacy")
            by_id = {r["callId"]:r for r in rows}
            require(len(rows)==len(values),"Missing imported records")
            for before in values:
                after = by_id[before["callId"]]
                require(not any(after.get(k) is not None for k in
                                ("groupIdentity","groupId","groupName","multiplier","consumptionPoints"))
                        and after["consumptionPricing"]=="legacy", "Guessed consumption on imported row")
                require(before["pricing"]==after["pricing"] and before.get("valueUsd")==after.get("originalValue")
                        and after.get("valuePoints") is None
                        and all(before["price"].get(k)==after["price"].get(k) for k in ("revision","rates","conditional"))
                        and before["call"]["tokens"]==after["call"]["tokens"],"Historical amount changed")
            totals=http(STATS+"?scope=global&view=analysis&group=legacy")["totals"]
            require(totals["legacy"]==len(values) and totals.get("consumptionPoints") is None,
                    "Unknown historical consumption turned into zero")
            require(http(API+"/consumption")["channels"]["remote-a"]["multiplier"]=="1.0000",
                    "Missing standard grant after cutover")
            fresh = turn(original)
            verify_value(fresh,1,"1")
            run.wait_for(lambda: http(API+"/usage/storage")["rollup"]["status"]=="ready", 30, "old business coverage")
            business = http(API+"/usage/reconciliation")
            require(not business["differences"] and business["global"]["legacyMeter"] == len(values)
                    and business["global"]["legacyDebit"] == len(values) and business["global"]["legacy"] == len(values)
                    and Decimal(business["global"]["legacyValueUsd"]) == sum(Decimal(r.get("valueUsd") or 0) for r in values),
                    "Historical usage lost its original money or inherited new meter evidence")
            restore_pricing(run,runtime[0],work)
            print("PASS #345 cutover, eight unchanged historical prices, old Key and a newly valued call",flush=True)
            return
        for group, first_rate, second_rate in (("vip","0.3","0.6"), ("staff","0","0")):
            policy(group=dict(id=group, name=group.upper(), revision=0, enabled=True, chargeCredits=True, userConcurrency=4,
                              description="", recommended=False, defaults={"general":"remote-a"},
                              channels={"remote-a":dict(scope="all", multiplier=first_rate),
                                        "remote-b":dict(scope="selected",models=["reasoning","flash"],
                                                        multiplier=second_rate)}))
        ui = Workspace(stack, gate)
        if args.invitations_only:
            # Two deterministic output tokens at 100000 points per million give exactly 0.20 points.
            sim.control("behavior",account="max",fault="normal",once=False,chunks=2)
            verify_invitations(fixture, ui, run, http, policy, ready, fixed=True)
            restore_pricing(run,runtime[0],work)
            return
        east = onboard(ui, gate, witness, api.key)
        http("/api/v1/users", dict(userId="agentb", displayName="West", role="agent", projectIds=["chat"]))
        west = http("/api/v1/users/agentb/access-key", {})["accessKey"]
        witness.add_credentials({"west":west})
        alice, secret = create("alice","vip","agenta")
        bob, other = create("bobb","lab","agentb")
        enroll("david","vip")
        http(REFERENCE, key=alice, expected=403)
        http(STATS+"?scope=global", key=bob, expected=403)
        http(HISTORY+"?host=remote-a", key=alice, expected=403)
        require(http(API + "/usage/storage")["status"] == "ready", "usage storage unavailable")
        # Lock only the derivative. Keep the real member, credential and call paths available.
        with run.postgres.lock_usage(projection=True):
            http(API+"/agents/statistics?period=month",expected=503)
            require(len(http(API+"/agents"))==2,"Monthly failure hid the directory")
            enroll("charlie","vip","agentb")
            previous_west = west
            http("/api/v1/users/agentb/enabled", {"enabled": False})
            http(API+"/customers",key=previous_west,expected=401)
            unpriced = turn(other,"pro")
            run.wait_for(lambda: http(API+"/usage/storage")["rollup"]["status"]=="error", 8, "projection error")
            require(http(API+"/usage/storage")["status"]=="ready","Report contention marked the writer unhealthy")
            west = http("/api/v1/users/agentb/access-key",{})["accessKey"]
            witness.add_credentials({"westActive":west})
            detail = http(API+"/customers/history?user=bobb",key=west)
            require(len(detail["rows"])==1,"Latest customer detail waited for the report")
        run.wait_for(lambda: http(API+"/usage/storage")["rollup"]["status"]=="ready", 10, "projection recovery")
        require(http(STATS,key=bob)["totals"]["completed"]==1,"Recovered wrong customer total")
        print("PASS blocked daily reports, account changes, real inference, durable receipt and catch-up",flush=True)
        http(API+"/customers",key=previous_west,expected=401)
        require(unpriced["pricing"] == "unpriced" and not unpriced.get("valuePoints"), "Unpriced call")
        page = ui.login(api.key, console=True)
        console = ui.browser.new_context(viewport={"width":1536,"height":960},locale="zh-CN").new_page()
        console.set_default_timeout(12000)
        console.goto(run.url + "/")
        console.get_by_label("访问密钥",exact=True).fill(api.key)
        click(console,"进入控制台")
        console.get_by_text("用户管理", exact=True).first.click()
        console.get_by_label("查询余额 userId").fill("alice")
        click(console,"查询钱包")
        wallet = console.locator(".points-account")
        wallet.get_by_label("金额 · 积分").fill("10")
        wallet.get_by_label("调整原因").fill("isolated acceptance")
        click(wallet,"核对调整")
        click(wallet,"确认调整")
        wallet.get_by_text("调整已入账",exact=False).wait_for()
        verify_wallet(console,wallet,run,http)
        console.context.close()
        account = "/api/v1/credits/accounts/alice"
        require(http(account)["availablePoints"]=="10", "Unexpected opening balance")
        http(account,key=east,expected=403)
        page.goto(run.url + "/llm/providers?tab=actual-models")
        page.get_by_label("价格状态").select_option("official")
        page.locator(".model-row").filter(has_text="官方请求名匹配").first.wait_for()
        page.locator(".model-row a").filter(has_text="flash").first.click()
        facts = page.locator(".facts")
        facts.get_by_text("文本、图片",exact=True).wait_for()
        require("$1" in facts.inner_text() and "2026-12-23" in facts.inner_text(), "Browser model reference")
        require("general/flash-1214" in facts.inner_text(), "Wrong reference for official upstream name")
        first = turn(secret)
        amount = verify_value(first, 1, "0.3")
        mid = first["call"]["messageId"]
        http("/api/v1/users", dict(userId="chief", displayName="Project lead", role="admin",
                                   allProjects=False, projectIds=["chat"]))
        chief = http("/api/v1/users/chief/access-key", {})["accessKey"]
        witness.add_credentials({"projectAdmin": chief})
        require("runtime.view" not in http("/api/v1/me", key=chief)["role"]["permissions"], "Expected assigned scope")
        http(account,key=chief,expected=403)
        for credential in (chief,alice,east):
            http("/api/v1/credits/reconciliation",key=credential,expected=403)
            http("/api/v1/credits/reconciliation/alice",key=credential,expected=403)
        options = http(API + "/consumption/groups/options", key=chief)
        require("members" not in options and any(g["id"] == "vip" for g in options["groups"]), "Wrong options")
        host, instance = first["call"]["provider"].split("/")
        (linked,) = history(chief, scope="global", host=host, instance=instance, messageId=mid)
        (sample,) = http(API+"/usage?scope=global&messageId="+mid, key=chief)["recent"]
        for evidence in [linked["call"], sample]:
            require(evidence.get("provider") == first["call"]["provider"] and evidence["receiptVerified"]
                    and evidence["terminalWritten"] and not evidence.get("taskId") and not evidence.get("workerId"),
                    "Wrong Project evidence")
        http(HISTORY+"?scope=global&worker="+first["call"]["workerId"], key=chief, expected=403)
        lead = ui.login(chief)
        lead.goto(run.url + "/llm/scheduling?tab=traces")
        click(lead, "全局调用")
        lead.get_by_label("Host", exact=True).fill(host)
        lead.get_by_label("Provider 实例", exact=True).fill(instance)
        require(not lead.get_by_label("Worker ID", exact=True).count(), "Unexpected platform filter")
        click(lead, "应用筛选")
        lead.locator(".calls tbody tr").filter(has_text=mid).first.click()
        detail = lead.locator(".usage-detail.trace")
        detail.get_by_text("实际 Provider", exact=True).wait_for()
        require(first["call"]["provider"] in detail.inner_text() and first["call"]["workerId"] not in detail.inner_text(),
                "Project browser trace exposed the wrong execution identity")
        lead.context.close()
        require(not history(bob,messageId=mid), "Cross-user exposure")
        (personal,) = history(alice,messageId=mid)
        require(all(not personal["call"].get(k) for k in ("taskId","workerId","provider","apiProvider")), "Technical leak")
        authorization = http(API+"/consumption", key=alice)["authorization"]
        offers = http(API+"/consumption", key=alice)
        require(offers["prices"]["flash"]["revision"] == 20261223 and
                offers["channels"]["remote-a"]["multiplier"]=="0.3000", "Personal quote mismatch")
        require(http(API+"/consumption",key=bob)["channels"]["remote-a"]["multiplier"]=="1.0000",
                "Existing channel without multiplier is not standard")
        http(STATS+"?view=analysis&groupBy=group",key=alice,expected=400)
        http(HISTORY+"?group="+first["groupIdentity"],key=bob,expected=400)
        require(not personal.get("groupIdentity") and personal["groupName"]=="VIP", "Group scope leak")
        # Edit two prices in the real administrator UI. Existing Key ownership/choices must survive.
        original_keys = http(API+"/keys",key=alice)
        page.goto(run.url+"/llm/providers?tab=model-groups")
        editor = page.locator(".access-group-editor:visible")
        click(page.locator(".group-panel article").filter(has_text="VIP"),"编辑")
        editor.get_by_label("Lab A 的消费倍率").fill("0.5")
        editor.get_by_label("Lab B 的消费倍率").fill("0.7")
        direct = editor.locator(".maker").filter(has_text="Lab A")
        direct.locator(".quote summary").click()
        direct.locator(".price-table").get_by_text("0.5 积分",exact=True).wait_for()
        direct.locator(".quote summary").click()
        click(editor,"核对变更")
        editor.get_by_text("消费价格变化",exact=True).wait_for()
        require("需重新配置 0 把 Key" in editor.inner_text() and "1 把 Key 的适用价格变化" in editor.inner_text(),
                "Combined review counted one Key twice or changed authorization")
        click(editor,"确认编辑分组")
        def repriced():
            channels = http(API+"/consumption", key=alice)["channels"]
            return (Decimal(channels["remote-a"]["multiplier"]) == Decimal("0.5") and
                    Decimal(channels["remote-b"]["multiplier"]) == Decimal("0.7"))
        run.wait_for(repriced, 10, "both edited rates visible to the actual member")
        require(authorization == http(API+"/consumption",key=alice)["authorization"] and
                original_keys == http(API+"/keys",key=alice), "Repricing changed a Key")
        require(history(alice,messageId=mid) == [personal], "Repricing changed a committed amount")
        publish("2026-12-24",2)
        require(http(REFERENCE)["date"]=="2026-12-23", "Running snapshot changed")
        # Force another instance behind the same channel, then restore the owned test Host.
        manager = next(m for m in http(HOSTS)["managers"] if m["hostKey"]=="remote-a")
        def inspect():
            return http(HOSTS+"/observe",dict(**manager,operation="DESCRIBE",offset=0))
        def toggle(instance, action):
            view=inspect()
            http(HOSTS+"/instances",dict(**manager,operation=action,operationId=str(uuid.uuid4()),
                 bootId=view["bootId"],providerId=instance,expectedRevision=view["revision"]))
        second = turn(secret)
        amount += verify_value(second, 1, "0.5")
        held=second["call"]["provider"].split("/")[1]
        toggle(held,"DISABLE")
        run.wait_for(lambda: inspect()["providers"][held]["state"]=="disabled",15,"instance disabled")
        borrowed=turn(secret)
        require(borrowed["call"]["provider"]!=second["call"]["provider"] and
                borrowed["call"]["actualApiProvider"]=="remote-a","Did not change instances")
        amount += verify_value(borrowed,1,"0.5")
        toggle(held,"ENABLE")
        run.wait_for(ready,60,"restored provider")
        alt = http(API+"/keys",dict(name="Alternate",assignments={"general":"remote-b"},
                   authorization=authorization),key=alice)
        witness.add_credentials({"secondAliceKey":alt["token"]})
        # Rotate a paused key and exercise the new Secret against the real Host.
        alt_id = alt["key"]["keyId"]
        alt_path = API + "/keys/" + alt_id
        old_secret = alt["token"]
        paused = http(alt_path+"/enabled",dict(revision=alt["key"]["revision"],enabled=False),key=alice)
        http(API+"/v1/models",key=old_secret,expected=403)
        alt = http(alt_path+"/reset",dict(revision=paused["revision"]),key=alice)
        witness.add_credentials({"rotatedAliceKey":alt["token"]})
        require(not alt["key"]["enabled"] and alt["key"]["keyId"] == alt_id, "Rotation re-enabled or replaced identity")
        http(alt_path+"/reset",dict(revision=paused["revision"]),key=alice,expected=409)
        http(API+"/v1/models",key=old_secret,expected=401)
        http(API+"/v1/models",key=alt["token"],expected=403)
        active = http(alt_path+"/enabled",dict(revision=alt["key"]["revision"],enabled=True),key=alice)
        alt["key"] = http(alt_path+"/configure",dict(revision=active["revision"],dailyLimitPoints="0.000001",
                          maxConcurrency=2,totalLimitPoints="30"),key=alice)
        alternate = turn(alt["token"])
        require(alternate["call"]["actualApiProvider"]=="remote-b", "Personal channel selection lost")
        amount += verify_value(alternate,1,"0.7")
        regular = turn(other)
        regular_amount = verify_value(regular,1,"1")
        policy(userId="bobb",groupId="staff")
        staff = ui.login(bob)
        staff.goto(run.url+"/llm/")
        staff.get_by_label("模型授权范围").select_option(regular["call"]["consumptionKeyId"])
        for layout in ("列表视图", "卡片视图"):
            click(staff,layout)
            quote = staff.get_by_role("link",name="查看 reasoning 的渠道价格")
            require("免费使用" in quote.inner_text(), "Free model missing from Key quote")
            quote.click()
            staff.locator(".channel-quote").filter(has_text="免费").first.wait_for()
            require("暂无标准参考价" in staff.locator(".channel-quote").first.inner_text(),
                    "Free offer appeared as a zero reference")
            staff.keyboard.press("Escape")
            staff.locator(".channel-quote").first.wait_for(state="hidden")
        free = turn(other, "reasoning")
        require(free["call"]["actualApiProvider"] == "remote-b" and free["groupId"]=="staff"
                and free["consumptionPricing"]=="free" and free["consumptionPoints"]=="0"
                and free["pricing"]=="unpriced", "Free model without reference must remain free")
        policy(userId="bobb",groupId="lab")
        staff.goto(run.url+"/llm/usage?messageId="+free["call"]["messageId"])
        staff.locator(".usage-detail").filter(has_text="免费").wait_for()
        require("STAFF" in staff.locator(".usage-detail").inner_text(), "Current group relabeled free usage")
        print("PASS two Hosts, two members, fixed reference and SDK calls", flush=True)

        rev = http(API+"/supply/definitions")["revision"]
        http(API+"/supply/definitions/desktop/general", dict(revision=rev,enabled=True,models={"desktop-flash":"flash"}))
        # This explicit mapping edit advances the directory revision used in Key authorization.
        after_mapping = http(API+"/consumption",key=alice)["authorization"]
        require(authorization != after_mapping and http(API+"/supply/definitions")["revision"] == rev+1,
                "Desktop edit did not advance definition revision")
        request = dict(model="desktop-flash",messages=[dict(role="user",content="xa-usage-private-marker")],max_tokens=8)
        http(API+"/desktop/general/v1/messages",request,key=secret)
        run.wait_for(lambda: history(alice, entrypoint="desktop"), 5, "desktop record")
        (desktop,) = history(alice, entrypoint="desktop")
        require(desktop["call"]["model"] == "flash", "Desktop alias")
        amount += verify_value(desktop, 1, "0.5")
        request.update(model="flash",stream=True)
        def reviewed(key_id, channel):
            return {"X-XA-Expected-Channel":channel, "X-XA-Expected-Key-Id":key_id,
                    "X-XA-Expected-Authorization":after_mapping}
        status, _, headers = gate.request("localhost","POST", API+"/v1/messages",secret,
            headers={"Content-Type":"application/json",**reviewed(personal["call"]["consumptionKeyId"],"remote-a")},
            body=json.dumps(request))
        require(status == 200, f"Reviewed Messages returned {status}")
        reviewed_id = {k.lower():v for k,v in headers.items()}["x-xa-message-id"]
        run.wait_for(lambda: history(alice,messageId=reviewed_id), 5, "reviewed personal record")
        (play,) = history(alice,messageId=reviewed_id)
        require(play["call"]["entrypoint"]=="native" and play["call"]["streaming"],"Wrong public entrypoint")
        amount += verify_value(play, 1, "0.5")
        run.wait_for(lambda: http(STATS, key=alice)["totals"]["completed"]==6, 8, "member day projection")
        require(Decimal(http(STATS, key=alice)["totals"]["valuePoints"]) == amount, "Member totals")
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
        require("0.3000" in member.locator(".usage-detail").inner_text() and
                personal["consumptionPoints"] in member.locator(".usage-detail").inner_text(),"Missing historical price")
        member.goto(run.url+"/llm/keys")
        click(member,"创建 Key")
        form=member.locator("#key-assignment")
        form.locator(".route-row").filter(has_text="Lab A").locator(".key-prices summary").click()
        form.locator(".price-table").first.wait_for()
        form.locator(".price-table").get_by_text("0.5 积分",exact=True).wait_for()
        require("0.5 ×" in form.inner_text() and "0.7 ×" in form.inner_text(), "Missing channel comparison")
        member.goto(run.url+"/llm/")
        for key_id, rate in ((alt["key"]["keyId"],"0.7"),(personal["call"]["consumptionKeyId"],"0.5")):
            member.get_by_label("模型授权范围").select_option(key_id)
            flash = member.locator(".model-card").filter(has_text="flash").first
            flash.locator(".model-price").filter(has_text="输入 "+rate+" 积分").wait_for()
        click(flash,"开始对话")
        member.locator(".chat-price summary").filter(has_text="输入 0.5 积分").wait_for()
        page.goto(run.url+"/llm/usage")
        click(page,"全局使用")
        click(page,"核对本次累计")
        detail_time = page.locator(".call-page small")
        detail_time.filter(has_text="按本次累计范围核对 · 读取于").wait_for()
        require(not detail_time.filter(has_text="首屏缓存").count(), "Pinned comparison offered cached data")
        click(page,"查看最新明细")
        detail_time.filter(has_text="已入库明细 · 读取于").filter(has_text="首屏缓存最多 5 秒").wait_for()
        page.locator(".coverage-note button").filter(has_text="缺少标准价").click()
        run.wait_for(lambda: page.locator(".calls tbody tr").count()==1, 5,"unpriced consumption status drilldown")
        require("pro" in page.locator(".calls tbody tr").first.inner_text(),"Wrong unpriced model")
        click(page,"清空筛选")
        click(page,"按模型或渠道分析")
        page.locator(".rank").get_by_text("flash",exact=True).wait_for()
        require(page.get_by_text("近 15 分钟",exact=True).get_attribute("aria-pressed")=="true",
                "Platform analysis did not select its short default")
        page.get_by_label("排行维度").select_option("group")
        page.locator(".rank").get_by_text("VIP",exact=True).click()
        page.locator(".calls tbody tr").first.wait_for()
        run.wait_for(lambda: page.locator(".calls tbody tr").count()==6,5,"stable VIP drilldown")
        page.get_by_label("排行维度").select_option("user")
        page.locator(".rank").get_by_text("alice",exact=True).click()
        page.locator(".calls tbody tr").first.wait_for()
        click(page,"清空筛选")
        run.wait_for(lambda: page.locator(".calls tbody tr").count()==9, 8, "all customer calls")
        page.get_by_label("排行维度").select_option("agent")
        page.locator(".rank").get_by_text("华东团队",exact=True).click()
        run.wait_for(lambda: page.locator(".calls tbody tr").count()==6, 8, "agency drilldown")
        require(page.get_by_label("代理商 ID", exact=True).input_value()=="agenta", "Agent filter lost")
        print("PASS Native, Desktop, reviewed Messages, browser drilldown and historical detail", flush=True)

        def totals():
            return http(STATS+"?scope=global")["totals"]

        persisted = history(scope="global")
        require(len(persisted) == 9, "Missing persisted call")
        by_group = http(STATS+"?scope=global&view=analysis&groupBy=group&sort=consumption")
        require(len(by_group["ranking"])==3 and by_group["totals"]["free"]==1 and
                by_group["totals"]["consumptionValued"]==8,"Missing group totals")
        actual = sum(Decimal(r["consumptionPoints"]) for r in persisted if r.get("consumptionPoints") is not None)
        require(Decimal(by_group["totals"]["consumptionPoints"])==actual, "Group value differs from detail")
        paid = [r for r in persisted if r["call"]["userId"] == "alice"]
        debit = sum(Decimal(r["debitedPoints"]) for r in paid)
        require(len(paid)==6 and debit>0 and all(r["debitStatus"]=="charged"
                and r["debitedPoints"]==r["consumptionPoints"] for r in paid),"Incorrect member charges")
        require(Decimal(http(API+"/credits",key=alice)["balance"]["availablePoints"])==10-debit
                and Decimal(totals()["debitedPoints"])==debit and totals()["debitCount"]==6,
                "Posted and available balances do not reconcile")
        require(free["debitStatus"]=="free" and free["debitedPoints"]=="0","Accidental debit")
        print("PASS Console topup, two personal keys, native, desktop and reviewed Messages debits",flush=True)
        east_active = verify_scope(ui, gate, witness, api.key, east, west, persisted)
        upstream = sim.control()["recent"]
        require(len(upstream) == 9 and Counter((r["input"], r["output"]) for r in upstream)
                == Counter((r["call"]["tokens"]["input"], r["call"]["tokens"]["output"]) for r in persisted),
                "Token evidence differs from independent origins")
        verify_business(ui, run, http, api.key, alice, east_active, persisted, upstream)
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
        run.wait_for(lambda: totals()["requests"] == 11, 5, "failed request")
        expected = totals()
        east_totals = http(API + "/customers/statistics", key=east_active)["totals"]
        require(expected["completed"] == 9 and Decimal(expected["valuePoints"]) == amount + regular_amount
                and Decimal(expected["consumptionPoints"])==actual,"Failed call entered main value")
        def meters():
            listing = http(API + "/keys",key=alice)
            require(len(listing)==2, "Unexpected Key count")
            for key in listing:
                meter = key["spend"]
                due = sum(Decimal(r["debitedPoints"]) for r in paid if r["call"]["consumptionKeyId"]==key["keyId"])
                require(meter["available"] and Decimal(meter["totalPoints"])==due and meter["activeCalls"]==0,
                        "Personal Key debit differs from wallet facts")
            return {k["keyId"]:k for k in listing}

        snapshot = meters()
        require(snapshot[alt_id]["spend"]["lastUsedAt"] and snapshot[alt_id]["maxConcurrency"]==2 and
                snapshot[alt_id]["secretResetAt"] and snapshot[alt_id]["dailyLimitPoints"]=="0.000001" and
                Decimal(snapshot[alt_id]["spend"]["dailyPoints"])>=Decimal("0.000001"), "Missing lifecycle or spend")
        # Stop owned suppliers before restarting the Runtime. Reuse the exact local
        # files and credentials, then check the previous registered execution ID.
        for _, child in children.values():
            stop_process(child)
        run.restart()
        for start, _ in children.values():
            start()
        require(totals() == expected, "History changed across restart")
        require(Decimal(http(account)["availablePoints"])==10-debit and http(account)["pendingPoints"]=="0",
                "Failed execution, restart or price change altered balance")
        http(API + "/customers", key=east, expected=401)
        require(http(API + "/customers/statistics", key=east_active)["totals"] == east_totals,
                "Agent summary or access changed after restart")
        require(http(REFERENCE)["date"]=="2026-12-24", "New reference not loaded")
        require(http(API+"/consumption",key=alice)["channels"]["remote-a"]["multiplier"]=="0.5000",
                "Current multiplier not restored")
        require(after_mapping == http(API+"/consumption",key=alice)["authorization"], "Reference changed authorization")
        restored = meters()
        for listing in (snapshot,restored):
            for k in listing.values():
                k["spend"].pop("lastUsedAt",None)
        require(snapshot==restored, "Key identity, controls or spend changed after restart")
        http(API+"/v1/models",key=old_secret,expected=401)
        http(API+"/v1/models",key=alt["token"])
        require(history(alice,messageId=mid) == [personal], "Earlier price not frozen")
        require(history(bob,messageId=unpriced["call"]["messageId"])[0]["pricing"] == "unpriced", "Unexpected backfill")
        signed = ui.login(alice)
        signed.goto(run.url+"/llm/usage?messageId="+mid)
        saved = signed.locator(".usage-detail")
        saved.filter(has_text="0.3000").wait_for()
        require(personal["consumptionPoints"] in saved.inner_text(),"Historical amount changed after login")
        signed.goto(run.url+"/llm/")
        signed.get_by_label("模型授权范围").select_option(personal["call"]["consumptionKeyId"])
        signed.locator(".model-card").filter(has_text="flash").first.locator(".model-price").filter(
            has_text="输入 1 积分 ·").wait_for()
        print("PASS free quotes, frozen member group and reference change after login",flush=True)
        page.goto(run.url+"/llm/scheduling?tab=traces")
        click(page,"全局调用")
        page.get_by_label("历史用户组").locator("option").filter(has_text="VIP").first.wait_for(state="attached")
        page.get_by_label("Call ID",exact=True).fill(first["callId"])
        click(page,"应用筛选")
        run.wait_for(lambda: page.locator(".calls tbody tr").count()==1 and mid in
                     page.locator(".calls tbody tr").first.inner_text(), 8, "original Call ID after restart")
        page.get_by_label("Message ID",exact=True).fill(mid)
        click(page,"应用筛选")
        page.locator(".calls tbody tr").filter(has_text=mid).first.click()
        page.locator(".usage-detail.trace").get_by_text("首字前后耗时").wait_for()
        raw = run.postgres.sql("COPY llm.usage_calls TO STDOUT")
        for marker in (alice,bob,secret,other,east,east_active,west,previous_west,alt["token"],"xa-usage-private-marker",*markers.values()):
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
        require(http(API+"/usage/reconciliation")["period"]["gap"],"Business view hid a lost call")
        print("PASS PostgreSQL locked, real terminal delivered and coverage gap reported",flush=True)
        sent = sim.control()["recent"]
        def denied(path, token, model, extra=None):
            response, _, headers = gate.request("localhost","POST",API+path,token,
                    headers={"Content-Type":"application/json",**(extra or {})},
                    body=json.dumps({**request,"model":model}))
            lowered = {k.lower():v for k,v in headers.items()}
            require(response==402 and lowered.get("x-xa-access-reason")=="key_daily_limit_reached"
                    and "x-xa-message-id" not in lowered, f"Missing personal limit refusal at {path} (HTTP {response})")
        denied("/v1/messages",alt["token"],"flash")
        denied("/desktop/general/v1/messages",alt["token"],"desktop-flash")
        denied("/v1/messages",alt["token"],"flash",reviewed(alt_id,"remote-b"))
        require(sent==sim.control()["recent"],"A denied call reached the upstream simulator")
        signed.goto(run.url+"/llm/keys")
        card = signed.locator(".consumer article").filter(has_text="Alternate")
        card.get_by_text("今日达限",exact=True).wait_for()
        click(card,"编辑")
        config = signed.locator("#key-assignment")
        config.get_by_label("每日消费上限").fill("10")
        click(signed,"确认修改")
        card.locator(".figures").filter(has_text="10 积分").wait_for()
        click(card,"暂停使用")
        card.get_by_text("已暂停",exact=True).wait_for()
        click(card,"恢复使用")
        card.get_by_text("使用中",exact=True).wait_for()
        signed.once("dialog",lambda dialog:dialog.accept())
        click(card,"重置密钥")
        signed.locator(".one-time").wait_for()
        click(signed,"我已保存")
        http(API+"/v1/models",key=alt["token"],expected=401)
        require(meters()[alt_id]["spend"]["totalPoints"]==snapshot[alt_id]["spend"]["totalPoints"],"Browser rotation lost spend")
        card.get_by_role("link",name="查看消费明细").click()
        table = signed.locator(".calls tbody tr")
        success = table.filter(has=signed.locator(".result.completed"))
        success.first.wait_for()
        require(signed.get_by_placeholder("Key ID，非密钥").input_value()==alt_id and success.count()==1,
                "History did not isolate the chosen Key")
        success.first.click()
        signed.locator(".usage-detail").filter(has_text=alternate["call"]["messageId"]).wait_for()
        print("PASS soft limit on all three paths, no upstream request, browser lifecycle and Key detail",flush=True)

        # Keep the earlier fixed receipt set intact. All calls below use the controlled simulator.
        run.wait_for(ready,60,"both supply Hosts after restart")
        def send(token, *, stream=True, path="/v1/messages", model="flash", extra=None):
            payload = (dict(input="xa-usage-private-marker", store=False)
                       if path == "/v1/responses" else request)
            status, _, headers = gate.request("localhost","POST",API+path,token,
                    headers={"Content-Type":"application/json", **(extra or {})},
                    body=json.dumps({**payload,"model":model,"stream":stream}))
            return status,{k.lower():v for k,v in headers.items()}

        def expect_denied(token, code, reason, **kwargs):
            status, h = send(token,**kwargs)
            require(status==code and h.get("x-xa-access-reason")==reason and "x-xa-message-id" not in h,
                    f"Expected {reason}, got HTTP {status} and {h.get('x-xa-access-reason')}")
            if code==503:
                require(1<=int(h["x-xa-metering-retry-after"])<=60,"Invalid metering recovery hint")

        def fresh_key(name, channel):
            k = http(API+"/keys",dict(name=name,assignments={"general":channel},
                     authorization=after_mapping),key=alice)
            witness.add_credentials({name:k["token"]})
            return k["key"]["keyId"],k["token"]

        primary_id = personal["call"]["consumptionKeyId"]
        secondary, token_b = fresh_key("SecondChannel","remote-b")
        pause_path=API+"/keys/"+secondary
        paused=http(pause_path+"/enabled",dict(revision=1,enabled=False),key=alice)
        before=sim.control()["recent"]
        def all_paths(token, kid, channel, status, reason):
            expect_denied(token,status,reason)
            expect_denied(token,status,reason,path="/desktop/general/v1/messages",model="desktop-flash")
            # These Hosts only offer Messages. Paused/expired credentials also fail before routing.
            expect_denied(token,status,reason,extra=reviewed(kid,channel))
            if reason in ("key_paused", "key_expired"):
                expect_denied(token,status,reason,path="/v1/responses",extra=reviewed(kid,channel))
        all_paths(token_b,secondary,"remote-b",403,"key_paused")
        stale=http(pause_path+"/configure",dict(revision=paused["revision"],expiresAt="2000-01-01T00:00:00Z"),key=alice)
        enabled=http(pause_path+"/enabled",dict(revision=stale["revision"],enabled=True),key=alice)
        all_paths(token_b,secondary,"remote-b",403,"key_expired")
        http(pause_path+"/configure",dict(revision=enabled["revision"],expiresAt=None),key=alice)
        require(before==sim.control()["recent"],"Inactive Key reached the origin")
        def key_denials():
            rows=http(HISTORY+"?key="+secondary,key=alice)["rows"]
            return Counter((r["call"].get("reason"),r["call"]["entrypoint"]) for r in rows
                           if r["call"]["outcome"]=="rejected" and not r["call"]["submitted"])
        run.wait_for(lambda:key_denials()==Counter((cause,entry) for cause in ("key_paused","key_expired")
                     for entry in ("native","native","desktop","responses")),6,"verified Key denial ownership")
        print("PASS paused and expired Key refusals in own history on all three paths",flush=True)

        def delivered(token, stream=True):
            status,h=send(token,stream=stream)
            require(status==200 and "x-xa-message-id" in h,f"Unexpected delivery HTTP {status}")
            message=h["x-xa-message-id"]
            run.wait_for(lambda:history(alice,messageId=message),8,"committed metering evidence")
            row,=history(alice,messageId=message)
            call=row["call"]
            require(call["outcome"]=="completed" and call["receiptVerified"] and call["terminalWritten"]
                    and call["streaming"]==stream, "Delivery or mode was lost")
            return row

        def behavior(fault):
            for account_id in ("pro-a","pro-b"):
                sim.control("behavior",account=account_id,fault=fault,once=False,firstMs=10,intervalMs=5,chunks=2)

        def spend(kid):
            return Decimal(next(k["spend"]["totalPoints"] for k in http(API+"/keys",key=alice) if k["keyId"]==kid))
        def funds():
            return Decimal(http(account)["availablePoints"])

        start_funds, start_spend = funds(),spend(primary_id)
        behavior("cache_read")
        missing_rate=delivered(secret,False)
        require(missing_rate["call"]["tokens"]["cacheRead"]==7 and missing_rate["call"]["reason"]=="missing_cache_read_price"
                and missing_rate["debitStatus"]=="unbillable" and Decimal(missing_rate["debitedPoints"])==0,
                "Nonzero cache hit without a rate was mispriced")
        behavior("normal")
        _, free_token = create("meterfree","staff",None)
        _, observed_token = create("meterobs","lab",None)
        for token in (free_token, observed_token):
            valid = turn(token)
            require(valid["finalOutput"] and valid["pricing"]=="estimated" and Decimal(valid["valuePoints"])>0,
                    "Non-paying stream lost a real final meter")
        behavior("missing_final_usage")
        for token, charge, pricing in ((free_token,"free","free"),(observed_token,"observation_only","incomplete")):
            missing = turn(token)
            require(not missing["finalOutput"] and missing["pricing"]=="incomplete" and missing.get("valuePoints") is None
                    and missing["pricingReason"]=="missing_final_usage" and missing["debitStatus"]==charge
                    and missing["consumptionPricing"]==pricing and missing["debitedPoints"]=="0"
                    and (pricing!="free" or missing["consumptionPoints"]=="0"), "Group changed the standard meter")
        for _ in range(5):
            missing=delivered(secret)
            require(missing["call"]["reason"]=="missing_final_usage" and missing["debitStatus"]=="unbillable"
                    and Decimal(missing["debitedPoints"])==0,"Missing stream evidence must not debit")
        last=missing["call"]["messageId"]
        live,=http(API+"/usage?messageId="+last,key=alice)["recent"]
        require(live["reason"]=="missing_final_usage" and not live.get("provider"),"Live reason or visibility differs")
        before=sim.control()["recent"]
        all_paths(secret,primary_id,"remote-a",503,"metering_unavailable")
        require(before==sim.control()["recent"] and funds()==start_funds and spend(primary_id)==start_spend,
                "Unbillable or blocked calls changed debits or forwarded a rejected request")
        http(API+"/usage/storage",key=alice,expected=403)
        health=http(API+"/usage/storage",key=chief)
        pause,=[r for r in health["metering"]["routes"] if r["status"]=="paused"]
        require(health["settlement"]["status"]=="ready" and pause["streaming"] and pause["model"]=="flash"
                and pause["channel"]=="remote-a" and pause["host"]=="remote-a" and pause["instance"] in ("p1","p2")
                and pause["reasons"]=={"missing_final_usage":5},"Incorrect pause scope or counters")
        report=http(API+"/usage/reconciliation?groupBy=instance&issue=missing_final")
        require(report["global"]["missingFinal"]==7 and not report["differences"],"Missing policy-independent exceptions")
        print("PASS identical missing final usage for observation, free and paid, with paid-only pause", flush=True)
        paid_json=delivered(secret,False)
        paid_other=delivered(token_b)
        charges=[Decimal(r["debitedPoints"]) for r in (paid_json,paid_other)]
        require(min(charges)>0 and funds()==start_funds-sum(charges) and spend(primary_id)==start_spend+charges[0]
                and spend(secondary)==charges[1],"Unrelated channel or JSON did not settle normally")
        lead=ui.login(chief)
        lead.goto(run.url+"/llm/usage")
        paused_row=lead.locator(".health article").filter(has_text="流式 SSE")
        paused_row.filter(has_text="暂停").wait_for()
        click(paused_row,"查看相关调用")
        lead.locator(".calls tbody tr").filter(has_text=last).first.click()
        lead.locator(".usage-detail").filter(has_text="缺少最终输出用量").wait_for()
        require(not lead.get_by_label("Worker ID",exact=True).count(),"Project administrator gained Worker visibility")
        require(lead.get_by_label("请求渠道",exact=True).input_value()=="remote-a"
                and lead.get_by_label("输出方式").input_value()=="true"
                and lead.get_by_role("button",name="近 15 分钟").get_attribute("aria-pressed")=="true",
                "Trace did not inherit mode, time or channel")
        lead.goto(run.url+"/llm/usage?kind=business")
        report = lead.get_by_role("region", name="业务对账")
        click(report, "查看原始调用")
        report.get_by_label("筛选原始调用").select_option("missing_final")
        records = report.locator(".calls tbody tr")
        run.wait_for(lambda: records.count() == 7, 8, "all three metering policies in the same exception list")
        records.filter(has_text=last).first.click()
        lead.locator(".usage-detail").filter(has_text="未取得最终用量").wait_for()
        require(not report.get_by_role("button",name="进入钱包对账").count(),
                "Project-only manager gained wallet navigation")
        lead.context.close()
        print("PASS original missing-final receipts in business drilldown without wallet authority", flush=True)

        endpoint = API + "/usage/reconciliation"
        chief_page = http(endpoint + "?limit=1", key=chief)
        next_page = endpoint + "?limit=1&cursor=" + chief_page["nextCursor"]
        voucher = HISTORY + "?reconciliation=" + chief_page["snapshot"] + "&user=alice"
        cached = HISTORY + "?scope=global&observe=true&limit=2"
        for uid, role in (("isolated", "admin"), ("supptest", "supplier")):
            http("/api/v1/users", dict(userId=uid, displayName=uid, role=role, allProjects=False, projectIds=[]))
            restricted = http("/api/v1/users/" + uid + "/access-key", {})["accessKey"]
            witness.add_credentials({uid: restricted})
            for path in (endpoint, voucher, cached):
                http(path, key=restricted, expected=403)
        require(http(cached, key=chief)["rows"], "Missing observation before revocation")
        http("/api/v1/users/chief/enabled", {"enabled": False})
        for path in (cached, next_page, voucher):
            http(path, key=chief, expected=401)
        print("PASS restricted administrator, supplier and revoked observation, cursor and receipt", flush=True)
        signed.goto(run.url+"/llm/usage?messageId="+last)
        signed.locator(".usage-detail").filter(has_text="本次未扣款").wait_for()
        print("PASS pricing vs stream faults, no overcharge, 503 before dispatch, normal JSON and second channel, admin trace",flush=True)
        verify_browser(fixture, ui, run, http, alice, token_b, send, funds, request, ready, bob)
        verify_existing_login(fixture, ui, run, http, east_active)
        verify_invitations(fixture, ui, run, http, policy, ready)
        restore_pricing(run,runtime[0],work)


if __name__ == "__main__":
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("--runtime-zip", required=True, type=Path)
    parser.add_argument("--invitations-only", action="store_true")
    parser.add_argument("--import-from", type=Path)
    parser.add_argument("--importer", type=Path)
    parser.add_argument("--host-jar", required=True, type=Path)
    os.umask(0o077)
    with tempfile.TemporaryDirectory() as directory:
        verify(parser.parse_args(), Path(directory))
