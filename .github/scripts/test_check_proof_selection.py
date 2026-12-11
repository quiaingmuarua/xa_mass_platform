from __future__ import annotations

import re
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import check_proof_selection as proof_selection
from explain_proof_selection import explain, prerequisites


class ProofSelectionContractTest(unittest.TestCase):

    def test_double_star_matches_root_and_nested_paths(self) -> None:
        self.assertTrue(proof_selection.matches("README.md", "**/*.md"))
        self.assertTrue(proof_selection.matches("doc/README.md", "**/*.md"))
        self.assertFalse(proof_selection.matches("README.txt", "**/*.md"))

    def test_double_star_between_segments_can_be_empty(self) -> None:
        pattern = "xa-android/**/src/main/**"
        self.assertTrue(
            proof_selection.matches("xa-android/demo/src/main/App.java", pattern)
        )
        self.assertTrue(
            proof_selection.matches(
                "xa-android/worker/demo/src/main/App.java",
                pattern,
            )
        )

    def test_star_does_not_cross_directory_boundary(self) -> None:
        pattern = "server/api/model/TaskRpcCall*.java"
        self.assertTrue(
            proof_selection.matches(
                "server/api/model/TaskRpcCallRequest.java",
                pattern,
            )
        )
        self.assertFalse(
            proof_selection.matches(
                "server/api/model/nested/TaskRpcCallRequest.java",
                pattern,
            )
        )

    def test_markdown_exclusion_overrides_positive_rule(self) -> None:
        rules = ["transport/worker-core/**", "!**/*.md"]
        self.assertTrue(
            proof_selection.lane_matches(
                "transport/worker-core/src/main/Worker.java",
                rules,
            )
        )
        self.assertFalse(
            proof_selection.lane_matches(
                "transport/worker-core/README.md",
                rules,
            )
        )

    def test_filter_parser_rejects_unowned_yaml_shape(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            filters = Path(directory) / "filters.yml"
            filters.write_text(
                "lane:\n    nested: value\n",
                encoding="utf-8",
            )
            with self.assertRaisesRegex(ValueError, "unsupported filter syntax"):
                proof_selection.load_filters(filters)

    def test_current_repository_contract_is_closed(self) -> None:
        self.assertEqual([], proof_selection.validate())

    def test_sms_has_one_pr_orchestrator_and_preserves_existing_manual_proof(self) -> None:
        workflow = proof_selection.WORKFLOW_FILE.read_text(encoding="utf-8")
        sms = (proof_selection.ROOT / ".github/workflows/sms-reception-preview.yml").read_text(encoding="utf-8")
        triggers = sms.split("permissions:", 1)[0]
        self.assertIn("  workflow_call:", triggers)
        self.assertIn("  workflow_dispatch:", triggers)
        self.assertNotIn("  pull_request:", triggers)
        self.assertIn("group: sms-reception-${{ github.workflow }}-${{ github.ref }}", sms)
        call = "uses: ./.github/workflows/sms-reception-preview.yml"
        self.assertEqual(1, workflow.count(call))
        job = re.search(r"(?ms)^  sms-reception-preview:\n(.*?)(?=^  [a-z]|\Z)", workflow)
        self.assertIsNotNone(job)
        for contract in ("name: SMS Reception Preview", "needs: [changes, candidate-preview]", call,
                         "needs.changes.outputs.sms_reception_preview == 'true'",
                         "github.event_name == 'workflow_dispatch'"):
            self.assertIn(contract, job.group(1))
        gate = workflow.split("  proof-gate:", 1)[1]
        self.assertIn("      - sms-reception-preview\n", gate)
        for command in (":server_boot_jvm:smsCompositionIntegrationTest",
                        "run_acceptance.py --scenario functional --port 18440 --root",
                        "run_acceptance.py --scenario lifecycle --port 18420 --root"):
            self.assertIn(command, sms)

    def test_public_acceptance_routes_each_cron_to_one_workload(self):
        workflows = proof_selection.ROOT / ".github/workflows"
        scheduled = {}
        for path in workflows.glob("*.yml"):
            body = path.read_text(encoding="utf-8")
            if "  schedule:" in body and ("distribution.canary.StagingCanary" in body
                                          or "run_independent_runtime.py release" in body):
                scheduled[path.name] = body
        self.assertEqual({"independent-runtime-nightly.yml"}, set(scheduled))
        triggers, jobs = scheduled["independent-runtime-nightly.yml"].split("\njobs:\n", 1)
        routes = {"hourly": "15 * * * *", "nightly": "43 18 * * *"}
        self.assertCountEqual(routes.values(), re.findall(r"^    - cron: '([^']+)'", triggers, re.M))
        for job, cron in routes.items():
            with self.subTest(job=job):
                body = re.search(rf"(?ms)^  {job}:\n(.*?)(?=^  [\w-]+:|\Z)", jobs).group(1)
                self.assertEqual([cron], re.findall(r"github.event.schedule == '([^']+)'", body))
                self.assertIn(f"github.event_name == 'workflow_dispatch' && inputs.mode == '{job}'", body)
        for job in ("released-consumer", "staged-consumer"):
            with self.subTest(job=job):
                body = re.search(rf"(?ms)^  {job}:\n(.*?)(?=^  [\w-]+:|\Z)", jobs).group(1)
                guard = re.search(r"^    if: (.*)$", body, re.M).group(1)
                self.assertIn("github.event_name == 'workflow_dispatch'", guard)
                self.assertIn("inputs.mode == 'legacy'", guard)
                self.assertNotIn("schedule", guard)
        nightly_gcp = re.search(r"(?ms)^  nightly:\n(.*?)(?=^  [\w-]+:|\Z)", jobs).group(1)
        self.assertIn("environment: release-preview-load", nightly_gcp)
        self.assertNotIn("services:", nightly_gcp)
        nightly_local = re.search(r"(?ms)^  nightly-local:\n(.*?)(?=^  [\w-]+:|\Z)", jobs).group(1)
        self.assertNotIn("environment: release-preview-load", nightly_local)
        self.assertIn("services:", nightly_local)
        self.assertNotIn("schedule", nightly_local)

    def test_single_path_selects_its_evidence_and_producers(self):
        filters = proof_selection.load_filters()
        examples = [
            ("integrations/independent-runtime/consumer/worker/src/main/java/nightly/NightlyWorker.java",
             {"android_emulator", "independent_consumer"}, {"android_apk", "candidate_distributions"}),
            ("distribution/server/staging_runtime_proof.py", {"runtime_distribution"}, {"candidate_distributions"}),
            ("scenarios/sms-reception-jvm/run_acceptance.py", {"sms_reception_preview"}, {"candidate_preview", "candidate_distributions"}),
            ("xa-llm/providers/Dockerfile", {"chat_provider"}, {"candidate_preview", "candidate_distributions"}),
            ("xa-llm/run_consumer.py", {"chat_provider"}, {"candidate_preview", "candidate_distributions"}),
            ("xa-llm/web/src/ChatPage.vue", {"frontend"}, set()),
            ("distribution/server/staging-canary.properties", {"jvm_contracts"}, set()),
            ("distribution/worker-sdk/build.gradle", {"android_consumer", "independent_consumer", "chat_provider"},
             {"android_apk", "candidate_distributions", "candidate_preview"}),
            ("xa-llm/AGENTS.md", set(), set()),
            ("TESTING.md", set(), set()),
        ]
        for path, lanes, producers in examples:
            with self.subTest(path=path):
                actual = proof_selection.selected_lanes(path, filters)
                self.assertEqual(lanes, actual)
                self.assertEqual(producers, {job for job, active in prerequisites(actual).items() if active})

    def test_canary_and_packaged_config_changes_select_both_owners(self) -> None:
        paths = [
            "distribution/server/staging-canary.properties",
            "distribution/server/src/main/dist/examples/consumer-business/runtime.yaml",
        ]
        with patch("explain_proof_selection.changed_paths", return_value=paths), patch("builtins.print") as output:
            explain("origin/main")
        output.assert_any_call("selectedLanes=jvm_contracts,product_coexistence,runtime_distribution,sms_reception_preview")
        output.assert_any_call("candidate_distributions=selected")
        output.assert_any_call("candidate_preview=selected")
        output.assert_any_call("android_apk=skipped")

    def test_repository_files_follow_uncommitted_moves(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            subprocess.run(["git", "init", "--quiet", str(root)], check=True)
            (root / ".gitignore").write_text("build/\n", encoding="utf-8")
            old = root / "binding.java"
            old.write_text("class Binding {}", encoding="utf-8")
            subprocess.run(["git", "add", "."], cwd=root, check=True)
            old.rename(root / "Endpoint 目录.java")
            (root / "build").mkdir()
            (root / "build/ignored.java").write_text("", encoding="utf-8")

            with patch.object(proof_selection, "ROOT", root):
                self.assertEqual(
                    {".gitignore", "Endpoint 目录.java"},
                    proof_selection.repository_files(),
                )


if __name__ == "__main__":
    unittest.main()
