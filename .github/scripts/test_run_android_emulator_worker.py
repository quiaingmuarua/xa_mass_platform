from __future__ import annotations

import argparse
import copy
import json
import tempfile
from pathlib import Path
import unittest
from unittest.mock import Mock, call, patch
import yaml

import run_android_emulator_worker as proof


class EmulatorChoreographyTest(unittest.TestCase):
    def test_cooldown_restarts_only_the_app_without_clearing_identity_or_server_state(self):
        with tempfile.TemporaryDirectory() as directory:
            runner = self.runner(Path(directory))
            runner.evidence.mkdir(parents=True)
            events = []
            for name in ("preflight", "setup_device", "start_server", "stop_server", "reset_apps", "start_app", "stop_app", "adb"):
                setattr(runner, name, Mock(side_effect=lambda *args, _name=name, **kwargs: events.append((_name, args))))
            def phase(*args, **kwargs):
                events.append(("phase", args))
                if args[:3] == ("Messages", "android-messages", "initial"):
                    (runner.evidence / "messages-initial.json").write_text('{"checks":{"messageIds":["known"]}}')
            runner.phase = Mock(side_effect=phase)
            runner.run()
            first = next(i for i, event in enumerate(events) if event ==
                         ("phase", ("Cooldown", "android-worker-cooldown", "initial", "cooldown-initial")))
            self.assertEqual([
                ("stop_app", (proof.APPLICATIONS[0],)),
                ("start_app", (proof.APPLICATIONS[0],)),
                ("phase", ("Cooldown", "android-worker-cooldown", "process-restart", "cooldown-process-restart", "cooldown-initial")),
            ], events[first + 1:first + 4])
            self.assertIn(("phase", ("BatchChecks", "android-batch-checks", "initial", "batch-checks-initial")), events)
            self.assertIn(("phase", ("BatchChecks", "android-batch-checks", "restart", "batch-checks-restart", "batch-checks-initial")), events)
            started_labels = [args[0] for kind, args in events if kind == "start_server"]
            self.assertNotIn("cooldown", started_labels)
            self.assertEqual("correctness", started_labels[0])

    def test_setup_uses_only_required_apps_and_mappings(self):
        for suite, count in (("all", 4), ("messages", 1), ("batch-checks", 1)):
            with self.subTest(suite=suite), tempfile.TemporaryDirectory() as directory:
                runner = self.runner(Path(directory), suite)
                runner.disable_freezer = Mock()
                runner.adb = Mock()
                runner.setup_device()
                self.assertEqual(set(proof.APPLICATIONS[:count]), runner.touched_apps)
                self.assertEqual([proof.APK_NAMES[i] for i in range(count)],
                                 [Path(c.args[2]).name for c in runner.adb.call_args_list if c.args[0] == "install"])
                self.assertEqual([("forward", port) for port in proof.FORWARD_PORTS[:count]] +
                                 [("reverse", port) for port in proof.REVERSE_PORTS], runner.mappings)

    def test_isolated_application_keeps_all_its_restart_and_recovery_phases(self):
        for suite, main, phases in (
            ("batch-checks", "BatchChecks", ["initial", "restart", "window"]),
            ("messages", "Messages", ["initial", "open", "reply", "notification", "stop-start", "bulk", "restart"]),
        ):
            with self.subTest(suite=suite), tempfile.TemporaryDirectory() as directory:
                runner = self.runner(Path(directory), suite)
                runner.evidence.mkdir(parents=True)
                for name in ("preflight", "setup_device", "start_server", "stop_server", "reset_apps",
                             "start_app", "stop_app", "adb"):
                    setattr(runner, name, Mock())
                (runner.evidence / "messages-initial.json").write_text('{"checks":{"messageIds":["known"]}}')
                runner.phase = Mock()
                runner.run()
                self.assertEqual([(main, p) for p in phases],
                                 [(entry.args[0], entry.args[2]) for entry in runner.phase.call_args_list])
                runner.preflight.assert_called_once()
                runner.setup_device.assert_called_once()

    def test_rpc_phase_explicitly_loads_platform_only_configuration(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            runner = self.runner(root)
            runner.logs.mkdir(); runner.evidence.mkdir()
            runner.consumption = {"runtimeRoot": str(root / "runtime"), "serverJar": "verified.jar"}
            runner.pg = Mock()
            runner.pg.initialize.return_value = {"XA_MASS_DATABASE_DEPLOYMENT_ID":"test_pg"}
            process = Mock(); process.poll.return_value = None
            with patch.object(proof.consumer, "server_command", return_value=["java"]) as command, \
                    patch.object(proof, "spawn", return_value=process), patch.object(proof, "urlopen") as ready:
                ready.return_value.__enter__.return_value.status = 200
                runner.start_server("rpc", "test_rpc")
            selected = command.call_args.kwargs["runtime_config"]
            self.assertEqual(proof.ROOT / "xa-android/config/platform-runtime.yaml", selected)
            scenarios = yaml.safe_load(selected.read_text(encoding="utf-8"))["xa"]["mass"]["scenarios"]
            self.assertEqual({"batch-checks": {"enabled": False}, "messages": {"enabled": False}}, scenarios)
            self.assertEqual(proof.consumer.digest(selected), runner.consumption["runtimeInputs"]["rpc"]["runtimeSha256"])
            for stream in runner.streams:
                stream.close()

    def test_messages_uses_packaged_runtime_and_group_without_scenario_store(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            runner = self.runner(root)
            runner.logs.mkdir(); runner.evidence.mkdir()
            example = root / "runtime/examples/messages"
            example.mkdir(parents=True)
            for name in ("messages-runtime.yaml", "worker-groups.json"):
                (example / name).write_bytes((proof.ROOT / "xa-android/config" / name).read_bytes())
            runner.consumption = {"runtimeRoot": str(root / "runtime"), "serverJar": "verified.jar"}
            runner.pg = Mock()
            runner.pg.initialize.return_value = {"XA_MASS_DATABASE_DEPLOYMENT_ID":"test_pg"}
            process = Mock(); process.poll.return_value = None
            with patch.object(proof.consumer, "server_command", return_value=["java"]) as command, \
                    patch.object(proof, "spawn", return_value=process) as spawn, patch.object(proof, "urlopen") as ready:
                ready.return_value.__enter__.return_value.status = 200
                runner.start_server("messages", "test_messages", configuration="messages-runtime.yaml")
            self.assertEqual(example / "messages-runtime.yaml", command.call_args.kwargs["runtime_config"])
            self.assertEqual(example / "worker-groups.json", command.call_args.kwargs["groups"])
            scenarios = yaml.safe_load((example / "messages-runtime.yaml").read_text(encoding="utf-8"))["xa"]["mass"]["scenarios"]
            self.assertTrue(scenarios["messages"]["enabled"])
            self.assertFalse(scenarios["batch-checks"]["enabled"])
            self.assertNotIn("XA_MASS_BATCH_CHECKS_CONFIG_PATH", spawn.call_args.kwargs["env"])
            self.assertIsNone(runner.consumption["runtimeInputs"]["messages"]["seedSha256"])
            for stream in runner.streams:
                stream.close()

    def test_ui_selection_is_by_identity_and_scopes_notification_actions(self):
        xml = """<hierarchy><node><node text="Other"><node text="回复" bounds="[0,0][20,20]"/></node>
          <node><node text="本地演示 · recipient"/><node text="回复" bounds="[20,40][40,60]"/></node>
          <node content-desc="message:known" enabled="true" bounds="[0,100][100,140]"/>
          <node resource-id="app:id/messageReply" enabled="false" bounds="[0,100][100,140]"/>
          </node></hierarchy>"""
        self.assertEqual((30, 50), proof.ui_target(xml, text="回复", notification=True))
        self.assertIsNone(proof.ui_target(xml, text="回复"))
        self.assertEqual((50, 120), proof.ui_target(xml, description="message:known"))
        self.assertIsNone(proof.ui_target(xml, description="message:missing"))
        self.assertIsNone(proof.ui_target(xml, resource=":id/messageReply"))

    def test_batch_checks_uses_packaged_inputs_and_window_copy_keeps_originals(self):
        for configuration in ("batch-checks-runtime.yaml", "batch-checks-window.yaml"):
            with self.subTest(configuration=configuration), tempfile.TemporaryDirectory(prefix="external 配置 ") as directory:
                root = Path(directory)
                runner = self.runner(root)
                runner.logs.mkdir(); runner.evidence.mkdir()
                example = root / "runtime/examples/batch-checks"
                example.mkdir(parents=True)
                for name in ("batch-checks-runtime.yaml", "batch-checks-configuration.json", "worker-groups.json"):
                    (example / name).write_bytes((proof.ROOT / "xa-android/config" / name).read_bytes())
                before = {file.name: file.read_bytes() for file in example.iterdir()}
                runner.consumption = {"runtimeRoot": str(root / "runtime"), "serverJar": "verified.jar"}
                runner.pg = Mock()
                runner.pg.initialize.return_value = {"XA_MASS_DATABASE_DEPLOYMENT_ID":"test_pg"}
                process = Mock(); process.poll.return_value = None
                with patch.object(proof.consumer, "server_command", return_value=["java", "-jar", "verified.jar"]) as command, \
                        patch.object(proof, "spawn", return_value=process) as spawn, patch.object(proof, "urlopen") as ready:
                    ready.return_value.__enter__.return_value.status = 200
                    runner.start_server("external", "test_external", configuration=configuration)
                self.assertEqual(example / "worker-groups.json", command.call_args.kwargs["groups"])
                runtime = command.call_args.kwargs["runtime_config"]
                scenarios = yaml.safe_load(runtime.read_text(encoding="utf-8"))["xa"]["mass"]["scenarios"]
                self.assertTrue(scenarios["batch-checks"]["enabled"])
                self.assertFalse(scenarios["messages"]["enabled"])
                environment = spawn.call_args.kwargs["env"]
                if configuration == "batch-checks-runtime.yaml":
                    self.assertEqual(example / configuration, runtime)
                    self.assertEqual(example / "batch-checks-configuration.json",runner.pg.initialize.call_args.kwargs["batch"])
                    self.assertEqual("test_pg",environment["XA_MASS_DATABASE_DEPLOYMENT_ID"])
                else:
                    self.assertIn("window-inputs", runtime.parts)
                    execution = json.loads((root / "window-inputs/checks.json").read_text(encoding="utf-8"))["checks"]["android-md5-prefix"]["execution"]
                    self.assertEqual("device-window", execution["refill"][0]["poolName"])
                    self.assertEqual("worker.device.available", execution["workerSelector"]["executorName"])
                self.assertEqual(before, {file.name: file.read_bytes() for file in example.iterdir()})
                self.assertIn("external", runner.consumption["runtimeInputs"])
                for stream in runner.streams:
                    stream.close()

    def runner(self, root: Path, suite="all") -> proof.ProofRunner:
        return proof.ProofRunner(argparse.Namespace(
            android_serial="emulator-5554", proof_root=root, suite=suite,
            runtime_archive=root / "runtime.zip", sdk_archive=root / "sdk.zip",
            version="3.0.0", commit="a" * 40, runtime_sha256="b" * 64, sdk_sha256="c" * 64,
            apk_root=root / "apks",
            proof_runtime=root / "jars", redis_url="redis://127.0.0.1:6379/15",
            redis_scope="test_owned", maximum_wait_millis=180000))

    def test_checkpoint_cannot_succeed_after_child_failure(self):
        with tempfile.TemporaryDirectory() as directory:
            process = Mock()
            process.poll.return_value = 1
            with self.assertRaisesRegex(RuntimeError, "exited before checkpoint"):
                proof.await_marker(process, Path(directory) / "output", "READY", 1)

    def test_invalid_archive_input_fails_before_any_adb_operation(self):
        with tempfile.TemporaryDirectory() as directory:
            runner = self.runner(Path(directory))
            runner.adb = Mock()
            with patch.object(proof.consumer, "prepare_options", side_effect=ValueError("SHA256 mismatch")), \
                    self.assertRaisesRegex(ValueError, "SHA256"):
                runner.preflight()
            runner.adb.assert_not_called()

    def test_provenance_cannot_substitute_a_different_archive_pair(self):
        with tempfile.TemporaryDirectory() as directory:
            runner = self.runner(Path(directory))
            runner.options.apk_root.mkdir()
            (runner.options.apk_root / "apk-provenance.json").write_text('{}')
            with patch.object(proof.consumer, "prepare_options", return_value={"version": "3.0.0"}), \
                    self.assertRaisesRegex(RuntimeError, "provenance"):
                runner.validate_inputs()

    def test_apk_and_resolved_sdk_bytes_are_checked_before_adb(self):
        with tempfile.TemporaryDirectory() as directory:
            runner = self.runner(Path(directory))
            runner.options.apk_root.mkdir()
            receipt = dict(version=runner.options.version, gitCommit=runner.options.commit,
                           archives={}, serverJarSha256="d" * 64,
                           sdkArtifacts={name: {"sha256": "e" * 64} for name in proof.consumer.ANDROID_ARTIFACTS})
            hashes = {}
            for name in proof.APK_NAMES:
                path = runner.options.apk_root / name
                path.write_bytes(name.encode())
                hashes[name] = proof.consumer.digest(path)
            resolved = {name: dict(version=runner.options.version, sha256="e" * 64)
                        for name in proof.consumer.ANDROID_ARTIFACTS}
            provenance = dict(receipt, runtimeApiBaseUrl="http://127.0.0.1:18082", projectId="android-demo",
                              caller=dict(userId="1000", role="admin"), profile="consumer", pacerPreset="DEFAULT",
                              endpointManagerId="runtime-websocket", independentBuild=True, apkSha256=hashes,
                              sdkConsumption=dict(version=runner.options.version, gitCommit=runner.options.commit,
                                  sdkArchiveSha256=runner.options.sdk_sha256,
                                  runtimeApiBaseUrl="http://127.0.0.1:18082",
                                  variants={variant: copy.deepcopy(resolved) for variant in ("debug", "lab1", "lab2", "lab3")}))
            path = runner.options.apk_root / "apk-provenance.json"
            runner.adb = Mock()
            with patch.object(proof.consumer, "prepare_options", return_value=receipt):
                path.write_text(json.dumps(provenance))
                runner.validate_inputs()
                invalid = copy.deepcopy(provenance)
                invalid["sdkConsumption"]["variants"]["lab2"].pop(next(iter(resolved)))
                path.write_text(json.dumps(invalid))
                with self.assertRaisesRegex(RuntimeError, "resolved SDK bytes"):
                    runner.preflight()
                path.write_text(json.dumps(provenance))
                (runner.options.apk_root / proof.APK_NAMES[0]).write_bytes(b"different APK")
                with self.assertRaisesRegex(RuntimeError, "APK bytes"):
                    runner.preflight()
            runner.adb.assert_not_called()

    def test_checkpoint_timeout_is_bounded(self):
        with tempfile.TemporaryDirectory() as directory:
            process = Mock()
            process.poll.return_value = None
            with patch.object(proof.time, "monotonic", side_effect=[0, 0, 2]), \
                    patch.object(proof.time, "sleep"), \
                    self.assertRaises(TimeoutError):
                proof.await_marker(process, Path(directory) / "output", "READY", 1)

    def test_phase_rejects_child_failure_and_keeps_output(self):
        with tempfile.TemporaryDirectory() as directory:
            runner = self.runner(Path(directory))
            process = Mock()
            process.wait.return_value = 1
            with patch.object(proof, "spawn", return_value=process), \
                    self.assertRaisesRegex(RuntimeError, "Java proof"):
                runner.phase("Correctness", "proof", "initial", "initial")
            self.assertTrue((Path(directory) / "initial.out").is_file())
            runner.cleanup()

    def test_all_mains_use_the_existing_shared_option_contract(self):
        with tempfile.TemporaryDirectory() as directory:
            runner = self.runner(Path(directory))
            process = Mock()
            process.wait.return_value = 0
            with patch.object(proof, "spawn", return_value=process) as start:
                runner.phase("Correctness", "proof", "initial", "single")
                single = start.call_args.args[0]
                runner.phase("TriadConvergenceHealth", "proof", "baseline", "triad")
                triad = start.call_args.args[0]
            self.assertIn("--device-base-url=http://127.0.0.1:18084", single)
            self.assertFalse(any(argument.startswith("--lab") for argument in single))
            self.assertIn("--device-base-url=http://127.0.0.1:18084", triad)
            self.assertFalse(any(argument.startswith("--lab") for argument in triad))
            runner.cleanup()

    def test_exception_cleanup_releases_only_owned_resources(self):
        with tempfile.TemporaryDirectory() as directory:
            runner = self.runner(Path(directory))
            runner.proof = Mock()
            runner.touched_apps.add(proof.APPLICATIONS[0])
            runner.mappings = [("forward", 18084)]
            runner.scopes = {"test_owned_correctness"}
            runner.adb = Mock()
            runner.stop_app = Mock()
            runner.stop_server = Mock()
            runner.restore_freezer = Mock()
            with patch.object(proof, "stop_process") as stop, \
                    patch.object(proof, "cleanup_scope") as clear:
                runner.cleanup()
                stop.assert_called_once_with(runner.proof)
                clear.assert_called_once_with(runner.options.redis_url, "test_owned_correctness")
            runner.adb.assert_called_once_with("forward", "--remove", "tcp:18084")
            runner.stop_app.assert_called_once_with(proof.APPLICATIONS[0])
            runner.restore_freezer.assert_called_once()

    def test_cleanup_continues_after_process_failure_but_reports_failure(self):
        with tempfile.TemporaryDirectory() as directory:
            runner = self.runner(Path(directory))
            runner.stop_server = Mock(side_effect=RuntimeError("server"))
            runner.restore_freezer = Mock()
            runner.scopes.add("test_owned")
            with patch.object(proof, "cleanup_scope") as clear, \
                    self.assertRaisesRegex(RuntimeError, "cleanup did not finish"):
                runner.cleanup()
            clear.assert_called_once()
            runner.restore_freezer.assert_called_once()

    def test_adb_always_addresses_selected_device(self):
        with tempfile.TemporaryDirectory() as directory:
            runner = self.runner(Path(directory))
            with patch.object(proof.subprocess, "run") as run:
                run.return_value.stdout = "device\n"
                run.return_value.returncode = 0
                self.assertEqual("device", runner.adb("get-state"))
            self.assertEqual(["adb", "-s", "emulator-5554", "get-state"], run.call_args.args[0])

    def test_adb_failure_retains_install_diagnostic(self):
        with tempfile.TemporaryDirectory() as directory:
            runner = self.runner(Path(directory))
            with patch.object(proof.subprocess, "run") as run:
                run.return_value.returncode = 1
                run.return_value.stderr = "Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]"
                with self.assertRaisesRegex(RuntimeError, "INSTALL_FAILED_UPDATE_INCOMPATIBLE"):
                    runner.adb("install", "-r", "demo.apk")

    def test_freezer_changes_and_restores_the_effective_state_without_reboot(self):
        with tempfile.TemporaryDirectory() as directory:
            runner = self.runner(Path(directory))
            runner.adb = Mock(return_value="null")
            runner.freezer_enabled = Mock(side_effect=[True, False, True])
            runner.reboot = Mock()
            runner.disable_freezer()
            runner.restore_freezer()
            self.assertEqual([
                call("shell", "settings", "get", "global", "cached_apps_freezer"),
                call("shell", "settings", "put", "global", "cached_apps_freezer", "disabled"),
                call("shell", "settings", "delete", "global", "cached_apps_freezer"),
            ], runner.adb.call_args_list)
            runner.reboot.assert_not_called()
            self.assertIsNone(runner.freezer_original)

    def test_deferred_freezer_change_requires_effective_state_after_reboot(self):
        with tempfile.TemporaryDirectory() as directory:
            runner = self.runner(Path(directory))
            runner.reboot = Mock()
            for final in (False, True):
                runner.freezer_enabled = Mock(side_effect=[True, final])
                with patch("emulator_freezer.time.monotonic", side_effect=[0, 5]):
                    if final:
                        with self.assertRaisesRegex(RuntimeError, "did not apply"):
                            runner.await_freezer(False)
                    else:
                        runner.await_freezer(False)
            self.assertEqual(2, runner.reboot.call_count)

    def test_reboot_fences_the_old_transport_before_reading_boot_state(self):
        with tempfile.TemporaryDirectory() as directory:
            runner = self.runner(Path(directory))
            steps = Mock()
            runner.adb = steps.adb
            runner.wait_boot = steps.wait_boot
            runner.reboot()
            self.assertEqual([call.adb("shell", "svc", "power", "reboot"), call.adb("wait-for-disconnect", timeout=60),
                              call.wait_boot()], steps.mock_calls)


if __name__ == "__main__":
    unittest.main()
