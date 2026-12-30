from __future__ import annotations

import importlib.util
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import proof_gate

ROOT = Path(__file__).resolve().parents[2]


class ConsumerProofGateTest(unittest.TestCase):
    @staticmethod
    def jobs(*selected, manual=False):
        owners = set(proof_gate.DECISIONS) if manual else set(selected)
        active = proof_gate.ALWAYS | owners
        if manual:
            active.add(proof_gate.RELEASE)
        jobs = {job: {"result": "success" if job in active else "skipped", "outputs": {}}
                for job in proof_gate.ALWAYS | set(proof_gate.DECISIONS) | {proof_gate.RELEASE}}
        choices = jobs["changes"]["outputs"]
        choices.update({key: str(job in owners).lower() for job, key in proof_gate.DECISIONS.items()})
        choices.update(preflight="success", android_consumer=str(manual).lower(),
                       android_suite="all", runtime_suite="all", usage_evidence=str(manual).lower(),
                       provider_delivery="true")
        if manual:
            jobs["product-coexistence"]["outputs"]["usage_outcome"] = "success"
        return jobs

    def test_every_owner_producer_and_consumer_is_binding(self):
        for manual, selected in (
            (True, ()), (False, ()), (False, ("android-host",)),
            (False, ("candidate-distributions", "independent-consumer")),
            (False, ("candidate-distributions", "chat-provider")),
            (False, ("candidate-distributions", "candidate-preview", "product-coexistence", "chat-provider")),
        ):
            jobs = self.jobs(*selected, manual=manual)
            proof_gate.evaluate(jobs, manual=manual)
            for job, task in jobs.items():
                for outcome in ("success", "skipped", "failure", "cancelled", ""):
                    if outcome == task["result"]:
                        continue
                    with self.subTest(job=job, outcome=outcome, manual=manual), self.assertRaises(ValueError):
                        proof_gate.evaluate({**jobs, job: dict(task, result=outcome)}, manual=manual)

    def test_missing_dependency_or_decision_is_never_a_skip(self):
        jobs = self.jobs()
        for key in ("changes", "docs-contract", "candidate-preview", "forward-upgrade", "android-emulator-worker"):
            with self.assertRaises(ValueError):
                proof_gate.evaluate({k: v for k, v in jobs.items() if k != key}, manual=False)
        del jobs["changes"]["outputs"]["jvm_contracts"]
        with self.assertRaises(ValueError):
            proof_gate.evaluate(jobs, manual=False)

    def test_missing_producers_and_unconfirmed_preflight_are_rejected(self):
        for consumer in ("product-coexistence", "chat-provider", "android-emulator-worker",
                         "forward-upgrade", "independent-consumer", "runtime-distribution"):
            with self.assertRaises(ValueError):
                proof_gate.evaluate(self.jobs(consumer), manual=False)
        jobs = self.jobs()
        jobs["changes"]["outputs"]["preflight"] = "skipped"
        with self.assertRaises(ValueError):
            proof_gate.evaluate(jobs, manual=False)

    def test_mixed_consumer_uses_its_own_apks_unless_the_sdk_is_also_selected(self):
        jobs = self.jobs("android-emulator-worker", "candidate-distributions")
        choices = jobs["changes"]["outputs"]
        choices["android_suite"] = "mixed"
        proof_gate.evaluate(jobs, manual=False)
        choices["android_consumer"] = "true"
        with self.assertRaises(ValueError):
            proof_gate.evaluate(jobs, manual=False)
        jobs["android-apk"]["result"] = "success"
        choices["android_apk"] = "true"
        proof_gate.evaluate(jobs, manual=False)
        choices["android_consumer"] = "false"
        with self.assertRaises(ValueError):
            proof_gate.evaluate(jobs, manual=False)

    def test_exactly_one_consumer_must_prove_usage(self):
        for preview in (True, False):
            jobs = self.jobs("candidate-distributions", "chat-provider",
                             *(("candidate-preview", "product-coexistence") if preview else ()))
            jobs["changes"]["outputs"]["usage_evidence"] = "true"
            selected, other = ("product-coexistence", "chat-provider") if preview else ("chat-provider", "product-coexistence")
            jobs[selected]["outputs"]["usage_outcome"] = "success"
            proof_gate.evaluate(jobs, manual=False)
            for result in ("skipped", "failure", "cancelled", ""):
                with self.assertRaises(ValueError):
                    jobs[selected]["outputs"]["usage_outcome"] = result
                    proof_gate.evaluate(jobs, manual=False)
            jobs[selected]["outputs"]["usage_outcome"] = jobs[other]["outputs"]["usage_outcome"] = "success"
            with self.assertRaises(ValueError):
                proof_gate.evaluate(jobs, manual=False)

    def test_manual_proof_cannot_narrow_any_stage(self):
        for key, choices in (("android_suite", ["batch-checks", "messages", "mixed"]),
                             ("runtime_suite", ["package", "installation", "gateway"]), ("usage_evidence", ["false"]),
                             ("provider_delivery", ["false"])):
            for value in choices + [""]:
                jobs = self.jobs(manual=True)
                jobs["changes"]["outputs"][key] = value
                with self.assertRaises(ValueError):
                    proof_gate.evaluate(jobs, manual=True)
        for stage in ("package", "installation", "gateway", "all"):
            jobs = self.jobs("candidate-distributions", "runtime-distribution")
            jobs["changes"]["outputs"]["runtime_suite"] = stage
            proof_gate.evaluate(jobs, manual=False)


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
