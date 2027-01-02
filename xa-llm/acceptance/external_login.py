"""OAuth/OIDC fixtures for a disposable Runtime. No production endpoint or trust overrides."""
import base64
import hashlib
import http.server
import json
import secrets
import ssl
import subprocess
import threading
import uuid
from urllib.parse import parse_qs, urlencode, urlsplit

from archives import require


def encoded(data):
    return base64.urlsafe_b64encode(data).decode().rstrip("=")


def compact(data):
    return encoded(json.dumps(data, separators=(",", ":")).encode())


class IdentityFixture:
    """Terminate only the expected HTTPS exchanges on a private CONNECT proxy for this test JVM."""
    def __init__(self, work, stack):
        cert, self.key = work / "issuer.crt", work / "issuer.key"
        self.secret = work / "login-secret"
        self.secret.write_text(secrets.token_urlsafe(32))
        self.secret.chmod(0o600)
        self.codes = {}
        self.subject = 4123
        self.cancel = False
        self.invalid_audience = False
        self.domains = ("github.com", "api.github.com", "oauth2.googleapis.com", "www.googleapis.com")
        subprocess.run(["openssl", "req", "-x509", "-nodes", "-newkey", "rsa:2048", "-days", "2",
                        "-subj", "/CN=fixture", "-addext", "subjectAltName=" + ",".join("DNS:" + h for h in self.domains),
                        "-keyout", self.key, "-out", cert], check=True, capture_output=True)
        modulus = subprocess.check_output(["openssl", "rsa", "-in", self.key, "-modulus", "-noout"])
        self.modulus = encoded(bytes.fromhex(modulus.decode().strip().split("=")[1]))
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.load_cert_chain(cert, self.key)
        fixture = self

        class Endpoint(http.server.BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def respond(self, body):
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                self.wfile.write(json.dumps(body).encode())

            def do_GET(self):
                if self.headers["Host"] == "www.googleapis.com" and self.path == "/oauth2/v3/certs":
                    self.respond({"keys": [dict(kty="RSA", alg="RS256", use="sig", kid="test",
                                                n=fixture.modulus, e="AQAB")]})
                elif (self.headers["Host"] == "api.github.com" and self.path == "/user"
                      and self.headers.get("Authorization") == "Bearer test-access"):
                    self.respond(dict(id=fixture.subject, login="example-account"))
                else:
                    self.send_error(400)

            def do_POST(self):
                import time
                fields = parse_qs(self.rfile.read(int(self.headers["Content-Length"])).decode())
                data = fixture.codes.pop(fields["code"][0], None)
                if not data or fields["client_secret"] != [fixture.secret.read_text()] or (
                        fields["client_id"] != data["client_id"] or fields["grant_type"] != ["authorization_code"]
                        or fields["redirect_uri"] != data["redirect_uri"] or
                        encoded(hashlib.sha256(fields["code_verifier"][0].encode()).digest()) != data["code_challenge"][0]):
                    self.send_error(400)
                elif (self.headers["Host"], self.path) == ("github.com", "/login/oauth/access_token"):
                    self.respond(dict(access_token="test-access", token_type="bearer"))
                elif (self.headers["Host"], self.path) == ("oauth2.googleapis.com", "/token"):
                    now = int(time.time())
                    claims = dict(iss="https://accounts.google.com", nonce=data["nonce"][0],
                                  aud="other" if fixture.invalid_audience else data["client_id"][0],
                                  iat=now, exp=now + 3600, sub=str(fixture.subject), name="Example Account")
                    payload = compact(dict(alg="RS256", kid="test")) + "." + compact(claims)
                    signature = subprocess.check_output(["openssl", "dgst", "-sha256", "-sign", fixture.key],
                                                        input=payload.encode())
                    self.respond(dict(id_token=payload + "." + encoded(signature)))
                else:
                    self.send_error(400)

        class Proxy(http.server.BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_CONNECT(self):
                if self.path not in {h + ":443" for h in fixture.domains}:
                    self.send_error(403)
                    return
                self.send_response(200)
                self.end_headers()
                with context.wrap_socket(self.connection, server_side=True) as tls:
                    Endpoint(tls, self.client_address, self.server)

        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Proxy)
        self.port = server.server_port
        threading.Thread(target=server.serve_forever, daemon=True).start()
        stack.callback(server.server_close)
        stack.callback(server.shutdown)
        self.cert = cert

    def configure(self, flags, settings, trust, origin):
        subprocess.run(["keytool", "-importcert", "-noprompt", "-alias", "issuer", "-file", self.cert,
                        "-keystore", trust, "-storepass", "changeit"], check=True, capture_output=True)
        flags.extend(["-Dhttps.proxyHost=127.0.0.1", f"-Dhttps.proxyPort={self.port}"])
        settings.append("--xa.mass.authentication.public-origin=" + origin)
        for provider in ("github", "google"):
            name = "--xa.mass.authentication." + provider
            settings.extend([name + ".enabled=true", name + ".client-id=local-" + provider,
                             name + ".client-secret-file=" + str(self.secret)])

    def intercept(self, page, origin):
        # Playwright routing disables HTTP caching. Pace repeated cold asset
        # downloads, leaving API, callback and ingress budgets untouched.
        def asset(route):
            import time
            time.sleep(0.055)
            route.continue_()
        page.context.route(origin + "/static/**", asset)

        def redirect(route):
            url = urlsplit(route.request.url)
            name = "github" if url.hostname == "github.com" else "google"
            data = parse_qs(url.query)
            target = origin + "/api/v1/auth/" + name + "/callback"
            require(data["client_id"] == ["local-" + name] and data["redirect_uri"] == [target]
                    and data["code_challenge_method"] == ["S256"], "Unexpected authorization client")
            code = secrets.token_urlsafe(24)
            self.codes[code] = data
            params = {"error": "access_denied"} if self.cancel else {"code": code}
            self.callback = target + "?" + urlencode(dict(params, state=data["state"][0]))
            route.fulfill(status=302, headers={"location": self.callback}, body="")

        page.route("https://github.com/**", redirect)
        page.route("https://accounts.google.com/**", redirect)


def verify_browser(fixture, ui, run, http, alice, model_key, send, funds, request, ready, bob):
    page = ui.login(alice)
    context = page.context
    fixture.intercept(page, run.url)

    def click(label, tab=page):
        tab.get_by_role("button", name=label, exact=True).first.click()

    def fetch(path, headers=None, data=None, method=None, tab=page):
        return tab.evaluate("""async ({path, headers, data, method})=>{
            const r=await fetch('/api/v1'+path,{headers:{'Content-Type':'application/json',...headers},
               method:method??(data?'POST':'GET'),credentials:headers?.Authorization?'omit':'same-origin',body:data?JSON.stringify(data):undefined})
            const text=await r.text()
            return {status:r.status,body:r.headers.get('content-type')?.includes('json')&&text?JSON.parse(text):null}
        }""", dict(path=path, headers=headers, data=data, method=method))

    def credentials(tab=page):
        result = fetch("/auth/session", tab=tab)["body"]
        require(result and result["userId"] == "alice", "Wrong account after OAuth")
        return {"X-XA-Login": result["instance"], "X-XA-CSRF": result["csrf"]}

    def login(name):
        click("使用 " + name + " 登录")
        page.locator(".gateway").wait_for()
        headers = credentials()
        require(fetch("/me", headers)["body"]["userId"] == "alice", "Login did not restore Alice")
        return headers

    def link(name):
        click("登录方式")
        click("绑定 " + name)
        page.get_by_role("dialog", name="登录方式").get_by_text("确认绑定", exact=True).wait_for()
        require(run.postgres.sql("SELECT count(*) FROM platform.external_identities WHERE provider='" +
                                 name.lower() + "'").strip() == "0", "Callback linked without explicit confirmation")
        click("确认绑定")
        page.get_by_role("dialog", name="登录方式").get_by_text(name + " · ", exact=False).first.wait_for()
        run.wait_for(lambda: run.postgres.sql("SELECT count(*) FROM platform.external_identities WHERE provider='"
                     + name.lower() + "' AND user_id='alice'").strip() == "1", 5, "identity confirmation")
        click("关闭")

    # Anonymous Console startup must not pin the first directory read. Simulate
    # a single failed public lookup while the administrator signs in by key.
    admin = context.new_page()
    admin.route(run.url + "/api/v1/auth/providers", lambda route: route.fulfill(status=503, body=""), times=1)
    admin.goto(run.url + "/")
    admin.get_by_label("访问密钥", exact=True).fill(run.management.key)
    click("进入控制台", admin)
    admin.get_by_text("用户管理", exact=True).first.click()
    admin.get_by_text("暂时无法核对外部登录方式", exact=False).first.wait_for()
    clear = admin.get_by_role("button", name="清除访问密钥 alice", exact=True)
    require(not clear.count(), "Unknown login methods exposed credential removal")
    link("GitHub")
    click("退出登录")
    with admin.expect_response(run.url + "/api/v1/users") as refreshed:
        click("刷新用户", admin)
    require(refreshed.value.status == 200, "User refresh did not read the directory")
    clear.click()
    with admin.expect_response(run.url + "/api/v1/users/alice/access-key") as removed:
        click("清除", admin)
    require(removed.value.status == 200 and removed.value.json()["enabled"],
            "Clearing the platform credential disabled the linked account")
    http("/api/v1/me", key=alice, expected=401)
    headers = login("GitHub")
    page.reload()
    page.locator(".gateway").wait_for()
    require(credentials() == headers and "__Host-xa-mass-session" not in page.evaluate("document.cookie"),
            "Session was lost or exposed")
    link("Google")
    require(fetch("/me", {**headers, "Authorization": "Bearer invalid"})["status"] == 401
            and fetch("/me", {"Authorization": "Bearer invalid"})["status"] == 401
            and fetch("/me")["status"] == 401
            and fetch("/auth/logout", {"X-XA-Login": headers["X-XA-Login"]}, {})["status"] == 401
            and fetch("/llm/v1/models", headers)["status"] == 401, "Credentials were confused")
    sibling = context.new_page()
    sibling.goto(run.url + "/")
    sibling.wait_for_url(lambda url: "/llm/" in url)
    sibling.locator(".gateway").wait_for()
    require(credentials(sibling) == headers, "Session did not cross workbenches")
    click("退出登录")
    sibling.wait_for_url("**/llm/login")
    require(fetch("/me", headers)["status"] == 401, "Logged out session still usable")
    fixture.invalid_audience = True
    click("使用 Google 登录")
    page.get_by_role("alert").filter(has_text="外部登录未完成").first.wait_for()
    require(not fetch("/auth/session")["body"], "Wrong audience admitted")
    fixture.invalid_audience = False
    fixture.subject += 1
    click("使用 Google 登录")
    page.get_by_role("alert").filter(has_text="尚未关联").first.wait_for()
    fixture.subject -= 1
    google = login("Google")
    require(fetch("/me", headers)["status"] == 401, "Re-login reused a stale instance")
    with admin.expect_response(run.url + "/api/v1/users") as refreshed:
        click("刷新用户", admin)
    require(refreshed.value.status == 200, "Browser identity replaced the administrator key tab")
    require(fetch("/me/identities/github", google, method="DELETE")["status"] == 200 and
            fetch("/me/identities/google", google, method="DELETE")["status"] == 409, "Lost final login method")
    print("PASS signed Google login, GitHub linking, no implicit registration, tab and credential isolation", flush=True)

    before = funds()
    access = fetch("/llm/consumption", google)["body"]
    issued = fetch("/llm/keys", google, dict(name="Browser", assignments={"general": "remote-b"},
                                             authorization=access["authorization"]))["body"]
    kid = issued["key"]["keyId"]
    require(send(model_key, stream=False)[0] == 200 and send(issued["token"], stream=False)[0] == 200,
            "Session-only owner cannot call with existing and newly issued keys")
    result = fetch("/llm/v1/messages", {"Authorization": "Bearer "+issued["token"], "X-XA-Expected-Key-Id":kid,
                   "X-XA-Expected-Authorization":access["authorization"], "X-XA-Expected-Channel":"remote-b"},
                   dict(request, model="flash", stream=False))
    require(result["status"] == 200, "Session Playground failed")
    def spent():
        listing = fetch("/llm/keys", google)["body"]
        return next(k["spend"]["totalPoints"] for k in listing if k["keyId"] == kid)
    run.wait_for(lambda: funds() < before and float(spent()) > 0, 10, "session-only consumption")
    http("/api/v1/users/alice/enabled", {"enabled": False})
    require(fetch("/me", google)["status"] == 401 and send(issued["token"], stream=False)[0] == 401,
            "Account suspension failed")
    http("/api/v1/users/alice/enabled", {"enabled": True})
    require(fetch("/me", google)["status"] == 401, "Old login revived")
    page.goto(run.url + "/llm/login")
    google = login("Google")
    total, remaining = spent(), funds()
    run.restart()
    run.wait_for(ready, 60, "supply after browser restart")
    require(fetch("/me", google)["status"] == 401, "Session survived restart")
    page.goto(run.url + "/llm/login")
    google = login("Google")
    require(total == spent() and remaining == funds(), "Session-only wallet or key changed on restart")
    # A different account replaces the shared cookie while an Alice editor still
    # holds the old request headers. Check the server independently of tab notifications.
    fixture.subject += 1
    fixture.intercept(sibling, run.url)
    sibling.goto(run.url + "/llm/login")
    sibling.get_by_placeholder("xak_…").fill(bob)
    click("登录", sibling)
    click("登录方式", sibling)
    click("绑定 GitHub", sibling)
    click("确认绑定", sibling)
    sibling.get_by_role("button", name="解除绑定", exact=True).wait_for()
    click("关闭", sibling)
    click("退出登录", sibling)
    require(fetch("/me", google)["status"] == 200, "Explicit tab logout revoked another session")
    click("使用 GitHub 登录", sibling)
    sibling.locator(".gateway").wait_for()
    observed = fetch("/auth/session", tab=sibling)["body"]
    require(observed["userId"] == "bobb", "Wrong replacement account")
    pinned = {"X-XA-Login": observed["instance"], "X-XA-CSRF": observed["csrf"]}
    require(fetch("/me", google, tab=sibling)["status"] == 401
            and fetch("/auth/logout", google, {}, tab=sibling)["status"] == 401
            and fetch("/me", pinned, tab=sibling)["body"]["userId"] == "bobb",
            "Old Alice editor could act as Bob")
    require(fetch("/auth/logout-all", pinned, {}, tab=sibling)["status"] == 204
            and fetch("/me", pinned, tab=sibling)["status"] == 401, "Logout-all was ineffective")
    context.close()
    print("PASS session-only Key and Playground billing, suspension, restart and relogin", flush=True)


def verify_existing_login(fixture, ui, run, http, agent):
    """An existing Messages member keeps the same Session, ID and existing grants through Project activation."""
    from operator_journey.browser import click
    fixture.subject += 1
    http("/api/v1/users", dict(userId="joiner", displayName="Joiner", role="member", projectIds=["messages"]))
    account = "/api/v1/credits/accounts/joiner"
    http(account + "/adjustments", dict(requestId=str(uuid.uuid4()), kind="grant", amountPoints="2.75",
                                        reason="isolated enrollment check"))
    platform_key = http("/api/v1/users/joiner/access-key", {})["accessKey"]
    task = http("/api/v1/messages/tasks", dict(requestId=str(uuid.uuid4()), appId="example-messages",
        name="Existing member", recipientCountry="CN", body="isolated task without recipients"),
        key=platform_key, expected=201)["taskId"]
    ctx = ui.browser.new_context(viewport={"width": 1536, "height": 960}, locale="zh-CN")
    page = ctx.new_page()
    page.set_default_timeout(15000)
    fixture.intercept(page, run.url)
    page.goto(run.url + "/")
    page.get_by_label("访问密钥", exact=True).fill(platform_key)
    click(page, "进入控制台")
    click(page, "登录方式")
    click(page, "绑定 GitHub")
    click(page, "确认绑定")
    page.get_by_role("button", name="解除绑定", exact=True).wait_for()
    click(page, "关闭")
    click(page, "退出")
    http("/api/v1/users/joiner/access-key", method="DELETE")
    page.goto(run.url + "/llm/login")
    click(page, "使用 GitHub 登录")
    page.get_by_text("当前账号没有 XA LLM 使用权限", exact=False).first.wait_for()
    instance = page.evaluate("async()=> (await (await fetch('/api/v1/auth/session')).json()).instance")
    def access_statuses():
        return page.evaluate("""({instance, task}) => Promise.all([
            'projects/messages/tasks/' + task, 'messages/catalog', 'llm/catalog'
        ].map(async path => (await fetch('/api/v1/' + path, {headers:{'X-XA-Login':instance}})).status))""",
            dict(instance=instance, task=task))

    require(access_statuses() == [200, 200, 403], "Messages membership granted premature model access")
    click(page, "申请开通模型服务")
    page.get_by_label("使用已有 XA Mass 账号").check()
    require(page.get_by_label("使用浏览器登录账号", exact=False).is_checked(), "Session was not selectable")
    click(page, "获取申请编号")
    code = page.locator(".enrollment .number").inner_text()
    dealer = ui.login(agent)
    click(dealer, "开通客户")
    dealer.get_by_label("申请编号").fill(code)
    dealer.get_by_label("服务方案").select_option(index=1)
    with dealer.expect_response(lambda r: r.url.endswith("/enrollments/confirm")) as accepted:
        click(dealer, "确认开通")
    require(accepted.value.status == 204, "Agent did not approve existing customer")
    dealer.context.close()
    click(page, "查询申请状态")
    with page.expect_response(lambda r: r.url.endswith("/enrollments/claim")) as activated:
        click(page, "确认加入项目")
    require(activated.value.status == 200 and not activated.value.json().get("accessKey"), "Activation issued a key")
    click(page, "登录工作台")
    page.locator(".gateway").wait_for()
    grant = next(u for u in http("/api/v1/users") if u["userId"] == "joiner")
    require(http(account)["availablePoints"] == "2.75", "Activation replaced the pre-existing wallet")
    require(grant["enabled"] and not grant["hasAccessKey"] and grant["loginProviders"] == ["github"]
            and grant["role"] == "member" and set(grant["projectIds"]) == {"messages", "chat"}
            and set(grant["effectivePermissions"]) == {"platform.use", "console.view", "messages.use", "chat.use"}
            and access_statuses() == [200, 200, 200]
            and page.evaluate("async()=> (await (await fetch('/api/v1/auth/session')).json()).instance") == instance,
            "Existing user's credentials or previous grants changed")
    ctx.close()
    print("PASS browser-only Project activation with original login and grants", flush=True)
