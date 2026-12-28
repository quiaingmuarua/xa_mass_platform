"""Focused checks on the release consumer's archive, evidence and cleanup boundaries."""

import json
import os
from pathlib import Path
from argparse import Namespace
import stat
import subprocess
import tempfile
import unittest
import uuid
from unittest.mock import Mock, patch
import zipfile

import run
import android_supply


class ConsumerRunnerTest(unittest.TestCase):
    def test_mixed_fleet_reader_does_not_elevate_consumers(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "users.json"
            run.seeds(path, "synthetic", mixed=True)
            roles = {r["id"]: r for r in json.loads(path.read_text())["roles"]}
            self.assertEqual({"runtime.view", "console.view"}, set(roles["fleet-reader"]["permissions"]))
            self.assertEqual({"platform.use", "batch-checks.tasks", "credits.view"}, set(roles["operator"]["permissions"]))
            run.seeds(path, "synthetic")
            self.assertNotIn("fleet-reader", {r["id"] for r in json.loads(path.read_text())["roles"]})

    def test_provisioning_passes_a_private_origin_bound_file_to_each_lab(self):
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            (work / "logs").mkdir()
            key = work / "provider"
            key.write_text("synthetic-provider")
            device = Mock(work=work, app=work, registration=work / "receipts", origin="https://example.test",
                          serial="emulator-5554", ca=None, env={}, installed=[],
                          apks={lab: work / (lab + ".apk") for lab in android_supply.LABS})
            device.has_package.return_value = False
            device.adb.side_effect = lambda *args, **kw: Mock(stdout=b"33" if args[-1] == "ro.build.version.sdk" else b"1")
            packages = []

            def provision(command, **kwargs):
                path = Path(command[command.index("--credential-file") + 1])
                if os.name == "posix":
                    self.assertEqual(0o600, stat.S_IMODE(path.stat().st_mode))
                self.assertEqual({"allowedOrigin": device.origin, "providerAccessKey": key.read_text(),
                                  "providerUserId": "supplier", "workerGroupId": "supply"}, json.loads(path.read_text()))
                self.assertNotIn(key.read_text(), command)
                packages.append(command[command.index("--package") + 1])
                return Mock(returncode=0)

            with patch.object(android_supply.subprocess, "run", side_effect=provision):
                android_supply.AndroidSupply.open(device, key, "supplier", "supply")
            self.assertEqual([android_supply.PACKAGE + lab for lab in android_supply.LABS], packages)
            self.assertFalse((work / "android-access.json").exists())

    def test_android_source_uses_the_exact_committed_app_tree(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            app = root / "xa-android"
            app.mkdir()
            (app / "gradlew").write_text("committed")
            subprocess.run(["git", "init", "-q", str(root)], check=True)
            subprocess.run(["git", "-C", str(root), "add", "xa-android/gradlew"], check=True)
            subprocess.run(["git", "-C", str(root), "-c", "user.name=test", "-c", "user.email=test@example.invalid",
                            "commit", "-qm", "fixture"], check=True)
            commit = subprocess.check_output(["git", "-C", str(root), "rev-parse", "HEAD"], text=True).strip()
            (app / "gradlew").write_text("worktree")
            work = root / "scratch"
            work.mkdir()
            self.assertEqual("committed", (android_supply.pinned_app(app, commit, work) / "gradlew").read_text())
            with self.assertRaises(android_supply.AndroidFailure):
                android_supply.pinned_app(app, "0" * 40, work)

    def test_android_cleanup_attempts_each_owned_package_reverse_and_cache_policy(self):
        device = android_supply.AndroidSupply.__new__(android_supply.AndroidSupply)
        device.installed = ["package1", "package2"]
        device.reverse = "tcp:1234"
        device.freezer = Mock()
        device.adb = Mock(side_effect=[android_supply.AndroidFailure("failed"), None, None])
        device.has_package = Mock(side_effect=[True, True, False])
        with self.assertRaises(android_supply.AndroidFailure):
            device.close()
        self.assertEqual([("uninstall", "package2"), ("uninstall", "package1"), ("reverse", "--remove", "tcp:1234")],
                         [c.args for c in device.adb.call_args_list])
        device.freezer.restore_freezer.assert_called_once()

    def test_batch_reports_keep_coordinates_and_original_debit_after_failure(self):
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            registration = work / "witnesses/registration"
            registration.mkdir(parents=True)
            (registration / "task-coordinates.json").write_text(json.dumps({
                "restricted": {"createRequestId": "create-1", "taskId": "task1", "debitRequestId": "debit-1",
                               "number": "private"}, "ordinary": {"createRequestId": "create-2"}}))
            identifiers = run.known_ids(work)["batchTasks"]
            self.assertEqual({"ordinary": {"createRequestId": "create-2"},
                              "restricted": {"createRequestId": "create-1", "debitRequestId": "debit-1", "taskId": "task1"}},
                             identifiers)
            raw = work / "batch-submit.log"
            raw.write_text(json.dumps({"passed": True, "checkId": "check", "privatePayload": "sensitive",
                                       "restricted": {"items": 3, "input": "sensitive"}, "ordinary": {"items": 12}}))
            self.assertEqual({"passed": True, "checkId": "check", "restricted": {"items": 3}, "ordinary": {"items": 12}},
                             run.batch_evidence("batch-submit", raw))

    def test_archives_are_verified_before_extraction(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            archive = root / "sdk.zip"
            folder = "xa-mass-worker-sdk-4.15.0"
            manifest = {"schemaVersion": 2, "repository": "repository", "version": "4.15.0", "gitCommit": "a" * 40}
            with zipfile.ZipFile(archive, "w") as sdk:
                sdk.writestr(folder + "/manifest.json", json.dumps(manifest))
            dest = root / "extracted"
            for commit, digest in [("b" * 40, run.file_hash(archive)), ("a" * 40, "0" * 64)]:
                with self.assertRaises(run.ProofFailure):
                    run.unpack(archive, dest, "worker-sdk", "4.15.0", commit, digest)
            self.assertFalse(dest.exists())
            with zipfile.ZipFile(archive, "a") as sdk:
                entry = zipfile.ZipInfo(folder + "/example")
                entry.external_attr = (stat.S_IFLNK | 0o777) << 16
                sdk.writestr(entry, "../other")
            with self.assertRaisesRegex(run.ProofFailure, "Unsafe"):
                run.unpack(archive, dest, "worker-sdk", "4.15.0", "a" * 40, run.file_hash(archive))
            self.assertFalse(dest.exists())

    def test_online_binding_receipt_exports_prior_hot_workers_and_admission(self):
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / "caller.log"
            channel = "rpc-" + "a" * 32
            expected = {"passed": True, "projectId": "accounts", "poolName": "invoice"}
            receipt = expected | {"channelTaskId": channel, "prepareBeforeBindingStatus": 400,
                                  "prepareBeforeBindingCode": 12001, "hotWorkerIdsBeforeBinding":
                                  {cohort: str(uuid.uuid4()) for cohort in ("blue", "amber")}}
            log.write_text("private inputs\n" + json.dumps(receipt | {"opaque": "private"}))
            self.assertEqual(receipt, run.caller_evidence(log, expected))
            log.write_text(json.dumps(receipt | {"hotWorkerIdsBeforeBinding": {}}))
            with self.assertRaisesRegex(run.ProofFailure, "Host identities"):
                run.caller_evidence(log, expected)
            log.write_text(json.dumps(receipt | {"passed": 1}))
            with self.assertRaises(run.ProofFailure):
                run.caller_evidence(log, expected)

    def test_routing_evidence_preserves_verified_ids_without_payload_or_unknown_fields(self):
        channel = "rpc-" + "0" * 32
        run_id = "1" * 32
        workers = {cohort: str(uuid.uuid4()) for cohort in ("blue", "amber")}
        rows = [{"messageId": f"invoice-{run_id}-{cohort}", "cohort": cohort, "expectedWorkerId": workers[cohort],
                 "actualWorkerId": workers[cohort], "expectedTotal": total, "actualTotal": total}
                for cohort, total in (("blue", 12), ("amber", 21))]
        expected = {"passed": True, "pendingWhileHandlerHeld": True, "resultsVerified": len(rows)}
        summary = expected | {"channelTaskId": channel, "cohortsVerified": sorted(workers), "rejectedMessageId": "rejected-" + run_id,
                              "routeChecks": rows, "workerIdsByCohort": workers}
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / "execute.log"
            log.write_text(json.dumps(summary | {"routeChecks": [r | {"requestBody": "private"} for r in rows]}))
            self.assertEqual(summary, run.caller_evidence(log, expected, channel, run_id))
            with self.assertRaisesRegex(run.ProofFailure, "different channel"):
                run.caller_evidence(log, expected, "rpc-" + "1" * 32, run_id)
            log.write_text(json.dumps(summary | {"pendingWhileHandlerHeld": False}))
            with self.assertRaisesRegex(run.ProofFailure, "pendingWhileHandlerHeld"):
                run.caller_evidence(log, expected, channel, run_id)
            rows[0]["actualWorkerId"] = "private"
            log.write_text(json.dumps(summary))
            with self.assertRaisesRegex(run.ProofFailure, "Malformed execution Worker ID"):
                run.caller_evidence(log, expected, channel, run_id)

    def test_failure_diagnostics_do_not_publish_user_content(self):
        safe = {"stage": "execute", "operation": "invoice-verify", "completedChecks": 1,
                "httpStatus": 400, "code": 12001, "messageId": "invoice-" + "1" * 32 + "-amber",
                "channelTaskId": "rpc-" + "4" * 32}
        tail = "unsafe user info\nNIGHTLY_DIAGNOSTIC " + json.dumps(safe | {"exceptionMessage": "private"})
        self.assertEqual(safe, run.caller_diagnostic(tail, "execute"))
        self.assertIsNone(run.caller_diagnostic(tail, "provision"))
        self.assertIsNone(run.caller_diagnostic(tail.replace("invoice-verify", "private text"), "execute"))

    def test_failed_gradle_task_and_cause_are_independent(self):
        compile_task = ":caller:compileJava"
        verify_task = ":worker:verifyReleaseDependencies"
        cases = [
            (compile_task, "Compilation failed; see the compiler output below.", "compilation"),
            (compile_task, "Could not resolve all files for configuration ':caller:compileClasspath'.", "dependency-resolution"),
            (verify_task, "Could not resolve all artifacts for configuration ':worker:runtimeClasspath'.", "dependency-resolution"),
            (verify_task, "Unexpected XA Mass modules in worker", "sdk-dependency-verification"),
            (verify_task, "Resolved com.xa.mass:xa-mass-java-worker:1.2.3 differs from the SDK ZIP", "sdk-dependency-verification"),
            (compile_task, "private failure message", "unknown"),
        ]
        for task, cause, kind in cases:
            with self.subTest(task=task, cause=cause):
                tail = f"> Task {task} FAILED\r\n* What went wrong:\r\nExecution failed for task '{task}'.\r\n> {cause}\r\n"
                self.assertEqual({"failedTask": task, "failureKind": kind}, run.gradle_failure(tail))
        wrapper = ('Exception in thread "main" java.lang.RuntimeException: Verification of Gradle distribution failed!\n'
                   '\tat org.gradle.wrapper.Install.verifyDownloadChecksum(SourceFile:2)')
        self.assertEqual({"failureKind": "wrapper-bootstrap"}, run.gradle_failure(wrapper))
        self.assertEqual({"failedTask": compile_task, "failureKind": "unknown"},
                         run.gradle_failure(f"> Task {compile_task} FAILED"))
        self.assertEqual({"failureKind": "unknown"}, run.gradle_failure("Downloading https://private\n> Task :worker:jar"))

    def test_gradle_summary_is_bounded_and_reports_only_this_stages_failure(self):
        with tempfile.TemporaryDirectory() as directory:
            logs = Path(directory)
            log = logs / "gradle.log"
            log.write_bytes(b"> Task :worker:installDist FAILED\n" + b"x" * 32768
                            + b"\n> Task :worker:secret FAILED\n* What went wrong:\n"
                              b"Execution failed for task ':worker:secret'.\n> private.customer.SecretException\n"
                              b"/home/operator/item.csv https://user:password@private/ Authorization: Bearer private")
            base = {"bytes": log.stat().st_size, "exceptionClasses": []}
            self.assertEqual(base | {"failureKind": "unknown"},
                             run.failure_diagnostics(logs, "build-consumers", 1)["gradle"])
            log.write_text("> Task :worker:compileJava FAILED")
            base["bytes"] = log.stat().st_size
            for exit_code in (None, 0):
                self.assertEqual(base | {"failureKind": "unknown"},
                                 run.failure_diagnostics(logs, "build-consumers", exit_code)["gradle"])
            self.assertEqual(base, run.failure_diagnostics(logs, "execute", 0)["gradle"])

    def test_only_valid_ready_witness_ids_survive_failure_cleanup(self):
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            witnesses = work / "witnesses"
            witnesses.mkdir()
            channel = "rpc-" + "1" * 32
            (work / "channel").write_text(channel)
            worker = str(uuid.uuid4())
            (witnesses / "blue-ready.json").write_text(json.dumps({"cohort": "blue", "workerId": worker, "extra": "private"}))
            (witnesses / "amber-ready.json").write_text('{"cohort":"amber","workerId":"private"}')
            self.assertEqual({"channelTaskId": channel, "readyWorkerIds": {"blue": worker}}, run.known_ids(work))

    def test_stop_distinguishes_graceful_shutdown_from_forced_termination(self):
        process = Mock(pid=1234)
        process.poll.return_value = None
        with patch("run.os.killpg") as send:
            self.assertEqual("terminated", run.stop(process))
            send.assert_called_once_with(1234, run.signal.SIGTERM)
        process.wait.side_effect = [subprocess.TimeoutExpired([], 12), 137]
        with patch("run.os.killpg") as send:
            self.assertEqual("killed", run.stop(process))
            self.assertEqual([run.signal.SIGTERM, run.signal.SIGKILL], [call.args[1] for call in send.call_args_list])

    def test_cleanup_verifies_the_exact_scope_after_unlink(self):
        scope = "test_independent_" + "a" * 32
        prefix = "xa_mass:" + scope + ":"
        responses = [["8", []], ["0", [prefix + "item"]], 1, ["0", []]]
        with patch("run.subprocess.run", side_effect=[
                subprocess.CompletedProcess([], 0, stdout=json.dumps(value)) for value in responses
        ]) as redis:
            result = run.clear_scope("redis://127.0.0.1:6379/0", scope, {})
        self.assertEqual(0, result["keysRemaining"])
        self.assertEqual(1, result["keysRemoved"])
        calls = [call.args[0][4:] for call in redis.call_args_list]
        self.assertEqual([
            ["SCAN", "0", "MATCH", prefix + "*", "COUNT", "100"],
            ["SCAN", "8", "MATCH", prefix + "*", "COUNT", "100"],
            ["UNLINK", prefix + "item"],
            ["SCAN", "0", "MATCH", prefix + "*", "COUNT", "100"],
        ], calls)
        with self.assertRaises(run.ProofFailure):
            run.clear_scope("redis://127.0.0.1:6379/0", "test_*", {})

    def test_private_state_is_discarded_on_failure(self):
        cleanup = {}
        with self.assertRaises(RuntimeError):
            with run.private_workdir(cleanup) as directory:
                (directory / "control-plane.sqlite").touch()
                raise RuntimeError
        self.assertFalse(directory.exists())
        self.assertTrue(cleanup["temporaryFilesRemoved"])

    def test_deployed_coordinates_pin_release_and_separate_provider_and_consumer(self):
        coords = {"version": "4.16.0", "gitCommit": "a"*40, "runtimeUrl": "https://management.example",
                  "workerUrl": "https://workers.example", "consumerUserId": "1001", "providerUserId": "1002",
                  "group": "provider", "pool": "target", "project": "rpc", "rpcTaskId": "rpc-" + "0"*32}
        for override in ({}, {"providerUserId": "1001"}, {"gitCommit": "b"*40}, {"workerUrl":"http://example"}):
            with self.subTest(override=override), patch.dict("os.environ", {"INDEPENDENT_DEPLOYMENT": json.dumps(coords | override)}):
                if override:
                    with self.assertRaises(run.ProofFailure):
                        run.deployed_coordinates("4.16.0", "a"*40)
                else:
                    self.assertEqual(coords, run.deployed_coordinates("4.16.0", "a"*40))

    def test_deployed_cleanup_owns_only_runner_processes_and_files(self):
        coords = {"version": "4.16.0", "gitCommit": "a"*40, "runtimeUrl": "https://management.example",
                  "workerUrl": "https://workers.example", "consumerUserId": "1001", "providerUserId": "1002",
                  "group": "provider", "pool": "target", "project": "rpc", "rpcTaskId": "rpc-" + "0"*32}
        args = Namespace(target="gcp", version="4.16.0", commit=coords["gitCommit"], sdk_sha256="a"*64,
                         sdk_zip=Path("sdk.zip"), runtime_zip=None, runtime_sha256=None, redis_url=None)
        env = {"INDEPENDENT_DEPLOYMENT": json.dumps(coords), "INDEPENDENT_CONSUMER_KEY": "xak_user_a",
               "INDEPENDENT_PROVIDER_KEY": "xak_user_b"}
        with tempfile.TemporaryDirectory() as root:
            example = Path(root) / "examples/independent-runtime"
            example.mkdir(parents=True)
            for entry in ("gradlew", "settings.gradle"):
                (example / entry).touch()

            def started(name, _cmd, _cwd, child_env, _logs, processes):
                self.assertNotIn("INDEPENDENT_CONSUMER_KEY", child_env)
                self.assertNotIn("INDEPENDENT_PROVIDER_KEY", child_env)
                self.assertNotIn("XA_NIGHTLY_ADMIN_KEY", child_env)
                if name in ("blue", "amber"):
                    self.assertEqual("xak_user_b", Path(child_env["XA_NIGHTLY_PROVIDER_KEY_FILE"]).read_text())
                    self.assertNotIn("XA_NIGHTLY_OPERATOR_KEY_FILE", child_env)
                if name == "execute":
                    self.assertEqual("xak_user_a", Path(child_env["XA_NIGHTLY_OPERATOR_KEY_FILE"]).read_text())
                    self.assertNotIn("XA_NIGHTLY_PROVIDER_KEY_FILE", child_env)
                processes[name] = Mock(returncode=0)
                return processes[name]

            report = {"cleanup": {"errors": []}}
            with patch.dict("os.environ", env), patch.object(run, "unpack", return_value=(Path(root), {})), \
                    patch.object(run, "start", side_effect=started) as start, \
                    patch.object(run, "wait_for"), patch.object(run, "dependency_hashes"), \
                    patch.object(run, "stop", return_value="terminated"), patch.object(run, "caller_evidence"), \
                    patch.object(run, "clear_scope") as clear, patch.object(run, "local_runtime") as runtime:
                run.run(args, report)
            self.assertEqual(["gradle", "blue", "amber", "execute"], [c.args[0] for c in start.call_args_list])
            self.assertTrue(report["cleanup"]["temporaryFilesRemoved"])
            self.assertNotIn("scope", report)
            clear.assert_not_called()
            runtime.assert_not_called()


if __name__ == "__main__":
    unittest.main()
