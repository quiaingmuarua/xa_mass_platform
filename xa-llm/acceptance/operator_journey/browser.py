"""Drive only the packaged, visible Console and workspace."""

import base64
import hashlib
import json
import re
import subprocess
from urllib.parse import parse_qs, urlsplit

from playwright.sync_api import expect, sync_playwright

from archives import require
from .client import BASE
from .lab import ENDPOINT, FLASH, PRO


def button(page, name):
    return page.get_by_role("button", name=name, exact=isinstance(name, str))


def click(page, name):
    button(page, name).click()


def create_agent(page, uid="agenta"):
    """Platform accounts come from Console. Set the exact Project before issuing the key."""
    if urlsplit(page.url).path != "/llm/agents":
        page.get_by_role("link", name="代理商管理").click()
    page.get_by_role("link", name="管理平台账号").click()
    click(page, "新增用户")
    page.get_by_label("userId", exact=True).fill(uid)
    page.get_by_label("用户名称", exact=True).fill("华东团队" if uid == "agenta" else "代理开户")
    page.get_by_role("combobox", name="用户角色", exact=True).press("ArrowDown")
    page.get_by_role("option", name=re.compile("代理商 · agent$")).click()
    page.get_by_role("combobox", name="支持的 Project", exact=True).press("ArrowDown")
    page.get_by_role("option", name="chat", exact=True).click()
    page.keyboard.press("Escape")
    click(page, "保存用户")
    click(page, "签发访问密钥 " + uid)
    click(page.get_by_role("dialog", name="启用并签发平台密钥"), "启用并签发")
    key = page.get_by_label("新访问密钥").input_value()
    click(page, "我已保存，关闭")
    click(page, "切换应用")
    page.get_by_role("menuitem", name="XA LLM").click()
    page.get_by_role("link", name="代理商管理").click()
    page.locator(".agency tbody tr").filter(has_text=uid).first.wait_for()
    return key


class Workspace:
    def __init__(self, stack, gate, *, preview_origin=None):
        self.url = preview_origin or gate.admin_url
        self.same_origin = True
        self.writes = []
        self.page = None
        pub = subprocess.check_output(
            ["openssl", "pkey", "-in", str(gate.directory / "server.key"), "-pubout", "-outform", "DER"]
        )
        pin = base64.b64encode(hashlib.sha256(pub).digest()).decode()
        pw = stack.enter_context(sync_playwright())
        self.browser = pw.chromium.launch(
            args=["--ignore-certificate-errors-spki-list=" + pin, "--no-proxy-server"]
        )
        stack.callback(self.browser.close)

    def observe_request(self, request):
        path = urlsplit(request.url).path
        if not path.startswith("/api/v1/"):
            return
        if not request.url.startswith(self.url + "/api/v1/") or request.redirected_from:
            self.same_origin = False
        if (
            request.method in {"POST", "PUT", "DELETE"}
            and not path.endswith(
                ("/review", "/observe", ":preview", ":network-observe", ":scheduling-observe")
            )
        ):
            self.writes.append(path)

    def diagnostic(self, report):
        # A failure can leave a one-time key, credential dialog or prompt visible.
        # Save just the static navigation, with overlays and editors masked.
        p = self.page
        if p is None or p.is_closed():
            return
        path = urlsplit(p.url).path
        if path in (
            "/",
            "/llm/",
            "/llm/providers",
            "/llm/members",
            "/llm/keys",
            "/llm/guide",
            "/llm/playground",
            "/llm/usage",
            "/llm/login",
        ):
            report.data["page"] = path
        nav = p.locator('nav[aria-label="XA LLM 导航"],.application-switch').first
        if nav.is_visible():
            nav.screenshot(
                path=report.out / "screenshots" / "last-navigation.png",
                mask=[p.locator('input,textarea,code,dialog,[role="dialog"],.one-time,.delivery')],
                timeout=1800,
            )

    def login(self, key, console=False):
        p = self.browser.new_context(viewport={"width": 1536, "height": 960}, locale="zh-CN").new_page()
        self.page = p
        p.set_default_timeout(15000)
        p.on("request", self.observe_request)
        p.goto(self.url + ("/" if console else "/llm/login"))
        if console:
            p.get_by_label("访问密钥", exact=True).fill(key)
            click(p, "进入控制台")
            p.get_by_text("用户管理", exact=True).first.click()
            button(p, "新增用户").wait_for()
            click(p, "角色管理")
            click(p, "用户管理")
            click(p, "切换应用")
            p.get_by_role("menuitem", name="XA LLM").click()
        else:
            p.get_by_placeholder("xak_…").fill(key)
            click(p, "登录")
        p.wait_for_url(lambda u: "/llm/" in u and "/login" not in u)
        return p

    def supply(self, p, sim):
        p.get_by_role("link", name="模型服务", exact=True).click()
        click(p, re.compile("自定义服务"))
        # Register both models as part of the first service. Never put an origin key in JSON.
        click(p, "粘贴 JSON")
        p.get_by_label("渠道 JSON").fill(json.dumps({
            "name": "Subscription", "endpoint": ENDPOINT, "modelProvider": "fiction",
            "modelMapping": {FLASH: "fake-flash", PRO: "fake-pro"},
        }))
        click(p, "填入表单")
        click(p, "保存渠道")
        expect(p.locator("#supply-edit")).to_contain_text(ENDPOINT)
        expect(p.locator("#upstream-key")).to_have_count(0)
        p.locator("#supply-edit .choice input[required]").check()
        click(p, "确认并继续")
        p.locator("#upstream-key").fill("sk-fake-pro-b")
        for model in (FLASH, PRO):
            expect(p.locator(f'#supply-edit input[value="{model}"]')).to_be_checked()
        p.get_by_label("并发容量").fill("4")
        p.locator("#supply-edit .choice input[required]").check()
        click(p, "保存账号")
        click(p, "验证上游（可选，可能计费）")
        require(not sim.control()["recent"], "Implicit verification")
        p.get_by_label("验证模型").select_option(FLASH)
        click(p, "确认验证一次")
        p.get_by_text("上游验证成功").wait_for()
        click(p, "完成")
        click(p, "启用实例")
        p.locator("#supply-edit .choice input[required]").check()
        click(p, "启用并参与调度")
        click(p, "完成")
        p.get_by_role("link", name="内置供给", exact=True).click()

    def second_account(self, p):
        """Reuse the installed route in the actual browser while the first account serves a stream."""
        self.page = p
        p.get_by_role("link", name="模型服务", exact=True).click()
        click(p.get_by_role("article", name="Subscription", exact=True), "添加账号")
        form = p.locator("#supply-edit")
        expect(form).to_contain_text(ENDPOINT)
        expect(form.locator("#upstream-key")).to_have_value("")
        for model in (FLASH, PRO):
            expect(form.locator(f'input[value="{model}"]')).to_be_checked()
        form.locator("details.advanced summary").click()
        form.get_by_label("账号 ID", exact=True).fill("pro-a")
        form.get_by_label("并发容量", exact=True).fill("8")
        form.locator("#upstream-key").fill("sk-fake-pro-a")
        form.locator(".choice input[required]").check()
        click(p, "保存账号")
        click(p, "启用实例")
        form.locator(".choice input[required]").check()
        click(p, "启用并参与调度")
        expect(p.get_by_text("账号已启用", exact=True)).to_be_visible()
        click(p, "完成")

    def authorize(self, p):
        p.get_by_text("已启用", exact=True).first.wait_for()
        click(p, "切换应用")
        p.get_by_role("menuitem", name="XA Mass").click()
        p.get_by_text("用户管理", exact=True).first.click()
        click(p,"角色管理")
        p.get_by_role("button", name="常用角色", pressed=True).wait_for()
        click(p, "高级角色")
        click(p,"新增角色")
        p.get_by_placeholder("例如 AI 团队负责人").fill("受限开户")
        p.get_by_placeholder("例如 ai-team-lead").fill("member-issuer")
        p.get_by_role("checkbox", name=re.compile("开通普通成员")).check()
        click(p,"创建角色")
        p.get_by_text("已创建「受限开户」",exact=False).wait_for()
        click(p,"用户管理")
        click(p, "新增用户")
        p.get_by_label("userId", exact=True).fill("manager")
        p.get_by_label("用户名称").fill("Manager")
        p.get_by_role("combobox", name="用户角色", exact=True).press("ArrowDown")
        p.get_by_role("option", name=re.compile("member-issuer")).click()
        click(p, "保存用户")
        click(p, "签发访问密钥 manager")
        click(p.get_by_role("dialog", name="启用并签发平台密钥"), "启用并签发")
        manager = p.get_by_label("新访问密钥").input_value()
        click(p, "我已保存，关闭")
        click(p, "切换应用")
        p.get_by_role("menuitem", name="XA LLM").click()
        personal = self.self_service(p)
        sponsor = create_agent(p, "agentx")
        row = p.locator(".agency tbody tr").filter(has_text="agentx")
        click(row, "可发放方案")
        p.get_by_role("checkbox", name="Developer").check()
        click(p, "保存可发放方案")
        p.get_by_text("已更新", exact=False).first.wait_for()
        alice = self.activate(sponsor, "alice", "Alice", "Developer")
        user, token = self.issue(alice, FLASH)
        return user, manager, alice, token, sponsor, personal

    def self_service(self, p):
        p.get_by_role("link", name="个人 API Key", exact=True).click()
        click(p, "创建新的用户组")
        p.get_by_placeholder("例如 开发团队").fill("Developer")
        p.get_by_role("checkbox", name=re.compile("Subscription")).check()
        click(p, "核对变更")
        click(p, "保存并核对本人授权")
        expect(p.get_by_label("Developer", exact=True)).to_be_checked()
        click(p, "核对变更")
        dialog = p.get_by_role("dialog", name="确认本人授权")
        expect(dialog).to_contain_text("未分配")
        expect(dialog).to_contain_text("Developer")
        click(dialog, "取消")
        p.get_by_role("link", name="个人 API Key", exact=True).click()
        expect(p.locator(".enroll")).to_contain_text("尚未加入用户组")
        click(p, "选择分组并继续创建 Key")
        p.get_by_label("Developer", exact=True).check()
        click(p, "核对变更")
        expect(dialog).to_contain_text("未分配")
        click(dialog, "确认授权并继续")
        expect(p.get_by_placeholder("例如 My Coding Key")).to_have_value("个人开发")
        click(p, "签发并显示一次")
        click(p, "显示")
        token = p.locator(".one-time code").inner_text()
        click(p, "我已保存")
        return token

    def extend(self, p, model, key):
        self.page = p
        p.get_by_role("link", name="模型广场", exact=True).click()
        click(p.locator(".model-card").filter(has_text=model), "开始对话")
        expect(p.get_by_label("复用或新建个人 Key")).to_have_value(key)
        expect(p.locator("#key-assignment")).to_contain_text("Subscription")
        click(p, "确认扩展并继续")
        expect(p.get_by_label("使用个人 Key")).to_have_value(key)
        expect(p.locator(".one-time")).to_have_count(0)

    def check_delivery(self, p, model, channel, key, mid):
        self.page = p
        p.get_by_role("link", name="模型广场", exact=True).click()
        p.locator(".model-card").filter(has_text=model).get_by_role("link", name="配置客户端").click()
        with p.expect_response(lambda r: urlsplit(r.url).path.endswith("/usage/history")) as response:
            click(p, "核对最近调用")
        r = response.value
        filters = parse_qs(urlsplit(r.url).query)
        require(all(filters.get(k) == [v] for k, v in dict(scope="me", model=model, entrypoint="native",
                key=key, requestedChannel=channel, period="15m").items()), "Unexpected delivery filters")
        row, = r.json()["rows"]
        require(row["call"]["messageId"] == mid, "Guide selected a different call")
        delivery = p.get_by_role("region", name="核对平台交付")
        expect(delivery).to_contain_text("已确认平台交付")
        expect(delivery.locator("article a")).to_have_attribute("href", re.compile("callId=" + re.escape(row["callId"])))

    def activate(self, agent, uid, name, group):
        member = self.browser.new_context(viewport={"width": 1280, "height": 900}, locale="zh-CN").new_page()
        member.on("request", self.observe_request)
        member.set_default_timeout(15000)
        self.page = member
        member.goto(self.url + "/llm/login")
        click(member, "申请开通模型服务")
        member.get_by_label("用户 ID").fill(uid)
        member.get_by_label("显示名称").fill(name)
        click(member, "获取申请编号")
        code = member.locator(".enrollment .number").inner_text()
        dealer = self.login(agent)
        click(dealer, "开通客户")
        dealer.get_by_label("申请编号").fill(code)
        dealer.get_by_label("服务方案").select_option(index=1 if not group else 2)
        require((group or "暂不分组") in dealer.locator(".approve option:checked").inner_text(), "Wrong grant displayed")
        with dealer.expect_response(lambda r: r.url.endswith("/enrollments/confirm")) as response:
            click(dealer, "确认开通")
        require(response.value.status == 204 and not any("xak_" in v for v in response.value.headers.values()), "Agent received an unexpected credential")
        dealer.close()
        self.page = member
        click(member, "查询申请状态")
        member.get_by_text("请核对代理商和授权").wait_for()
        require((group or "暂不分组") in member.locator(".enrollment").inner_text(), "Mismatched approved grant")
        click(member, "确认并领取登录 Key")
        click(member, "显示登录 Key")
        login = member.locator(".enrollment code").inner_text()
        member.close()
        return login

    def create_group(self, p, channel):
        p.get_by_role("link", name="用户与授权", exact=True).click()
        click(p, "创建分组")
        p.get_by_placeholder("例如 开发团队").fill("Developer")
        p.get_by_role("checkbox", name=re.compile(re.escape(channel))).check()
        click(p, "核对变更")
        click(p, "确认创建分组")
        p.get_by_text("Developer", exact=True).first.wait_for()

    def grant_and_issue(self, p, alice, channel, *, model=FLASH):
        self.create_group(p, channel)
        p.get_by_role("link", name="成员分组").click()
        click(p.get_by_role("group", name="选择成员"), re.compile("Alice"))
        p.get_by_label("Developer", exact=True).check()
        click(p, "核对变更")
        click(p, "确认保存")
        p.get_by_text("当前 · Developer", exact=True).wait_for()
        return self.issue(alice, model)

    def issue_from_guide(self, login, model):
        user = self.login(login)
        writes = len(self.writes)
        user.locator(".model-card").filter(has_text=model).get_by_role("link", name="配置客户端").click()
        expect(user.get_by_role("button", name="Claude Code", exact=True)).to_have_attribute("aria-pressed", "true")
        click(user, f"为 {model} 创建 Key")
        user.get_by_placeholder("例如 My Coding Key").fill("Bob")
        click(user, "签发并显示一次")
        click(user, "显示")
        token = user.locator(".one-time code").inner_text()
        click(user, "带入 Playground 验证")
        expect(user.get_by_label("消息", exact=True)).to_be_enabled()
        require([p for p in self.writes[writes:] if p.startswith(BASE + "/keys") or p.startswith(BASE + "/v1/")]
                == [BASE + "/keys"], "Unexpected credential write or implicit inference")
        return user, token

    def issue(self, alice, model):
        user = self.login(alice)
        nav = user.locator('nav[aria-label="XA LLM 导航"]')
        expect(nav).to_be_visible()
        for label in ("模型服务", "用户与授权", "成员管理", "调用追踪"):
            expect(nav.get_by_text(label, exact=True)).to_have_count(0)
        card = user.locator(".model-card").filter(has_text=model)
        click(card, "开始对话")
        user.get_by_placeholder("例如 My Coding Key").fill("Alice Coding")
        click(user, "签发并显示一次")
        click(user, "显示")
        token = user.locator(".one-time code").inner_text()
        click(user, "我已保存，开始对话")
        expect(user.get_by_label("消息", exact=True)).to_be_enabled()
        expect(user.get_by_label("使用个人 Key").locator("option:checked")).to_contain_text("Alice Coding")
        expect(user.get_by_role("link", name="查看本次调用")).to_have_count(0)
        return user, token

    def reopen(self, user, key_id, model, personal):
        # A new login has no conversation. Select the existing key explicitly
        # on the catalog, then require the new turn to keep both selections.
        user.get_by_label("模型授权范围").select_option(value=key_id)
        click(user.locator(".model-card").filter(has_text=model), "开始对话")
        expect(user.get_by_label("使用个人 Key")).to_have_value(key_id)
        user.get_by_label("个人 Key 密钥", exact=True).fill(personal)
        click(user, "本次使用")

    def order(self, user, prompt, *, model=FLASH, answer="模拟回复"):
        # Preserve the destination selected on the model card. Re-selecting it
        # here would conceal a lost target during one-time credential delivery.
        expect(user.locator(".model-picker")).to_contain_text(model)
        user.get_by_label("消息", exact=True).fill(prompt)
        # Chromium does not retain streaming response bodies. Read this one response passively.
        cdp = user.context.new_cdp_session(user)
        cdp.send("Network.enable")
        parts = []

        def observe(evt):
            if evt["response"]["status"] != 200 or urlsplit(evt["response"]["url"]).path != "/api/v1/llm/v1/messages":
                return
            request = evt["requestId"]

            def chunk(item):
                if item["requestId"] == request and item.get("data"):
                    parts.append(base64.b64decode(item["data"]))

            cdp.on("Network.dataReceived", chunk)
            buffered = cdp.send("Network.streamResourceContent", {"requestId": request})
            parts.insert(0, base64.b64decode(buffered["bufferedData"]))

        cdp.on("Network.responseReceived", observe)
        with user.expect_response(
            lambda r: r.request.method == "POST" and urlsplit(r.url).path == "/api/v1/llm/v1/messages"
        ) as pending:
            click(user, "发送")
        response = pending.value
        require(response.ok and response.url == self.url + "/api/v1/llm/v1/messages"
                and not response.request.redirected_from, f"Playground origin or HTTP {response.status}")
        headers = response.request.all_headers()
        require(headers.get("authorization","").startswith("Bearer xllm_") and
                not {"x-api-key", "cookie", "x-xa-login", "x-xa-csrf", "x-xa-consumption-key-id"}.intersection(headers)
                and headers.get("x-xa-expected-key-id") == user.get_by_label("使用个人 Key").input_value()
                and headers.get("x-xa-expected-channel") and headers.get("x-xa-expected-authorization"),
                "Playground credential isolation")
        mid = response.headers["x-xa-message-id"]
        user.get_by_text(re.compile(re.escape(answer))).first.wait_for()
        user.get_by_role("link", name="查看本次调用").wait_for()
        cdp.detach()
        data = b"".join(parts).decode()
        user.get_by_role("link", name="查看本次调用").click()
        expect(user.locator(".usage-detail")).to_contain_text(mid)
        return mid, data
