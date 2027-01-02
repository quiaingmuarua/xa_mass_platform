from __future__ import annotations

import copy
import json
from pathlib import Path
import tempfile
import unittest
import zipfile
from unittest.mock import patch

import prepare_release as release


class ReleasePromotionTest(unittest.TestCase):
    def setUp(self):
        self.commit = "a" * 40
        self.repository = "quiaingmuarua/xa_mass_platform"
        self.run = dict(head_sha=self.commit, event="workflow_dispatch", status="completed",
                        conclusion="success", path=".github/workflows/proof-ci.yml",
                        repository={"full_name": self.repository})
        self.jobs = [dict(name=name, status="completed", conclusion="success")
                     for name in sorted(release.REQUIRED_JOBS)]

    def test_checked_in_version_and_upgrade_source(self):
        release.release_contract(release.metadata()["version"])
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            (root / "distribution").mkdir()
            path = root / "distribution/release.json"
            for baseline in ("v5.10.0", "v5.11.0", "v5.9", "5.9.0", "v5.9.0\n", None):
                path.write_text(json.dumps(dict(version="5.10.0", upgradeFrom=baseline)))
                with self.assertRaises(ValueError):
                    release.metadata(root)
            path.write_text(json.dumps(dict(version="5.10.0", upgradeFrom="v5.9.0")))
            self.assertEqual("5.10.0", release.metadata(root)["version"])

    def test_forward_upgrade_is_bound_to_exact_releases_attempt_and_effects(self):
        run = dict(id=7, runtime_producer_attempt=1, upgrade_attempt=2)
        source = dict(version="5.4.0", releaseId=42, commit="a"*40, sha256="b"*64)
        target = dict(version="5.5.0", commit="d"*40, sha256="e"*64)
        receipt = dict(schemaVersion=1, source=source, target=target, producerAttempt=1,
                       passed=True, cleanup=True, noChange=True, assetContinuity=True,
                       calls=2, recoveryPoints=1, seconds=60)
        change = {}
        def download(*args):
            self.assertEqual(args[:7], ("run","download","7","--repo",self.repository,"--name","forward-upgrade-2"))
            (Path(args[-1]) / "forward.json").write_text(json.dumps({**receipt, **change}))
        with patch.object(release,"gh",side_effect=download),patch.object(release,"baseline",return_value=source):
            evidence = release.forward_evidence(self.repository,run,"v5.4.0",target)
            self.assertEqual(source,evidence["source"])
            self.assertNotIn("seconds",evidence)
            for change in [dict(producerAttempt=2),dict(source=dict(source,releaseId=9)),
                           dict(target=dict(target,sha256="0"*64)),dict(coverage=True,cleanup=False),
                           dict(assetContinuity=False),dict(noChange=False),dict(calls=3),dict(recoveryPoints=2)]:
                with self.subTest(change=change), self.assertRaisesRegex(ValueError,"Forward upgrade"):
                    release.forward_evidence(self.repository,run,"v5.4.0",target)

    def test_complete_manual_proof_is_accepted(self):
        release.validate_run(self.run, self.jobs, self.commit, self.repository)

    def test_reusable_workflow_job_name_is_accepted(self):
        jobs = copy.deepcopy(self.jobs)
        next(job for job in jobs if job["name"] == "Product Coexistence")["name"] += " / Shared products and recipient outcomes"
        release.validate_run(self.run, jobs, self.commit, self.repository)

    def test_runtime_boundary_is_required_with_its_real_result(self):
        missing = [job for job in self.jobs if job["name"] != "Runtime Boundary"]
        with self.assertRaisesRegex(ValueError, "missing required jobs"):
            release.validate_run(self.run, missing, self.commit, self.repository)
        for outcome in ("failure", "cancelled", "skipped", None):
            with self.subTest(outcome=outcome):
                jobs = copy.deepcopy(self.jobs)
                next(job for job in jobs if job["name"] == "Runtime Boundary")["conclusion"] = outcome
                with self.assertRaisesRegex(ValueError, "failed, incomplete or skipped"):
                    release.validate_run(self.run, jobs, self.commit, self.repository)

    def test_wrong_sha_partial_failed_and_foreign_runs_are_rejected(self):
        changes = [dict(head_sha="b" * 40), dict(event="push"), dict(conclusion="failure"),
                   dict(status="in_progress"), dict(repository={"full_name": "other/repo"}),
                   dict(path=".github/workflows/other.yml")]
        for change in changes:
            with self.subTest(change=change), self.assertRaises(ValueError):
                release.validate_run(dict(self.run, **change), self.jobs, self.commit, self.repository)

    def test_missing_skipped_and_failed_jobs_are_rejected(self):
        for jobs in [self.jobs[:-1], [dict(job, conclusion="skipped") for job in self.jobs],
                     [dict(job, conclusion="failure") for job in self.jobs]]:
            with self.subTest(jobs=jobs), self.assertRaises(ValueError):
                release.validate_run(self.run, jobs, self.commit, self.repository)

    def test_archive_producer_and_real_consumer_are_release_requirements(self):
        for name in ("Candidate Distribution Archives", "Android APK Assembly",
                     "Candidate Preview Archive", "Chat Provider", "Independent Runtime Consumer"):
            with self.subTest(name=name), self.assertRaises(ValueError):
                release.validate_run(self.run, [job for job in self.jobs if job["name"] != name],
                                     self.commit, self.repository)
            with self.subTest(skipped=name), self.assertRaises(ValueError):
                release.validate_run(self.run, [dict(job, conclusion="skipped") if job["name"] == name else job
                                               for job in self.jobs], self.commit, self.repository)

    def test_artifacts_require_current_attempt_and_every_unexpired_component(self):
        artifacts = [dict(name=f"xa-mass-{component}-2", expired=False) for component in release.COMPONENTS]
        self.assertEqual(3, len(release.validate_artifacts(artifacts, 2)))
        for invalid, attempt in [(artifacts[:1], 2), (artifacts[:2], 2),
                                 ([dict(artifact, expired=True) for artifact in artifacts], 2),
                                 (artifacts + [artifacts[0]], 2), (artifacts, 1)]:
            with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                release.validate_artifacts(invalid, attempt)

    def test_candidate_origin_uses_execution_window_for_selective_rerun(self):
        run = dict(self.run, id=17, run_attempt=2, run_started_at="2026-12-09T04:08:43Z")
        jobs = copy.deepcopy(self.jobs)
        producer = next(job for job in jobs if job["name"] == "Candidate Distribution Archives")
        producer.update(id=200, run_attempt=2, started_at="2026-12-09T03:54:50Z", completed_at="2026-12-09T03:57:20Z")
        first = dict(run, run_attempt=1, run_started_at="2026-12-09T03:54:18Z")
        with patch.object(release, "api", return_value=first) as get:
            self.assertEqual(1, release.candidate_artifact_attempt(self.repository, run, jobs))
            get.assert_called_once_with(f"repos/{self.repository}/actions/runs/17/attempts/1")

        producer.update(started_at="2026-12-09T04:09:20Z", completed_at="2026-12-09T04:11:10Z")
        with patch.object(release, "api") as get:
            self.assertEqual(2, release.candidate_artifact_attempt(self.repository, run, jobs))
            get.assert_not_called()
        third = dict(run, run_attempt=3, run_started_at="2026-12-09T05:00:00Z")
        producer.update(id=300, run_attempt=3)
        with patch.object(release, "api", return_value=run):
            self.assertEqual(2, release.candidate_artifact_attempt(self.repository, third, jobs))

    def test_missing_or_inconsistent_history_cannot_select_an_archive(self):
        run = dict(self.run, id=17, run_attempt=2, run_started_at="2026-12-09T04:08:43Z")
        jobs = copy.deepcopy(self.jobs)
        producer = next(job for job in jobs if job["name"] == "Candidate Distribution Archives")
        with self.assertRaisesRegex(ValueError, "Missing execution time"):
            release.candidate_artifact_attempt(self.repository, run, jobs)
        producer.update(started_at="2026-12-09T03:54:50Z", completed_at="2026-12-09T03:57:20Z")
        for previous in ({}, dict(run, run_attempt=1), dict(run, run_attempt=1, id=19)):
            with self.subTest(previous=previous), patch.object(release, "api", return_value=previous), self.assertRaises(ValueError):
                release.candidate_artifact_attempt(self.repository, run, jobs)
        producer["completed_at"] = "2026-12-09T04:09:10Z"
        with self.assertRaisesRegex(ValueError, "single Proof attempt"):
            release.candidate_artifact_attempt(self.repository, run, jobs)
        for attempt in (0, True, "2"):
            with self.subTest(attempt=attempt), self.assertRaises(ValueError):
                release.candidate_artifact_attempt(self.repository, dict(run, run_attempt=attempt), jobs)

    def test_find_run_refuses_another_attempts_assets(self):
        run = dict(self.run, id=17, run_attempt=2, run_started_at="2026-12-09T04:08:43Z")
        jobs = copy.deepcopy(self.jobs)
        producer = next(job for job in jobs if job["name"] == "Candidate Distribution Archives")
        producer.update(id=200, run_attempt=2, started_at="2026-12-09T04:09:00Z", completed_at="2026-12-09T04:11:20Z")
        older = [dict(name=f"xa-mass-{component}-1", expired=False) for component in release.COMPONENTS]
        with patch.object(release, "api", return_value=run), patch.object(release, "paged", side_effect=[[run], jobs, older]):
            with self.assertRaisesRegex(ValueError, "xa-mass-server-runtime-2"):
                release.find_run(self.repository, self.commit)

    def test_find_run_requires_chat_bundle_from_its_producer(self):
        run = dict(self.run, id=17, run_attempt=1, run_started_at="2026-12-09T04:08:43Z")
        artifacts = [dict(name=f"xa-mass-{component}-1", expired=False) for component in release.COMPONENTS]
        with patch.object(release, "api", return_value=run), patch.object(release, "paged", side_effect=[[run], self.jobs, artifacts]):
            with self.assertRaisesRegex(ValueError, "xa-mass-chat-release-1"):
                release.find_run(self.repository, self.commit)
        artifacts.extend(dict(name=n,expired=False) for n in ("xa-mass-chat-release-1","xa-mass-chat-release-diagnostics-1",
                                                              "xa-mass-scenario-preview-1",))
        with patch.object(release, "api", return_value=run), patch.object(release, "paged", side_effect=[[run], self.jobs, artifacts]):
            with self.assertRaisesRegex(ValueError, "xa-mass-chat-release-proof-1"):
                release.find_run(self.repository, self.commit)
        artifacts.extend(dict(name=name, expired=False) for name in (
            "xa-mass-chat-release-proof-1", "distribution-candidate-1", "xa-mass-llm-worker-host-1"))
        with patch.object(release, "api", return_value=run), patch.object(release, "paged", side_effect=[[run], self.jobs, artifacts]):
            with self.assertRaisesRegex(ValueError, "xa-llm-check-1"):
                release.find_run(self.repository, self.commit)
        artifacts.append(dict(name="xa-llm-check-1", expired=False))
        with patch.object(release, "api", return_value=run), patch.object(release, "paged", side_effect=[[run], self.jobs, artifacts]):
            with self.assertRaisesRegex(ValueError, "forward-upgrade-1"):
                release.find_run(self.repository, self.commit)
        artifacts.append(dict(name="forward-upgrade-1", expired=False))
        with patch.object(release, "api", return_value=run), patch.object(release, "paged", side_effect=[[run], self.jobs, artifacts]):
            selected, published = release.find_run(self.repository, self.commit)
        self.assertEqual(1, selected["chat_producer_attempt"])
        self.assertEqual(3, len(published))

    def test_standalone_release_consumes_the_original_export_and_preview_attempts(self):
        version = "4.19.0"
        run = dict(id=24, chat_producer_attempt=2, chat_consumer_attempt=3, preview_producer_attempt=1, runtime_producer_attempt=1)
        names = [release.chat.host_name(version), *(release.chat.image_name(version, model)
                 for model, _, _ in release.chat.MODELS.values())]
        evidence = dict(passed=True, version=version, gitCommit=self.commit, files={n: "f"*64 for n in names},
                        proof=dict(runId=24, producerAttempt=2, previewAttempt=1))
        import hashlib
        candidate = dict(version=version, gitCommit=self.commit, serverJarSha256="b"*64,
                         archives={"runtime": {"sha256": "c"*64}, "sdk": {"sha256": "d"*64}})
        evidence.update(runtime=dict(producerAttempt=1, version=version, gitCommit=self.commit,
                                     serverJarSha256="b"*64, archiveSha256="c"*64),
                        anthropicSdk="2.20.0",
                        jarSha256="e"*64, hostBuild=dict(sdkProducerAttempt=1, sha256={"llm-worker.jar":"e"*64},
                            sdk=dict(version=version, gitCommit=self.commit, archiveSha256="d"*64)))
        messages = dict(sdkLanguage="java", sdk="3.25.0", stage="complete", deployment="independent",
                        upstreamCalls=9, usageRows=10, toolRoundTrip=True, cancelAndReuse=True,
                        incompleteRejected=True, nativeSessionForwarded=True, nativeExtension=True,
                        thinkingRoundTrip=True, cacheUsage=True, statelessHistory=True)
        standalone = dict(passed=True, stage="complete", version=version, gitCommit=self.commit, archiveSha256="f"*64,
                          gatewayCliSha256=hashlib.sha256(b"exercised-cli").hexdigest(),
                          jarSha256="e"*64, proof=evidence["proof"], anthropicSdk="2.20.0",
                          gatewayOnly=dict(passed=True, personalDiscovery=True, platformInferenceDenied=True, hostJarSha256="e"*64, runtime=evidence["runtime"],
                                           stage="complete", cleanup=True, messages=messages,
                                           responses=dict(verified=True, sameKeyAndWorkers=True,
                                                          earlyText=True, usageRows=1, upstreamCalls=1)),
                          sharedCapacity=dict(passed=True, personalDiscovery=True, offlineCheck=True, sourcesVerified=True, runtime=evidence["runtime"]))
        def download(*args):
            name = args[args.index("--name")+1]
            dest = Path(args[-1])
            if name == "xa-llm-check-2":
                (dest/"xa-llm-check.zip").write_bytes(b"exercised-cli")
            elif name == "distribution-candidate-1":
                (dest/"candidate.json").write_text(json.dumps(candidate))
            else:
                self.assertEqual(name, "xa-mass-chat-release-proof-3")
                (dest/"standalone.json").write_text(json.dumps(standalone))
                evidence["standaloneSha256"] = release.digest(dest/"standalone.json")
                (dest/"release-proof.json").write_text(json.dumps(evidence))
        with patch.object(release, "gh", side_effect=download):
            self.assertEqual(evidence, release.chat_evidence(self.repository, run, version, self.commit))
            # The downloader recomputes standaloneSha256, so these failures require content checks.
            with patch.dict(standalone, gatewayCliSha256="a"*64), self.assertRaisesRegex(ValueError, "Java consumer"):
                release.chat_evidence(self.repository, run, version, self.commit)
            for owner, field, wrong in [(messages, "sdkLanguage", "python"), (messages, "sdk", "2.20.0"),
                                        (messages, "deployment", "builtin"), (messages, "stage", "stream"),
                                        (messages, "usageRows", 9), (messages, "upstreamCalls", 10),
                                        (messages, "toolRoundTrip", False), (messages, "cancelAndReuse", False),
                                        (messages, "incompleteRejected", False), (standalone["gatewayOnly"], "cleanup", False),
                                        (standalone["gatewayOnly"]["responses"], "earlyText", False),
                                        (standalone["gatewayOnly"]["responses"], "verified", False),
                                        (standalone["gatewayOnly"]["responses"], "sameKeyAndWorkers", False),
                                        (standalone["gatewayOnly"]["responses"], "usageRows", 0),
                                        (standalone["gatewayOnly"]["responses"], "upstreamCalls", 2),
                                        (standalone["gatewayOnly"], "personalDiscovery", False),
                                        (standalone["gatewayOnly"], "platformInferenceDenied", False),
                                        (standalone["sharedCapacity"], "personalDiscovery", False)]:
                with self.subTest(field=field), patch.dict(owner, {field: wrong}), self.assertRaises(ValueError):
                    release.chat_evidence(self.repository, run, version, self.commit)
                with self.subTest(missing=field), patch.dict(owner), self.assertRaises(ValueError):
                    del owner[field]
                    release.chat_evidence(self.repository, run, version, self.commit)
            for key in ("archiveSha256", "jarSha256"):
                with patch.dict(standalone, {key: "unexpected"}), self.assertRaisesRegex(ValueError, "Independent Host"):
                    release.chat_evidence(self.repository, run, version, self.commit)
            with patch.dict(standalone["sharedCapacity"], offlineCheck=False), self.assertRaises(ValueError):
                release.chat_evidence(self.repository, run, version, self.commit)
            for field, key in (("runtime", "producerAttempt"), ("runtime", "archiveSha256"),
                               ("hostBuild", "sdkProducerAttempt")):
                with self.subTest(field=field, key=key), patch.dict(evidence[field], {key: "wrong"}):
                    with self.assertRaises(ValueError):
                        release.chat_evidence(self.repository, run, version, self.commit)
            with patch.dict(evidence, anthropicSdk="unverified"):
                with self.assertRaisesRegex(ValueError, "Messages SDK"):
                    release.chat_evidence(self.repository, run, version, self.commit)
            evidence["proof"]["producerAttempt"] = 3
            with self.assertRaisesRegex(ValueError, "original attempts"):
                release.chat_evidence(self.repository, run, version, self.commit)

    def test_archive_version_sha_and_schema_are_verified(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "runtime.zip"
            for changes in [{}, {"version": "0.5.0"}, {"gitCommit": "b" * 40}, {"schemaVersion": 3}]:
                manifest = dict(version="1.0.0", gitCommit=self.commit, schemaVersion=6)
                manifest.update(changes)
                with zipfile.ZipFile(path, "w") as archive:
                    archive.writestr("xa-mass-server-runtime-1.0.0/manifest.json", json.dumps(manifest))
                if changes:
                    with self.assertRaises(ValueError):
                        release.archive_manifest(path, "server-runtime", "1.0.0", self.commit)
                else:
                    release.archive_manifest(path, "server-runtime", "1.0.0", self.commit)

    def test_checksum_uses_only_asset_basename(self):
        with tempfile.TemporaryDirectory() as directory:
            archive = Path(directory) / "runtime.zip"
            archive.write_bytes(b"published bytes")
            sidecar = release.checksum(archive)
            self.assertEqual(release.digest(archive) + "  runtime.zip\n", sidecar.read_text())
            self.assertEqual(sidecar, release.checksum(archive))

    def test_sdk_promotion_requires_schema_two(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "sdk.zip"
            for schema in (1, 2):
                with zipfile.ZipFile(path, "w") as archive:
                    archive.writestr("xa-mass-worker-sdk-1.0.0/manifest.json", json.dumps({
                        "version": "1.0.0", "gitCommit": self.commit, "schemaVersion": schema}))
                if schema == 2:
                    release.archive_manifest(path, "worker-sdk", "1.0.0", self.commit)
                else:
                    with self.assertRaisesRegex(ValueError, "schema"):
                        release.archive_manifest(path, "worker-sdk", "1.0.0", self.commit)

    def test_simulator_requires_current_schema_without_changing_other_components(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "simulator.zip"
            for schema in (2, 3):
                with zipfile.ZipFile(path, "w") as archive:
                    archive.writestr("xa-mass-worker-simulator-4.4.0/manifest.json", json.dumps({
                        "version": "4.4.0", "gitCommit": self.commit, "schemaVersion": schema}))
                if schema == 3:
                    release.archive_manifest(path, "worker-simulator", "4.4.0", self.commit)
                else:
                    with self.assertRaisesRegex(ValueError, "schema"):
                        release.archive_manifest(path, "worker-simulator", "4.4.0", self.commit)

    def test_draft_resume_accepts_only_identical_assets(self):
        with tempfile.TemporaryDirectory() as directory:
            expected = Path(directory) / "runtime.zip"
            downloaded = Path(directory) / "download.zip"
            expected.write_bytes(b"exact")
            downloaded.write_bytes(b"exact")
            release.validate_draft(dict(tag_name="v1.0.0", draft=True, assets=[{"name": expected.name}]), "v1.0.0", [expected])
            release.verify_existing_asset(expected, downloaded)
            downloaded.write_bytes(b"different")
            with self.assertRaises(ValueError):
                release.verify_existing_asset(expected, downloaded)
            for changes in [dict(draft=False), dict(tag_name="v0.5.0"), dict(assets=[{"name": "unknown"}])]:
                with self.assertRaises(ValueError):
                    release.validate_draft({**dict(tag_name="v1.0.0", draft=True, assets=[]), **changes}, "v1.0.0", [expected])

    def test_minor_contracts_use_exact_versions_and_all_three_components(self):
        self.assertEqual(("server-runtime", "worker-sdk", "worker-simulator"), release.COMPONENTS)
        for version in ("1.0.0", "2.0.0", "3.0.0", "3.1.0", "3.1.1", "3.2.0",
                        "4.0.0", "4.1.0", "4.2.0", "4.3.0", "4.3.1", "4.3.2"):
            with self.subTest(version=version):
                self._assert_draft_creation(version)

    def test_accounts_and_wallet_release_contract(self):
        notes = release.release_contract("5.4.0")
        self.assertTrue(notes.startswith("# XA Mass v5.4.0"))
        for expected in ("v5.3.0", "PostgreSQL 17", "V10", "V11", "V12", "V13", "V14", "V15",
                         "minimum_runtime_contract", "unitPriceUsd", "GitHub", "Google", "invitation",
                         "xa-mass deploy", "--accept-calls", "NO_CHANGE"):
            self.assertIn(expected, notes)

    def test_customer_operations_release_contract(self):
        notes = release.release_contract("5.3.0")
        self.assertTrue(notes.startswith("# XA Mass v5.3.0"))
        for expected in ("v5.2.0", "PostgreSQL 17", "V7", "V8", "V9", "minimum_runtime_contract",
                         "llm-agent", "rollup", "xa-mass deploy", "--accept-calls", "NO_CHANGE"):
            self.assertIn(expected, notes)

    def test_deployment_handoff_release_contract(self):
        notes = release.release_contract("5.2.0")
        self.assertTrue(notes.startswith("# XA Mass v5.2.0"))
        for expected in ("PostgreSQL 17", "xa-mass deploy", "--accept-calls",
                         "CONFIRM_CALLS", "NO_CHANGE", "v5.1.0", "llm-worker.jar"):
            self.assertIn(expected, notes)

    def test_group_grants_release_contract(self):
        notes = release.release_contract("5.1.0")
        self.assertTrue(notes.startswith("# XA Mass v5.1.0"))
        for expected in ("PostgreSQL 17", "WorkerGroup", "xa-mass deploy", "calls.json",
                         "NO_CHANGE", "v5.0.0", "V5", "V6"):
            self.assertIn(expected, notes)

    def test_first_pg_release_contract(self):
        notes = release.release_contract("5.0.0")
        self.assertTrue(notes.startswith("# XA Mass v5.0.0"))
        for expected in ("PostgreSQL 17", "verify-import", "xa-mass deploy", "RESTART_VERIFICATION_REQUIRED",
                         "personal key", "channel-review", "master key"):
            self.assertIn(expected, notes)

    def test_current_four_four_contract_is_read_from_repository(self):
        contract = release.ROOT / "distribution/server/RELEASE-4.4.md"
        expected = contract.read_text(encoding="utf-8")
        self.assertTrue(expected.startswith("# XA Mass 4.4 release"))
        for version in ("4.4.0", "4.4.5"):
            with self.subTest(version=version):
                self.assertEqual(expected, release.release_contract(version))

    def test_current_four_five_contract_is_read_from_repository(self):
        contract = release.ROOT / "distribution/server/RELEASE-4.5.md"
        expected = contract.read_text(encoding="utf-8")
        self.assertTrue(expected.startswith("# XA Mass 4.5 release"))
        for version in ("4.5.0",):
            with self.subTest(version=version):
                self.assertEqual(expected, release.release_contract(version))

    def test_current_four_six_contract_is_read_from_repository(self):
        contract = release.ROOT / "distribution/server/RELEASE-4.6.md"
        expected = contract.read_text(encoding="utf-8")
        self.assertTrue(expected.startswith("# XA Mass 4.6 release"))
        for version in ("4.6.0",):
            with self.subTest(version=version):
                self.assertEqual(expected, release.release_contract(version))

    def test_current_four_seven_contract_is_read_from_repository(self):
        contract = release.ROOT / "distribution/server/RELEASE-4.7.md"
        expected = contract.read_text(encoding="utf-8")
        self.assertTrue(expected.startswith("# XA Mass 4.7 release"))
        for version in ("4.7.0",):
            with self.subTest(version=version):
                self.assertEqual(expected, release.release_contract(version))

    def test_current_four_eight_contract_is_read_from_repository(self):
        contract = release.ROOT / "distribution/server/RELEASE-4.8.md"
        expected = contract.read_text(encoding="utf-8")
        self.assertTrue(expected.startswith("# XA Mass 4.8 release"))
        for version in ("4.8.0", "4.8.1"):
            with self.subTest(version=version):
                self.assertEqual(expected, release.release_contract(version))

    def test_current_four_nine_contract_is_read_from_repository(self):
        contract = release.ROOT / "distribution/server/RELEASE-4.9.md"
        expected = contract.read_text(encoding="utf-8")
        self.assertTrue(expected.startswith("# XA Mass 4.9 release"))
        self.assertEqual(expected, release.release_contract("4.9.0"))

    def test_current_four_ten_contract_is_read_from_repository(self):
        contract = release.ROOT / "distribution/server/RELEASE-4.10.md"
        expected = contract.read_text(encoding="utf-8")
        self.assertTrue(expected.startswith("# XA Mass 4.10 release"))
        self.assertEqual(expected, release.release_contract("4.10.0"))

    def test_current_four_eleven_contract_is_read_from_repository(self):
        contract = release.ROOT / "distribution/server/RELEASE-4.11.md"
        expected = contract.read_text(encoding="utf-8")
        self.assertTrue(expected.startswith("# XA Mass 4.11 release"))
        self.assertEqual(expected, release.release_contract("4.11.0"))

    def test_current_four_twelve_contract_is_read_from_repository(self):
        contract = release.ROOT / "distribution/server/RELEASE-4.12.md"
        expected = contract.read_text(encoding="utf-8")
        self.assertTrue(expected.startswith("# XA Mass 4.12 release"))
        self.assertEqual(expected, release.release_contract("4.12.0"))

    def test_current_four_thirteen_contract_is_read_from_repository(self):
        contract = release.ROOT / "distribution/server/RELEASE-4.13.md"
        expected = contract.read_text(encoding="utf-8")
        self.assertTrue(expected.startswith("# XA Mass 4.13 release"))
        self.assertEqual(expected, release.release_contract("4.13.0"))

    def test_current_four_fourteen_contract_is_read_from_repository(self):
        contract = release.ROOT / "distribution/server/RELEASE-4.14.md"
        expected = contract.read_text(encoding="utf-8")
        self.assertTrue(expected.startswith("# XA Mass 4.14 release"))
        self.assertEqual(expected, release.release_contract("4.14.0"))

    def test_current_four_fifteen_through_seventeen_contracts_are_read_from_repository(self):
        for version, prefix in (
            ("4.15.0", "# XA Mass 4.15 release"),
            ("4.16.0", "# XA Mass 4.16 Provider admission"),
            ("4.17.0", "# XA Mass 4.17 public runtime acceptance"),
        ):
            with self.subTest(version=version):
                major, minor, _ = version.split(".")
                contract = release.ROOT / f"distribution/server/RELEASE-{major}.{minor}.md"
                expected = contract.read_text(encoding="utf-8")
                self.assertTrue(expected.startswith(prefix))
                self.assertEqual(expected, release.release_contract(version))

    def test_preflight_checks_release_version_and_reports_missing_manual_proof(self):
        with patch.object(release, "metadata", return_value={"version": "4.11.0"}), \
             patch.object(release, "api", return_value={"status": "identical"}), \
             patch.object(release, "find_run", side_effect=ValueError("No complete manual Proof exists for release SHA")):
            summary = release.check_preflight(self.repository, "v4.11.0", self.commit)
            self.assertFalse(summary["readyToTag"])
            self.assertIsNone(summary["manualProofRunId"])
        with patch.object(release, "metadata", return_value={"version": "4.10.0"}):
            with self.assertRaisesRegex(ValueError, "distribution/release.json version"):
                release.check_preflight(self.repository, "v4.11.0", self.commit)

    def test_missing_minor_contract_fails_before_github_without_major_fallback(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            documents = root / "distribution/server"
            documents.mkdir(parents=True)
            (documents / "RELEASE-3.0.md").write_text("synthetic major contract", encoding="utf-8")
            with patch.object(release, "ROOT", root), patch.object(release, "gh") as github:
                with self.assertRaisesRegex(ValueError, "RELEASE-3.1.md"):
                    release.prepare(self.repository, "v3.1.0", self.commit, root / "output")
                github.assert_not_called()

    def _assert_draft_creation(self, version):
        tag = "v" + version
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            major, minor, _ = version.split(".")
            documents = root / "distribution/server"
            documents.mkdir(parents=True)
            contract = f"# XA Mass {major}.{minor} release\n\nSynthetic minor contract.\n"
            (documents / f"RELEASE-{major}.{minor}.md").write_text(contract, encoding="utf-8")
            fixtures = {}
            for component in release.COMPONENTS:
                name = f"xa-mass-{component}-{version}.zip"
                path = root / name
                manifest = dict(version=version, gitCommit=self.commit,
                                schemaVersion={"server-runtime": 6, "worker-sdk": 2, "worker-simulator": 3}[component])
                with zipfile.ZipFile(path, "w") as archive:
                    archive.writestr(name[:-4] + "/manifest.json", json.dumps(manifest))
                fixtures[component] = path
            uploaded = []
            created = dict(id=42, tag_name=tag, draft=True, assets=[])
            def fake_gh(*arguments):
                if arguments[:2] == ("run", "download"):
                    component = next(component for component in release.COMPONENTS
                                     if f"xa-mass-{component}-1" in arguments)
                    target = Path(arguments[-1]) / fixtures[component].name
                    target.write_bytes(fixtures[component].read_bytes())
                    return ""
                if arguments[:3] == ("api", "--method", "POST"):
                    document = json.loads(Path(arguments[-1]).read_text())
                    self.assertTrue(document["draft"])
                    self.assertEqual(tag, document["tag_name"])
                    self.assertEqual(contract + f"\nVerified full Proof: {run['html_url']}\n\n"
                                     f"Commit: `{self.commit}`\n", document["body"])
                    return json.dumps(created)
                if arguments[:2] == ("release", "upload"):
                    uploaded.append(Path(arguments[3]).name)
                    return ""
                self.fail(f"Unexpected GitHub operation: {arguments[:3]}")
            def fake_api(endpoint):
                self.assertTrue(endpoint.endswith("/releases/42"))
                return {**created, "assets": [{"name": name} for name in uploaded]}
            run = dict(id=1, html_url="https://github.com/example/proof")
            with patch.object(release, "ROOT", root), \
                    patch.object(release, "verify_tag"), \
                    patch.object(release, "find_run",
                                 return_value=(run, [f"xa-mass-{c}-1" for c in release.COMPONENTS])), \
                    patch.object(release, "paged", return_value=[]) as listing, \
                    patch.object(release, "gh", side_effect=fake_gh), \
                    patch.object(release, "api", side_effect=fake_api), \
                    patch.object(release, "verify_runtime"), \
                    patch.object(release, "verify_sdk"), \
                    patch.object(release, "verify_simulator") as simulator:
                release.prepare(self.repository, tag, self.commit, root / "output")
            listing.assert_called_once()
            simulator.assert_called_once()
            self.assertEqual(2 * len(release.COMPONENTS), len(uploaded))
            expected_archives = {path.name for path in fixtures.values()}
            self.assertEqual(expected_archives | {name + ".sha256" for name in expected_archives},
                             set(uploaded))


if __name__ == "__main__":
    unittest.main()
