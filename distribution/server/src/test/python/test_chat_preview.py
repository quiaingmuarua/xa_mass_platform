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
    @classmethod
    def setUpClass(cls):
        launcher = importlib.util.spec_from_file_location("chat_test_launcher", SRC / "local_runtime.py")
        cls.local = importlib.util.module_from_spec(launcher)
        launcher.loader.exec_module(cls.local)

    def test_partial_worker_start_releases_private_credentials(self):
        local = self.local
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
                self.assertEqual(config["providerId"], "preview-fixture")
                self.assertNotIn(config["apiKey"], str(args) + str(env))
                raise RuntimeError("fixture launch failure")
            with patch.object(run, "launch", side_effect=launch):
                with self.assertRaisesRegex(RuntimeError, "fixture launch failure"):
                    run.start_chat_workers()
            self.assertTrue(run.chat_private.exists())
            run.close()
            self.assertFalse(run.chat_private.exists())

    def test_explicit_provider_launches_only_workers_and_cleans_private_copies(self):
        local = self.local
        config = {"endpoint": "http://127.0.0.1:8080/v1/chat/completions",
                  "model": "qwen3-0.6b", "apiKey": "private-test-marker"}
        for fail in (False, True):
            with self.subTest(partial_failure=fail), tempfile.TemporaryDirectory() as temp:
                work = Path(temp)
                source = work / "upstream.json"
                source.write_text(json.dumps(config), encoding="utf-8")
                args = local.parse_arguments(["--work-dir", str(work), "--chat-upstream-config", str(source)], preview=True)
                run = local.LocalRun(local.resolve(args, product=SRC), output=work / "run")
                run.output.mkdir()
                run.chat_lib = work
                launched = []

                def launch(name, command, env):
                    launched.append(name)
                    private = Path(command[-2])
                    self.assertEqual(run.output / "chat-private", private.parent)
                    self.assertEqual(dict(config, providerId="preview-local"), json.loads(private.read_text(encoding="utf-8")))
                    self.assertNotIn(config["apiKey"], str(command) + str(env))
                    if fail and name == "chat-beta":
                        raise RuntimeError("second Worker launch failed")
                    Path(command[-1]).write_text(json.dumps({"workerId": name}), encoding="utf-8")

                with patch.object(run, "launch", side_effect=launch), patch.object(run, "network_connected", return_value=True):
                    try:
                        if fail:
                            with self.assertRaisesRegex(RuntimeError, "second Worker launch failed"):
                                run.start_chat_workers()
                        else:
                            run.start_chat_workers()
                            self.assertEqual({"alpha": "chat-alpha", "beta": "chat-beta"}, run.chat_workers)
                    finally:
                        run.close()
                self.assertEqual(["chat-alpha", "chat-beta"], launched)
                self.assertFalse(run.chat_private.exists())
                self.assertEqual(config, json.loads(source.read_text(encoding="utf-8")))

    def test_rejects_explicit_provider_when_preview_chat_workers_are_disabled(self):
        local = self.local
        with tempfile.TemporaryDirectory() as temp:
            runtime = Path(temp) / "runtime.yml"
            runtime.write_text("xa.mass.scenarios.chat.enabled: false\n", encoding="utf-8")
            for flags in (["--profile", "consumer"], ["--no-java-workers"], ["--runtime-config", str(runtime)]):
                with self.subTest(flags=flags):
                    args = local.parse_arguments([*flags, "--chat-upstream-config", "unused.json"])
                    with self.assertRaisesRegex(ValueError, "requires enabled Preview Chat Workers"):
                        local.resolve(args, product=SRC)

    def test_reference_topology_uses_three_private_files_and_distinct_provider_endpoints(self):
        local = self.local
        with tempfile.TemporaryDirectory() as temp:
            work = Path(temp)
            path = work / "reference.json"
            models = {model: {"endpoint": f"http://127.0.0.1:{8080 + offset}/v1/chat/completions",
                              "model": model, "apiKey": f"synthetic-credential-{offset}"}
                      for offset, model in enumerate(local.CHAT_REFERENCE_MODELS)}
            path.write_text(json.dumps(models), encoding="utf-8")
            flags = ["--work-dir", str(work), "--chat-reference-config", str(path)]
            with self.assertRaises(SystemExit):
                local.parse_arguments([*flags, "--chat-upstream-config", str(path)], preview=True)
            with self.assertRaisesRegex(ValueError, "requires enabled Preview Chat Workers"):
                local.resolve(local.parse_arguments([*flags, "--no-java-workers"], preview=True), product=SRC)
            run = local.LocalRun(local.resolve(local.parse_arguments(flags, preview=True), product=SRC),
                                 output=work / "run")
            run.output.mkdir()
            run.chat_lib = work
            launched = {}

            def launch(name, args, env):
                private = Path(args[-2])
                self.assertEqual(run.output / "chat-private", private.parent)
                launched[name] = json.loads(private.read_text(encoding="utf-8"))
                self.assertNotIn(launched[name]["apiKey"], str(args) + str(env))
                Path(args[-1]).write_text(json.dumps({"workerId": name}), encoding="utf-8")

            try:
                with patch.object(run, "launch", side_effect=launch), patch.object(run, "network_connected", return_value=True):
                    run.start_chat_workers()
                small = dict(models["qwen3-0.6b"], providerId="provider-a")
                large = dict(models["qwen3-1.7b"], providerId="provider-b")
                self.assertEqual({"chat-alpha": small, "chat-beta": small, "chat-gamma": large}, launched)
            finally:
                run.close()
            self.assertFalse(run.chat_private.exists())
            models["qwen3-1.7b"]["endpoint"] = models["qwen3-0.6b"]["endpoint"]
            path.write_text(json.dumps(models), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "distinct loopback ports"):
                local.load_chat_reference(path)

    def test_rejects_invalid_upstream_without_exposing_its_values(self):
        local = self.local
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "upstream.json"
            for endpoint in ("http://localhost:8080/v1/chat/completions", "http://127.0.0.1:0/v1/chat/completions",
                             "http://127.0.0.1:8080/v1/messages", "http://127.0.0.1:8080/v1/chat/completions?secret=value"):
                with self.subTest(endpoint=endpoint):
                    path.write_text(json.dumps({"endpoint": endpoint, "model": "test", "apiKey": "private-marker"}), encoding="utf-8")
                    with self.assertRaises(ValueError) as error:
                        local.load_chat_upstream(path)
                    self.assertNotIn("private-marker", str(error.exception))
                    self.assertNotIn(endpoint, str(error.exception))
            path.write_text('{"apiKey":"private-marker","apiKey":"private-marker"}', encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "JSON object with unique keys"):
                local.load_chat_upstream(path)


class ChatUpstreamTest(unittest.TestCase):
    def setUp(self):
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), fake.Upstream)
        self.server.model = "preview-chat"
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
