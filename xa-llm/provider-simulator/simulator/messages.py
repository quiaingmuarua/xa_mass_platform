"""The supported Messages subset. No conversation, prompts or tool arguments are retained."""

from dataclasses import dataclass
import json
import select
import socket
from time import monotonic_ns

from .accounts import MODELS, Problem, integer

TOOL = "fake_lookup"
MAX_EXECUTION = 180


def encode(value):
    return json.dumps(value, ensure_ascii=False, allow_nan=False, separators=(",", ":")).encode()


def require(ok):
    if not ok:
        raise Problem(400, "invalid_request")


@dataclass(frozen=True)
class Turn:
    limit: int
    tool: bool


def validate(call, body, length):
    model = body.get("model")
    if isinstance(model, str) and model in MODELS:
        call.model = model
    else:
        raise Problem(400, "unknown_model")
    stream = body.get("stream", False)
    require(type(stream) is bool)
    call.stream = stream
    limit = integer(body.get("max_tokens"), 1, 2**31 - 1)
    messages = body.get("messages")
    require(isinstance(messages, list) and 1 <= len(messages) <= 2048)
    pending = None
    for item in messages:
        require(isinstance(item, dict) and item.get("role") in ("user", "assistant"))
        blocks = item.get("content")
        if isinstance(blocks, str):
            require(bool(blocks) and pending is None)
            continue
        require(isinstance(blocks, list) and blocks)
        for block in blocks:
            require(isinstance(block, dict))
            kind = block.get("type")
            if kind == "text":
                require(isinstance(block.get("text"), str))
            elif kind == "tool_use":
                require(
                    item["role"] == "assistant"
                    and block.get("name") == TOOL
                    and pending is None
                    and isinstance(block.get("id"), str)
                    and block["id"]
                    and isinstance(block.get("input"), dict)
                )
                pending = block["id"]
            elif kind == "tool_result":
                require(item["role"] == "user" and pending is not None and block.get("tool_use_id") == pending)
                pending = None
            else:
                raise Problem(400, "unsupported_block")
    require(messages[-1]["role"] == "user" and pending is None)
    tools = body.get("tools", [])
    require(
        isinstance(tools, list) and all(isinstance(t, dict) and isinstance(t.get("name"), str) for t in tools)
    )
    last = messages[-1]["content"]
    answered = isinstance(last, list) and any(b["type"] == "tool_result" for b in last)
    call.input = (length + 3) // 4
    return Turn(limit, not answered and any(t["name"] == TOOL for t in tools))


class Deadline(Exception):
    pass


class Writer:
    def __init__(self, handler, call):
        self.handler = handler
        self.call = call
        self.deadline = monotonic_ns() + MAX_EXECUTION * 1_000_000_000

    def wait(self, ms):
        # Detect a consumer leaving even during a long first-byte delay or a stalled stream.
        target = min(self.deadline, monotonic_ns() + ms * 1_000_000)
        sock = self.handler.connection
        while True:
            now = monotonic_ns()
            if now >= self.deadline:
                raise Deadline()
            if self.handler.server.stopping.is_set():
                raise ConnectionAbortedError()
            left = max(0, target - now) / 1e9
            if select.select([sock], [], [], min(left, 0.1))[0]:
                if not sock.recv(1, socket.MSG_PEEK):
                    raise ConnectionAbortedError()
                # Requests are served on single-use connections, never pipelined.
                raise ConnectionAbortedError()
            if left == 0:
                return

    def event(self, kind, **fields):
        data = encode(dict(type=kind, **fields))
        self.handler.wfile.write(b"event: " + kind.encode() + b"\ndata: " + data + b"\n\n")
        self.handler.wfile.flush()

    def reply(self, turn, model):
        call = self.call
        if call.fault == "after_error":
            raise Problem(503, "after_error")
        if call.fault == "disconnect":
            call.result = "disconnect"
            return
        if call.fault == "timeout":
            self.wait(MAX_EXECUTION * 1000)
        tool = call.tool and turn.tool
        count = 1 if tool else min(model.chunks, turn.limit)
        reason = "tool_use" if tool else "max_tokens" if count < model.chunks else "end_turn"
        content = (
            dict(type="tool_use", id="toolu_" + call.id[4:], name=TOOL, input={"query": "example"})
            if tool
            else None
        )
        parts = [f"模拟回复 · {call.model} · {call.id[-8:]}"] + [f" {i}" for i in range(2, count + 1)]
        message = dict(
            id=call.id,
            type="message",
            role="assistant",
            model=call.model,
            content=[],
            stop_reason=None,
            stop_sequence=None,
            usage=dict(input_tokens=call.input, output_tokens=0),
        )
        if call.fault == "cache_read":
            message["usage"]["cache_read_input_tokens"] = 7
        if not call.stream:
            self.wait(model.firstMs + (count - 1) * model.intervalMs)
            message.update(content=[content or dict(type="text", text="".join(parts))], stop_reason=reason)
            message["usage"]["output_tokens"] = count
            self.handler.json(200, message)
            call.first_ms = call.ms()
            call.output = count
        else:
            self.handler.start_response(200, "text/event-stream")
            self.event("message_start", message=message)
            block = dict(content, input={}) if tool else dict(type="text", text="")
            self.event("content_block_start", index=0, content_block=block)
            for i in range(count):
                self.wait(model.firstMs if i == 0 else model.intervalMs)
                delta = (
                    dict(type="input_json_delta", partial_json=encode(content["input"]).decode())
                    if tool
                    else dict(type="text_delta", text=parts[i])
                )
                self.event("content_block_delta", index=0, delta=delta)
                call.output = i + 1
                if i == 0:
                    call.first_ms = call.ms()
                    if call.fault in ("stream_drop", "stream_error"):
                        if call.fault == "stream_error":
                            self.event("error", error=dict(type="api_error", message="Simulated stream failure"))
                        call.result = call.fault
                        return
            self.event("content_block_stop", index=0)
            self.event(
                "message_delta",
                delta=dict(stop_reason=reason, stop_sequence=None),
                usage={} if call.fault == "missing_final_usage" else dict(output_tokens=call.output),
            )
            self.event("message_stop")
        call.result = "completed"
