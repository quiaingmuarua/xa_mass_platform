"""Official clients through the packaged Runtime and a separate candidate Host."""
from contextlib import contextmanager, nullcontext
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import shutil
import ssl
import subprocess
import threading
import time
import uuid

from candidate_host import stop_process

MODEL = "claude-haiku-5-5"
FIXTURE_MODEL = "google/models/gemini-flash-lite-latest"
GO = "https://opencode.ai/inference/go/anthropic/v1/messages"


def check(ok, reason):
    if not ok:
        raise RuntimeError(reason)


@contextmanager
def upstream(gate, token, marker, *, capacity=None):
    """Only synthetic inputs. Force transport boundaries inside native events."""
    requests = []
    closed = threading.Event()
    release = threading.Event()

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def do_POST(self):
            body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            if (self.headers.get("Authorization") != "Bearer " + token
                    or self.headers.get("x-api-key") or not self.headers.get("anthropic-version")
                    or (capacity is None and (body["model"] != FIXTURE_MODEL or not self.headers.get("x-opencode-session")))):
                self.send_error(403)
                return
            requests.append(body)
            case = body["messages"][-1]["content"]
            if capacity is None:
                self.respond(body, case, None)
            else:
                with capacity.call(body["model"], case) as slot:
                    self.respond(body, case, slot)

        def respond(self, body, case, slot):
            if case == "reject":
                self.send_error(429)
                return
            message = dict(id="msg_fixture", type="message", role="assistant", model=body["model"],
                           content=[], stop_reason=None, stop_sequence=None,
                           usage=dict(input_tokens=2, output_tokens=0))
            if case == "reported-name":
                message["model"] = "origin-reported-name"
            stream = body.get("stream")
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream" if stream else "application/json")
            self.send_header("request-id", "req_fixture")
            self.end_headers()
            if not stream:
                message.update(content=[dict(type="text", text="OK")], stop_reason="end_turn")
                self.wfile.write(json.dumps(message).encode())
                return

            def send(kind, **values):
                data = json.dumps(dict(type=kind, **values), ensure_ascii=False)
                raw = ("event: " + kind + "\r\ndata: " + data + "\r\n\r\n").encode()
                self.wfile.write(raw[:11])
                self.wfile.write(raw[11:])
            try:
                send("message_start", message=message)
                tool = case == "tool"
                if tool:
                    if self.path != "/v1/messages?beta=true" or self.headers.get("anthropic-beta") != "fixture":
                        return
                    send("content_block_start", index=0, content_block=dict(type="tool_use", id="tool_1", name="read", input={}))
                    send("content_block_delta", index=0, delta=dict(type="input_json_delta", partial_json='{"n":1}'))
                else:
                    send("content_block_start", index=0, content_block=dict(type="text", text=""))
                    send("content_block_delta", index=0, delta=dict(type="text_delta", text="首段"))
                    if slot is not None:
                        while not slot.release.wait(.08):
                            send("ping")
                    if case == "eof":
                        return
                    if case == "stop":
                        for _ in range(200):
                            time.sleep(.05)
                            send("ping")
                        return
                    if case == marker:
                        if not release.wait(4):
                            return
                        time.sleep(10.5)  # Beyond both the old lease and the old HTTP session deadline.
                send("content_block_stop", index=0)
                send("message_delta", delta=dict(stop_reason="tool_use" if tool else "end_turn", stop_sequence=None),
                     usage=dict(output_tokens=1))
                send("message_stop")
                if slot is not None:
                    slot.outcome = "complete"
            except (BrokenPipeError, ConnectionResetError, ssl.SSLError):
                if slot is not None:
                    slot.outcome = "closed"
                if case == "stop":
                    closed.set()

    with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as http:
        tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        tls.load_cert_chain(gate.certificate, gate.directory / "server.key")
        http.socket = tls.wrap_socket(http.socket, server_side=True)
        thread = threading.Thread(target=http.serve_forever, daemon=True)
        thread.start()
        try:
            yield f"https://127.0.0.1:{http.server_port}/v1/messages", (requests, closed, release)
        finally:
            release.set()
            http.shutdown()
            thread.join(5)


def claude_code(work, gate, key, base, worker, evidence):
    home = work / "code"
    home.mkdir()
    expected = secrets.token_hex(8)
    (home / "sample.py").write_text("BUILD = " + repr(expected) + "\n")
    # No developer settings, login, MCP servers or access to the repository.
    env = dict(PATH=os.environ["PATH"], HOME=str(home), CLAUDE_CONFIG_DIR=str(home / ".config"),
               ANTHROPIC_BASE_URL=base, ANTHROPIC_AUTH_TOKEN=key, ANTHROPIC_MODEL=MODEL,
               NODE_EXTRA_CA_CERTS=str(gate.ca_file), CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC="1",
               ANTHROPIC_DEFAULT_SONNET_MODEL=MODEL, ANTHROPIC_DEFAULT_HAIKU_MODEL=MODEL,
               ANTHROPIC_DEFAULT_OPUS_MODEL=MODEL)
    cmd = ["claude", "-p", "Use Read on sample.py and return only the exact BUILD string.",
           "--model", MODEL, "--tools", "Read", "--allowedTools", "Read", "--max-turns", "3",
           "--no-session-persistence", "--strict-mcp-config", "--output-format", "stream-json", "--verbose"]
    log = work / "server.log"
    offset = log.stat().st_size
    result = subprocess.run(cmd, cwd=home, env=env, capture_output=True, text=True, timeout=160)
    rows = [json.loads(line) for line in result.stdout.splitlines() if line.startswith("{")]
    blocks = [b for r in rows for b in r.get("message", {}).get("content", []) if isinstance(b, dict)]
    calls = {b["id"] for b in blocks if b.get("type") == "tool_use" and b.get("name") == "Read"}
    returned = any(b.get("tool_use_id") in calls and not b.get("is_error") for b in blocks if b.get("type") == "tool_result")
    with log.open("rb") as stream:
        stream.seek(offset)
        verified = sum("Messages verified" in line and worker in line and MODEL in line for line in stream.read().decode().splitlines())
    evidence["claudeCode"] = dict(exit=result.returncode, readCalls=len(calls), toolResult=returned,
                                  verifiedRequests=verified, version=next((r.get("claude_code_version") for r in rows
                                                                           if r.get("type") == "system"), None))
    check(result.returncode == 0 and returned and verified >= 2 and
          any(expected in r.get("result", "") for r in rows if r.get("type") == "result"), "Claude Code tool round trip")


def exercise(work, run, gate, worker, marker, fixture, evidence):
    import anthropic
    model = FIXTURE_MODEL if fixture else MODEL
    base = run.url + "/api/v1/llm"
    key = run.consumer_key
    headers = {"user-agent": "xa-llm-personal-code-review/1.0", "x-opencode-session": str(uuid.uuid4())}
    evidence.update(sdk=anthropic.__version__, workerId=worker, model=model)
    with anthropic.Anthropic(base_url=base, auth_token=key, default_headers=headers, max_retries=0, timeout=75) as client:
        def request(content, stream=False, **kw):
            return dict(model=model, messages=[{"role": "user", "content": content}], max_tokens=256, stream=stream, **kw)

        def verified(headers):
            check(headers.get("x-xa-worker-id") == worker and headers.get("x-xa-message-id"), "Wrong Messages Worker")

        evidence["stage"] = "json"
        started = time.monotonic()
        response = client.messages.with_raw_response.create(**request("Review Python 'def add(a,b): return a-b'. Return corrected code only."))
        verified(response.headers)
        message = response.parse()
        check(message.content and message.stop_reason and message.model == model, "Invalid JSON completion")
        evidence["json"] = dict(responseModel=message.model, reason=message.stop_reason, tokens=message.usage.output_tokens,
                                elapsedMillis=round(1000 * (time.monotonic() - started)))
        evidence["stage"] = "stream"
        started = time.monotonic()
        with client.messages.stream(model=model, max_tokens=256, messages=[dict(role="user", content=marker if fixture else
                "In Python, write a one-line function that sums a list of integers. Return only code.")]) as stream:
            verified(stream.response.headers)
            first = next(stream.text_stream)
            elapsed = round(1000 * (time.monotonic() - started))
            if fixture:
                fixture[2].set()
            final = stream.get_final_message()
        check(first and final.stop_reason and final.model == model, "Invalid stream completion")
        evidence["stream"] = dict(firstMillis=elapsed, elapsedMillis=round(1000 * (time.monotonic() - started)),
                                  responseModel=final.model, reason=final.stop_reason, tokens=final.usage.output_tokens)
        if not fixture:
            for item, name in ((message, "json"), (final, "stream")):
                billing = (getattr(item.usage, "opencode", None) or {}).get("billing_source")
                if billing:
                    check(billing == "go", "Unexpected billing source")
                    evidence[name]["billing"] = billing
            evidence["stage"] = "claude-code"
            claude_code(work, gate, key, base, worker, evidence)
        else:
            requests, closed, _ = fixture
            check(first == "首段" and evidence["stream"]["elapsedMillis"] > 10000, "Long streaming call")
            evidence["stage"] = "tools"
            tools = [dict(name="read", input_schema={"type": "object"})]
            with client.messages.stream(model=model, messages=[dict(role="user", content="tool")],
                                       max_tokens=32, tools=tools, extra_headers={"anthropic-beta": "fixture"},
                                       extra_query={"beta": "true"}) as stream:
                tool = stream.get_final_message()
            check(tool.stop_reason == "tool_use" and tool.content[0].input == {"n": 1}, "Missing tool input")
            follow = request("tool")
            follow["messages"].extend([dict(role="assistant", content=tool.content), dict(role="user",
                    content=[dict(type="tool_result", tool_use_id="tool_1", content=marker)])])
            client.messages.create(**follow)
            check(requests[-1]["messages"][-1]["content"][0]["content"] == marker, "Missing tool result")
            evidence["stage"] = "errors"
            for values, code in [(dict(request("wrong"), model="not-declared"), 400), (request("reject"), 429)]:
                try:
                    client.messages.create(**values)
                    raise RuntimeError("Expected rejection")
                except anthropic.APIStatusError as error:
                    check(error.status_code == code, "Wrong rejection status")
            try:
                list(client.messages.create(**request("eof", True)))
                raise RuntimeError("Dropped stream reported success")
            except anthropic.APIError:
                pass
            evidence["stage"] = "cancel"
            with client.messages.stream(model=model, messages=[dict(role="user", content="stop")], max_tokens=32) as stream:
                check(next(stream.text_stream) == "首段", "No prefix")
            check(closed.wait(5), "Upstream did not stop")
            verified(client.messages.with_raw_response.create(**request("again")).headers)
            with client.messages.stream(model=model, max_tokens=32,
                                        messages=[dict(role="user", content="reported-name")]) as renamed:
                verified(renamed.response.headers)
                returned = renamed.get_final_message()
            check(returned.model == "origin-reported-name" and requests[-1]["model"] == model,
                  "Gateway changed request or response model")
            evidence["reportedName"] = dict(requested=model, response=returned.model, sameName=False)
            check(len(requests) == 9, "Unexpected upstream replay")
            evidence.update(toolRoundTrip=True, cancelAndReuse=True, upstreamCalls=len(requests))
    evidence["stage"] = "complete"


@contextmanager
def messages_proof(work, run, host, gate, markers, result, go_key):
    model = MODEL if go_key else FIXTURE_MODEL
    proof = result["messages"] = {"stage": "registration", "live": bool(go_key)}
    token = markers["messagesCredential"]
    source = nullcontext((GO, None)) if go_key else upstream(gate, token, markers["input"])
    with source as (endpoint, fixture):
        config = dict(hostKey="messages-proof", runtimeApiBaseUrl=gate.worker_url, statusFile="messages-status.json",
                      providerAccessKeyFile="provider.key", providers={"messages": dict(
                          endpoint=endpoint, models=[model], maxParallel=1,
                          apiKeyFile=str(go_key.resolve()) if go_key else "upstream.key", authentication="bearer")})
        if not go_key:
            (host.dir / "upstream.key").write_text(token)
            for credential, expected in ((None, 401), ((host.dir / "provider.key").read_text().strip(), 403)):
                code, _, _ = gate.request("localhost", "POST", "/api/v1/llm/v1/messages", credential,
                                           headers={"Content-Type": "application/json"}, body="{}")
                check(code == expected, "Messages authentication boundary")
        java = list(host.java)
        if go_key:
            # The local gateway CA and real origin CAs must both be trusted by this JVM.
            trust = host.dir / "messages-cacerts"
            shutil.copyfile(Path(java[0]).resolve().parents[1] / "lib/security/cacerts", trust)
            subprocess.run(["keytool", "-importcert", "-noprompt", "-alias", "fixture", "-file", str(gate.ca_file),
                            "-keystore", str(trust), "-storepass", "changeit"], check=True, capture_output=True)
            java = [f"-Djavax.net.ssl.trustStore={trust}" if x.startswith("-Djavax.net.ssl.trustStore=") else x for x in java]
        cmd = [*java, "-jar", host.jar, "--config", host.write("messages.json", config)]
        with host.log.open("ab") as log, subprocess.Popen(cmd, cwd=host.dir, env=run.environment,
                                                         stdout=log, stderr=subprocess.STDOUT) as child:
            try:
                def ready():
                    check(child.poll() is None, "External Messages Host exited")
                    state = json.loads((host.dir / "messages-status.json").read_text())["replicas"][0]
                    wid = state.get("workerId")
                    return (wid and state["state"] == "socket_open" and wid not in run.chat_workers.values()
                            and run.network_connected([wid]) and any(row["workerId"] == wid and
                            json.loads(row["workerProperties"].get("chat.models", "[]")) == [model] for row in run.workers("chat-workers")))
                run.wait_for(ready, 35, "Messages model property")
                wid = json.loads((host.dir / "messages-status.json").read_text())["replicas"][0]["workerId"]
                exercise(work, run, gate, wid, markers["input"], fixture, proof)
                yield
                check(child.poll() is None and run.network_connected([wid]), "Messages Host lost its verified route")
            finally:
                stop_process(child)
        for path in (host.log, work / "server.log"):
            check(token not in path.read_text() and run.consumer_key not in path.read_text(), "Credential in logs")
