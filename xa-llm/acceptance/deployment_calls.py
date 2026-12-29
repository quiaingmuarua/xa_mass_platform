"""Drive the installed, restricted HTTPS entry using two external Java suppliers."""

import base64
import hashlib
import os
import subprocess
import time
from types import SimpleNamespace
from unittest.mock import patch

from remote_hosts import install
from simulator_proof import Simulator
from candidate_host import stop_process


def approve_and_exercise(root, jar, stack, http, admin, *, browser_check=True):
    def api_request(url, route, body=None, method=None, key=None, **kwargs):
        assert route.startswith("/api/v1/")
        if method == "POST" and body is None:
            body = {}
        return http(route[8:], key or admin, body, method=method, **kwargs)

    def read(path, body=None, **kw):
        return api_request("", "/api/v1/llm" + path, body, **kw)

    if browser_check:
        from playwright.sync_api import sync_playwright
        key = subprocess.check_output(["openssl", "pkey", "-in", root / "key.pem", "-pubout", "-outform", "DER"])
        pin = base64.b64encode(hashlib.sha256(key).digest()).decode()
        with sync_playwright() as pw:
            browser = pw.chromium.launch(
                args=[
                    "--ignore-certificate-errors-spki-list=" + pin,
                    "--host-resolver-rules=MAP console.example.com 127.0.0.1",
                    "--no-proxy-server",
                ]
            )
            page = browser.new_page()
            page.goto("https://console.example.com:18443/")
            page.get_by_label("访问密钥", exact=True).fill(admin)
            page.get_by_role("button", name="进入控制台").click()
            page.get_by_text("用户管理", exact=True).first.click()
            page.get_by_role("button", name="新增用户").wait_for(timeout=10000)
            page.get_by_role("button", name="新增用户").click()
            page.get_by_label("userId", exact=True).fill("operator2")
            page.get_by_label("用户名称").fill("Operator")
            page.locator(".el-select__wrapper").filter(has=page.get_by_role("combobox", name="用户角色")).click()
            page.get_by_role("option", name="operator").first.click()
            page.get_by_role("button", name="保存用户").click()
            page.get_by_role("button", name="签发访问密钥 operator2").wait_for(timeout=10000)
            browser.close()
        print("PASS browser console login on the installed Release", flush=True)

    work = root / "suppliers"
    work.mkdir(mode=0o700)
    sim = Simulator(stack, work)
    (work / "hosts").write_text("127.0.0.1 localhost workers.example.com console.example.com\n")
    subprocess.run(
        [
            "keytool",
            "-importcert",
            "-noprompt",
            "-alias",
            "test",
            "-file",
            root / "cert.pem",
            "-keystore",
            work / "origins.p12",
            "-storepass",
            "changeit",
        ],
        check=True,
        capture_output=True,
    )
    conf = work / "origin.conf"
    conf.write_text(
        f"""pid {work}/origin.pid;
error_log {work}/error.log;
events {{}}
http {{
    log_format receipt '$status';
    access_log {work}/responses.log receipt;
    server {{
        listen 127.0.0.1:18444 ssl;
        ssl_certificate {root}/cert.pem;
        ssl_certificate_key {root}/key.pem;
        location = /v1/messages {{
            proxy_set_header Host 127.0.0.1:{sim.port};
            proxy_pass {sim.url};
            proxy_buffering off;
        }}
    }}
}}"""
    )
    proxy = subprocess.Popen(["nginx", "-c", conf, "-g", "daemon off;"], cwd=work)
    stack.callback(stop_process, proxy)
    channels = SimpleNamespace(url="https://console.example.com:18444")
    remote = SimpleNamespace(worker_url="https://workers.example.com:18443")
    credentials = {}
    with patch.dict(os.environ, JAVA_TOOL_OPTIONS=f"-Djdk.net.hosts.file={work}/hosts"):
        install(
            SimpleNamespace(http=api_request),
            SimpleNamespace(url=""),
            SimpleNamespace(add_credentials=credentials.update),
            remote,
            channels,
            work,
            jar,
            stack,
            12,
            administrator="1000",
        )
    deadline = time.monotonic() + 45
    while True:
        hosts = read("/supply/hosts")["managers"]
        if len(hosts) == 2 and all(
            sum(
                p["connected"]
                for p in read("/supply/hosts/observe", dict(**m, operation="DESCRIBE", offset=0))[
                    "providers"
                ].values()
            )
            for m in hosts
        ):
            break
        assert time.monotonic() < deadline, "Managers or remote supply unavailable"
        time.sleep(0.5)
    print("PASS approved channels and two registered Manager Workers", flush=True)
    alice = read("/members", dict(userId="alice", displayName="Alice"), expected=201)["accessKey"]
    groups = read("/consumption/groups")
    assignment = dict(
        revision=groups["revision"],
        definitionRevision=groups["definitionRevision"],
        userId="alice",
        groupId="lab",
    )
    review = read("/consumption/groups/review", assignment)
    read("/consumption/groups", dict(**assignment, confirmation=review["confirmation"]))
    auth = read("/consumption", key=alice)["authorization"]
    personal = read(
        "/keys",
        dict(
            name="Installed proof",
            assignments={"general": "remote-a", "reason": "remote-b"},
            authorization=auth,
        ),
        key=alice,
    )["token"]
    body = dict(model="flash", stream=True, max_tokens=16, messages=[dict(role="user", content="proof")])
    native = read("/v1/messages", body, key=personal, stream=True)
    (call,) = read("/usage?messageId=" + native, key=alice)["recent"]
    play = read(
        "/playground/messages",
        body,
        key=alice,
        stream=True,
        extra={"X-XA-Expected-Channel": "remote-a", "X-XA-Consumption-Key-Id": call["consumptionKeyId"]},
    )
    assert native and play and native != play
    read("/keys/" + call["consumptionKeyId"] + "/revoke", dict(revision=1), key=alice, expected=204)
    return native, play
