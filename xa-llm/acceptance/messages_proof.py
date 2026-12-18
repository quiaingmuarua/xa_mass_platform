"""Official clients through the packaged Runtime and a separate candidate Host."""
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import secrets
import ssl
import subprocess
import threading
import time

from candidate_host import stop_process

FIXTURE_MODEL = "google/models/gemini-flash-lite-latest"


def check(ok, reason):
    if not ok:
        raise RuntimeError(reason)


@contextmanager
def upstream(gate, token, marker, *, capacity=None, coding=None, instances=None, api_key=False):
    """Only synthetic inputs. Force transport boundaries inside native events."""
    requests = []
    closed = threading.Event()
    release = threading.Event()

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def do_POST(self):
            raw = self.rfile.read(int(self.headers["Content-Length"]))
            body = json.loads(raw)
            case = body["messages"][-1]["content"]
            # Only the dedicated forwarding check has a native client session.
            expected_session = marker if case == "reported-name" else None
            origin = capacity
            expected_key = token
            if instances is not None:
                expected_key = (self.headers.get("x-api-key") if api_key else
                                self.headers.get("Authorization", "").removeprefix("Bearer "))
                origin = instances.get(expected_key)
                if not origin or self.path not in ("/v1/messages", "/v1/messages?beta=true"):
                    requests.append(None)
                    self.send_error(403)
                    return
            if (self.headers.get("Authorization") != ("Bearer " + expected_key if expected_key and not api_key else None)
                    or self.headers.get("x-api-key") != (expected_key if api_key else None)
                    or not self.headers.get("anthropic-version")
                    or self.headers.get("x-xa-session-id") is not None
                    or (coding is None and origin is None and (
                        body["model"] != FIXTURE_MODEL or self.headers.get("x-claude-code-session-id") is not None
                        or self.headers.get("x-opencode-session") != expected_session))):
                self.send_error(403)
                return
            requests.append(body)
            if origin is None:
                self.respond(body, case, None)
            else:
                with origin.call(body["model"], case, raw) as slot:
                    self.respond(body, case, slot)

        def respond(self, body, case, slot):
            if case == "reject":
                self.send_error(429)
                return
            message = dict(id="msg_fixture", type="message", role="assistant", model=body["model"],
                           content=[], stop_reason=None, stop_sequence=None,
                           usage=dict(input_tokens=2, output_tokens=0))
            if case == "tool":
                message["usage"].update(cache_read_input_tokens=128, cache_creation_input_tokens=32)
            if case == "reported-name" or instances is not None:
                message["model"] = "origin-reported-name"
            stream = body.get("stream")
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream" if stream else "application/json")
            self.send_header("request-id", "req_fixture")
            self.end_headers()
            if not stream:
                message.update(content=[dict(type="text", text="OK")], stop_reason="end_turn")
                self.wfile.write(json.dumps(message).encode())
                if slot is not None:
                    slot.outcome = "complete"
                return

            def send(kind, **values):
                data = json.dumps(dict(type=kind, **values), ensure_ascii=False)
                raw = ("event: " + kind + "\r\ndata: " + data + "\r\n\r\n").encode()
                self.wfile.write(raw[:11])
                self.wfile.write(raw[11:])
            try:
                send("message_start", message=message)
                tool = case == "tool"
                if coding:
                    tool = coding(send, body)
                elif tool:
                    if self.path != "/v1/messages?beta=true" or self.headers.get("anthropic-beta") != "fixture":
                        return
                    send("content_block_start", index=0, content_block=dict(type="thinking", thinking="", signature=""))
                    send("content_block_delta", index=0, delta=dict(type="thinking_delta", thinking="fixture thought"))
                    send("content_block_delta", index=0, delta=dict(type="signature_delta", signature="signed_fixture"))
                    send("content_block_stop", index=0)
                    send("content_block_start", index=1, content_block=dict(type="tool_use", id="tool_1", name="read", input={}))
                    for part in ('{"n":', '1}'):
                        send("content_block_delta", index=1, delta=dict(type="input_json_delta", partial_json=part))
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
                send("content_block_stop", index=1 if tool and not coding else 0)
                usage = dict(output_tokens=1)
                if coding:
                    usage.update(input_tokens=50, cache_creation_input_tokens=0,
                                 cache_read_input_tokens=64 if len(body["messages"]) > 1 else 0)
                send("message_delta", delta=dict(stop_reason="tool_use" if tool else "end_turn", stop_sequence=None),
                     usage=usage)
                send("message_stop")
                if slot is not None:
                    slot.outcome = "complete"
            except (BrokenPipeError, ConnectionResetError, ssl.SSLError):
                if slot is not None:
                    slot.outcome = "closed"
                if case == "stop":
                    closed.set()

    with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as http:
        if gate is not None:
            tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            tls.load_cert_chain(gate.certificate, gate.directory / "server.key")
            http.socket = tls.wrap_socket(http.socket, server_side=True)
        else:
            check(token is None, "Keyless loopback only")
        thread = threading.Thread(target=http.serve_forever, daemon=True)
        thread.start()
        try:
            scheme = "https" if gate is not None else "http"
            yield f"{scheme}://127.0.0.1:{http.server_port}/v1/messages", (requests, closed, release)
        finally:
            release.set()
            http.shutdown()
            thread.join(5)


def exercise(work, run, gate, worker, marker, fixture, evidence):
    import anthropic
    model = FIXTURE_MODEL
    base = run.url + "/api/v1/llm"
    key = run.consumer_key
    evidence.update(sdk=anthropic.__version__, workerId=worker, model=model)
    with anthropic.Anthropic(base_url=base, auth_token=key, max_retries=0, timeout=75) as client:
        def request(content, stream=False, **kw):
            return dict(model=model, messages=[{"role": "user", "content": content}], max_tokens=256, stream=stream, **kw)

        def verified(headers):
            check(headers.get("x-xa-worker-id") == worker and headers.get("x-xa-message-id"), "Wrong Messages Worker")
            check(headers.get("x-xa-selection") == "independent", "Unexpected session preference")

        evidence["stage"] = "json"
        started = time.monotonic()
        response = client.messages.with_raw_response.create(**request("Review Python 'def add(a,b): return a-b'.",
                                                                     system="Review only"))
        check(fixture[0][-1]["system"] == "Review only", "JSON system string changed")
        verified(response.headers)
        message = response.parse()
        check(message.content and message.stop_reason and message.model == model, "Invalid JSON completion")
        evidence["json"] = dict(responseModel=message.model, reason=message.stop_reason, tokens=message.usage.output_tokens,
                                elapsedMillis=round(1000 * (time.monotonic() - started)))
        evidence["stage"] = "stream"
        started = time.monotonic()
        with client.messages.stream(model=model, max_tokens=256, messages=[dict(role="user", content=marker)]) as stream:
            verified(stream.response.headers)
            first = next(stream.text_stream)
            elapsed = round(1000 * (time.monotonic() - started))
            fixture[2].set()
            final = stream.get_final_message()
        check(first and final.stop_reason and final.model == model, "Invalid stream completion")
        evidence["stream"] = dict(firstMillis=elapsed, elapsedMillis=round(1000 * (time.monotonic() - started)),
                                  responseModel=final.model, reason=final.stop_reason, tokens=final.usage.output_tokens)
        requests, closed, _ = fixture
        check(first == "首段" and evidence["stream"]["elapsedMillis"] > 10000, "Long streaming call")
        evidence["stage"] = "tools"
        tools = [dict(name="read", input_schema={"type": "object"})]
        system = [dict(type="text", text="Fixture system", cache_control=dict(type="ephemeral"))]
        thinking = dict(type="enabled", budget_tokens=1024)
        with client.messages.stream(model=model, messages=[dict(role="user", content="tool")],
                                    max_tokens=2048, tools=tools, tool_choice={"type": "auto"},
                                    system=system, thinking=thinking, extra_body={"fixture_extension": {"v": 29}},
                                    extra_headers={"anthropic-beta": "fixture"}, extra_query={"beta": "true"}) as stream:
            verified(stream.response.headers)
            tool = stream.get_final_message()
        received = requests[-1]
        check(received["system"] == system and received["tools"] == tools and received["thinking"] == thinking
              and received["tool_choice"] == {"type": "auto"} and received["fixture_extension"] == {"v": 29},
              "Messages request structure changed")
        thought, call = tool.content
        check(tool.stop_reason == "tool_use" and call.input == {"n": 1} and call.id == "tool_1"
              and thought.thinking == "fixture thought" and thought.signature == "signed_fixture",
              "Thinking or fragmented tool input changed")
        usage = tool.usage
        check((usage.input_tokens, usage.output_tokens, usage.cache_read_input_tokens,
               usage.cache_creation_input_tokens) == (2, 1, 128, 32), "Usage changed")
        follow = request("tool", system=system, tools=tools, thinking=thinking)
        follow["max_tokens"] = 2048
        follow["messages"].extend([dict(role="assistant", content=tool.content), dict(role="user",
                content=[dict(type="tool_result", tool_use_id=call.id, content=marker)])])
        reply = client.messages.with_raw_response.create(**follow)
        verified(reply.headers)
        history = requests[-1]["messages"]
        blocks = history[-2]["content"]
        result = history[-1]["content"][0]
        check(reply.parse().stop_reason == "end_turn" and blocks[0]["signature"] == thought.signature
              and blocks[0]["thinking"] == thought.thinking and blocks[1]["input"] == {"n": 1}
              and blocks[1]["id"] == result["tool_use_id"] == call.id and result["content"] == marker,
              "Assistant history or tool result changed")
        evidence.update(thinkingRoundTrip=True, cacheUsage=True, nativeExtension=True)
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
                                    messages=[dict(role="user", content="reported-name")],
                                    extra_headers={"user-agent": "opencode/fixture", "x-opencode-session": marker}) as renamed:
            verified(renamed.response.headers)
            returned = renamed.get_final_message()
        check(returned.model == "origin-reported-name" and requests[-1]["model"] == model,
              "Gateway changed request or response model")
        evidence["reportedName"] = dict(requested=model, response=returned.model, sameName=False)
        check(len(requests) == 9, "Unexpected upstream replay")
        evidence.update(toolRoundTrip=True, cancelAndReuse=True, upstreamCalls=len(requests),
                        statelessHistory=True, nativeSessionForwarded=True)
    evidence["stage"] = "complete"


@contextmanager
def messages_proof(work, run, host, gate, markers, result):
    model = FIXTURE_MODEL
    proof = result["messages"] = {"stage": "registration", "live": False}
    token = markers["messagesCredential"]
    with upstream(gate, token, markers["input"]) as (endpoint, fixture):
        config = dict(hostKey="messages-proof", runtimeApiBaseUrl=gate.worker_url, statusFile="messages-status.json",
                      providerAccessKeyFile="provider.key", providers={"messages": dict(
                          endpoint=endpoint, models=[model], maxParallel=1,
                          apiKeyFile="upstream.key", authentication="bearer")})
        (host.dir / "upstream.key").write_text(token)
        for credential, expected in ((None, 401), ((host.dir / "provider.key").read_text().strip(), 403)):
            code, _, _ = gate.request("localhost", "POST", "/api/v1/llm/v1/messages", credential,
                                       headers={"Content-Type": "application/json"}, body="{}")
            check(code == expected, "Messages authentication boundary")
        java = list(host.java)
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
