"""One browser journey through the source or extracted Preview's direct HTTP entry."""

import argparse
from contextlib import ExitStack
import json
import os
from pathlib import Path
import sys
import tempfile
import time
import traceback
import uuid

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "xa-llm/acceptance"))
from archives import require
from operator_journey.browser import Workspace, click, create_agent

API = "/api/v1/llm"


def exercise(run, launcher, report):
    admin = launcher.DEVELOPMENT_ADMIN_KEY
    with ExitStack() as stack:
        ui = Workspace(stack, run.supplier.gateway, preview_origin=run.url)
        from preview_supplier import INFERENCE, SUPPLIER

        report["stage"] = "supplier-login"
        # Use the real launcher's existing supplier in its own tab. Neither a demo
        # identity shortcut nor access to the XA LLM management catalog is needed.
        provider = ui.browser.new_context()
        try:
            supply = provider.new_page()
            supply.set_default_timeout(15000)
            key = (run.supplier.state / (SUPPLIER + ".key")).read_text().strip()
            routes = []
            supply.on("request", lambda req: routes.append(req.url))
            supply.goto(run.url + "/llm/login")
            supply.get_by_label("Access Key", exact=True).fill(key)
            click(supply, "登录")
            supply.wait_for_url(run.url + "/?view=supply")
            with supply.expect_response(run.url + "/api/v1/me/worker-groups/" + INFERENCE) as result:
                click(supply, "查看我的 Worker")
            require(result.value.ok and set(result.value.json()) == set(run.chat_workers.values())
                    and run.chat_workers, "Supplier could not observe its own Workers")
            require(not any(key in url or url.startswith(run.url + API + "/") for url in routes),
                    "Supplier login exposed a credential or requested business data")
            report["supplierLogin"] = True
        finally:
            provider.close()

        report["stage"] = "console"
        page = ui.login(admin, console=True)
        require(page.url.startswith(run.url + "/llm/"), "Console origin changed")

        def request(path, key=admin, body=None, expected=200, base=API, method=None):
            response = page.request.fetch(run.url + base + path, method=method or ("GET" if body is None else "POST"),
                                          headers={"Authorization": "Bearer " + key}, data=body, max_redirects=0)
            if response.status != expected:
                report.update(expected=expected, observed=response.status)
            require(response.status == expected, f"Unexpected management status {response.status}")
            return response.json() if expected in (200, 201) else None

        report["stage"] = "resources"
        with page.expect_response(run.url + API + "/supply/definitions") as definitions:
            page.get_by_role("link", name="模型服务", exact=True).click()
        require(definitions.value.ok, "Definitions failed")
        page.get_by_text("使用文件部署。", exact=False).wait_for()
        before = len(ui.writes)
        hosts_url = run.url + API + "/supply/hosts"
        accessed_hosts = False

        def observe_hosts(req):
            nonlocal accessed_hosts
            if req.url == hosts_url:
                accessed_hosts = True

        page.on("request", observe_hosts)
        require(not page.get_by_role("button", name="添加账号", exact=True).count(),
                "Online credentials offered in file mode")
        click(page, "连接独立 Host")
        click(page, "下一步")
        page.get_by_placeholder("https://workers.example.com").wait_for()
        require(not page.locator('.draft input[type="password"]').count(), "Remote credential requested")
        click(page, "取消")
        page.wait_for_url(run.url + "/llm/providers?tab=services")
        page.remove_listener("request", observe_hosts)
        require(not accessed_hosts and len(ui.writes) == before, "File editor accessed remote management")
        with page.expect_response(hosts_url) as hosts:
            page.get_by_role("link", name="远程 Host", exact=True).click()
        require(hosts.value.ok, "Host management failed")
        host = page.locator('section.host[aria-label="preview-chat"] button.expand-host')
        if host.get_attribute("aria-expanded") == "false":
            host.click()
        page.get_by_role("link", name="preview-chat-alpha").first.wait_for()
        report["stage"] = "member"
        agent = create_agent(page)
        page.get_by_role("link", name="开通客户").click()
        page.get_by_placeholder("alice01", exact=True).fill("alice")
        page.get_by_placeholder("Alice", exact=True).fill("Alice")
        click(page, "创建成员")
        click(page, "显示密钥")
        login = page.locator(".delivery code").filter(has_text="xak_").inner_text()
        page.goto(run.url + "/llm/keys")
        page.get_by_text("我的消费 Key", exact=True).wait_for()
        report["stage"] = "grant"
        member, token = ui.grant_and_issue(page, login, "preview-fixture", model="preview-chat")
        request("/supply/definitions", login, expected=403)
        require(request("/v1/models", token)["data"][0]["id"] == "preview-chat", "Personal discovery")
        report["stage"] = "playground"
        mid, data = ui.order(member, "请记住蓝色", model="preview-chat", answer="好的，我记住了蓝色")
        require("message_stop" in data and "蓝色" in data, "Incomplete browser delivery")
        for suffix in ("/members", "/consumption/groups", "/keys", "/playground/messages"):
            require(API + suffix in ui.writes, "Missing browser operation " + suffix)
        report["stage"] = "receipt"
        def recorded():
            return any(row["call"]["messageId"] == mid and row["call"]["receiptVerified"]
                       and row["call"]["workerId"] in run.chat_workers.values()
                       and row["call"]["outcome"] == "completed" for row in request("/usage/history?scope=global")["rows"])
        run.wait_for(recorded, 15, "Persisted Worker receipt")
        saved = run.proof_database.sql("SELECT message_id FROM llm.usage_calls WHERE user_id='alice' "
                                       "AND verified AND terminal AND outcome='completed'")
        require(saved.splitlines() == [mid], "Usage ledger")
        require(len(request("/customers/history?user=alice", agent)["rows"]) == 1, "Customer projection")
        report["stage"] = "project-isolation"
        # Same role ID, disjoint resources. Exercise both the real portal and the
        # operation checks, including reads without a Project path parameter.
        def assigned(uid, project):
            request("/users", body=dict(userId=uid, displayName=uid, role="admin",
                                         projectIds=[project], allProjects=False), base="/api/v1")
            key = request("/users/"+uid+"/access-key", body={}, base="/api/v1")["accessKey"]
            me = request("/me", key, base="/api/v1")
            rights = set(me["role"]["permissions"])
            require(me["role"]["projectScope"] == "assigned" and me["projectIds"] == [project]
                    and {"projects.manage", "projects.observe"} <= rights and not rights.intersection(
                        {"runtime.view", "platform.manage", "platform.use", "users.manage", "workers.provide"}),
                    "Project scope leaked global authority")
            projects = request("/projects", key, base="/api/v1")
            require([p["projectId"] for p in projects] == [project], "Cross-Project list")
            request("/users", key, expected=403, base="/api/v1")
            request("/users/alice/access-key", key, body={}, expected=403, base="/api/v1")
            request("/runtime-view/worker-groups/bindings", key, expected=403, base="/api/v1")
            return key

        local = assigned("scopea", "chat")
        other_app = assigned("scopeb", "messages")
        for path in ("/consumption/groups", "/agents", "/supply/hosts", "/usage/history?scope=global",
                     "/customers?limit=50", "/customers/statistics", "/customers/history?user=alice"):
            request(path, local)
            request(path, other_app, expected=403)
        request("/customers/export?period=month", other_app, expected=403)
        request("/consumption/groups/review", other_app, body={"userId": "alice", "groupId": ""}, expected=403)
        for key, forbidden in ((local, "messages"), (other_app, "chat")):
            for suffix in ("", "/tasks", "/worker-groups", "/tasks/unknown"):
                request("/projects/"+forbidden+suffix, key, base="/api/v1", expected=403)
            request("/projects/"+forbidden+"/tasks:stats", key, base="/api/v1", body=["test"], expected=403)
        request("/messages/catalog", local, expected=403, base="/api/v1")
        request("/messages/catalog", other_app, base="/api/v1")
        request("/worker-groups/chat-workers/workers/example:pause-scheduling", "xak_dev_1001",
                body={}, expected=403, base="/api/v1")
        request("/worker-groups/chat-workers/workers/example/platform-properties", "xak_dev_1001",
                method="PATCH", body={}, expected=403, base="/api/v1")
        request("/users/scopea", body=dict(displayName="scopea", role="admin", projectIds=[]),
                base="/api/v1", method="PUT")
        request("/agents", local, expected=403)
        require(not request("/projects", local, base="/api/v1"), "Empty grant is global")
        report["projectIsolation"] = True
        report["stage"] = "customer-isolation"
        request("/users", body=dict(userId="agentb", displayName="Other", role="agent", projectIds=["chat"]), base="/api/v1")
        other = request("/users/agentb/access-key", body={}, base="/api/v1")
        request("/customers/history?user=alice", other["accessKey"], expected=404)
        customers = ui.login(agent)
        customers.get_by_role("link", name="客户列表").click()
        customers.locator(".customers table").get_by_text("Alice", exact=True).wait_for()
        customers.close()
        report["stage"] = "cooldown"
        target = dict(hostKey="preview-chat", providerId="preview-chat-alpha", builtIn=False)
        for until in (int(time.time() * 1000) + 60000, None):
            state = request("/supply/cooldowns/observe", body=target)
            receipt = request("/supply/cooldowns", body=dict(target, selection=state["selection"], cooldownUntil=until))
            require(receipt["complete"] and receipt["applied"] == 1, "Cooldown mutation")
            require(request("/supply/cooldowns/observe", body=target)["cooling"] == int(bool(until)), "Cooldown read")
        report["stage"] = "restart"
        first = run.processes["server"]
        launcher.stop_process(first)
        run.launch("restarted", first.args, run.server_process_environment())
        del run.processes["server"]
        run.wait_for(lambda: launcher.http(run.url, "/actuator/health/readiness")["status"] == "UP", 90, "Restart")
        run.wait_for(lambda: run.network_connected(list(run.chat_workers.values())), 60, "Original Worker identities")
        require(recorded() and request("/consumption", login)["enabled"], "History or grants lost")
        require(run.supplier.api("/llm/v1/models", key=token)["data"][0]["id"] == "preview-chat", "HTTPS discovery")
        report["stage"] = "revoke"
        key, = request("/keys", login)
        revoke = "/keys/" + key["keyId"] + "/revoke"
        revision = dict(revision=key["revision"])
        refused = page.request.post(run.url + API + revoke, data=revision, max_redirects=0,
                                    headers={"Authorization": "Bearer " + login, "Origin": "https://other.invalid"})
        require(refused.status == 403 and refused.json()["code"] == 18023, "Cross-site revocation")
        require(request("/keys", login) == [key], "Refused write changed key state")
        request(revoke, login, revision, 204)
        request("/v1/models", token, expected=401)
        require(not run.supplier.api("/llm/keys", key=login), "Revocation not visible on HTTPS")
        require(ui.same_origin and run.url.startswith("http://127.0.0.1:"), "Browser API origin changed")
        report.update(httpBrowser=True, httpsGateway=True, restartPreserved=True,
                      verifiedCalls=1, customerIsolation=True, crossSiteWriteDenied=True)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", type=Path, required=True)
    parser.add_argument("--port", type=int, default=18660)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    root = args.root.resolve()
    sys.path.insert(0, str(root))
    import run_preview
    require(run_preview.PRODUCT == root, "Wrong Preview launcher")
    launcher = run_preview.local_runtime
    report = dict(passed=False, stage="startup")
    try:
        with tempfile.TemporaryDirectory(prefix="xa-preview-access-") as work:
            settings = run_preview.resolve(run_preview.parse_local_arguments([
                "--work-dir", work, "--server-port", str(args.port),
                "--adapter-port", str(args.port+3), "--redis-url", os.environ["XA_MASS_REDIS_URL"],
                "--redis-scope", "test_products_" + uuid.uuid4().hex, "--java-count", "demo-sim=1",
                "--java-count", "app-a-sim=1", "--java-count", "app-b-sim=1"], preview=True), product=root)
            settings["temporary_scope"] = True
            run = run_preview.LocalRun(settings)
            run.preflight()
            with run:
                exercise(run, launcher, report)
                report["stage"] = "cleanup"
        report.update(passed=True, stage="complete")
    except Exception as error:
        # A browser failure can contain issued secrets, request bodies or DOM fragments.
        report.update(failure=type(error).__name__, frames=[f"{Path(f.filename).name}:{f.lineno}"
                      for f in traceback.extract_tb(error.__traceback__) if "site-packages" not in f.filename][-5:])
        raise SystemExit("Preview failed at " + report["stage"]) from None
    finally:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(report, indent=2) + "\n")


if __name__ == "__main__":
    main()
