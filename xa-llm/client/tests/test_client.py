"""Black-box tests of an installed wheel. Only a loopback HTTP fixture is required."""
from contextlib import contextmanager
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import signal
import subprocess
import sys
import tempfile
import threading
import unittest
from unittest.mock import patch
from uuid import UUID, uuid4

from xa_llm import AdmissionError, Client, ConfigurationError, ProtocolError, TransportError


def frame(kind, **values):
    return f"event: {kind}\r\ndata: {json.dumps(values, ensure_ascii=False)}\r\n\r\n".encode()


TEXT = "你好🌍"
MESSAGE = [{"role": "user", "content": "one"}]
CATALOG = {"enabled": True, "models": ["small", "large"], "defaultModel": "small"}
RECEIPT = dict(lastSeq=1, bytes=len(TEXT.encode()), sha256=hashlib.sha256(TEXT.encode()).hexdigest(),
               workerId="w1")
START = b": admitted\n\n" + frame("trace", stage="admitted", atMs=0)
BOUND = frame("trace", stage="worker_bound", workerId="w1", atMs=2)
DATA = frame("data", seq=1, data=TEXT)
END = frame("complete", **RECEIPT)
SUCCESS = START + BOUND + DATA + END


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        s = self.server
        body = self.rfile.read(int(self.headers.get("Content-Length", "0")))
        s.requests.append((self.command, self.path, self.headers.get("Authorization"), body))
        if s.reject:
            self.send_response(s.reject)
            self.send_header("Location", s.base + "/redirect")
            self.end_headers()
            self.wfile.write(s.key.encode())
        elif self.command == "DELETE":
            self.send_response(204)
            self.end_headers()
            s.stop.set()
        elif self.command == "GET":
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(json.dumps(CATALOG).encode())
        else:
            self.send_response(200)
            self.send_header("Content-Type", s.media)
            if s.admit:
                self.send_header("X-XA-Message-Id", "item")
            self.end_headers()
            self.wfile.write(s.body)
            if s.tail and s.stop.wait(6):
                self.wfile.write(s.tail)

    do_POST = do_DELETE = do_GET


class ConsumerTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        cls.server.base = f"http://127.0.0.1:{cls.server.server_port}"
        cls.server.key = "secret-" + secrets.token_hex(16)
        cls.thread = threading.Thread(target=cls.server.serve_forever, daemon=True)
        cls.thread.start()

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()
        cls.thread.join()

    def setUp(self):
        s = self.server
        s.body, s.media, s.admit = SUCCESS, "text/event-stream;charset=utf-8", True
        s.reject, s.requests, s.tail, s.stop = None, [], None, threading.Event()
        self.client = Client(s.base + "/", s.key)
        self.env = {"XA_MASS_BASE_URL": s.base, "XA_MASS_API_KEY": s.key, "PYTHONUTF8": "1"}
        if os.name == "nt":
            self.env["SYSTEMROOT"] = os.environ["SYSTEMROOT"]
        self.exe = Path(sys.executable).with_name("xa-llm.exe" if os.name == "nt" else "xa-llm")

    def read(self):
        with self.client.infer(MESSAGE) as turn:
            list(turn)
            return turn.result

    def test_catalog_history_and_new_turns(self):
        with patch.dict(os.environ, self.env, clear=True):
            client = Client.from_env()
        self.assertEqual("small", client.models().default_model)
        history = [*MESSAGE, {"role": "assistant", "content": TEXT}, {"role": "user", "content": "two"}]
        with client.infer(history, model="large") as turn:
            self.assertEqual("item", turn.message_id)
            self.assertEqual([e.data for e in turn if e.type == "data"], [TEXT])
            self.assertEqual(TEXT, turn.result.text)
            self.assertEqual(RECEIPT["sha256"], turn.result.sha256)
            self.assertEqual("w1", turn.result.worker_id)
            self.assertEqual(2, len(turn.result.trace))
        with self.assertRaises(RuntimeError):
            with turn:
                pass
        self.assertNotEqual(self.read().turn_id, turn.turn_id)
        get, post, fresh = self.server.requests
        self.assertEqual("/api/v1/chat/catalog", get[1])
        self.assertEqual("/api/v1/chat/turns/" + turn.turn_id, post[1])
        self.assertEqual({"model": "large", "messages": history}, json.loads(post[3]))
        self.assertEqual({"messages": MESSAGE}, json.loads(fresh[3]))
        self.assertEqual({"Bearer " + self.server.key}, {r[2] for r in self.server.requests})
        self.assertNotIn(self.server.key, repr(client))

    def test_stream_is_live_and_stop_can_lose_to_completion(self):
        for tail, verdict in [(frame("error", reason="cancelled"), "incomplete"), (END, "complete")]:
            self.server.stop.clear()
            self.server.body, self.server.tail = START + BOUND + DATA, tail
            with self.client.infer(MESSAGE) as turn:
                for event in turn:
                    if event.type == "data":
                        self.assertIsNone(turn.result)
                        turn.cancel()
                self.assertEqual(verdict, turn.result.outcome)
                self.assertEqual(TEXT, turn.result.text)
            self.assertEqual(("DELETE", "/api/v1/chat/turns/" + turn.turn_id), self.server.requests[-1][:2])

    def test_partial_error_and_unobserved_diagnostics(self):
        for reason in ("execution", "upstream_failed", "deadline", "worker-disconnected", "shutdown"):
            self.server.body = START + BOUND + DATA + frame("error", reason=reason)
            r = self.read()
            self.assertEqual(("incomplete", reason, TEXT, None), (r.outcome, r.reason, r.text, r.sha256))
        self.server.body = START + frame("error", reason="deadline")
        r = self.read()
        self.assertIsNone(r.worker_id)
        self.assertIsNone(r.first_data_ms)
        self.server.body = DATA + END
        self.assertIsNone(self.read().provider)

    def test_invalid_stream_never_returns_success_or_replays(self):
        broken = [START, START + DATA, SUCCESS + END, SUCCESS + DATA, START + b"\xff",
                  START + b"event: data\ndata: {", START + b"data: garbage\n\n",
                  frame("data", seq=True, data=TEXT) + END, frame("bogus", seq=1),
                  START + BOUND + frame("data", seq=2, data=TEXT) + END,
                  START + BOUND + frame("trace", stage="upstream_started", workerId="w2", atMs=4),
                  b"event: data\ndata: {\"seq\":1,\"seq\":1,\"data\":\"hi\"}\n\n",
                  b":" + b"x" * (256 * 1024)]
        broken.extend(START + BOUND + DATA + frame("complete", **dict(RECEIPT, **{field: bad}))
                      for field, bad in (("workerId", "other"), ("lastSeq", 2), ("bytes", len(TEXT)),
                                         ("sha256", "a" * 64)))
        for i, blob in enumerate(broken):
            self.server.body = blob
            with self.subTest(i=i), self.assertRaises(ProtocolError):
                self.read()
        self.assertEqual(len(broken), len(self.server.requests))
        self.server.body, self.server.admit = SUCCESS, False
        with self.assertRaises(ProtocolError):
            self.read()
        self.server.media, self.server.admit = "text/html", True
        with self.assertRaises(ProtocolError):
            self.read()

    def test_origin_credentials_and_limits_fail_before_any_request(self):
        for origin in ("http://example.org", "http://127.0.0.1.example", "https://user@domain",
                       "https://domain?q=secret", "https://domain/path", "not a url", "http://localhost:99999"):
            with self.subTest(origin=origin), self.assertRaises(ConfigurationError):
                Client(origin, self.server.key)
        for key in ("", "x\r\nAuthorization: injected", " "):
            with self.assertRaises(ConfigurationError):
                Client(self.server.base, key)
        with patch.dict(os.environ, {}, clear=True), self.assertRaises(ConfigurationError):
            Client.from_env()
        for messages in ([], MESSAGE * 2, [{"role": "assistant", "content": "abc"}],
                         [{"role": "user", "content": "你" * 1366}], [*MESSAGE, {"role": "assistant",
                          "content": "x" * 32768}, *MESSAGE]):
            with self.assertRaises(ConfigurationError):
                self.client.infer(messages)
        with self.assertRaises(ConfigurationError):
            self.client.cancel("../other")
        self.assertEqual([], self.server.requests)

    def test_http_errors_do_not_redirect_or_echo_sensitive_content(self):
        for code in (301, 307, 401, 403, 409, 429, 503):
            self.server.reject = code
            with self.assertRaises(AdmissionError) as caught:
                self.read()
            self.assertEqual(code, caught.exception.status)
            self.assertNotIn(self.server.key, str(caught.exception))
        self.assertEqual(7, len(self.server.requests))
        with patch("http.client.HTTPConnection.request", side_effect=TimeoutError(self.server.key)):
            with self.assertRaises(TransportError) as caught:
                self.read()
            self.assertNotIn(self.server.key, str(caught.exception))

    @contextmanager
    def command(self, *args):
        with tempfile.TemporaryDirectory() as root:
            proc = subprocess.Popen([self.exe, *args], env=self.env, cwd=root, encoding="utf-8",
                                    stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
            try:
                yield proc
            finally:
                if proc.poll() is None:
                    proc.kill()
                proc.communicate(timeout=5)

    def cli(self, *args, stdin=""):
        with self.command(*args) as proc:
            out, err = proc.communicate(input=stdin, timeout=10)
            self.assertNotIn(self.server.key, out + err)
            return proc.returncode, out, err

    def test_installed_cli_output_exit_codes_and_default_model(self):
        self.assertEqual(2, self.cli("models", "--api-key", "unsupported")[0])
        self.assertIn("small (default)", self.cli("models")[1])
        rc, out, err = self.cli("infer", "--trace", stdin="提问")
        self.assertEqual((0, TEXT), (rc, out))
        self.assertIn("SHA-256 verified", err)
        self.assertEqual("small", json.loads(self.server.requests[-1][3])["model"])
        rc, out, _ = self.cli("infer", "--prompt", "one", "--json")
        rows = list(map(json.loads, out.splitlines()))
        self.assertEqual(0, rc)
        self.assertEqual(["trace", "trace", "data", "complete"], [r["type"] for r in rows])
        self.assertEqual(1, len({UUID(r["turnId"]) for r in rows}))
        self.assertEqual(0, self.cli("cancel", str(uuid4()))[0])
        self.server.body = START + DATA + frame("error", reason="upstream_failed")
        self.assertEqual((3, TEXT), self.cli("infer", "--prompt", "one")[:2])
        self.server.body = DATA
        self.assertEqual(5, self.cli("infer", "--prompt", "one")[0])
        self.server.reject = 403
        self.assertEqual(4, self.cli("infer", "--model", "small", "--prompt", "one")[0])

    @unittest.skipIf(os.name == "nt", "POSIX signal delivery")
    def test_second_ctrl_c_exits_while_the_stream_is_pending(self):
        self.server.body, self.server.tail = START + BOUND + DATA, END
        received, release = threading.Event(), threading.Event()
        def hold_delete(handler):
            received.set()
            release.wait(6)
        with patch.object(Handler, "do_DELETE", hold_delete):
            try:
                with self.command("infer", "--prompt", "hello", "--json") as proc:
                    for _ in range(3):
                        proc.stdout.readline()
                    proc.send_signal(signal.SIGINT)
                    self.assertTrue(received.wait(3))
                    proc.send_signal(signal.SIGINT)
                    proc.communicate(timeout=3)
                    self.assertEqual(130, proc.returncode)
            finally:
                release.set()
                self.server.stop.set()

    @unittest.skipIf(os.name == "nt", "POSIX signal delivery")
    def test_ctrl_c_sends_delete_and_reads_actual_terminal(self):
        self.server.body, self.server.tail = START + BOUND + DATA, frame("error", reason="cancelled")
        with self.command("infer", "--prompt", "hello", "--json") as proc:
            for _ in range(3):
                line = json.loads(proc.stdout.readline())
            self.assertEqual("data", line["type"])
            proc.send_signal(signal.SIGINT)
            out, err = proc.communicate(timeout=8)
            self.assertEqual("cancelled", json.loads(out)["reason"])
            self.assertEqual(3, proc.returncode)
            self.assertIn("Stop acknowledged", err)
            self.assertEqual(["GET", "POST", "DELETE"], [r[0] for r in self.server.requests])
