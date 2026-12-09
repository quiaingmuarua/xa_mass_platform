"""Real Console acceptance against either source staging or the verified, extracted Preview."""
from __future__ import annotations

import argparse
from contextlib import contextmanager
import hashlib
import importlib.util
import json
from pathlib import Path
import secrets
import socket
import tempfile
import time
import traceback
from urllib.parse import urlsplit

from playwright.sync_api import expect, sync_playwright

from redis_witness import RedisWitness, isolated_redis

REPO = Path(__file__).resolve().parents[2]
TURN_PATH = "/api/v1/chat/turns/"


def require(condition, diagnosis):
    if not condition:
        raise AssertionError(diagnosis)


def digest(value):
    return hashlib.sha256(value.encode("utf-8")).hexdigest()


def eventually(read, diagnosis, timeout=12):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if value := read():
            return value
        time.sleep(.025)
    raise AssertionError(diagnosis)


def independent_ports():
    # The Preview derives the Simulator control port from the HTTP port plus four.
    for _ in range(16):
        with socket.socket() as server, socket.socket() as adapter, socket.socket() as host:
            server.bind(("127.0.0.1", 0))
            port = server.getsockname()[1]
            if port > 65531:
                continue
            try:
                host.bind(("127.0.0.1", port + 4))
            except OSError:
                continue
            adapter.bind(("127.0.0.1", 0))
            return port, adapter.getsockname()[1]
    raise RuntimeError("No available Preview port set")


@contextmanager
def preview(root, workspace, url, controls):
    spec = importlib.util.spec_from_file_location("chat_acceptance_launcher", root / "run_preview.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    port, adapter = independent_ports()
    args = module.parse_local_arguments([
        "--work-dir", str(workspace), "--java-count", "demo-sim=1", "--java-count", "app-a-sim=1",
        "--java-count", "app-b-sim=1", "--server-port", str(port), "--adapter-port", str(adapter),
        "--redis-url", url], preview=True)
    settings = module.resolve(args, product=root)
    settings["chat_proof_dir"] = controls
    run = module.LocalRun(settings, output=workspace / "run")
    try:
        run.preflight()
        run.start()
        yield module, run
    finally:
        run.close()


class BrowserChat:
    def __init__(self, page, base, controls):
        self.page, self.base, self.controls = page, base, controls
        self.composer = page.get_by_role("textbox", name="消息", exact=True)
        self.new_button = page.get_by_role("button", name="新建会话", exact=True)
        self.replies = page.get_by_test_id("chat-assistant-message")
        self.history = page.get_by_test_id("chat-user-message")
        self.status = page.get_by_test_id("chat-turn-status")

    def login(self, key):
        self.page.goto(self.base + "/chat", wait_until="domcontentloaded")
        self.page.get_by_role("textbox", name="访问密钥").fill(key)
        self.page.get_by_role("button", name="进入控制台").click()
        expect(self.composer).to_be_visible()
        expect(self.page.get_by_role("link", name="Chat", exact=True).first).to_be_visible()

    def send(self, prompt, **control):
        if control:
            (self.controls / (digest(prompt) + ".json")).write_text(json.dumps(control, ensure_ascii=False))
        self.composer.fill(prompt)
        with self.page.expect_response(lambda r: r.request.method == "POST" and
                                            urlsplit(r.url).path.startswith(TURN_PATH)) as opened:
            self.page.get_by_role("button", name="发送", exact=True).click()
        response = opened.value
        require(response.ok and "text/event-stream" in response.headers.get("content-type", ""),
                f"Expected admitted HTTP stream, got {response.status}")
        return response

    def receipt(self, prompt, state):
        path = self.controls / (digest(prompt) + ".receipt.json")
        def read():
            record = json.loads(path.read_text()) if path.is_file() else {}
            return record if record.get("state") == state else None
        return eventually(read, f"Fake did not observe the requested stage ({state})")

    def release(self, prompt):
        (self.controls / (digest(prompt) + ".release")).touch()

    def switch(self, text):
        self.page.get_by_test_id("chat-conversation").filter(has_text=text).click()

    def completion(self, response, expected=None):
        expect(self.status.last).to_have_text("已完成")
        displayed = self.replies.last.text_content()
        if expected is not None:
            require(displayed == expected, "Displayed text differed from the fake upstream")
        path = urlsplit(response.url).path
        self.page.wait_for_function("(p) => !!window.chatProofReceipts.get(p)", arg=path)
        result = self.page.evaluate("(p) => window.chatProofReceipts.get(p)", path)
        require(result is not None and result["sha256"] == digest(displayed)
                and result["bytes"] == len(displayed.encode()), "Final receipt did not match the browser's text")
        return displayed, result["workerId"]

    def verify_receipt(self, prompt, messages, worker_id, identities):
        actual = self.receipt(prompt, "completed")
        require(actual["requests"] == 1 and actual["roles"] == [role for role, text in messages]
                and actual["hashes"] == [digest(text) for role, text in messages],
                "Fake received mixed, duplicated or incomplete conversation context")
        require(identities[actual["alias"]] == worker_id, "Authenticated upstream alias disagreed with scheduled Worker")
        return actual["alias"]


def browser_workload(page, module, run, controls, markers, result, smoke):
    # Chromium does not expose fetch event-stream bodies via Network.getResponseBody.
    # Observe a clone of the real response without intercepting, replaying, or modifying the request.
    page.add_init_script(r"""
        window.chatProofReceipts = new Map();
        const send = window.fetch.bind(window);
        window.fetch = async (...args) => {
          const response = await send(...args);
          const path = new URL(response.url).pathname;
          if (path.startsWith("/api/v1/chat/turns/") &&
              response.headers.get("content-type")?.startsWith("text/event-stream")) {
            response.clone().text().then(text => {
              for (const event of text.replaceAll("\r\n", "\n").split("\n\n")) {
                const lines = event.split("\n");
                if (!lines.includes("event: complete")) continue;
                const value = JSON.parse(lines.filter(line => line.startsWith("data:"))
                    .map(line => line.slice(5).trimStart()).join("\n"));
                window.chatProofReceipts.set(path, {workerId: value.workerId, bytes: value.bytes,
                    lastSeq: value.lastSeq, sha256: value.sha256});
              }
            }).catch(() => {}); // Cancellation has no completion receipt.
          }
          return response;
        };
    """)
    chat = BrowserChat(page, run.url, controls)
    identity = json.loads((run.output / "run.json").read_text())["chatWorkers"]
    require(len(identity) == len(set(identity.values())) == 2, "Two independent ready Worker identities required")
    result["workerIds"] = identity
    result["serverSha256"] = run.artifacts["server"]["sha256"]
    result["upstreamSha256"] = run.artifacts["chatUpstreamSha256"]
    result["stage"] = "incremental-and-isolated"
    chat.login("xak_dev_1001")
    a = "记住蓝色 " + markers["history"]
    b = "记住绿色 " + markers["otherConversation"]
    answer_a = "已记住蓝色 " + markers["reply"]
    answer_b = "已记住绿色。"
    question = "我刚才说的是什么颜色？ " + markers["currentPrompt"]
    first = chat.send(a, holdAfterFirst=True, reply=answer_a)
    expect(chat.replies.last).to_have_text(answer_a[:len(answer_a) // 2])
    expect(chat.status.last).to_have_text("生成中")
    chat.receipt(a, "first")
    result["partialVisibleBeforeUpstreamRelease"] = True
    if smoke:
        chat.release(a)
        _, worker = chat.completion(first, answer_a)
        chat.verify_receipt(a, [("user", a)], worker, identity)
        return
    chat.new_button.click()
    expect(chat.history).to_have_count(0)
    second = chat.send(b, reply=answer_b)
    chat.completion(second, answer_b)
    # A finishes while B is still the displayed conversation.
    chat.release(a)
    chat.receipt(a, "completed")
    expect(chat.history).to_have_count(1)
    expect(chat.history.first).to_have_text(b)
    expect(chat.replies.first).to_have_text(answer_b)
    chat.composer.fill("B 的未发送草稿")
    chat.switch("蓝色")
    chat.composer.fill("A 的未发送草稿")
    _, first_worker = chat.completion(first, answer_a)
    first_alias = chat.verify_receipt(a, [("user", a)], first_worker, identity)
    chat.switch("绿色")
    expect(chat.composer).to_have_value("B 的未发送草稿")
    _, second_worker = chat.completion(second, answer_b)
    chat.verify_receipt(b, [("user", b)], second_worker, identity)
    chat.switch("蓝色")
    expect(chat.composer).to_have_value("A 的未发送草稿")
    result["isolatedConversationsAndDrafts"] = True

    result["stage"] = "cross-worker"
    pause = f"/api/v1/worker-groups/chat-workers/workers/{first_worker}:pause-scheduling"
    module.http(run.url, pause, {}, method="POST")
    try:
        follow = chat.send(question)
        color, next_worker = chat.completion(follow)
        require("蓝色" in color and "绿色" not in color and first_worker != next_worker,
                "Follow-up did not use the other Worker and A's remembered color")
        next_alias = chat.verify_receipt(question, [("user", a), ("assistant", answer_a), ("user", question)],
                                         next_worker, identity)
        require(first_alias != next_alias, "Expected different authenticated upstream credentials")
        result["crossWorker"] = {"first": first_worker, "followUp": next_worker, "contextMatched": True,
                                 "distinctAuthenticatedKeys": True}
    finally:
        module.http(run.url, pause.replace(":pause-", ":resume-"), {}, method="POST")

    result["stage"] = "abort-and-upstream-failures"
    stopped = "停止这一轮 " + markers["cancelled"]
    chat.send(stopped, holdAfterFirst=True, reply="这是会中断的回复")
    expect(chat.replies.last).not_to_be_empty()
    page.get_by_role("button", name="停止生成", exact=True).click()
    expect(chat.status.last).to_have_text("已停止")
    chat.receipt(stopped, "cancelled")
    failed = "模拟上游错误 " + markers["failedPrompt"]
    chat.send(failed, error="provider error " + markers["upstreamError"])
    expect(chat.status.last).to_have_text("回复不完整", timeout=12000)
    error_receipt = chat.receipt(failed, "error")
    require(error_receipt["hashes"] == list(map(digest, (a, answer_a, question, color, failed))),
            "Cancelled conversation pair was included in subsequent upstream input")
    require(markers["upstreamError"] not in page.locator("main").inner_text(), "Provider error echoed to Console")
    cut = "模拟上游断流 " + markers["disconnect"]
    chat.send(cut, truncate=True, reply="部分 " + markers["partialReply"])
    expect(chat.status.last).to_have_text("回复不完整", timeout=12000)
    chat.receipt(cut, "truncated")
    timed = "等待本轮截止 " + markers["deadline"]
    chat.send(timed, holdAfterFirst=True)
    expect(chat.replies.last).not_to_be_empty()
    expect(chat.status.last).to_have_text("回复不完整", timeout=12000)
    chat.receipt(timed, "cancelled")
    result["stopAndUpstreamErrors"] = True
    result["deadlineStoppedUpstream"] = True

    result["stage"] = "lifecycle"
    # Ordinary SPA navigation preserves login-instance memory.
    page.locator('a[href="/batch-checks"]').first.click()
    page.locator('a[href="/chat"]').first.click()
    expect(chat.history.first).to_have_text(a)
    storage = page.evaluate("() => [localStorage, sessionStorage].map(s => Object.values(s).join(' ')).join(' ')")
    require(all(m not in storage for m in markers.values()), "Chat content found in persistent browser storage")
    page.reload(wait_until="domcontentloaded")
    expect(chat.composer).to_be_visible()
    expect(chat.history).to_have_count(0)
    old = "旧用户的请求 " + markers["oldLogin"]
    chat.send(old, holdAfterFirst=True)
    expect(chat.replies.last).not_to_be_empty()
    page.get_by_role("button", name="退出", exact=True).click()
    chat.login("xak_dev_1000")
    expect(chat.history).to_have_count(0)
    expect(chat.replies).to_have_count(0)
    chat.receipt(old, "cancelled")
    expect(chat.history).to_have_count(0)
    expect(chat.replies).to_have_count(0)
    result["inMemoryLoginLifecycle"] = True

    result["stage"] = "worker-disconnect"
    dropped = "模拟 Worker 断开 " + markers["workerDisconnect"]
    chat.send(dropped, holdAfterFirst=True)
    expect(chat.replies.last).not_to_be_empty()
    before = chat.receipt(dropped, "first")
    owned = run.processes["chat-" + before["alias"]]
    owned.terminate()
    owned.wait(8)
    expect(chat.status.last).to_have_text("回复不完整", timeout=12000)
    after = chat.receipt(dropped, "cancelled")
    require(after["requests"] == 1, "Disconnected Worker replayed the turn upstream")
    result["physicalDisconnect"] = True


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=REPO / "distribution/server",
                        help="Source product root (staged) or verified extracted Preview")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--smoke", action="store_true", help="Exercise a real, gated first turn only")
    parser.add_argument("--redis-image", help="Use a private disposable Redis Docker container instead of redis-server")
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    result = {"smoke": args.smoke, "passed": False, "stage": "setup", "redis": {}, "delivery":
              "source" if (args.root / "build.gradle").is_file() else "zip"}
    markers = {name: "chatproof" + secrets.token_hex(16) for name in (
        "history", "otherConversation", "reply", "currentPrompt", "cancelled", "failedPrompt",
        "upstreamError", "disconnect", "partialReply", "oldLogin", "deadline", "workerDisconnect")}
    markers["credentialPrefix"] = "xa_chat_fixture_"
    try:
        with tempfile.TemporaryDirectory(prefix="xa-chat-proof-") as directory:
            work = Path(directory)
            controls = work / "controls"
            controls.mkdir(mode=0o700)
            with isolated_redis(work, args.redis_image) as (client, url):
                with RedisWitness(client, markers, result["redis"]) as observer:
                    with preview(args.root.resolve(), work, url, controls) as (module, run), sync_playwright() as pw:
                        credentials = {a: json.loads((run.output / "chat-private" / (a + ".json")).read_text())["apiKey"]
                                       for a in ("alpha", "beta")}
                        require(len(set(credentials.values())) == 2 and
                                all(key.startswith(markers["credentialPrefix"]) for key in credentials.values()),
                                "Expected distinct private fake credentials")
                        observer.add_credentials(credentials)
                        browser = pw.chromium.launch()
                        try:
                            result["chromium"] = browser.version
                            page = browser.new_page(viewport={"width": 1440, "height": 900})
                            page.set_default_timeout(10000)
                            browser_workload(page, module, run, controls, markers, result, args.smoke)
                        finally:
                            browser.close()
                require(client.dbsize() == 0, "Private Redis retained keys after Preview cleanup")
        result.update(stage="complete", passed=True)
    except Exception as error:
        # Browser assertions and network exceptions can contain chat text. Record only the failure type and stage.
        result["failure"] = type(error).__name__
        result["failureLocation"] = [f"{Path(frame.filename).name}:{frame.lineno}" for frame in
                                     traceback.extract_tb(error.__traceback__) if frame.filename == __file__]
        if isinstance(error, AssertionError) and str(error).startswith(("Fake did not", "Expected admitted HTTP",
                "Chat content", "Authenticated upstream", "Cancelled conversation", "Final receipt", "Displayed text",
                "Follow-up did", "Redis privacy", "Redis observer", "Private Redis", "Expected different")):
            result["diagnosis"] = str(error)
        raise SystemExit(f"Chat Preview failed during {result['stage']} ({result['failure']}); see summary.json") from None
    finally:
        (args.output / "summary.json").write_text(json.dumps(result, indent=2) + "\n")
    print(f"Chat Preview {result['delivery']} passed in Chromium {result['chromium']}; Redis markers=0")


if __name__ == "__main__":
    main()
