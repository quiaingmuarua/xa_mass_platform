"""Test-only admission in front of the packaged HTTPS fixture. Never connects to a model."""
from contextlib import contextmanager
from hashlib import sha256
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
import re
import socketserver
import ssl
import threading
import time

from coding_host import HOST, MODELS, check

LIMITS = {"deepseek-tools": 2, "claude-code": 8}
PATH = "/api/v1/llm/v1/messages"


class Budget:
    """One exclusive run per case. Unknown outcomes are spent and seal the case."""
    def __init__(self, directory, case, *, public=False, pi=False):
        self.case = case
        self.public = public
        self.limit = 20 if public and case == "deepseek-tools" else LIMITS[case]
        self.pi = pi
        self.session = None
        if pi:
            check(case == "claude-code" and not public, "Pi requires isolated Claude Code")
            self.limit = 24
        self.parallel = 2 if public and case == "deepseek-tools" else 1
        self.lock = threading.Lock()
        self.used = set()
        self.failed = False
        self.busy = 0
        self.rows = []
        self.rejected = []
        directory.mkdir(mode=0o700, parents=True, exist_ok=True)
        self.journal = directory / (case + ".jsonl")
        # Never reinitialize an existing run, even after a crash before the first response.
        with self.journal.open("x") as f:
            f.write(json.dumps(dict(case=case, limit=self.limit)) + "\n")
            f.flush()
            os.fsync(f.fileno())
        fd = os.open(directory, os.O_RDONLY)
        try:
            os.fsync(fd)
        finally:
            os.close(fd)

    def reserve(self, body, headers):
        with self.lock:
            parsed = json.loads(body)
            check(isinstance(parsed, dict) and isinstance(parsed.get("messages"), list), "Invalid request")
            model = MODELS[self.case]
            check(parsed["model"] == model and parsed["stream"] is True, "Unexpected model or non-streaming call")
            check(headers.get("x-stainless-retry-count", "0") == "0", "Automatic retry")
            if self.case == "deepseek-tools":
                check(0 < parsed["max_tokens"] <= (2048 if self.public else 512) and parsed["thinking"] == {"type": "disabled"},
                      "DeepSeek generation limits")
            else:
                check(headers.get("x-claude-code-session-id") and headers.get("user-agent"), "Missing CLI session")
                if self.pi:
                    session = headers["x-claude-code-session-id"]
                    check(headers["user-agent"].startswith("claude-cli/") and self.session in (None, session),
                          "Changed CLI session")
                    self.session = session
            fingerprint = sha256(json.dumps(parsed["messages"], sort_keys=True).encode()).hexdigest()
            check(not self.failed and self.busy < self.parallel and fingerprint not in self.used and len(self.used) < self.limit,
                  "Duplicate, concurrent, failed or exhausted request")
            self.busy += 1
            self.used.add(fingerprint)
            row = dict(number=len(self.used), model=model, host=HOST, inputBytes=len(body), http=None,
                       messageId=None, workerIdSha256=None, responseModel=None, inputTokens=None, outputTokens=None,
                       firstDeltaMillis=None, firstTextMillis=None, stopReason=None, messageStop=False,
                       receiptVerified=False, tools=[], terminal="unknown")
            self.rows.append(row)
            with self.journal.open("a") as f:
                f.write(json.dumps(dict(reserved=len(self.used), model=model, fingerprint=fingerprint)) + "\n")
                f.flush()
                os.fsync(f.fileno())
            return row

    def summary(self):
        return dict(case=self.case, limit=self.limit, reserved=len(self.used), remaining=self.limit-len(self.used),
                    blocked=self.rejected, closed=True)


def event(row, data, millis, *, evaluation=False, pi=False):
    kind = data["type"]
    if kind == "message_start":
        message = data["message"]
        name = message["model"]
        check(re.fullmatch(r"[A-Za-z0-9_./:-]{1,128}", name), "Unexpected response model")
        row["responseModel"] = name
        if pi:
            for field in ("cache_read_input_tokens", "cache_creation_input_tokens"):
                row[field] = message["usage"].get(field)
        row["inputTokens"] = message["usage"]["input_tokens"]
    if kind == "content_block_start" and data["content_block"]["type"] == "tool_use":
        name = data["content_block"]["name"]
        if evaluation:
            row["tools"].append(name if name in ("read_test_failure", "read_transactions", "submit_fix",
                                                 "submit_reconciliation") else "unexpected")
        else:
            tools = ("Grep", "Glob", "Read", "Edit") if pi else ("read_test_failure", "read_source", "submit_fix", "Read", "Edit")
            check(name in tools, "Unexpected tool")
            if pi:
                row["toolIndex"] = data["index"]
            row["tools"].append(name)
    if kind == "content_block_delta":
        delta = data["delta"]
        if row["firstDeltaMillis"] is None and any(delta.get(k) for k in ("text", "partial_json", "thinking")):
            row["firstDeltaMillis"] = millis
        if row["firstTextMillis"] is None and delta.get("text"):
            row["firstTextMillis"] = millis
    if pi and kind == "content_block_stop" and data["index"] == row.get("toolIndex"):
        row.pop("toolIndex")
        row.setdefault("toolsReadyMillis", []).append(millis)
    if kind == "message_delta":
        reason = data["delta"].get("stop_reason")
        check(isinstance(reason, str) and re.fullmatch("[a-z_]{1,48}", reason), "Invalid stop reason")
        row["stopReason"] = reason
        final = data.get("usage") or {}
        row["outputTokens"] = final.get("output_tokens")
        if "input_tokens" in final:
            row["inputTokens"] = final["input_tokens"]
        for key in ("cache_read_input_tokens", "cache_creation_input_tokens"):
            if key in final:
                row[key] = final[key]
    if kind == "message_stop":
        row["messageStop"] = True
    if kind == "error":
        row["terminal"] = "stream_error"
    usage = (data.get("message") or data).get("usage") or {}
    billing = (usage.get("opencode") or {}).get("billing_source")
    if billing:
        check(billing == "go", "Unexpected billing")
        row["billing"] = "go"


@contextmanager
def admission(gate, key, budget, workers, log, bridge=None, *, public_key=None):
    """Keep the CLI in a networkless container. Its only socket leads to this observer."""
    check(bool(public_key) == budget.public, "Wrong admission mode")
    context = ssl.create_default_context(cafile=None if public_key else str(gate.ca_file))

    class Guard(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def do_POST(self):
            self.connection.settimeout(80)
            try:
                check(self.path in (PATH, PATH + "?beta=true"), "Unknown path")
                check(self.headers.get_all("Authorization") == ["Bearer " + key], "Unknown caller")
                size = int(self.headers["Content-Length"])
                check(0 < size <= (2097152 if budget.pi else 262144) and not self.headers.get("Transfer-Encoding"), "Request size")
                body = self.rfile.read(size)
                check(len(body) == size, "Incomplete request")
                row = budget.reserve(body, self.headers)
            except (ValueError, TypeError, KeyError, OSError) as err:
                budget.rejected.append(str(err) if type(err) is ValueError and str(err) in (
                    "Unknown path", "Unknown caller", "Request size", "Missing CLI session",
                    "Automatic retry", "Unexpected model or non-streaming call") else "denied")
                self.send_error(403)
                return
            start = time.monotonic()
            def ms():
                return round((time.monotonic() - start) * 1000)

            conn = http.client.HTTPSConnection("staging.xamass.net" if public_key else "localhost",
                                                443 if public_key else gate.config.https_port, context=context, timeout=76)
            try:
                headers = {n: v for n, v in self.headers.items() if n.lower() in
                           ("authorization", "content-type", "anthropic-version", "anthropic-beta",
                            "x-claude-code-session-id", "x-opencode-session", "user-agent", "accept")}
                if public_key:
                    headers = {k: v for k, v in headers.items() if k.lower() != "authorization"}
                    headers["Authorization"] = "Bearer " + public_key
                conn.request("POST", self.path, body, headers)
                with conn.getresponse() as response:
                    row["http"] = response.status
                    message = response.getheader("X-XA-Message-Id")
                    worker = response.getheader("X-XA-Worker-Id")
                    if message and re.fullmatch(r"[a-f0-9-]{36}", message):
                        row["messageId"] = message
                    if worker:
                        digest = sha256(worker.encode()).hexdigest()
                        identity = digest if public_key else worker
                        check(identity in workers, "Misrouted")
                        row.update(workerIdSha256=digest, **workers[identity])
                    check(response.status == 200 and worker and row["messageId"], "Missing successful binding")
                    if budget.pi:
                        selection = response.getheader("X-XA-Selection")
                        check(not response.getheader("X-XA-Provider") and not response.getheader("X-XA-Preferred-Provider")
                              and selection == ("initial" if row["number"] == 1 else "reused"),
                              "Wrong Pi affinity or disclosed Provider")
                        row.update(selection=selection)
                    self.send_response(200)
                    for header in ("Content-Type", "X-XA-Message-Id", "X-XA-Worker-Id", "request-id"):
                        if response.getheader(header):
                            self.send_header(header, response.getheader(header))
                    self.end_headers()
                    fields = []
                    for line in response:
                        if line.startswith(b"data:"):
                            fields.append(line[5:].strip())
                        if not line.strip() and fields:
                            event(row, json.loads(b"\n".join(fields)), ms(), pi=budget.pi)
                            fields.clear()
                            if row["messageStop"]:
                                record = f"Messages verified messageId={message} model={row['model']} workerId={worker} upstreamStatus=200"
                                row["receiptVerified"] = (log(record) if public_key else
                                                          log.read_text(encoding="utf-8").count(record) == 1)
                                check(row["receiptVerified"] and row["stopReason"] and row["terminal"] == "unknown",
                                      "Unconfirmed execution")
                                row["terminal"] = "complete"
                        self.wfile.write(line)
            except Exception as error:
                row.update(error=type(error).__name__, terminal="failed")
                if row["http"] != 200 or not row["workerIdSha256"]:
                    self.send_error(400)
            finally:
                conn.close()
                row["elapsedMillis"] = ms()
                with budget.lock:
                    budget.busy -= 1
                    if row["terminal"] != "complete":
                        budget.failed = True

    if bridge:
        class LocalSocket(socketserver.ThreadingMixIn, socketserver.UnixStreamServer):
            daemon_threads = False

        server = LocalSocket(str(bridge), Guard)
        bridge.chmod(0o666)  # Containing directory is private, only this socket is mounted.
    else:
        server = ThreadingHTTPServer(("127.0.0.1", 0), Guard)
        server.daemon_threads = False
    with server:
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield None if bridge else f"http://127.0.0.1:{server.server_port}/api/v1/llm"
        finally:
            server.shutdown()
            thread.join()
