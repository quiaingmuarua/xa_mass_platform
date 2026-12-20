from __future__ import annotations

import io
import re
import subprocess
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from unittest.mock import patch

import check_proof_selection as proof_selection
from explain_proof_selection import ALL_CHAT, chat_selection, explain, prerequisites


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
            ("integrations/scenario-coexistence/run_proof.py",
             {"product_coexistence"}, {"candidate_distributions", "candidate_preview"}),
            ("xa-llm/deployment/worker-groups.json",
             {"chat_provider", "runtime_distribution"}, {"candidate_distributions", "candidate_preview"}),
            ("xa-llm/acceptance/BusinessWorker.java", {"chat_provider"}, {"candidate_distributions"}),
            ("xa-llm/providers/Dockerfile", {"chat_provider"}, {"candidate_distributions", "candidate_preview"}),
            ("xa-llm/run_consumer.py", {"chat_provider"}, {"candidate_distributions", "candidate_preview"}),
            ("xa-llm/acceptance/ProviderOwnerCheck.java", {"chat_provider"}, {"candidate_distributions", "candidate_preview"}),
            ("xa-llm/worker-host/packaging/chat_host_assets/reference/install.py",
             {"chat_provider", "product_coexistence", "runtime_distribution"}, {"candidate_distributions", "candidate_preview"}),
            ("xa-llm/worker-host/src/provider/java/com/xa/mass/worker/javase/MessagesProvider.java",
             {"chat_provider", "jvm_contracts", "runtime_boundary"}, {"candidate_distributions"}),
            ("xa-llm/worker-host/src/main/java/com/xa/mass/worker/javase/ChatHostConfig.java",
             {"chat_provider", "jvm_contracts", "runtime_boundary"}, {"candidate_distributions"}),
            ("xa-llm/acceptance/requirements-sdk.txt", {"chat_provider", "llm_evaluation_checks"}, {"candidate_distributions"}),
            ("xa-llm/acceptance/builtin_proof.py", {"chat_provider"}, {"candidate_distributions"}),
            ("xa-llm/acceptance/model_identity_proof.py", {"chat_provider"}, {"candidate_distributions"}),
            ("xa-llm/acceptance/shared_capacity.py", {"chat_provider"}, {"candidate_distributions"}),
            ("xa-llm/acceptance/sdk_evidence.py", {"chat_provider"}, {"candidate_distributions"}),
            ("xa-llm/acceptance/java/build.gradle", {"chat_provider", "llm_capacity_checks"}, {"candidate_distributions"}),
            ("xa-llm/acceptance/java/src/main/java/com/xa/mass/llm/check/Main.java",
             {"chat_provider"}, {"candidate_distributions"}),
            ("xa-llm/acceptance/consume_release.py", {"chat_provider"}, {"candidate_distributions"}),
            ("xa-llm/acceptance/java/src/main/java/com/xa/mass/llm/check/NativeMessages.java",
             {"chat_provider"}, {"candidate_distributions"}),
            ("xa-llm/acceptance/gateway_process.py", {"chat_provider"}, {"candidate_distributions"}),
            ("xa-llm/acceptance/run_coding_task.py", {"llm_evaluation_checks"}, set()),
            ("xa-llm/acceptance/public_coding.py", {"llm_evaluation_checks"}, set()),
            ("xa-llm/acceptance/coding_budget.py", {"llm_evaluation_checks"}, set()),
            ("xa-llm/acceptance/README.md", set(), set()),
            ("xa-llm/acceptance/capacity/README.md", set(), set()),
            ("xa-llm/acceptance/java/src/performance/java/com/xa/mass/llm/perf/Generator.java", {"llm_capacity_checks"}, set()),
            ("xa-llm/acceptance/test_capacity.py", {"llm_capacity_checks"}, set()),
            ("xa-llm/acceptance/java/src/performanceTest/java/com/xa/mass/llm/perf/WorkloadTest.java",
             {"llm_capacity_checks"}, set()),
            ("xa-llm/web/src/LlmWorkspace.vue", {"frontend"}, set()),
            ("xa-llm/web/src/chat/ChatPage.vue", {"frontend"}, set()),
            ("distribution/server/staging-canary.properties", {"jvm_contracts"}, set()),
            ("distribution/worker-sdk/build.gradle",
             {"android_consumer", "chat_provider", "independent_consumer"}, {"android_apk", "candidate_distributions"}),
            ("xa-llm/AGENTS.md", set(), set()),
            ("TESTING.md", set(), set()),
        ]
        for path, lanes, producers in examples:
            with self.subTest(path=path):
                actual = proof_selection.selected_lanes(path, filters)
                self.assertEqual(lanes, actual)
                checks = chat_selection([path]) if "chat_provider" in actual else set()
                self.assertEqual(producers, {job for job, active in prerequisites(actual, checks).items() if active})

    def test_chat_uses_the_event_file_union_without_implicit_preview_or_capacity(self):
        def select(files, *extra):
            output = io.StringIO()
            with patch("explain_proof_selection.changed_paths", return_value=[".github/workflows/proof-ci.yml"]), redirect_stdout(io.StringIO()):
                explain("main", {"chat_provider", *extra}, chat_files=files, output=output)
            return dict(line.split("=", 1) for line in output.getvalue().splitlines())
        task = "xa-llm/acceptance/repair_task.py"
        ordinary = select([task])
        self.assertEqual("repair", ordinary["chat_checks"])
        self.assertEqual("false", ordinary["candidate_preview"])
        self.assertEqual("true", ordinary["candidate_distributions"])
        self.assertEqual("skipped", ordinary["capacity_checks_owner"])
        sdk = select(["distribution/worker-sdk/build.gradle"])
        self.assertEqual("repair,gatewayOnly", sdk["chat_checks"])
        self.assertEqual("false", sdk["candidate_preview"])
        mixed = select([task, "xa-llm/chat-api/src/main/MessagesController.java"], "product_coexistence",
                       "llm_capacity_checks")
        self.assertEqual("true", mixed["candidate_preview"])
        self.assertEqual("chat-provider", mixed["capacity_checks_owner"])
        self.assertEqual({"gatewayOnly", "personal", "repair"}, set(mixed["chat_checks"].split(",")))
        self.assertEqual("", mixed["preview_checks"])
        self.assertEqual("repair", mixed["chat_checks"].split(",")[0])
        self.assertEqual("false", mixed["chat_image"])
        self.assertEqual(ALL_CHAT, chat_selection(["unknown-shared-input"]))
        self.assertEqual("true", select([task], "llm_evaluation_checks")["evaluation"])
        self.assertEqual(ALL_CHAT, chat_selection([], manual=True))
        with self.assertRaises(ValueError):
            select([])

    def test_chat_risks_include_their_shared_callers(self):
        for path, required in [
                ("chat-api/ProviderAffinity.java", {"providerAffinity", "gatewayOnly"}),
                ("worker-host/src/provider/java/MessagesProvider.java", {"personal", "builtIn", "gatewayOnly", "recovery"}),
                ("acceptance/shared_capacity.py", {"sharedCapacity", "providerAffinity", "members", "personal", "builtIn"}),
                ("acceptance/adapter_relay.py", {"preview", "liveness"}),
                ("providers/Dockerfile", {"image"}),
                ("chat-api/UsageController.java", {"gatewayOnly", "members"}),
                ("worker-host/src/provider/ChatStreamingHandler.java", {"gatewayOnly", "recovery", "builtIn"}),
                ("chat-api/ClientModels.java", {"gatewayOnly", "personal", "cutover"}),
                ("chat-api/UserDirectory.java", {"members"})]:
            with self.subTest(path=path):
                self.assertTrue(required <= chat_selection(["xa-llm/" + path]))

    def test_capacity_checks_follow_the_event_without_forcing_artifacts(self):
        checks = {"llm_capacity_checks"}
        for paths, manual, owner, preview in (
            ([], False, "skipped", "skipped"),
            (["xa-llm/acceptance/java/src/performance/java/com/xa/mass/llm/perf/Scale.java"], False, "changes", "skipped"),
            (["xa-llm/acceptance/run_capacity.py", "xa-llm/acceptance/standard_runtime.py"],
             False, "chat-provider", "selected"),
            (["xa-llm/acceptance/java/src/performanceTest/java/com/xa/mass/llm/perf/WorkloadTest.java"], True, "chat-provider", "selected"),
        ):
            with self.subTest(paths=paths, manual=manual), patch("explain_proof_selection.changed_paths",
                    return_value=paths), patch("builtins.print") as output:
                explain("origin/main", manual=manual)
                output.assert_any_call("llm_capacity_checks=" + owner)
                output.assert_any_call("candidate_preview=" + preview)
                output.assert_any_call("candidate_distributions=" + preview)
        # The event list can differ from a local diff, e.g. when GitHub classifies a rename.
        with patch("explain_proof_selection.changed_paths", return_value=[]), patch("builtins.print") as output:
            explain("origin/main", filtered=checks)
            output.assert_any_call("llm_capacity_checks=changes")

    def test_canary_and_packaged_config_changes_select_both_owners(self) -> None:
        paths = [
            "distribution/server/staging-canary.properties",
            "distribution/server/src/main/dist/examples/consumer-business/runtime.yaml",
        ]
        with patch("explain_proof_selection.changed_paths", return_value=paths), patch("builtins.print") as output:
            explain("origin/main")
        output.assert_any_call("selectedLanes=chat_provider,jvm_contracts,product_coexistence,runtime_distribution")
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
