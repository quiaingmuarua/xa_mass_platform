"""A controlled native origin. Only Chromium knows the tool data until a result is returned."""

import json
import secrets
from threading import Event
from urllib.parse import urlsplit

from playwright.sync_api import expect

from archives import require
from member_calls import verify_delivery
from .client import BASE
from .lab import FLASH, HOST

MODEL = "fake-flash"


def events(responses, calls, answer, index):
    """Emit one native model turn. Split arguments deliberately and end tools before the stop."""
    rid = "agent_" + secrets.token_hex(8)
    usage = dict(input_tokens=100 + index, output_tokens=10)
    if not responses:
        yield dict(type="message_start", message=dict(id=rid, type="message", role="assistant", model=MODEL,
                                                     content=[], usage=dict(usage, output_tokens=0)))
        for i, (cid, name, args) in enumerate(calls or [(None, None, None)]):
            block = dict(type="tool_use", id=cid, name=name, input={}) if cid else dict(type="text", text="")
            yield dict(type="content_block_start", index=i, content_block=block)
            for delta in ([args[:1], args[1:]] if cid else [answer]):
                data = dict(type="input_json_delta", partial_json=delta) if cid else dict(type="text_delta", text=delta)
                yield dict(type="content_block_delta", index=i, delta=data)
            yield dict(type="content_block_stop", index=i)
        yield dict(type="message_delta", delta=dict(stop_reason="tool_use" if calls else "end_turn"), usage=usage)
        yield dict(type="message_stop")
        return
    metadata = dict(id=rid, model=MODEL, created_at=1700000000)
    yield dict(type="response.created", response=dict(metadata, status="in_progress"))
    output = []
    for i, (cid, name, args) in enumerate(calls or [(None, None, None)]):
        item = dict(id="item_" + str(i) + rid, type="function_call" if cid else "message")
        if cid:
            item.update(call_id=cid, name=name)
            # The two parallel calls deliberately exercise both start shapes.
            if i == 0:
                item["arguments"] = ""
        else:
            item.update(role="assistant", content=[])
        yield dict(type="response.output_item.added", output_index=i, item=dict(item, status="in_progress"))
        meta = dict(item_id=item["id"], output_index=i)
        if cid:
            for delta in [args[:1], args[1:]]:
                yield dict(meta, type="response.function_call_arguments.delta", delta=delta)
            yield dict(meta, type="response.function_call_arguments.done", arguments=args)
            item["arguments"] = args
        else:
            meta["content_index"] = 0
            part = dict(type="output_text", text=answer, annotations=[])
            yield dict(meta, type="response.content_part.added", part=dict(part, text=""))
            yield dict(meta, type="response.output_text.delta", delta=answer)
            yield dict(meta, type="response.output_text.done", text=answer)
            yield dict(meta, type="response.content_part.done", part=part)
            item["content"].append(part)
        output.append(dict(item, status="completed"))
        yield dict(type="response.output_item.done", output_index=i, item=output[-1])
    yield dict(type="response.completed", response=dict(metadata, status="completed", output=output,
                                                        usage=dict(usage, total_tokens=110 + index)))


class Task:
    def __init__(self, responses, rows):
        self.responses, self.rows = responses, rows
        self.path = "/v1/responses" if responses else "/v1/messages"
        self.ids = []
        self.steps = 0
        self.answer = ""
        self.release = Event()

    def reply(self, handler, auth):
        self.steps += 1
        n = self.steps
        require(n <= (5 if self.responses else 6) and handler.path == self.path and auth == "Bearer sk-fake-free", "Wrong agent destination")
        body = json.loads(handler.rfile.read(int(handler.headers["Content-Length"])))
        require(body["stream"] and body["model"] == MODEL, "Unexpected model")
        if self.responses:
            require(body.get("store") is False and "previous_response_id" not in body, "Stateful request")
            outputs = [(b["call_id"], b["output"]) for b in body["input"] if b.get("type") == "function_call_output"]
        else:
            outputs = [(b["tool_use_id"], b["content"]) for m in body["messages"] if isinstance(m["content"], list)
                       for b in m["content"] if b["type"] == "tool_result"]
        if n == 6:
            # A separate marker in the winning row was sent in a tool result,
            # but was never part of any visible question or answer.
            raw = json.dumps(body)
            require(not outputs and not body.get("tools") and all(cid not in raw for cid in self.ids)
                    and all(row["private"] not in raw for row in self.rows),
                    "Cleared tool data reached the origin")
        else:
            require([key for key, _ in outputs] == self.ids, "Tool call identity or ordering changed")
        values = [json.loads(v) for _, v in outputs]
        calls, answer = [], ""

        def ask(name, **args):
            cid = "call_" + secrets.token_hex(10)
            self.ids.append(cid)
            calls.append((cid, name, json.dumps(args)))

        if n == 1:
            require({t["name"] for t in body["tools"]} == {"describe_data", "aggregate_rows", "query_rows"},
                    "Unexpected tool set")
            require(all(r["id"] not in json.dumps(body) for r in self.rows), "Initial request included private rows")
            ask("describe_data")
        elif n == 2:
            require(values[0]["count"] == len(self.rows), "Row count")
            for region in ("A", "B"):
                ask("aggregate_rows", where=dict(field="region", equals=region), groupBy=None, field="amount", operation="sum")
        elif n == 3:
            totals = [sum(r["amount"] for r in self.rows if r["region"] == g) for g in ("A","B")]
            require(values[1:] == [[dict(group=None, value=v)] for v in totals], "Incorrect parallel results")
            self.winner = "A" if totals[0] >= totals[1] else "B"
            ask("query_rows", where=dict(field="region", equals=self.winner), sort="amount", descending=True, limit=1, offset=0)
        elif n == 4:
            top = max((r for r in self.rows if r["region"] == self.winner), key=lambda r:r["amount"])
            require(values[-1]["rows"] == [top], "Wrong dependent query or missing private control")
            self.answer = answer = top["id"]
        else:
            require(self.answer in json.dumps(body), "Follow-up lost the final answer")
            answer = ("OK " if n == 5 else "CLEAN ") + self.answer
        handler.send_response(200)
        handler.send_header("Content-Type", "text/event-stream")
        handler.end_headers()
        for i, event in enumerate(events(self.responses, calls, answer, n)):
            if self.responses:
                event["sequence_number"] = i
            handler.wfile.write(("data: " + json.dumps(event) + "\n\n").encode())
            handler.wfile.flush()
            if n == 4 and event["type"] in {"content_block_delta", "response.output_text.delta"}:
                require(self.release.wait(12), "Text was buffered until the terminal")


def exercise(lab, page):
    """Run the same challenge on the same personal Key and dual-protocol account."""
    member = lab.bob
    writes = len(lab.ui.writes)
    book = {}
    for label, entry in (("anthropic_messages","native"), ("openai_responses","responses")):
        rows = [dict(id=secrets.token_hex(8), private=secrets.token_hex(10),
                     region=k, amount=10 + secrets.randbelow(300)) for k in "ABBABA"]
        oracle = Task(entry == "responses", rows)
        mids = []
        sessions = set()
        attempts = []

        def observe(response):
            if urlsplit(response.url).path in (BASE+"/v1/messages", BASE+"/v1/responses"):
                lab.operations["agentStep"].update(status=response.status, upstream=oracle.steps)
                attempts.append(response.request)
                if response.url == lab.ui.url + BASE + oracle.path and response.status == 200:
                    mids.append(response.headers.get("x-xa-message-id"))

        page.on("response", observe)
        lab.sim.agent_task = oracle
        try:
            if entry == "responses":
                page.get_by_role("link", name="模型广场", exact=True).click()
                page.locator(".model-card").filter(has_text=FLASH).get_by_role("link", name="配置客户端").click()
                page.get_by_role("button", name="Codex", exact=True).click()
                expect(page.get_by_label("接入 Key")).to_have_value(member.key)
                page.get_by_role("button", name="在 Playground 验证 Responses").click()
            # Selecting the protocol here would hide an incorrect browser handoff.
            expect(page.get_by_label("使用个人 Key")).to_have_value(member.key)
            expect(page.get_by_label("调用协议")).to_have_value(label)
            expect(page.get_by_role("link", name="返回 " + ("Codex" if entry == "responses" else "Claude Code") + " 配置")).to_be_visible()
            page.get_by_role("button", name="Agent 体验").click()
            expect(page.get_by_label("调用协议")).to_have_value(label)
            page.get_by_role("button", name="提供本页数据").click()
            page.get_by_label("本页 JSON 数据").fill(json.dumps(rows))
            page.get_by_role("button", name="使用这份数据").click()
            expect(page.get_by_role("button", name=f"{len(rows)} 行数据")).to_be_visible()
            expect(page.get_by_label("本页 JSON 数据")).not_to_be_visible()
            for step, prompt in enumerate(("Find the biggest order of the largest region", "Confirm its ID")):
                page.get_by_label("消息", exact=True).fill(prompt)
                lab.operations["agentStep"] = dict(protocol=entry, turn=step+1, sent=len(mids))
                page.get_by_role("button",name="发送",exact=True).click()
                if not step:
                    expect(page.get_by_test_id("chat-assistant-message").last).not_to_be_empty(timeout=15000)
                    expect(page.get_by_test_id("chat-turn-status").last).to_have_text("生成中")
                    oracle.release.set()
                expect(page.get_by_test_id("chat-turn-status").nth(step)).to_have_text(
                    "已回答，本次未执行工具" if step else "已完成", timeout=25000)
                require(oracle.steps == len(mids) == 4+step, "Missing or duplicated model step")
                expect(page.get_by_test_id("chat-assistant-message").last).to_have_text(("OK " if step else "")+oracle.answer)
            require(page.locator(".tool").count()==4 and all(mids) and len(set(mids))==len(attempts)==5,
                    "Wrong tool count, replay or repeated Message ID")
            if entry == "responses":
                expect(page.locator(".receipt").first).to_contain_text("工具开始事件省略")
            if entry == "native":
                # Reuse this exact session to prove clear-data is not a switch
                # to an empty history. The other protocol still tests reload.
                page.get_by_role("button", name=f"{len(rows)} 行数据").click()
                page.get_by_role("button", name="清除数据", exact=True).click()
                expect(page.locator(".tool pre")).to_have_count(0)
                page.get_by_role("button", name="仅用问答继续").click()
                expect(page.get_by_test_id("chat-assistant-message")).to_have_count(2)
                page.get_by_label("消息", exact=True).fill("Recall just the visible answer")
                page.get_by_role("button", name="发送", exact=True).click()
                expect(page.get_by_test_id("chat-turn-status").nth(2)).to_have_text("已完成", timeout=25000)
                expect(page.get_by_test_id("chat-assistant-message").last).to_have_text("CLEAN " + oracle.answer)
                require(oracle.steps == len(mids) == len(set(mids)) == len(attempts) == 6,
                        "Wrong post-clear delivery count")
            for attempt in attempts:
                headers = attempt.all_headers()
                require(headers.get("authorization") == "Bearer " + member.sdk.auth_token
                        and headers.get("x-xa-expected-key-id") == member.key
                        and headers.get("x-xa-expected-channel") == "economy"
                        and headers.get("x-xa-expected-authorization")
                        and not {"x-api-key", "cookie", "x-xa-login", "x-xa-csrf"}.intersection(headers),
                        "Wrong Agent credential or route")
                sessions.add(headers.get("x-xa-session-id"))
            require(len(sessions)==1 and all(sessions), "Agent session changed")
        finally:
            oracle.release.set()
            lab.sim.agent_task = None
            page.remove_listener("response",observe)
        for n, mid in enumerate(mids,1):
            row, mine = member.rows(mid)
            require(row["provider"]==HOST+"/free" and lab.roster()[row["workerId"]]=="free","Wrong Worker")
            path=BASE+"/usage/history?scope=me&messageId="+mid
            lab.run.wait_for(lambda: member.login.request(path)["rows"],6,"Missing Agent history")
            (line,)=member.login.request(path)["rows"]
            for call in (row,mine,line["call"]):
                verify_delivery(call,mid=mid,user=member.user,key=member.key,model=FLASH,channel="economy")
                require(call["entrypoint"]==entry and call["nativeStop"] and call["tokens"]["input"]==100+n
                        and call["tokens"]["output"]==10,"Unmatched per-step usage")
        # Personal confirmation uses the same IDs. A delayed ledger can be re-read without inference.
        for receipt in page.locator("details.receipt").all():
            receipt.locator("summary").click()
            button = receipt.get_by_role("button", name="核对消费")
            if button.is_visible():
                button.click()
        expect(page.locator(".receipt .step").filter(has_text="已确认平台交付")).to_have_count(len(mids))
        book[entry]=dict(requests=len(mids),tools=len(oracle.ids),followup=True,streamed=True,matched=len(mids))
    def inference_count():
        return sum(path in {BASE+"/v1/messages", BASE+"/v1/responses"} for path in lab.ui.writes)

    require(not any(p.startswith(BASE+"/keys") for p in lab.ui.writes[writes:]),
            "Guide did not reuse the issued Key")
    sends = inference_count()
    page.reload()
    expect(page.get_by_label("个人 Key 密钥", exact=True)).to_be_empty()
    expect(page.get_by_test_id("chat-assistant-message").last).to_have_text("OK "+oracle.answer)
    expect(page.get_by_role("button", name="仅用问答继续")).to_be_visible()
    require(inference_count() == sends and page.locator(".tool pre").count() == 0,
            "Refresh replayed work or restored tool data")
    # Reload has discarded the secret. Verify a different valid Bearer
    # cannot be paired with this Key even on a fresh text conversation.
    page.get_by_role("button", name="文本对话", exact=True).click()
    expect(page.get_by_label("使用个人 Key")).to_have_value(member.key)
    page.get_by_label("个人 Key 密钥", exact=True).fill(lab.me.sdk.auth_token)
    page.get_by_role("button", name="本次使用").click()
    page.get_by_label("消息", exact=True).fill("Check the selected Key")
    before = lab.sim.control()["recent"]
    with page.expect_response(lambda r: r.url == lab.ui.url + BASE + "/v1/responses") as denied:
        page.get_by_role("button", name="发送", exact=True).click()
    rejected = denied.value
    require(rejected.status == 403 and rejected.headers.get("x-xa-access-reason") == "key_mismatch"
            and "x-xa-message-id" not in rejected.headers and lab.sim.control()["recent"] == before,
            "Unexpected work with the wrong Bearer")
    lab.operations["clearedToolsConfirmed"] = True
    lab.operations["wrongBearerRejected"] = True
    page.context.close()
    lab.operations.pop("agentStep")
    lab.operations["browserAgent"]=book
