"""Private Host migration has no network, runtime or credential dependencies."""

import copy
import json
from pathlib import Path
import stat
import sys
from tempfile import TemporaryDirectory
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[3]))
import chat_reference as migration


class ProviderBindingsTest(unittest.TestCase):
    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        directory = Path(temp.name)
        self.source, self.plan, self.output = (
            directory / n for n in ("worker.json", "bindings.json", "next.json")
        )
        self.channel = dict(
            endpoint="https://private.example/v1/messages",
            authentication="bearer",
            modelMapping={"a": "via/a", "b": "via/b"},
        )
        self.old = dict(
            hostKey="lab",
            runtimeApiBaseUrl="https://runtime.example",
            statusFile="state.json",
            gatewayCredentialFile="secret-dir/old",
            apiProviders={"local": self.channel},
            providers={
                "p1": dict(
                    apiProvider="local",
                    models=["a"],
                    maxParallel=2,
                    clientWorkerKeys=["w1", "w2"],
                    apiKeyFile="secret-dir/upstream",
                ),
                "p2": dict(apiProvider="local", models=["b"], maxParallel=1, apiKeyFile="secret-dir/other"),
            },
        )
        self.approved = dict(
            hostKey="lab",
            providerAccessKeyFile="secret-dir/provider",
            enableManagement=True,
            providers={
                pid: dict(
                    copy.deepcopy(self.channel),
                    apiProvider="local",
                    definitionId="magpie-lab",
                    definitionRevision=1,
                    addressMode="host",
                )
                for pid in self.old["providers"]
            },
        )

    def save(self):
        self.source.write_text(json.dumps(self.old))
        self.plan.write_text(json.dumps(self.approved))

    def generate(self):
        return migration.migrate_provider_bindings(self.source, self.plan, self.output)

    def test_exact_bindings_without_reading_credentials_or_overwriting_files(self):
        self.save()
        report = migration.inspect_provider_bindings(self.source)
        self.assertEqual(3, report["maxParallel"])
        self.assertTrue(all("unbound" in p["issues"] for p in report["instances"]))
        result = self.generate()
        self.assertTrue(result["registrationMayChange"])
        self.assertEqual(result["channels"], 1)
        self.assertNotRegex(json.dumps([report, result]), "https|secret-dir|private.example")
        new = json.loads(self.output.read_text())
        self.assertEqual(new["providers"], self.old["providers"])
        self.assertTrue(new["requireQualifiedChannels"])
        self.assertEqual(new["management"], dict(enabled=True, revision=1))
        self.assertNotIn("gatewayCredentialFile", new)
        self.assertEqual("magpie-lab", new["apiProviders"]["local"]["definitionId"])
        self.assertEqual(self.old, json.loads(self.source.read_text()))
        if sys.platform != "win32":
            self.assertEqual(0o600, stat.S_IMODE(self.output.stat().st_mode))
        with self.assertRaises(ValueError):
            self.generate()
        self.assertEqual(new, json.loads(self.output.read_text()))

    def test_reject_changes_duplicates_inline_secrets_and_path_aliases(self):
        self.save()
        for name, value in (
            ("endpoint", "https://changed.example/v1/messages"),
            ("modelMapping", {"a": "b"}),
            ("definitionId", "alternate"),
            ("authentication", "none"),
            ("apiProvider", "other"),
        ):
            plan = copy.deepcopy(self.approved)
            plan["providers"]["p1"][name] = value
            self.plan.write_text(json.dumps(plan))
            with self.assertRaises(ValueError):
                self.generate()
        self.save()
        for raw in (
            self.source.read_text().replace('"p1":', '"p1":{},"p1":'),
            self.source.read_text().replace('"apiKeyFile"', '"apiKeys"'),
            self.source.read_text().replace("secret-dir/upstream", "secret-dir/provider"),
            self.source.read_text().replace("state.json", "next.json"),
            self.source.read_text().replace("secret-dir/other", ""),
            self.source.read_text().replace('"w2"', '"w1"'),
        ):
            self.source.write_text(raw)
            with self.assertRaisesRegex(ValueError, "^(?!.*(?:private|secret-dir|https))"):
                self.generate()
            self.assertEqual(raw, self.source.read_text())
            self.assertFalse(self.output.exists())
