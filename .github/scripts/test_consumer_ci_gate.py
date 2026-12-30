from __future__ import annotations

import os
import importlib.util
import json
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import textwrap
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]


class ConsumerProofGateTest(unittest.TestCase):
    def run_gate(self, *, manual=False, stages=False, **overrides):
        workflow = (ROOT / ".github/workflows/proof-ci.yml").read_text(encoding="utf-8")
        decisions, gate = workflow.split("      - name: Require every selected proof lane", 1)
        if stages:
            gate = decisions.split("      - name: Require complete, compatible stage decisions", 1)[1]
        script = textwrap.dedent(gate.split("        run: |\n", 1)[1])
        environment = dict(os.environ)
        for name in set(re.findall(r"\$([A-Z_]+)", script)):
            if name.endswith("_SELECTED"):
                environment[name] = "false"
            elif name.endswith("_RESULT"):
                environment[name] = "success" if manual else "skipped"
        environment.update(EVENT_NAME="workflow_dispatch" if manual else "push",
                           CHANGES_RESULT="success", DOCS_RESULT="success")
        environment.update(overrides)
        bash = Path("C:/Program Files/Git/bin/bash.exe") if os.name == "nt" else None
        executable = str(bash) if bash and bash.is_file() else shutil.which("bash")
        self.assertIsNotNone(executable, "Proof Gate contract requires Bash")
        with tempfile.TemporaryDirectory() as directory:
            environment["GITHUB_STEP_SUMMARY"] = (Path(directory) / "summary").as_posix()
            return subprocess.run([executable, "-c", script], env=environment,
                                  capture_output=True, text=True).returncode

    def test_manual_gate_requires_all_profiles_and_missing_decisions_fail(self):
        complete = dict(ANDROID="all", RUNTIME="all", USAGE="true", DELIVERY="true",
                        CANDIDATE_PREVIEW_SELECTED="true", PRODUCT_USAGE="success", CHAT_USAGE="skipped")
        for result in ("skipped", "failure", "cancelled", ""):
            self.assertNotEqual(0, self.run_gate(stages=True, **dict(complete, PRODUCT_USAGE=result)))
        self.assertNotEqual(0, self.run_gate(stages=True, **dict(complete, CHAT_USAGE="success")))
        direct = dict(complete, CANDIDATE_PREVIEW_SELECTED="false", PRODUCT_USAGE="", CHAT_USAGE="success")
        self.assertEqual(0, self.run_gate(stages=True, **direct))
        self.assertNotEqual(0, self.run_gate(stages=True, **dict(direct, CHAT_USAGE="skipped")))
        self.assertEqual(0, self.run_gate(manual=True, stages=True, **complete))
        for key, choices in (("ANDROID", ["batch-checks", "messages", "mixed"]), ("RUNTIME", ["installation"]),
                             ("USAGE", ["false"]), ("DELIVERY", ["false"])):
            for value in choices:
                partial = dict(complete, **{key: value})
                self.assertEqual(0, self.run_gate(stages=True, **partial))
                self.assertNotEqual(0, self.run_gate(stages=True, manual=True, **partial))
            self.assertNotEqual(0, self.run_gate(stages=True, **dict(complete, **{key: ""})))
        self.assertNotEqual(0, self.run_gate(JVM_CONTRACTS_SELECTED=""))
        self.assertNotEqual(0, self.run_gate(manual=True, BOOT_COMPOSITION_RESULT="skipped"))

    def test_independent_consumer_requires_the_candidate_and_skips_unrelated_consumers(self):
        selected = dict(CANDIDATE_DISTRIBUTIONS_SELECTED="true", CANDIDATE_DISTRIBUTIONS_RESULT="success",
                        INDEPENDENT_CONSUMER_SELECTED="true", INDEPENDENT_CONSUMER_RESULT="success")
        self.assertEqual(0, self.run_gate(**selected))
        for key in ("CANDIDATE_DISTRIBUTIONS_RESULT", "INDEPENDENT_CONSUMER_RESULT"):
            for outcome in ("skipped", "failure", ""):
                with self.subTest(key=key, outcome=outcome):
                    self.assertNotEqual(0, self.run_gate(**dict(selected, **{key: outcome})))
        for extra in ("ANDROID_APK_RESULT", "RUNTIME_DISTRIBUTION_RESULT", "CANDIDATE_PREVIEW_RESULT"):
            self.assertNotEqual(0, self.run_gate(**dict(selected, **{extra: "success"})))

    def test_chat_requires_only_selected_producers_and_cannot_silently_skip(self):
        event = dict(CANDIDATE_DISTRIBUTIONS_SELECTED="true", CANDIDATE_DISTRIBUTIONS_RESULT="success",
                     CHAT_PROVIDER_SELECTED="true", CHAT_PROVIDER_RESULT="success")
        for preview in (False, True):
            if preview:
                event.update(CANDIDATE_PREVIEW_SELECTED="true", CANDIDATE_PREVIEW_RESULT="success")
            self.assertEqual(0, self.run_gate(**event))
            for key in [k for k in event if k.endswith("_RESULT")]:
                for outcome in ("failure", "cancelled", "skipped", ""):
                    self.assertNotEqual(0, self.run_gate(**dict(event, **{key: outcome})))

    def test_pure_owner_checks_need_no_archive_chain(self):
        self.assertNotEqual(0, self.run_gate(CHANGES_RESULT="failure"))
        self.assertEqual(0, self.run_gate(ANDROID_HOST_SELECTED="true", ANDROID_HOST_RESULT="success"))

    def test_complete_manual_proof_rejects_missing_candidate_and_emulator(self):
        self.assertEqual(0, self.run_gate(manual=True))
        self.assertNotEqual(0, self.run_gate(manual=True, CANDIDATE_DISTRIBUTIONS_RESULT="skipped"))
        self.assertNotEqual(0, self.run_gate(manual=True, ANDROID_EMULATOR_RESULT="failure"))
        self.assertNotEqual(0, self.run_gate(manual=True, INDEPENDENT_CONSUMER_RESULT="skipped"))
        self.assertNotEqual(0, self.run_gate(manual=True, FORWARD_UPGRADE_RESULT="skipped"))
        self.assertNotEqual(0, self.run_gate(FORWARD_UPGRADE_SELECTED="true",FORWARD_UPGRADE_RESULT="failure"))
        self.assertNotEqual(0, self.run_gate(manual=True, CANDIDATE_PREVIEW_RESULT="skipped"))

    def test_product_selection_and_complete_manual_proof_require_success(self):
        selected = dict(CANDIDATE_PREVIEW_SELECTED="true", CANDIDATE_PREVIEW_RESULT="success",
                        PRODUCT_COEXISTENCE_SELECTED="true", PRODUCT_COEXISTENCE_RESULT="success", BOOT_COMPOSITION_RESULT="success")
        self.assertEqual(0, self.run_gate(**selected))
        for outcome in ("failure", "cancelled", "skipped", ""):
            with self.subTest(outcome=outcome):
                for key in ("PRODUCT_COEXISTENCE_RESULT", "CANDIDATE_PREVIEW_RESULT", "BOOT_COMPOSITION_RESULT"):
                    self.assertNotEqual(0, self.run_gate(**dict(selected, **{key: outcome})))
                self.assertNotEqual(0, self.run_gate(manual=True,
                                                   PRODUCT_COEXISTENCE_RESULT=outcome))
        self.assertEqual(0, self.run_gate(PRODUCT_COEXISTENCE_RESULT="skipped"))
        self.assertNotEqual(0, self.run_gate(PRODUCT_COEXISTENCE_RESULT="success"))


class AndroidConsumerCredentialBuildTest(unittest.TestCase):
    def test_build_property_and_provenance_match_each_explicit_mode(self):
        spec = importlib.util.spec_from_file_location("credential_build_consumer", ROOT / ".github/scripts/build_android_consumer.py")
        builder = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(builder)
        for required in (False, True):
            with self.subTest(required=required), tempfile.TemporaryDirectory() as directory:
                output = Path(directory) / "apks"
                commands = []
                def copy(project):
                    project.mkdir()
                    (project / "run_consumer.py").write_text(
                        "def prepare_options(options, workspace):\n    return {'sdkRoot': str(workspace / 'sdk')}\n", encoding="utf-8")
                def build(command, cwd):
                    commands.append(command)
                    project = Path(cwd)
                    (project / "build").mkdir()
                    (project / "build/sdk-consumption.json").write_text('{"fixture":true}', encoding="utf-8")
                    for variant in ("debug", "lab1", "lab2", "lab3"):
                        apk = project / f"worker-demo/build/outputs/apk/{variant}/xa-mass-android-worker-demo-{variant}.apk"
                        apk.parent.mkdir(parents=True)
                        apk.write_bytes(variant.encode())
                    return subprocess.CompletedProcess(command, 0)
                arguments = ["--runtime-archive", "runtime.zip", "--sdk-archive", "sdk.zip", "--version", "3.2.0",
                             "--commit", "a" * 40, "--runtime-sha256", "b" * 64, "--sdk-sha256", "c" * 64,
                             "--runtime-api-base-url", "https://workers.example", "--output-dir", str(output)]
                if required: arguments.append("--gateway-credential-required")
                with patch.object(builder.consumer, "copy_consumer", side_effect=copy), \
                        patch.object(builder.subprocess, "run", side_effect=build), \
                        patch.object(builder.subprocess, "check_output", return_value="d" * 40):
                    self.assertEqual(0, builder.main(arguments))
                self.assertEqual(1, len(commands))
                self.assertIn(f"-PxaMassGatewayCredentialRequired={str(required).lower()}", commands[0])
                provenance = json.loads((output / "apk-provenance.json").read_text())
                self.assertIs(provenance["gatewayCredentialRequired"], required)
                self.assertEqual("https://workers.example", provenance["runtimeApiBaseUrl"])
                self.assertEqual("d" * 40, provenance["consumerSourceCommit"])


if __name__ == "__main__":
    unittest.main()
