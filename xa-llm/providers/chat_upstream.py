"""Loopback model for the Preview Chat Workers. All conversation context arrives with the turn."""
from __future__ import annotations

import hashlib
import hmac
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import re
import select
import socket
import sys
import tempfile
import threading
import time
import uuid


def digest(text):
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def atomic_json(path, value):
    with tempfile.NamedTemporaryFile(dir=path.parent, mode="w", encoding="utf-8", delete=False) as temporary:
        json.dump(value, temporary, ensure_ascii=False)
    os.replace(temporary.name, path)


def answer(messages):
    last = messages[-1]["content"]
    colors = re.compile("蓝色|绿色|红色|黄色|橙色|紫色")
    for message in reversed(messages):
        if message["role"] == "user" and (color := colors.search(message["content"])):
            if message is messages[-1]:
                return f"好的，我记住了{color.group()}。"
            return f"你之前说的是{color.group()}。"
    if len(messages) > 1:
        return f"这段对话里，你先说了「{messages[0]['content'][:80]}」。我收到你的追问了。"
    return f"收到：「{last[:120]}」。你可以告诉我一个颜色，再问问我记住了什么。"


class Upstream(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def do_GET(self):
        if self.path != "/health":
            self.send_error(404)
            return
        if self.server.probe and (self.server.probe / "hold-health").exists():
            self.send_error(503)
            return
        body = b'{"status":"ok"}'
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_POST(self):
        if self.path.partition("?")[0] != "/v1/messages":
            self.send_error(404)
            return
        supplied = self.headers.get("Authorization", "").encode()
        alias = next((name for name, key in self.server.keys.items()
                      if hmac.compare_digest(supplied, ("Bearer " + key).encode())), None)
        if alias is None:
            self.send_error(401)
            return
        try:
            length = int(self.headers.get("Content-Length", "0"))
            if not 0 < length <= 256 * 1024:
                raise ValueError()
            body = json.loads(self.rfile.read(length))
            messages = body["messages"]
            if (body.get("model") != self.server.model or not isinstance(body.get("stream", False), bool)
                    or not isinstance(messages, list) or not 1 <= len(messages) <= 17
                    or not all(isinstance(m, dict) and m.get("role") in ("user", "assistant") for m in messages)
                    or messages[-1]["role"] != "user"):
                raise ValueError()
            # Native Messages clients may send either strings or text content blocks.
            for message in messages:
                content = message["content"]
                if isinstance(content, str):
                    continue
                if not (isinstance(content, list) and content and
                        all(isinstance(block, dict) and block.get("type") == "text" and
                            isinstance(block.get("text"), str) for block in content)):
                    raise ValueError()
                message["content"] = "".join(block["text"] for block in content)
        except (ValueError, KeyError, TypeError):
            self.send_error(400)
            return

        probe = self.server.probe
        plan = {}
        if probe:
            hashes = [digest(m["content"]) for m in messages]
            name = hashes[-1]
            plan_file = probe / f"{name}.json"
            if plan_file.exists():
                plan = json.loads(plan_file.read_text(encoding="utf-8"))
            receipt_path = probe / f"{name}.receipt.json"
            with self.server.lock:
                count = self.server.counts.get(name, 0) + 1
                self.server.counts[name] = count
            receipt = dict(alias=alias, roles=[m["role"] for m in messages], hashes=hashes, requests=count,
                           streamId=self.headers.get("X-Stream-Id"))

        def observed(state):
            if probe:
                atomic_json(receipt_path, dict(receipt, state=state))

        if "error" in plan:
            observed("error")
            self.send_response(503)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(json.dumps({"error": {"message": plan["error"]}}, ensure_ascii=False).encode())
            return
        reply = plan.get("reply", answer(messages))
        message = dict(id="msg_" + uuid.uuid4().hex, type="message", role="assistant", model=self.server.model,
                       content=[], stop_reason=None, stop_sequence=None, usage=dict(input_tokens=1, output_tokens=0))
        if not body.get("stream"):
            message.update(content=[dict(type="text", text=reply)], stop_reason="end_turn")
            message["usage"]["output_tokens"] = 1
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(json.dumps(message).encode())
            observed("completed")
            return
        split = max(1, len(reply) // 2)
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream; charset=utf-8")
        self.end_headers()
        try:
            self.event("message_start", message=message)
            self.event("content_block_start", index=0, content_block=dict(type="text", text=""))
            self.delta(reply[:split])
            observed("first")
            if plan.get("holdAfterFirst"):
                until = time.monotonic() + 7
                while not (probe / f"{name}.release").exists():
                    if time.monotonic() >= until:
                        observed("expired")
                        return
                    if select.select([self.connection], [], [], .02)[0] and not self.connection.recv(1, socket.MSG_PEEK):
                        observed("cancelled")
                        return
                    if plan.get("continueWriting"):
                        self.event("ping")
            else:
                time.sleep(.12)
            if plan.get("truncate"):
                observed("truncated")
                return
            if reply[split:]:
                self.delta(reply[split:])
            self.event("content_block_stop", index=0)
            self.event("message_delta", delta=dict(stop_reason="end_turn", stop_sequence=None), usage=dict(output_tokens=1))
            self.event("message_stop")
            self.wfile.flush()
            observed("completed")
        except (BrokenPipeError, ConnectionResetError):
            observed("cancelled")

    def delta(self, text):
        self.event("content_block_delta", index=0, delta=dict(type="text_delta", text=text))

    def event(self, kind, **fields):
        payload = json.dumps(dict(type=kind, **fields), ensure_ascii=False)
        self.wfile.write(f"event: {kind}\ndata: {payload}\n\n".encode())
        self.wfile.flush()


def main():
    config = json.loads(Path(sys.argv[1]).read_text(encoding="utf-8"))
    with ThreadingHTTPServer(("127.0.0.1", config.get("port", 0)), Upstream) as server:
        server.keys = config["keys"]
        server.model = config.get("model", "preview-chat")
        server.probe = Path(config["probe"]) if "probe" in config else None
        server.counts, server.lock = {}, threading.Lock()
        atomic_json(Path(sys.argv[2]), {"port": server.server_port})
        server.serve_forever()


if __name__ == "__main__":
    main()
