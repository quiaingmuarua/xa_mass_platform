"""Official SDK stream observations. No management credentials on the hourly path."""
import json
import re
import time
from uuid import uuid4

import anthropic
import httpx2 as httpx

from coding_budget import event
from coding_host import check
from evaluation_report import FLASH, digest, usage


def validate_identity(me, catalog, expected):
    check(me["userId"] == "llmci" and "chat.use" in me["role"]["permissions"]
          and not set(me["role"]["permissions"]).intersection(
              {"platform.manage","projects.manage","runtime.view","users.manage","workers.provide",
               "chat.members.create","customers.create","chat.customers.view"}) and not me["workerProvider"]
          and me["projectIds"] == ["chat"], "Wrong CI identity")
    check(catalog["enabled"] and catalog.get("consumptionEnabled") is True
          and set(catalog["models"]) == expected == set(catalog["playgroundModels"]),
          "Unexpected catalog")


def millis(start):
    return round((time.monotonic()-start)*1000)


class StreamObserver:
    def __init__(self, client, workers, ledger, executions, *, log=None, simulated=False):
        self.client = client
        self.workers = workers
        self.ledger = ledger
        self.executions = executions
        self.ids = set()
        self.log = log
        self.proof = "fixture" if simulated else "runtimeLog" if log else "publicContract"

    def headers(self, row, response):
        row["http"] = response.status_code
        message = response.headers.get("X-XA-Message-Id")
        worker = response.headers.get("X-XA-Worker-Id")
        if message:
            check(re.fullmatch(r"[0-9a-f-]{36}", message) and message not in self.ids, "Bad message identity")
            self.ids.add(message)
            row["messageIdSha256"] = digest(message)
        if worker:
            key = digest(worker)
            if key not in self.workers or self.workers[key]["model"] != row["model"]:
                # Preserve a safe join key, without assigning a Worker or Provider to invalid evidence.
                row["unverifiedWorkerIdSha256"] = key
                row["bindingError"] = "unknown_worker" if key not in self.workers else "model_mismatch"
                raise ValueError("Unexpected Worker")
            row.update(workerIdSha256=key, **self.workers[key])
        if row["http"] == 200:
            check(message and worker, "Missing binding")
        return message, worker

    def call(self, task, turn, model, messages, tools=None):
        limit = 2048 if model == FLASH else 32
        options = {}
        if tools:
            options.update(thinking={"type": "disabled"}, tools=tools, tool_choice=dict(
                type="tool", name=tools[turn-1]["name"]))
        row = dict(task=task, turn=turn, model=model, terminal="evidence_invalid", http=None,
                   firstDeltaMillis=None, firstTextMillis=None, responseModel=None, messageStop=False,
                   stopReason=None, tools=[], toolFragments=0, receiptVerified=None, evidence=self.proof,
                   inputBytes=len(json.dumps(messages, ensure_ascii=False, default=lambda m: m.model_dump()).encode()))
        self.ledger.reserve(model, task, turn, limit)
        self.executions.append(row)
        started = time.monotonic()
        try:
            with self.client.messages.stream(model=model, messages=messages, max_tokens=limit, **options) as stream:
                mid, wid = self.headers(row, stream.response)
                fragments = []
                for item in stream:
                    kind = item.type
                    if kind not in ("message_start", "content_block_start", "content_block_delta",
                                    "message_delta", "message_stop"):
                        continue
                    data = item.model_dump(exclude_unset=True)
                    event(row, data, millis(started), evaluation=True)
                    if kind == "content_block_delta" and data["delta"].get("partial_json"):
                        fragments.append(data["delta"]["partial_json"])
                    if kind == "message_delta":
                        usage(row, data.get("usage") or {})
                    if kind == "message_stop":
                        row["elapsedMillis"] = millis(started)
                if not row["messageStop"]:
                    row["terminal"] = "incomplete_stream"
                    return None
                msg = stream.get_final_message()
                check(row["responseModel"] and row["stopReason"] and msg.stop_reason == row["stopReason"],
                      "Malformed terminal")
                if self.log:
                    record = f"Messages verified messageId={mid} model={model} workerId={wid} upstreamStatus=200"
                    row["receiptVerified"] = record in self.log.read_text(encoding="utf-8")
                    check(row["receiptVerified"], "Missing Runtime receipt")
                row["terminal"] = "complete"
                row["toolFragments"] = len(fragments)
                calls = [b for b in msg.content if b.type == "tool_use"]
                if len(calls) == 1 and fragments:
                    try:
                        row["toolInputVerified"] = json.loads("".join(fragments)) == calls[0].input
                    except json.JSONDecodeError:
                        row["toolInputVerified"] = False
                return msg
        except anthropic.APIStatusError as exc:
            if row["http"] == 200:
                row["terminal"] = "incomplete_stream"
                return None
            self.headers(row, exc.response)
            row["terminal"] = ("admission_failed" if exc.status_code in (400, 401, 403) and not row.get("workerIdSha256")
                               else "upstream_failed" if row.get("workerIdSha256") else "binding_failed")
            check(exc.status_code not in (401, 403), "Authentication failure")
        except (anthropic.APIError, httpx.HTTPError, json.JSONDecodeError):
            row["terminal"] = "incomplete_stream" if row["http"] else "submission_unknown"
        finally:
            row.setdefault("elapsedMillis", millis(started))
            row.pop("inputTokens", None)
            row.pop("outputTokens", None)
            for k in ("cache_creation_input_tokens", "cache_read_input_tokens"):
                if type(row.get(k)) is not int:
                    row[k] = None


def scripted(cases):
    def provide(send, body):
        messages = body["messages"]
        case = cases[messages[0]["content"].split()[1].rstrip(".")]
        name = body["tool_choice"]["name"]
        send("content_block_start", index=0, content_block=dict(type="tool_use", id="tool_" + uuid4().hex,
                                                              name=name, input={}))
        encoded = json.dumps(case.scripted_answer(messages))
        for part in (encoded[:7], encoded[7:]):
            send("content_block_delta", index=0, delta=dict(type="input_json_delta", partial_json=part))
        return True
    return provide


def offline_transport(cases):
    """Small protocol fixture for deterministic report and accounting tests, no live binding claims."""
    def respond(request):
        body = json.loads(request.content)
        events = []

        def send(kind, **data):
            events.append(f"event: {kind}\ndata: {json.dumps(dict(type=kind, **data))}\n\n")
        send("message_start", message=dict(id="msg_control", type="message", role="assistant", model=FLASH,
             content=[], stop_reason=None, stop_sequence=None, usage=dict(input_tokens=10, output_tokens=0)))
        scripted(cases)(send, body)
        send("content_block_stop", index=0)
        send("message_delta", delta=dict(stop_reason="tool_use", stop_sequence=None),
             usage=dict(input_tokens=50, output_tokens=20, cache_creation_input_tokens=0,
                        cache_read_input_tokens=64 if len(body["messages"]) > 1 else 0))
        send("message_stop")
        return httpx.Response(200, text="".join(events), headers={"content-type": "text/event-stream",
                              "X-XA-Message-Id": str(uuid4()), "X-XA-Worker-Id": "fixture"})
    return httpx.MockTransport(respond)
