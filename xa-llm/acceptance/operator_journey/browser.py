"""Drive only the packaged, visible Console and workspace."""

import base64
import hashlib
import json
import re
import subprocess
from urllib.parse import urlsplit

from playwright.sync_api import expect, sync_playwright

from archives import require
from .lab import ENDPOINT, FLASH, PRO


def button(page, name):
    return page.get_by_role("button", name=name, exact=isinstance(name, str))


def click(page, name):
    button(page, name).click()


def create_agent(page):
    page.get_by_role("link", name="代理商管理").click()
    click(page, "创建代理商")
    page.get_by_label("代理商 ID", exact=True).fill("agenta")
    page.get_by_label("代理商名称", exact=True).fill("East")
    click(page, "创建并签发密钥")
    click(page, "显示密钥")
    key = page.locator(".editor code").inner_text()
    click(page, "已保存密钥")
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

    def authorize(self, p):
        p.get_by_text("已启用", exact=True).first.wait_for()
        click(p, "切换应用")
        p.get_by_role("menuitem", name="XA Mass").click()
        p.get_by_text("用户管理", exact=True).first.click()
        click(p, "新增用户")
        p.get_by_label("userId", exact=True).fill("manager")
        p.get_by_label("用户名称").fill("Manager")
        p.locator(".el-select__wrapper").filter(has=p.get_by_role("combobox", name="用户角色")).click()
        p.get_by_role("option", name=re.compile("llm-admin")).click()
        click(p, "保存用户")
        click(p, "签发访问密钥 manager")
        manager = p.get_by_label("新访问密钥").input_value()
        click(p, "我已保存，关闭")
        m = self.login(manager)
        m.get_by_text("成员管理", exact=True).first.click()
        m.get_by_placeholder("alice01", exact=True).fill("alice")
        m.get_by_placeholder("Alice", exact=True).fill("Alice")
        click(m, "创建成员")
        click(m, "显示密钥")
        alice = m.locator(".delivery code").filter(has_text=re.compile("^xak_")).inner_text()
        m.close()
        self.page = p
        click(p, "切换应用")
        p.get_by_role("menuitem", name="XA LLM").click()
        user, token = self.grant_and_issue(p, alice, "Subscription")
        return user, manager, alice, token

    def grant_and_issue(self, p, alice, channel, *, model=FLASH):
        p.get_by_role("link", name="用户与授权", exact=True).click()
        click(p, "创建分组")
        p.get_by_placeholder("例如 开发团队").fill("Developer")
        p.get_by_role("checkbox", name=re.compile(re.escape(channel))).check()
        click(p, "核对变更")
        click(p, "确认创建分组")
        p.get_by_role("link", name="成员分组").click()
        click(p.get_by_role("group", name="选择成员"), re.compile("Alice"))
        p.get_by_label("Developer", exact=True).check()
        click(p, "核对变更")
        click(p, "确认保存")
        p.get_by_text("当前 · Developer", exact=True).wait_for()
        user = self.login(alice)
        nav = user.locator('nav[aria-label="XA LLM 导航"]')
        expect(nav).to_be_visible()
        for label in ("模型服务", "用户与授权", "成员管理", "调用追踪"):
            expect(nav.get_by_text(label, exact=True)).to_have_count(0)
        card = user.locator(".model-card").filter(has_text=model)
        click(card, "立即试用")
        user.get_by_placeholder("例如 My Coding Key").fill("Alice Coding")
        click(user, "签发并显示一次")
        click(user, "显示")
        token = user.locator(".one-time code").inner_text()
        click(user, "我已保存，继续试用")
        expect(user.get_by_label("消息", exact=True)).to_be_enabled()
        expect(user.get_by_label("使用个人 Key").locator("option:checked")).to_contain_text("Alice Coding")
        expect(user.get_by_role("link", name="查看本次调用")).to_have_count(0)
        return user, token

    def reopen(self, user, key_id, model):
        # A new login has no conversation. Select the existing key explicitly
        # on the catalog, then require the new turn to keep both selections.
        user.get_by_label("模型授权范围").select_option(value=key_id)
        click(user.locator(".model-card").filter(has_text=model), "立即试用")
        expect(user.get_by_label("使用个人 Key")).to_have_value(key_id)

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
            if urlsplit(evt["response"]["url"]).path != "/api/v1/llm/playground/messages":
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
            lambda r: r.request.method == "POST" and urlsplit(r.url).path == "/api/v1/llm/playground/messages"
        ) as pending:
            click(user, "发送")
        response = pending.value
        require(response.ok and response.url == self.url + "/api/v1/llm/playground/messages"
                and not response.request.redirected_from, "Playground origin or response")
        mid = response.headers["x-xa-message-id"]
        user.get_by_text(re.compile(re.escape(answer))).first.wait_for()
        user.get_by_role("link", name="查看本次调用").wait_for()
        cdp.detach()
        data = b"".join(parts).decode()
        user.get_by_role("link", name="查看本次调用").click()
        expect(user.locator(".usage-detail")).to_contain_text(mid)
        return mid, data
