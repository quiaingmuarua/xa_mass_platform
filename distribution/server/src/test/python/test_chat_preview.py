from __future__ import annotations

import hashlib
import importlib.util
import json
from pathlib import Path
from unittest.mock import patch
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from http.server import ThreadingHTTPServer

SRC = Path(__file__).resolve().parents[3]
spec = importlib.util.spec_from_file_location("test_preview_chat_peer", SRC / "chat_upstream.py")
fake = importlib.util.module_from_spec(spec)
spec.loader.exec_module(fake)


class ChatLauncherTest(unittest.TestCase):
    def test_partial_worker_start_releases_private_credentials(self):
        launcher = importlib.util.spec_from_file_location("chat_test_launcher", SRC / "local_runtime.py")
        local = importlib.util.module_from_spec(launcher)
        launcher.loader.exec_module(local)
        with tempfile.TemporaryDirectory() as temp:
            work = Path(temp)
            settings = local.resolve(local.parse_arguments(["--profile", "preview", "--no-java-workers",
                                                            "--work-dir", str(work)]), product=SRC)
            self.assertFalse(settings["chat_workers"])
            run = local.LocalRun(dict(settings, chat_workers=True), output=work / "run")
            run.output.mkdir()
            run.chat_lib, run.chat_fake = work, SRC / "chat_upstream.py"
            def launch(name, args, env):
                if name == "chat-upstream":
                    upstream = json.loads(Path(args[-2]).read_text())
                    self.assertNotEqual(upstream["keys"]["alpha"], upstream["keys"]["beta"])
                    self.assertNotIn(upstream["keys"]["alpha"], str(args) + str(env))
                    Path(args[-1]).write_text('{"port": 12345}', encoding="utf-8")
                    return
                self.assertEqual("chat-alpha", name)
                config = json.loads(Path(args[-2]).read_text())
                self.assertNotIn(config["apiKey"], str(args) + str(env))
                raise RuntimeError("fixture launch failure")
            with patch.object(run, "launch", side_effect=launch):
                with self.assertRaisesRegex(RuntimeError, "fixture launch failure"):
                    run.start_chat_workers()
            self.assertTrue(run.chat_private.exists())
            run.close()
            self.assertFalse(run.chat_private.exists())


class ChatUpstreamTest(unittest.TestCase):
    def setUp(self):
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), fake.Upstream)
        self.server.keys = {"alpha": "alpha-test", "beta": "beta-test"}
        self.server.probe = None
        self.server.counts, self.server.lock = {}, threading.Lock()
        thread = threading.Thread(target=self.server.serve_forever, kwargs={"poll_interval": .02}, daemon=True)
        thread.start()
        self.addCleanup(thread.join, 1)
        self.addCleanup(self.server.server_close)
        self.addCleanup(self.server.shutdown)

    def call(self, key, messages):
        req = urllib.request.Request(f"http://127.0.0.1:{self.server.server_port}/v1/chat/completions",
            json.dumps({"model": "preview-chat", "stream": True, "messages": messages}).encode(),
            {"Content-Type": "application/json", "Authorization": "Bearer " + key})
        return urllib.request.urlopen(req, timeout=2)

    def test_independent_credentials_and_request_local_context(self):
        first = [{"role": "user", "content": "记住蓝色"}]
        question = [{"role": "user", "content": "我说的是什么颜色？"}]
        with self.call("alpha-test", first) as result:
            self.assertIn("蓝色", result.read().decode())
        with self.call("beta-test", first + [{"role": "assistant", "content": "好的"}] + question) as result:
            response = result.read().decode()
            self.assertIn("蓝色", response)
            self.assertIn("data: [DONE]", response)
        with self.call("beta-test", question) as result:
            self.assertNotIn("蓝色", result.read().decode())
        with self.assertRaises(urllib.error.HTTPError) as denied:
            self.call("unknown", first)
        self.assertEqual(401, denied.exception.code)
        denied.exception.close()

    def test_probe_receipts_identify_verified_key_and_hashes_only(self):
        with tempfile.TemporaryDirectory() as d:
            self.server.probe = Path(d)
            text = "prompt-private-input"
            name = hashlib.sha256(text.encode()).hexdigest()
            with self.call("beta-test", [{"role": "user", "content": text}]) as result:
                result.read()
            path = Path(d, f"{name}.receipt.json")
            self.assertNotIn(text, path.read_text())
            self.assertNotIn("beta-test", path.read_text())
            receipt = json.loads(path.read_text())
            self.assertEqual(("beta", [name], ["user"], 1, "completed"),
                             (receipt["alias"], receipt["hashes"], receipt["roles"], receipt["requests"], receipt["state"]))
