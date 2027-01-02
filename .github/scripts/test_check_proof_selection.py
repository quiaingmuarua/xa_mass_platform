from __future__ import annotations

import re
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import check_proof_selection as proof_selection
from explain_proof_selection import affected, explain, prerequisites, stages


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


    def test_android_cannot_cancel_a_release_on_the_same_main_ref(self):
        # A main push can reach the emulator after a release dispatch for the
        # very same SHA. Only the workflow owns supersession across runs.
        workflow = (proof_selection.ROOT / ".github/workflows/proof-ci.yml").read_text(encoding="utf-8")
        header, jobs = workflow.split("\njobs:\n", 1)
        group = re.search(r"(?m)^concurrency:\n  group: (.+)$", header).group(1)
        self.assertIn("github.event_name == 'workflow_dispatch' && github.sha", group)
        self.assertIn("github.event.pull_request.number || github.ref", group)
        android = re.search(r"(?ms)^  android-emulator-worker:\n(.*?)(?=^  [\w-]+:|\Z)", jobs).group(1)
        self.assertNotRegex(android, r"(?m)^    concurrency:")
        self.assertIn("!cancelled()", android.split("    runs-on:", 1)[0])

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

    def test_nightly_local_runtime_jobs_provision_postgres_on_their_own_runner(self):
        # Matrix legs and archive consumers do not inherit the build runner's binaries.
        workflows = proof_selection.ROOT / ".github/workflows"
        action = ".github/actions/setup-postgresql"
        for workflow, jobs in {
            "worker-loaded-recovery": ("worker-loaded-recovery", "worker-convergence-health",
                                       "worker-dynamic-matching-1k"),
            "worker-call-performance": ("lane", "lane-ab"),
            "scenario-nightly": ("batch-checks-1k", "batch-checks-retention"),
            "independent-runtime-nightly": ("nightly-local", "released-consumer"),
            "xa-llm-streaming-performance": ("challenge",),
            "xa-llm-operator-nightly": ("journey",),
        }.items():
            text = (workflows / f"{workflow}.yml").read_text(encoding="utf-8")
            for job in jobs:
                with self.subTest(workflow=workflow, job=job):
                    body = re.search(rf"(?ms)^  {job}:\n(.*?)(?=^  [\w-]+:|\Z)", text).group(1)
                    checkout, setup, _ = body.partition(f"- uses: ./{action}\n")
                    self.assertTrue(setup)
                    self.assertIn("uses: actions/checkout@", checkout)
                    if "sparse-checkout:" in checkout:
                        self.assertIn(action, checkout)

    def test_single_path_selects_its_evidence_and_producers(self):
        filters = proof_selection.load_filters()
        examples = [
            ("integrations/independent-runtime/consumer/worker/src/main/java/nightly/NightlyWorker.java",
             {"android_emulator", "independent_consumer"}, {"candidate_distributions"}),
            ("distribution/server/staging_runtime_proof.py", {"runtime_distribution"}, {"candidate_distributions"}),
            ("integrations/scenario-coexistence/run_proof.py",
             {"product_coexistence"}, {"candidate_distributions", "candidate_preview"}),
            ("xa-llm/deployment/worker-groups.json",
             {"chat_provider", "runtime_distribution", "runtime_boundary"}, {"candidate_distributions"}),
            ("xa-llm/providers/Dockerfile", {"chat_provider"}, {"candidate_distributions"}),
            (".github/workflows/xa-llm-operator-nightly.yml", {"chat_provider"}, {"candidate_distributions"}),
            ("xa-llm/acceptance/operator_journey/browser.py", {"chat_provider", "product_coexistence"},
             {"candidate_distributions", "candidate_preview"}),
            ("xa-llm/acceptance/run_operator_journey.py", {"chat_provider"}, {"candidate_distributions"}),
            ("xa-llm/acceptance/test_operator_journey.py", {"chat_provider"}, {"candidate_distributions"}),
            ("xa-llm/provider-simulator/run.py", {"chat_provider"}, {"candidate_distributions"}),
            ("xa-llm/provider-simulator/web/app.js", {"chat_provider"}, {"candidate_distributions"}),
            ("xa-llm/acceptance/export_simulator_quota.py", {"chat_provider"}, {"candidate_distributions"}),
            ("xa-llm/acceptance/magpie_quota_proof.py", {"chat_provider"}, {"candidate_distributions"}),
            ("xa-llm/acceptance/simulator_proof.py", {"chat_provider"}, {"candidate_distributions"}),
            ("xa-llm/acceptance/fixture_channels.py", {"chat_provider"}, {"candidate_distributions"}),
            ("xa-llm/run_consumer.py", {"chat_provider"}, {"candidate_distributions"}),
            ("xa-llm/worker-host/packaging/chat_host_assets/reference/install.py",
             {"chat_provider", "product_coexistence", "runtime_distribution"}, {"candidate_distributions", "candidate_preview"}),
            ("xa-llm/worker-host/src/provider/java/com/xa/mass/worker/javase/MessagesProvider.java",
             {"chat_provider", "jvm_contracts", "runtime_boundary"}, {"candidate_distributions"}),
            ("xa-llm/worker-host/src/main/java/com/xa/mass/worker/javase/ChatHostConfig.java",
             {"chat_provider", "jvm_contracts", "runtime_boundary"}, {"candidate_distributions"}),
            ("xa-llm/acceptance/requirements-sdk.txt", {"chat_provider"}, {"candidate_distributions"}),
            ("xa-llm/acceptance/shared_capacity.py", {"chat_provider"}, {"candidate_distributions"}),
            ("xa-llm/acceptance/sdk_evidence.py", {"chat_provider"}, {"candidate_distributions"}),
            ("xa-llm/acceptance/java/build.gradle", {"chat_provider", "llm_capacity_checks"}, {"candidate_distributions"}),
            ("xa-llm/acceptance/java/src/main/java/com/xa/mass/llm/check/Main.java",
             {"chat_provider"}, {"candidate_distributions"}),
            ("xa-llm/acceptance/codex/package-lock.json", {"chat_provider"}, {"candidate_distributions"}),
            ("xa-llm/acceptance/consume_release.py", {"chat_provider"}, {"candidate_distributions"}),
            ("xa-llm/acceptance/java/src/main/java/com/xa/mass/llm/check/NativeMessages.java",
             {"chat_provider"}, {"candidate_distributions"}),
            ("xa-llm/acceptance/gateway_process.py", {"chat_provider"}, {"candidate_distributions"}),
            ("xa-llm/acceptance/run_coding_task.py", {"chat_provider"}, {"candidate_distributions"}),
            ("xa-llm/acceptance/public_coding.py", {"chat_provider"}, {"candidate_distributions"}),
            ("xa-llm/acceptance/coding_budget.py", {"chat_provider"}, {"candidate_distributions"}),
            ("xa-llm/acceptance/README.md", set(), set()),
            ("xa-llm/acceptance/capacity/README.md", set(), set()),
            ("xa-llm/acceptance/java/src/performance/java/com/xa/mass/llm/perf/Generator.java", {"llm_capacity_checks"}, set()),
            ("xa-llm/acceptance/test_capacity.py", {"llm_capacity_checks"}, set()),
            ("xa-llm/acceptance/java/src/performanceTest/java/com/xa/mass/llm/perf/WorkloadTest.java",
             {"llm_capacity_checks"}, set()),
            ("xa-llm/web/src/resources/integration.ts", {"frontend", "chat_provider"}, {"candidate_distributions"}),
            ("xa-llm/web/src/LlmWorkspace.vue", {"frontend"}, set()),
            ("xa-llm/web/src/reference/model-library.schema.json", {"frontend", "jvm_contracts"}, set()),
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
                suite = stages({lane: [path] for lane in actual}, False)["android_suite"]
                required = prerequisites(actual, suite)
                self.assertEqual(producers, {job for job, active in required.items() if active})

    def test_capacity_checks_follow_the_event_without_forcing_artifacts(self):
        for paths, manual, owner, preview, distributions in (
            ([], False, "skipped", "skipped", "skipped"),
            (["xa-llm/acceptance/java/src/performance/java/com/xa/mass/llm/perf/Scale.java"], False, "changes", "skipped", "skipped"),
            (["xa-llm/acceptance/run_capacity.py", "xa-llm/acceptance/standard_runtime.py"],
             False, "changes", "skipped", "selected"),
            (["xa-llm/acceptance/java/src/performanceTest/java/com/xa/mass/llm/perf/WorkloadTest.java"], True, "changes", "selected", "selected"),
        ):
            with self.subTest(paths=paths, manual=manual), patch("explain_proof_selection.changed_paths",
                    return_value=paths), patch("builtins.print") as output:
                explain("origin/main", manual=manual)
                output.assert_any_call("llm_capacity_checks=" + owner)
                output.assert_any_call("candidate_preview=" + preview)
                output.assert_any_call("candidate_distributions=" + distributions)

    def test_restructured_test_conservatively_expands_instead_of_rejecting_refactoring(self):
        filters = proof_selection.load_filters()
        path = "server_jvm/src/test/java/com/xa/mass/server/credits/WalletReconciliationTest.java"
        with tempfile.TemporaryDirectory() as temp, patch("explain_proof_selection.ROOT", Path(temp)):
            source = Path(temp) / path
            source.parent.mkdir(parents=True)
            for content in ('@Tag("redis-owner") class Report {}', 'class Report extends Fixture {}'):
                source.write_text(content)
                self.assertEqual({"jvm_contracts", "redis_owner", "runtime_boundary"}, affected(path, filters))

    def test_independent_suites_never_mask_shared_or_manual_inputs(self):
        groups = {
            "android_emulator": ["scenarios/batch-checks-jvm/src/main/java/Purchase.java"],
            "runtime_distribution": ["distribution/server/deployment/database.py"],
            "chat_provider": ["xa-llm/acceptance/usage_proof.py"],
        }
        self.assertEqual({"android_suite": "batch-checks", "runtime_suite": "installation",
                          "usage_evidence": "true", "provider_delivery": "false"}, stages(groups, False))
        self.assertEqual("package", stages({"runtime_distribution": [
            "server_jvm/src/main/java/com/xa/mass/server/credits/PlatformWallet.java",
            "kernel_jvm/src/main/java/com/xa/mass/kernel/worker/WorkerResourceCatalog.java",
        ]}, False)["runtime_suite"])
        self.assertEqual("gateway", stages({"runtime_distribution": [
            "distribution/server/staging_ingress/renderer.py",
            "server_jvm/src/main/java/com/xa/mass/server/api/HttpIngressFilter.java",
        ]}, False)["runtime_suite"])
        self.assertEqual("installation", stages({"runtime_distribution": [
            "server_jvm/src/main/resources/db/migration/V19__llm_usage_evidence.sql",
            "server_jvm/src/main/java/com/xa/mass/server/credits/PlatformWallet.java",
        ]}, False)["runtime_suite"])
        self.assertEqual("all", stages({"runtime_distribution": [
            "distribution/server/deployment/database.py",
            "distribution/server/staging_ingress/renderer.py",
        ]}, False)["runtime_suite"])
        self.assertEqual("all", stages({"runtime_distribution": [
            "distribution/worker-simulator/build.gradle",
        ]}, False)["runtime_suite"])
        groups["android_emulator"] = ["scenarios/message-campaigns-jvm/src/main/java/Send.java"]
        self.assertEqual("messages", stages(groups, False)["android_suite"])
        complete = {"android_suite": "all", "runtime_suite": "all",
                    "usage_evidence": "true", "provider_delivery": "true"}
        self.assertEqual(complete, stages(groups, True))
        self.assertEqual(complete, stages({}, True))
        for paths in groups.values():
            paths.append("settings.gradle")
        self.assertEqual(complete, stages(groups, False))
        with patch("explain_proof_selection.changed_paths", return_value=["unknown/src/main/new.java"]):
            with self.assertRaisesRegex(ValueError, "no proof owner"):
                explain("origin/main")

    def test_mixed_supply_builds_its_own_app_but_cannot_suppress_a_second_consumer(self):
        independent = "integrations/independent-runtime/android_supply.py"
        inputs = {"android_emulator": [independent]}
        self.assertEqual("mixed", stages(inputs, False)["android_suite"])
        self.assertFalse(prerequisites(set(inputs), "mixed")["android_apk"])
        self.assertTrue(prerequisites(set(inputs), "mixed")["candidate_distributions"])
        self.assertTrue(prerequisites(set(inputs) | {"android_consumer"}, "mixed")["android_apk"])
        self.assertEqual("all", stages(inputs, True)["android_suite"])
        inputs["android_emulator"].append("xa-android/config/messages-runtime.yaml")
        self.assertEqual("all", stages(inputs, False)["android_suite"])
        self.assertEqual("mixed", stages({"android_emulator": [
            "kernel_pacer_jvm/src/main/java/com/xa/mass/kernel/pacer/KernelPacerRuntime.java",
            "server_jvm/src/main/java/com/xa/mass/server/worker/preparation/WorkerPreparationService.java",
        ]}, False)["android_suite"])
        self.assertEqual("all", stages({"android_emulator": [
            "transport/android-worker/src/main/java/com/xa/mass/worker/android/AndroidWorker.java",
        ]}, False)["android_suite"])
        for path, expected in (("xa-android/config/messages-runtime.yaml", "messages"),
                               ("xa-android/config/batch-checks-runtime.yaml", "batch-checks"),
                               ("xa-android/config/worker-groups.json", "all")):
            self.assertEqual(expected, stages({"android_emulator": [path]}, False)["android_suite"])

    def test_selection_unions_incomplete_history_and_checks_every_manual_job(self):
        import io
        fixtures = {"push": ["frontend/README.md"],
                    "previous": ["server_jvm/src/main/resources/db/migration/V19__llm_usage_evidence.sql"]}
        with patch("explain_proof_selection.changed_paths", side_effect=fixtures.__getitem__), patch("builtins.print"):
            self.assertIn("forward_upgrade", explain("push", outstanding="previous"))
        with patch("explain_proof_selection.changed_paths", return_value=[]):
            output = io.StringIO()
            from contextlib import redirect_stdout
            with redirect_stdout(io.StringIO()):
                manual = explain("head", manual=True, output=output)
            self.assertEqual(proof_selection.EXPECTED_FILTERS, manual)
            self.assertTrue(all(prerequisites(manual).values()))
            self.assertIn("usage_evidence=true", output.getvalue())

    def test_offline_eval_and_api_tests_do_not_require_runtime_archives(self):
        filters = proof_selection.load_filters()
        for path, expected in [
            ("xa-llm/acceptance/test_evaluation.py", {"evaluation_checks"}),
            ("xa-llm/chat-api/src/test/java/com/xa/mass/shortsse/SettlementTest.java", {"jvm_contracts"}),
            ("server_jvm/src/test/java/com/xa/mass/server/credits/WalletReconciliationTest.java", {"jvm_contracts"}),
        ]:
            with self.subTest(path=path):
                lanes = proof_selection.selected_lanes(path, filters)
                self.assertEqual(expected, lanes)
                self.assertFalse(any(prerequisites(lanes).values()))

    def test_tree_comparison_ignores_squashed_work_and_keeps_both_sides_of_moves(self):
        from explain_proof_selection import changed_paths, outstanding_base, verify_event
        with tempfile.TemporaryDirectory() as temp:
            repo = Path(temp)
            def git(*args):
                return subprocess.check_output(["git", "-c", "user.name=Proof", "-c",
                    "user.email=proof@example.invalid", *args], cwd=repo, text=True).strip()

            def commit(message):
                git("add", "-A")
                git("commit", "-qm", message)
                return git("rev-parse", "HEAD")

            git("init", "-q")
            (repo / "before.java").write_text("one")
            before = commit("start")
            git("checkout", "-qb", "feature")
            (repo / "wallet.java").write_text("wallet")
            wallet = commit("wallet")
            (repo / "before.java").rename(repo / "moved.vue")
            (repo / "账单.java").write_text("report")
            feature = commit("report")
            git("checkout", "-qb", "mainline", before)
            git("merge", "--squash", wallet)
            base = commit("squash")
            git("merge", "--no-ff", "-qm", "preview", feature)
            head = git("rev-parse", "HEAD")
            with patch("explain_proof_selection.ROOT", repo):
                self.assertEqual(["before.java", "moved.vue", "账单.java"], changed_paths(base))
                verify_event("pull_request", base, head, feature)
                self.assertEqual(before, outstanding_base(base, [feature, before]))
                self.assertIsNone(outstanding_base(base, []))
                self.assertEqual(base, outstanding_base(base, [base]))
                for bad in (before, feature):
                    with self.assertRaises(ValueError):
                        verify_event("pull_request", bad, head, feature)
                with self.assertRaises(ValueError):
                    verify_event("pull_request", base, head, wallet)
                with self.assertRaises(ValueError):
                    verify_event("push", base, feature, "")
                with self.assertRaises(ValueError):
                    verify_event("push", "0" * 40, head, "")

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
