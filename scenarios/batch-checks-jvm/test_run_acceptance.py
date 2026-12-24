import hashlib
import io
import json
import os
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch
from urllib.parse import urlparse
from urllib.request import url2pathname

import pool_benchmark
import run_acceptance as proof


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


class ConfiguredCheckLauncherTest(unittest.TestCase):
    def test_benchmark_routes_without_staging_or_starting_the_java_functional_proof(self):
        with TemporaryDirectory() as directory, redirect_stdout(io.StringIO()):
            root = Path(directory).resolve()
            out = root / "proof"
            redis_url = "redis://127.0.0.1:6381/15"
            with patch.object(proof, "load_preview") as load, patch.object(pool_benchmark, "benchmark", return_value={}) as bench:
                proof.main(["--root", str(root), "--benchmark", "--baseline", "--redis-url", redis_url,
                            "--output", str(out), "--port", "18730"])
                load.assert_called_once_with(root, False)
                bench.assert_called_once_with(load.return_value, root, out, 18730, True, redis_url=redis_url)
                proof.main(["--build", "--benchmark", "--output", str(out)])
                load.assert_called_with(proof.SOURCE_PREVIEW.resolve(), True)
                bench.assert_called_with(load.return_value, proof.SOURCE_PREVIEW.resolve(), out, 18620, False,
                                         redis_url="redis://127.0.0.1:6379/15")
                self.assertFalse((out / "private").exists())

    def test_invalid_cli_is_rejected_before_using_a_preview(self):
        for args in (["--baseline"], ["--port", "65532"], ["--build", "--root", str(proof.SCENARIO)]):
            with self.subTest(args=args), patch.object(proof, "load_preview") as load, redirect_stderr(io.StringIO()):
                with self.assertRaises(SystemExit):
                    proof.main(args)
                load.assert_not_called()

    def test_private_host_config_changes_only_reconnect_budget_for_every_shipped_group(self):
        original = (proof.REPOSITORY / "worker_simulator_jvm/config/products.json").read_text(encoding="utf8")

        class ArchivePreview:
            def __init__(self, *args, **kwargs):
                self.settings = {"java_config": json.loads(original)}

            def stage(self):
                self.staged = json.loads(json.dumps(self.settings["java_config"]))

        with TemporaryDirectory() as directory:
            root = Path(directory)
            run = proof.create_preview(SimpleNamespace(Preview=ArchivePreview), root, root, 18720, None)
            run.stage()
            for group in run.staged["workerGroups"].values():
                self.assertEqual({"maxUnstableAttempts": 600, "reconnectIntervalMillis": 500,
                                  "stableConnectionDurationMillis": 10000}, group.pop("reconnectPolicy"))
            self.assertEqual(json.loads(original), run.staged)

    def test_restart_reuses_server_arguments_artifact_and_worker_identities(self):
        with TemporaryDirectory() as directory:
            config = Path(directory) / "saved.json"
            jar = Path(directory) / "runtime.jar"
            jar.write_bytes(b"same-binary")
            args = ["java", "-jar", str(jar), "--xa.mass.redis.scope=test_mock"]
            server, host = Mock(args=args), Mock()
            host.poll.return_value = None
            run = Mock(processes={"server": server, "host": host}, scope="test_mock",
                       batch_checks_config=config, server_jar=jar, artifacts={"server": {"sha256": digest(jar)}})
            run.proof_database.name = "test_pg"
            run.server_process_environment.return_value = {"XA_MASS_DATABASE_DEPLOYMENT_ID":"test_pg"}
            run.launch.side_effect = lambda name, cmd, env: run.processes.update({name: Mock(args=cmd)})
            local = Mock(digest=digest)
            preview = Mock(local_runtime=local)
            row = {"workerGroupId": "app-a-sim", "labWorkerKey": "line-1", "runtimeState": "RUNNING", "workerId": "a"}
            preview.http.return_value = {"workers": [row]}
            self.assertEqual(1, proof.restart_server(preview, run))
            local.stop_process.assert_called_once_with(server)
            run.launch.assert_called_once_with("server-restarted", args, run.server_process_environment())
            self.assertIs(host, run.processes["host"])
            self.assertEqual(2, run.wait_for.call_count)
            run.processes = {"server": server, "host": host}
            preview.http.side_effect = [{"workers": [row]}, {"workers": [dict(row, workerId="replacement")]}]
            with self.assertRaisesRegex(RuntimeError, "identities"):
                proof.restart_server(preview, run)

    def test_phase_uses_separate_environment_keys_and_requires_its_own_evidence(self):
        with TemporaryDirectory() as directory:
            attempt = Path(directory)
            handoff = attempt / "handoff.json"
            preview = Mock(local_runtime=Mock(DEVELOPMENT_ADMIN_KEY="test-admin-key"))
            preview.child_environment.return_value = {}
            run = Mock(url="http://localhost:1", host="http://localhost:5")
            (attempt / "configure.json").write_text('{"passed":true,"phase":"configure"}', encoding="utf8")
            child = Mock(returncode=0)
            child.poll.return_value = 0
            with patch.object(proof.subprocess, "Popen", return_value=child) as spawn:
                with self.assertRaises(FileNotFoundError):
                    proof.phase(preview, run, "execute", attempt, handoff, 30)
            argv = spawn.call_args.args[0]
            env = spawn.call_args.kwargs["env"]
            self.assertEqual(["execute", run.url, run.host, str(handoff), str(attempt / "execute.json")], argv[-5:])
            self.assertEqual("test-admin-key", env["XA_BATCH_PROOF_ADMIN_KEY"])
            self.assertNotEqual(env["XA_BATCH_PROOF_ADMIN_KEY"], env["XA_BATCH_PROOF_OPERATOR_KEY"])
            self.assertNotIn(env["XA_BATCH_PROOF_ADMIN_KEY"], argv)
            self.assertNotIn(env["XA_BATCH_PROOF_OPERATOR_KEY"], argv)
            preview.local_runtime.stop_process.assert_called_once_with(child)

    def test_timed_out_phase_stops_its_java_process_and_never_accepts_a_verdict(self):
        with TemporaryDirectory() as directory:
            preview = Mock(local_runtime=Mock(DEVELOPMENT_ADMIN_KEY="test-key"))
            preview.child_environment.return_value = {}
            run = Mock(url="http://localhost:1", host="http://localhost:5")
            child = Mock()
            child.poll.return_value = None
            with patch.object(proof.subprocess, "Popen", return_value=child), \
                    patch.object(proof.time, "monotonic", side_effect=[0, 2]):
                with self.assertRaises(TimeoutError):
                    proof.phase(preview, run, "configure", Path(directory), Path(directory) / "state", 1)
            preview.local_runtime.stop_process.assert_called_once_with(child)

    def test_successful_java_phase_still_checks_server_and_host_before_publishing(self):
        with TemporaryDirectory() as directory:
            attempt = Path(directory)
            preview = Mock(local_runtime=Mock(DEVELOPMENT_ADMIN_KEY="test-key"))
            preview.child_environment.return_value = {}
            run = Mock(url="http://localhost:1", host="http://localhost:5")
            run.check.side_effect = RuntimeError("Host exited")
            def completed(command, **kwargs):
                Path(command[-1]).write_text('{"passed":true,"phase":"execute"}', encoding="utf8")
                child = Mock(returncode=0)
                child.poll.return_value = 0
                return child
            with patch.object(proof.subprocess, "Popen", side_effect=completed):
                with self.assertRaisesRegex(RuntimeError, "Host exited"):
                    proof.phase(preview, run, "execute", attempt, attempt / "handoff.json", 1)
            run.check.assert_called_once_with()

    def test_nonzero_vector_process_retains_its_named_negative_verdict(self):
        with TemporaryDirectory() as directory:
            attempt = Path(directory)
            report = {"phase": "vectors", "passed": False, "checks": {"uint32-prime": {"passed": False}}}
            def completed(command, **kwargs):
                Path(command[-1]).write_text(json.dumps(report), encoding="utf8")
                child = Mock(returncode=1)
                child.poll.return_value = 1
                return child
            preview = Mock(local_runtime=Mock(DEVELOPMENT_ADMIN_KEY="test-key"))
            preview.child_environment.return_value = {}
            run = Mock(url="http://localhost:1", host="http://localhost:5")
            with patch.object(proof.subprocess, "Popen", side_effect=completed):
                with self.assertRaises(proof.PhaseFailed) as failure:
                    proof.phase(preview, run, "vectors", attempt, attempt / "handoff.json", 1)
            self.assertEqual(report, failure.exception.report)
            run.check.assert_called_once_with()

    def test_extracted_preview_uses_one_saved_configuration_and_refreshes_reused_output(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)
            staged = root / "build/functional-proof/lib"
            staged.mkdir(parents=True)
            (staged / "fixture-functional-proof.jar").touch()
            zip_root, output = root / "extracted", root / "checks"
            zip_root.mkdir()
            (zip_root / "run_preview.py").write_bytes(b"extracted preview launcher")
            attempts = []

            class Preview:
                def __init__(self, count, port, **kwargs):
                    self.arguments = kwargs
                    self.url = "http://127.0.0.1:1"
                    self.batch_checks_config = kwargs["sandbox_root"].parent / "saved.json"
                    self.scope = "test_mock"
                    self.proof_database = SimpleNamespace(sql=lambda query: digest(self.batch_checks_config))
                    self.artifacts = {"server": {"sha256": "example-artifact"}}
                    self.closed = False
                    attempts.append(self)

                def __enter__(self):
                    self.batch_checks_config.parent.mkdir(parents=True)
                    self.batch_checks_config.write_bytes(b"original")
                    return self

                def __exit__(self, *_):
                    self.closed = True

                def check(self):
                    if self.closed:
                        raise RuntimeError("Closed Preview")

            def configured(preview, run, name, attempt, state, timeout):
                if name == "configure":
                    self.assertFalse(state.exists())
                    state.write_text('{"checkId":"new"}', encoding="utf8")
                    run.batch_checks_config.write_bytes(b"saved")
                else:
                    self.assertTrue(state.exists())
                    self.assertEqual(b"saved", run.batch_checks_config.read_bytes())
                return {"passed": True, "phase": name, "checkId": "new"}

            model = SimpleNamespace(Preview=Preview, local_runtime=SimpleNamespace(digest=digest), http=Mock(return_value={"status": "UP"}))
            with patch.object(proof, "SCENARIO", root), patch.object(proof, "load_preview", return_value=model), \
                    patch.object(proof, "load_module") as messages, \
                    patch.object(proof, "restart_server", return_value=7), \
                    patch.object(proof, "phase", side_effect=configured) as phase:
                messages.return_value.verify_text_restart.return_value = {"passed": True}
                options = ["--root", str(zip_root), "--output", str(output)]
                with redirect_stdout(io.StringIO()):
                    proof.main(options)
                success = json.loads((output / "summary.json").read_text(encoding="utf8"))
                self.assertTrue(success["passed"])
                self.assertEqual(digest(zip_root / "run_preview.py"), success["launcherSha256"])
                self.assertEqual(["configure", "messages", "execute", "vectors"], list(success["phases"]))
                self.assertEqual(7, success["retainedWorkerIdentities"])
                self.assertTrue(zip_root.samefile(attempts[0].arguments["root"]))
                self.assertEqual((3, 24), (attempts[0].arguments["app_count"], attempts[0].arguments["seed"]))
                messages.return_value.verify_text_restart.return_value = None
                with self.assertRaisesRegex(RuntimeError, "Missing Messages restart verdict"):
                    proof.main(options)
                failure = json.loads((output / "summary.json").read_text(encoding="utf8"))
                self.assertEqual((False, "messages-restart"), (failure["passed"], failure["stage"]))
                self.assertTrue(failure["phases"]["vectors"]["passed"])
                messages.return_value.verify_text_restart.return_value = {"passed": True}

                def failed_config(preview, run, name, attempt, state, timeout):
                    if name == "configure":
                        raise TimeoutError("configure expired")
                    self.assertEqual("vectors", name)
                    self.assertFalse(state.exists())
                    return {"passed": True, "phase": name}
                phase.side_effect = failed_config
                with self.assertRaises(TimeoutError):
                    proof.main(options)
                failure = json.loads((output / "summary.json").read_text(encoding="utf8"))
                self.assertEqual((False, "configure"), (failure["passed"], failure["stage"]))
                self.assertFalse(failure["phases"]["configure"]["passed"])
                self.assertTrue(failure["phases"]["vectors"]["passed"])
                self.assertNotEqual(attempts[0].arguments["sandbox_root"], attempts[1].arguments["sandbox_root"])

                def wrong_check(preview, run, name, attempt, state, timeout):
                    verdict = configured(preview, run, name, attempt, state, timeout)
                    if name == "execute":
                        verdict["checkId"] = "unrelated"
                    return verdict

                phase.side_effect = wrong_check
                with self.assertRaisesRegex(RuntimeError, "saved check"):
                    proof.main(options)
                failure = json.loads((output / "summary.json").read_text(encoding="utf8"))
                self.assertEqual((False, "execute"), (failure["passed"], failure["stage"]))
                self.assertTrue(failure["phases"]["vectors"]["passed"])

                def failed_vectors(preview, run, name, attempt, state, timeout):
                    if name != "vectors":
                        return configured(preview, run, name, attempt, state, timeout)
                    saved = json.loads((output / "summary.json").read_text(encoding="utf8"))
                    self.assertTrue(saved["phases"]["execute"]["passed"])
                    self.assertEqual("vectors", saved["stage"])
                    raise proof.PhaseFailed("vectors failed", {"phase": name, "passed": False,
                                            "checks": {"md5-prefix": {"passed": False}}})
                phase.side_effect = failed_vectors
                with self.assertRaisesRegex(proof.PhaseFailed, "vectors failed"):
                    proof.main(options)
                failure = json.loads((output / "summary.json").read_text(encoding="utf8"))
                self.assertEqual((False, "vectors"), (failure["passed"], failure["stage"]))
                self.assertTrue(failure["phases"]["execute"]["passed"])
                self.assertFalse(failure["phases"]["vectors"]["checks"]["md5-prefix"]["passed"])

                model.http.return_value = {"status": "DOWN"}
                phase.reset_mock()
                phase.side_effect = failed_config
                with self.assertRaisesRegex(TimeoutError, "configure expired"):
                    proof.main(options)
                self.assertEqual(["configure"], [entry.args[2] for entry in phase.call_args_list])
                self.assertTrue(all(run.closed for run in attempts))


class PoolBenchmarkConfigurationTest(unittest.TestCase):
    def test_current_fixture_pins_success_without_changing_other_check_parameters(self):
        with pool_benchmark.benchmark_configuration(False) as overrides:
            uri = urlparse(overrides["xa.mass.scenarios.batch-checks.configuration.seed"])
            path = Path(url2pathname(uri.path))
            checks = json.loads(path.read_text(encoding="utf8"))["checks"]
            self.assertEqual({"ranges": {"registered": [0, 1000], "unregistered": [1000, 1000], "failed": [1000, 1000]},
                              "delayMs": [0, 0]}, checks["app-a-registration"]["parameters"])
            self.assertNotIn("parameters", checks["app-b-registration"])
            self.assertEqual(1000, overrides["xa.mass.worker-assembly.target-pools.pools.batch-check-target.fixed-window.max-count"])
        self.assertFalse(path.exists())

    def test_historical_fixture_restores_the_previous_environment_on_failure(self):
        original = json.dumps({"retained": True})
        with patch.dict(os.environ, {"SPRING_APPLICATION_JSON": original}):
            with self.assertRaisesRegex(RuntimeError, "scenario failed"):
                with pool_benchmark.benchmark_configuration(True):
                    actual = json.loads(os.environ["SPRING_APPLICATION_JSON"])
                    self.assertTrue(actual["retained"])
                    for group in ("app-a-sim", "app-b-sim"):
                        self.assertEqual(1000, actual[f"xa.mass.worker-matching.groups.{group}.assignment-window.max-assignments"])
                    raise RuntimeError("scenario failed")
            self.assertEqual(original, os.environ["SPRING_APPLICATION_JSON"])
