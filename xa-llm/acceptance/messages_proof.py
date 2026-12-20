"""Controlled upstream for occupied capacity, instance mapping and coding tasks."""
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import ssl
import threading


def check(ok, reason):
    if not ok:
        raise RuntimeError(reason)


@contextmanager
def upstream(gate, token=None, *, capacity=None, coding=None, instances=None, api_key=False):
    """Only synthetic inputs. Force transport boundaries inside native events."""
    requests = []
    check(sum(x is not None for x in (capacity, coding, instances)) == 1, "Expected one upstream workload")

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def do_POST(self):
            raw = self.rfile.read(int(self.headers["Content-Length"]))
            body = json.loads(raw)
            case = body["messages"][-1]["content"]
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
                    or self.headers.get("x-xa-session-id") is not None):
                self.send_error(403)
                return
            requests.append(body)
            if origin is None:
                self.respond(body, None)
            else:
                with origin.call(body["model"], case, raw) as slot:
                    self.respond(body, slot)

        def respond(self, body, slot):
            message = dict(id="msg_fixture", type="message", role="assistant", model=body["model"],
                           content=[], stop_reason=None, stop_sequence=None,
                           usage=dict(input_tokens=2, output_tokens=0))
            if instances is not None:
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
                if coding:
                    tool = coding(send, body)
                else:
                    tool = False
                    send("content_block_start", index=0, content_block=dict(type="text", text=""))
                    send("content_block_delta", index=0, delta=dict(type="text_delta", text="首段"))
                    if slot is not None:
                        while not slot.release.wait(.08):
                            send("ping")
                send("content_block_stop", index=0)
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
            yield f"{scheme}://127.0.0.1:{http.server_port}/v1/messages", requests
        finally:
            http.shutdown()
            thread.join(5)
