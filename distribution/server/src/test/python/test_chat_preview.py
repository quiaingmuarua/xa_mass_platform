from __future__ import annotations

import hashlib
import importlib.util
import json
from pathlib import Path
from unittest.mock import Mock, patch
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from http.server import ThreadingHTTPServer

SRC = Path(__file__).resolve().parents[3]
FAKE = SRC.parents[1] / "xa-llm/providers/chat_upstream.py"
spec = importlib.util.spec_from_file_location("test_preview_chat_peer", FAKE)
fake = importlib.util.module_from_spec(spec)
spec.loader.exec_module(fake)


class ChatLauncherTest(unittest.TestCase):
    def test_fake_is_taken_from_the_selected_product_only(self):
        for source in (False, True):
            with self.subTest(source=source), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                product = root / "product"
                staged = product / "build/preview" if source else product
                lib = staged / ("server" if source else "lib")
                lib.mkdir(parents=True)
                (lib / "xa-mass-server-jvm-test.jar").touch()
                (staged / "frontend/dist").mkdir(parents=True)
                (staged / "chat-worker").mkdir()
                (staged / "chat-worker/llm-worker.jar").touch()
                settings = dict(product=product, source=source, java_config=None,
                                chat_workers=True, runtime_config=None)
                run = object.__new__(self.local.LocalRun)
                run.root, run.settings, run.android = product, settings, None
                run.output = root / "missing"
                with self.assertRaises(FileNotFoundError):
                    run.stage()
                (staged / "chat_upstream.py").write_bytes(b"this product's fake")
                run.output = root / "present"
                run.stage()
                self.assertEqual(run.chat_fake.read_bytes(), b"this product's fake")

    @staticmethod
    def snapshot(path, config):
        replicas = [{"clientWorkerKey": key, "workerId": "id-" + key, "state": "socket_open"}
                    for p in config["providers"].values() for key in p["clientWorkerKeys"]]
        (path.parent / config["statusFile"]).write_text(json.dumps({"replicas": replicas}), encoding="utf-8")

    @classmethod
    def setUpClass(cls):
        launcher = importlib.util.spec_from_file_location("chat_test_launcher", SRC / "local_runtime.py")
        cls.local = importlib.util.module_from_spec(launcher)
        launcher.loader.exec_module(cls.local)

    def supply(self, run):
        with patch("sys.path", [str(SRC), *__import__("sys").path]):
            from preview_supplier import PreviewSupplier
        supplier = run.supplier = PreviewSupplier.__new__(PreviewSupplier)
        supplier.private = run.chat_private = run.output / "chat-private"
        run.chat_private.mkdir()
        supplier.state = run.output
        supplier.gateway = Mock(worker_url="https://127.0.0.1:18501")
        supplier.account = Mock(return_value=run.output / "supplier.key")
        supplier.approve = lambda path: ["java","-jar",str(run.chat_jar),"--config",str(path)]
        def api(path, data=None):
            catalog = dict(revision=0, modelProviders={}, actualModels={}, apiProviders={})
            if data:
                data["definitionRevision"] = 1
                for bucket in ("modelProviders", "actualModels", "apiProviders"):
                    catalog[bucket][data["id"]] = data
            return catalog
        supplier.api = api

    def test_partial_worker_start_releases_private_credentials(self):
        local = self.local
        with tempfile.TemporaryDirectory() as temp:
            work = Path(temp)
            settings = local.resolve(local.parse_arguments(["--profile", "preview", "--no-java-workers",
                                                            "--work-dir", str(work)]), product=SRC)
            self.assertFalse(settings["chat_workers"])
            run = local.LocalRun(dict(settings, chat_workers=True), output=work / "run")
            run.output.mkdir()
            run.chat_jar, run.chat_fake = work / "llm-worker.jar", FAKE
            self.supply(run)
            def launch(name, args, env):
                if name == "chat-upstream":
                    upstream = json.loads(Path(args[-2]).read_text())
                    self.assertNotEqual(upstream["keys"]["alpha"], upstream["keys"]["beta"])
                    self.assertNotIn(upstream["keys"]["alpha"], str(args) + str(env))
                    Path(args[-1]).write_text('{"port": 12345}', encoding="utf-8")
                    return
                self.assertEqual("chat-host", name)
                config = json.loads(Path(args[-1]).read_text())
                self.assertTrue(config["requireQualifiedChannels"])
                self.assertEqual(set(config["providers"]), {"preview-chat-alpha", "preview-chat-beta"})
                keys = {(run.chat_private / p["apiKeyFile"]).read_text() for p in config["providers"].values()}
                self.assertEqual(2, len(keys))
                for key in keys:
                    self.assertNotIn(key, str(config) + str(args) + str(env))
                raise RuntimeError("fixture launch failure")
            with patch.object(run, "launch", side_effect=launch):
                with self.assertRaisesRegex(RuntimeError, "fixture launch failure"):
                    run.start_chat_workers()
            self.assertTrue(run.chat_private.exists())
            run.close()
            self.assertFalse(run.chat_private.exists())

    def test_explicit_provider_launches_only_workers_and_cleans_private_copies(self):
        local = self.local
        config = {"endpoint": "http://127.0.0.1:8080/v1/messages",
                  "model": "qwen3-0.6b", "apiKey": "private-test-marker"}
        for fail in (False, True):
            with self.subTest(partial_failure=fail), tempfile.TemporaryDirectory() as temp:
                work = Path(temp)
                source = work / "upstream.json"
                source.write_text(json.dumps(config), encoding="utf-8")
                args = local.parse_arguments(["--work-dir", str(work), "--chat-upstream-config", str(source)], preview=True)
                run = local.LocalRun(local.resolve(args, product=SRC), output=work / "run")
                run.output.mkdir()
                run.chat_jar = work / "llm-worker.jar"
                self.supply(run)
                launched = []

                def launch(name, command, env):
                    launched.append(name)
                    self.assertEqual(["-jar", str(run.chat_jar), "--config"], command[-4:-1])
                    private = Path(command[-1])
                    self.assertEqual(run.output / "chat-private", private.parent)
                    host = json.loads(private.read_text(encoding="utf-8"))
                    self.assertEqual(host["apiProviders"]["preview-local"]["endpoint"], config["endpoint"])
                    self.assertEqual(len(host["providers"]), 2)
                    for seat in host["providers"].values():
                        self.assertEqual(seat["models"], [config["model"]])
                        self.assertEqual(seat["maxParallel"], 1)
                        self.assertFalse(seat["awaitHealth"])
                        self.assertEqual((private.parent / seat["apiKeyFile"]).read_text(), config["apiKey"])
                    self.assertNotIn(config["apiKey"], str(command) + str(env))
                    if fail:
                        raise RuntimeError("Host launch failed")
                    self.snapshot(private, host)

                with patch.object(run, "launch", side_effect=launch), patch.object(run, "network_connected", return_value=True):
                    try:
                        if fail:
                            with self.assertRaisesRegex(RuntimeError, "Host launch failed"):
                                run.start_chat_workers()
                        else:
                            run.start_chat_workers()
                            self.assertEqual({"alpha": "id-preview-chat-alpha", "beta": "id-preview-chat-beta"}, run.chat_workers)
                    finally:
                        run.close()
                self.assertEqual(["chat-host"], launched)
                self.assertFalse(run.chat_private.exists())
                self.assertEqual(config, json.loads(source.read_text(encoding="utf-8")))

    def test_rejects_explicit_provider_when_preview_chat_workers_are_disabled(self):
        local = self.local
        with tempfile.TemporaryDirectory() as temp:
            runtime = Path(temp) / "runtime.yml"
            runtime.write_text("xa.mass.scenarios.llm.enabled: false\n", encoding="utf-8")
            for flags in (["--profile", "consumer"], ["--no-java-workers"], ["--runtime-config", str(runtime)]):
                with self.subTest(flags=flags):
                    args = local.parse_arguments([*flags, "--chat-upstream-config", "unused.json"])
                    with self.assertRaisesRegex(ValueError, "requires enabled Preview Chat Workers"):
                        local.resolve(args, product=SRC)

    def test_reference_topology_uses_one_host_and_distinct_provider_endpoints(self):
        local = self.local
        with tempfile.TemporaryDirectory() as temp:
            work = Path(temp)
            path = work / "reference.json"
            models = {model: {"endpoint": f"http://127.0.0.1:{8080 + offset}/v1/messages",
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
            run.chat_jar = work / "llm-worker.jar"
            self.supply(run)
            launched = {}

            def launch(name, args, env):
                private = Path(args[-1])
                self.assertEqual(run.output / "chat-private", private.parent)
                launched[name] = json.loads(private.read_text(encoding="utf-8"))
                for p in launched[name]["providers"].values():
                    self.assertNotIn((private.parent / p["apiKeyFile"]).read_text(), str(args) + str(env))
                self.snapshot(private, launched[name])

            try:
                with patch.object(run, "launch", side_effect=launch), patch.object(run, "network_connected", return_value=True):
                    run.start_chat_workers()
                self.assertEqual({"chat-host"}, set(launched))
                for id_, model, aliases in (("provider-a", "qwen3-0.6b", ["alpha", "beta"]), ("provider-b", "qwen3-1.7b", ["gamma"])):
                    host = launched["chat-host"]
                    self.assertEqual(host["apiProviders"][id_]["endpoint"], models[model]["endpoint"])
                    for alias in aliases:
                        client = "preview-chat-" + alias
                        self.assertEqual({"apiProvider": id_, "models": [model], "apiKeyFile": client+".key",
                                          "maxParallel": 1, "awaitHealth": True, "clientWorkerKeys": [client]},
                                         host["providers"][client])
                        self.assertEqual((run.chat_private / (client+".key")).read_text(), models[model]["apiKey"])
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
            for endpoint in ("http://localhost:8080/v1/messages", "http://127.0.0.1:0/v1/messages",
                             "http://127.0.0.1:8080/v1/chat/completions", "http://127.0.0.1:8080/v1/messages?secret=value"):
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
        req = urllib.request.Request(f"http://127.0.0.1:{self.server.server_port}/v1/messages",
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
            self.assertIn("event: message_stop", response)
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
