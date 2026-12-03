"""Environment handshakes and cleanup; Java owns HTTP outcomes and business assertions."""
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, patch

HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("template_proof_tested", HERE / "run_template_proof.py")
proof = importlib.util.module_from_spec(spec)
spec.loader.exec_module(proof)


class TemplateProofTest(unittest.TestCase):
    def test_formal_size_has_no_scale_override(self):
        self.assertEqual(1000, proof.WORKERS)
        with self.assertRaises(SystemExit):
            proof.parse_args(["--workers-per-group", "100"])

    def test_bootstrap_is_name_independent(self):
        entry = proof.bootstrap("other-group", "other-pool", "worker.other")["checks"]["bootstrap"]
        self.assertEqual("other-group", entry["workerGroupId"])
        self.assertEqual("worker.other", entry["execution"]["workerSelector"]["executorName"])
        self.assertEqual("other-pool", entry["execution"]["refill"][0]["poolName"])

    def fixture(self, directory):
        instance = proof.Proof(proof.parse_args(["--output", directory]))
        instance.run, instance.harness = Mock(), Mock()
        instance.harness.close_processes.return_value = []
        instance.prepare = Mock()
        return instance

    def test_environment_failure_stops_owned_resources_without_harness_replay(self):
        with tempfile.TemporaryDirectory() as directory:
            instance = self.fixture(directory)
            instance.prepare.side_effect = RuntimeError("startup failed")
            instance.execute_harness = Mock()
            with self.assertRaises(RuntimeError):
                instance.execute()
            instance.execute_harness.assert_not_called()
            instance.harness.close_processes.assert_called_once()
            instance.run.close.assert_called_once()
            report = json.loads((Path(directory) / "summary.json").read_text())
            self.assertEqual("failed", report["status"])
            self.assertEqual("completed", report["cleanup"])

    def test_java_unknown_outcome_preserves_original_identity(self):
        with tempfile.TemporaryDirectory() as directory:
            instance = self.fixture(directory)
            def fail():
                proof.write_json(instance.private / "java-evidence.json", {"passed": False, "status": "unconfirmed",
                                 "operations": [{"requestId": "original", "taskId": "known-task", "status": "unconfirmed"}]})
                raise AssertionError("Java Harness stopped")
            instance.execute_harness = Mock(side_effect=fail)
            with self.assertRaises(AssertionError):
                instance.execute()
            self.assertEqual(1, instance.execute_harness.call_count)
            report = json.loads((Path(directory) / "summary.json").read_text())
            self.assertEqual("unconfirmed", report["status"])
            self.assertEqual("original", report["operations"][0]["requestId"])

    def test_cleanup_failure_cannot_be_overwritten_by_java_success(self):
        with tempfile.TemporaryDirectory() as directory:
            instance = self.fixture(directory)
            instance.harness.close_processes.return_value = ["harness PID 123 still alive"]
            instance.execute_harness = lambda: proof.write_json(instance.private / "java-evidence.json", {"passed": True, "status": "passed"})
            with self.assertRaises(AssertionError):
                instance.execute()
            instance.run.close.assert_called_once()
            report = json.loads((Path(directory) / "summary.json").read_text())
            self.assertFalse(report["passed"])
            self.assertEqual("unconfirmed", report["cleanup"]["status"])

    def test_node_failure_cannot_restart_or_acknowledge_generation(self):
        with tempfile.TemporaryDirectory() as directory:
            instance = self.fixture(directory)
            instance.run.url, instance.run.host = "http://127.0.0.1:1", "http://127.0.0.1:2"
            instance.harness_lib = Path(directory) / "lib"
            instance.generator = Path(directory) / "generator.mjs"
            instance.harness.processes = {"harness": Mock()}
            instance.harness.processes["harness"].poll.return_value = None
            instance.restart = Mock()
            def launched(*args):
                proof.write_json(instance.control / "generator-input.json", {})
            instance.harness.launch.side_effect = launched
            with patch.object(proof.subprocess, "run", side_effect=RuntimeError("node failed")):
                with self.assertRaises(RuntimeError):
                    instance.execute_harness()
            instance.restart.assert_not_called()
            self.assertFalse((instance.control / "generator-done.json").exists())

    def test_no_reuse_of_prior_output(self):
        with tempfile.TemporaryDirectory() as directory:
            (Path(directory) / "summary.json").write_text('{"failed":true}')
            with self.assertRaisesRegex(AssertionError, "fresh output"):
                proof.Proof(proof.parse_args(["--output", directory])).execute()
            self.assertEqual('{"failed":true}', (Path(directory) / "summary.json").read_text())


if __name__ == "__main__":
    unittest.main()
