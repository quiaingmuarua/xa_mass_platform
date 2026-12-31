"""Customer operations through the installed workspace, real Access Keys and restricted report endpoints."""

import csv
import io
from decimal import Decimal
from urllib.parse import urlsplit

from archives import require
from .browser import click, create_agent
from .client import BASE, ManagementClient

AGENTS = BASE + "/agents"
CUSTOMERS = BASE + "/customers"
SAFE_LINE = {"userId", "displayName", "finishedAt", "model", "input", "output", "cacheRead",
             "cacheWrite", "consumptionPoints", "consumptionPricing", "outcome", "debitStatus", "debitedPoints",
             "service", "videoTokens"}


def onboard(ui, gate, witness, admin_key):
    """Create a scoped agent and an ungrouped customer via the standard administrator UI."""
    page = ui.login(admin_key)
    key = create_agent(page)
    witness.add_credentials({"agentLogin": key})
    agent = ManagementClient(gate, key)
    me = agent.request("/api/v1/me")
    require(me["displayName"] == "华东团队" and set(me["role"]["permissions"]) == {"chat.customers.view","customers.create"}
            and me["projectIds"] == ["chat"] and not me["workerProvider"], "Agent had additional permissions")
    for path in (BASE + "/catalog", BASE + "/keys", BASE + "/usage", BASE + "/usage/statistics?scope=global",
                 BASE + "/supply", AGENTS, "/api/v1/users", "/api/v1/roles"):
        agent.request(path, expected=403)
    agent.request(BASE + "/members", {"userId": "deny1", "displayName": "Denied"}, expected=403)
    agent.request("/api/v1/users/agenta/access-key", {}, expected=403)
    page.locator(".agency tbody tr").filter(has_text="agenta").get_by_role("link",name="开通客户").click()
    choice = page.get_by_label("客户归属", exact=True)
    choice.locator('option[value="agenta"]').wait_for(state="attached")
    require(choice.input_value() == "agenta", "Agent preselection lost")
    page.get_by_placeholder("alice01", exact=True).fill("eric")
    page.get_by_placeholder("Alice", exact=True).fill("Eric")
    page.get_by_role("combobox", name="用户组", exact=True).select_option("")
    click(page, "创建成员")
    click(page, "显示密钥")
    member = page.locator(".delivery code").filter(has_text="xak_").inner_text()
    witness.add_credentials({"unassignedLogin": member})
    page.close()
    customer = ManagementClient(gate, member)
    customer.request(CUSTOMERS, expected=403)
    customer.request(AGENTS, expected=403)
    require(not customer.request(BASE + "/consumption")["enabled"], "Ungrouped customer granted consumption")
    empty = agent.request(CUSTOMERS)
    require(empty["total"] == 1 and empty["rows"][0]["userId"] == "eric"
            and not empty["rows"][0]["grouped"] and not empty["rows"][0]["usage"]["requests"],
            "Missing ungrouped customer")
    return key


def verify_scope(ui, gate, witness, admin_key, key, other_key, rows):
    """Use the consumer's original frozen amounts. No revaluation or additional inference."""
    # Three simulated callers share the same local ingress address with Chromium.
    agent, other, admin = (ManagementClient(gate, k, requests_per_second=gate.config.admin_requests_per_second / 3)
                           for k in (key, other_key, admin_key))
    stats = agent.request(CUSTOMERS + "/statistics")
    expected = [r for r in rows if r["call"]["userId"] == "alice"]
    amount = sum(Decimal(r["consumptionPoints"]) for r in expected if r.get("consumptionPoints") is not None)
    debit = sum(Decimal(r["debitedPoints"]) for r in expected if r.get("debitedPoints") is not None)
    totals = stats["totals"]
    services = totals["services"]
    require(stats["customers"] == 2 and stats["activeCustomers"] == 1
            and Decimal(totals["consumptionPoints"]) == Decimal(services["messageConsumptionPoints"]) == amount
            and Decimal(totals["debitedPoints"]) == Decimal(services["messageDebitedPoints"]) == debit
            and services["videoTasks"] == 0 and services.get("videoTokens") is None,
            "Agent amounts, service attribution or population changed")
    require({r["userId"] for r in other.request(CUSTOMERS)["rows"]} == {"bobb", "charlie"},
            "Group membership broadened another agent")
    snap = stats["snapshot"]
    agent.request(CUSTOMERS + "/history?limit=1", expected=400)
    customer_snap = agent.request(CUSTOMERS + "/statistics?user=alice")["snapshot"]
    page = agent.request(CUSTOMERS + "/history?user=alice&limit=1&snapshot=" + customer_snap)
    require(len(page["rows"]) == 1 and page.get("nextCursor"), "Missing customer cursor")
    calls = page["rows"] + agent.request(CUSTOMERS + "/history?user=alice&cursor=" + page["nextCursor"])["rows"]
    require(len(calls) == len(expected) and all(set(c) <= SAFE_LINE and c["userId"] == "alice"
            and c["service"] == "messages" and c.get("videoTokens") is None for c in calls),
            "Customer detail projection")
    require(sum(Decimal(c["consumptionPoints"]) for c in calls) == amount
            and sum(Decimal(c["debitedPoints"]) for c in calls) == debit, "Customer detail amounts")
    other.request(CUSTOMERS + "/history?user=bobb&cursor=" + page["nextCursor"], expected=400)
    other.request(CUSTOMERS + "?snapshot=" + snap, expected=400)
    for path in ("", "/statistics", "/history", "/export"):
        agent.request(CUSTOMERS + path + "?agentId=agentb", expected=400)
        agent.request(CUSTOMERS + path + "?user=charlie&snapshot=" + snap, expected=404)
    for field in ("scope=global", "messageId=other", "callId=fake", "key=unused", "worker=fake", "group=vip"):
        agent.request(CUSTOMERS + "/history?user=alice&" + field, expected=400)
    other.request(CUSTOMERS + "/export?snapshot=" + snap, expected=400)
    global_rank = admin.request(BASE + "/usage/statistics?scope=global&groupBy=agent&sort=consumption")
    by_agent = {r["id"]: r for r in global_rank["ranking"]}
    require(set(by_agent) == {"agent:agenta", "agent:agentb"} and
            Decimal(by_agent["agent:agenta"]["consumptionPoints"]) == amount, "Incorrect administrator ranking")
    require({u["userId"] for u in admin.request(CUSTOMERS + "?customerKind=direct")["rows"]} >= {"david"},
            "Direct customer missing")
    status, body, _ = gate.request("localhost", "GET", CUSTOMERS + "/export?snapshot=" + snap, key)
    require(status == 200 and body.startswith(b"\xef\xbb\xbf"), "Invalid customer export")
    exported = list(csv.DictReader(io.StringIO(body.decode("utf-8-sig"))))
    require(len(exported) == 2 and {r["客户 ID"] for r in exported} == {"alice", "eric"}
            and not any("代理商" in c or "渠道" in c or "Key" in c or "倍率" in c for c in exported[0]),
            "Export escaped the verified roster")
    alice = next(r for r in exported if r["客户 ID"] == "alice")
    require(Decimal(alice["消费计价合计积分"]) == Decimal(alice["对话消费计价积分"]) == amount
            and Decimal(alice["实扣合计积分"]) == Decimal(alice["对话实扣积分"]) == debit
            and alice["视频任务"] == "0" and not alice["视频生成 Token"], "Export altered the service split")
    all_customers = admin.request(CUSTOMERS)
    status, body_admin, _ = gate.request("localhost", "GET", CUSTOMERS + "/export?snapshot=" +
                                          all_customers["snapshot"], admin_key)
    require(status == 200, "Administrator export denied")
    by_user = {r["客户 ID"]: r for r in csv.DictReader(io.StringIO(body_admin.decode("utf-8-sig")))}
    require(by_user["david"]["归属类型"] == "直营" and by_user["charlie"]["代理商 ID"] == "agentb"
            and by_user["alice"]["代理商名称"] == "华东团队", "CSV account ownership differs")
    view = ui.login(key)
    observed = []
    view.on("request", lambda req: observed.append(urlsplit(req.url).path))
    view.goto(ui.url + "/llm/providers?tab=hosts")
    view.locator(".overview-figures").wait_for()
    require(urlsplit(view.url).path == "/llm/customers", "Forbidden deep link")
    labels = view.locator(".gateway-side nav a").all_inner_texts()
    require([s.strip() for s in labels] == ["客户概览", "客户列表", "消费明细"], "Unexpected agency navigation")
    view.get_by_role("link", name="客户列表").click()
    view.locator(".customers table").get_by_text("Eric", exact=True).wait_for()
    with view.expect_download() as pending:
        click(view, "导出客户汇总")
    require(pending.value.path().read_bytes() == body, "Browser CSV and ledger differ")
    view.get_by_role("link", name="消费明细").click()
    view.get_by_text("选择一位客户",exact=False).wait_for()
    view.locator(".customers tbody tr").filter(has_text="alice").get_by_text("明细", exact=True).click()
    view.get_by_text("逐次消费 · 最新已入库", exact=True).wait_for()
    require(view.locator(".customers tbody tr").count() == len(expected), "Missing historical customer calls")
    view.locator(".customers tbody tr").first.locator("button").first.click()
    click(view,"核对本次累计")
    view.get_by_text("逐次消费 · 核对本次累计",exact=True).wait_for()
    require(view.locator(".customers tbody tr").count()==len(expected), "Reconciled customer count changed")
    require(all(path in ("/api/v1/me", "/api/v1/auth/providers", "/api/v1/auth/session",
                             "/api/v1/projects/chat/enrollments/availability") or path.startswith(CUSTOMERS)
                for path in observed if path.startswith("/api/v1/")), "Agent loaded a privileged API")
    admin.request("/api/v1/users/agenta/enabled", {"enabled": False})
    agent.request(CUSTOMERS, expected=401)
    admin.request(BASE + "/members", dict(userId="deny1", displayName="Denied", agentId="agenta"), expected=409)
    require(not any(u["userId"] == "deny1" for u in admin.request("/api/v1/users")), "Partial enrollment")
    view.reload()
    view.wait_for_url(lambda u: urlsplit(u).path == "/llm/login")
    require(not view.locator(".customers").count(), "Previous identity retained after revocation")
    view.close()
    restored = admin.request("/api/v1/users/agenta/access-key", {})["accessKey"]
    witness.add_credentials({"newAgentLogin": restored})
    agent.request(CUSTOMERS, expected=401)
    renewed = ManagementClient(gate, restored).request(CUSTOMERS + "/statistics")
    require(renewed["totals"] == stats["totals"], "Reactivation changed historical consumption")
    print("PASS Agent workspace, cross-agency denials, membership, CSV, disabled login and fixed consumption", flush=True)
    return restored
