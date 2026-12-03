"""Bounded fixture and failure contracts; real scheduling belongs to the 1k proof."""
import importlib.util
import io
import json
from pathlib import Path
import tempfile
import types
import unittest
from unittest.mock import Mock, patch
import urllib.error

HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("template_proof_tested", HERE / "run_template_proof.py")
proof = importlib.util.module_from_spec(spec)
spec.loader.exec_module(proof)


class TemplateProofTest(unittest.TestCase):
    def test_cooldown_witness_requires_the_actual_unexpired_worker_and_deadline(self):
        sample = {"workerId": "probe", "ready": False, "expiredPending": False, "availableAt": "2026-12-03T00:00:30Z"}
        until = round(proof.datetime.fromisoformat(sample["availableAt"]).timestamp() * 1000)
        self.assertTrue(proof.deferred_probe([sample], "probe", until))
        for changed in ({"workerId": "another"}, {"ready": True}, {"expiredPending": True}, {"availableAt": None},
                        {"availableAt": "2026-12-03T00:00:29Z"}):
            self.assertFalse(proof.deferred_probe([{**sample, **changed}], "probe", until))

    def test_exact_cohorts_and_no_scale_override(self):
        self.assertEqual({("US", "android"): 400, ("US", "ios"): 300, ("CN", "android"): 299, ("GB", "android"): 1},
                         dict(proof.Counter(proof.cohort(i) for i in range(proof.WORKERS))))
        with self.assertRaises(AssertionError):
            proof.cohort(1000)
        with self.assertRaises(SystemExit):
            proof.parse_args(["--workers-per-group", "100"])

    def test_fixture_is_name_independent_and_uses_target_pool(self):
        seed = proof.bootstrap("other-group", "other-pool", "worker.other")
        entry = seed["checks"]["bootstrap"]
        self.assertEqual("other-group", entry["workerGroupId"])
        self.assertEqual("worker.other", entry["execution"]["workerSelector"]["executorName"])
        cases = proof.intents("other-pool")
        self.assertEqual(4, len(cases))
        self.assertTrue(all(c["poolName"] == "other-pool" for c in cases))
        self.assertEqual([10, 1, 1, 1], [c["seedsPerItem"] for c in cases])

    def test_write_timeout_is_unconfirmed_without_replay(self):
        instance = object.__new__(proof.Proof)
        instance.run = types.SimpleNamespace(url="http://127.0.0.1:1")
        instance.local = types.SimpleNamespace(http=Mock(side_effect=TimeoutError("lost response")))
        instance.report = {"operations": []}
        instance.stage = "configuration"
        with self.assertRaises(proof.Unconfirmed):
            instance.call("/api/v1/batch-checks/tasks", {"requestId": "original"})
        self.assertEqual(1, instance.local.http.call_count)
        self.assertEqual("unconfirmed", instance.report["operations"][0]["status"])
        self.assertNotIn("Authorization", json.dumps(instance.report))
        self.assertEqual("original", instance.report["operations"][0]["requestId"])

    def test_explicit_rejection_is_not_mistaken_for_unconfirmed(self):
        instance = object.__new__(proof.Proof)
        instance.run = types.SimpleNamespace(url="http://127.0.0.1:1")
        error = urllib.error.HTTPError(instance.run.url, 400, "invalid", {}, io.BytesIO())
        instance.local = types.SimpleNamespace(http=Mock(side_effect=error))
        instance.report = {"operations": []}
        instance.stage = "routing"
        with self.assertRaises(urllib.error.HTTPError):
            instance.call("/api/v1/batch-checks/tasks", {})
        self.assertEqual(400, instance.report["operations"][0]["status"])

    def test_failed_stage_stops_following_work_and_cleans_owned_run(self):
        with tempfile.TemporaryDirectory() as directory:
            args = proof.parse_args(["--output", str(Path(directory) / "evidence")])
            instance = proof.Proof(args)
            instance.private.mkdir(parents=True)
            instance.run = Mock()
            def fail():
                instance.phase("configuration")
                raise proof.Unconfirmed("response lost")
            instance.configure = fail
            instance.routing = Mock()
            with self.assertRaises(proof.Unconfirmed):
                instance.execute()
            instance.routing.assert_not_called()
            instance.run.close.assert_called_once()
            summary = json.loads((instance.output / "summary.json").read_text())
            self.assertFalse(summary["passed"])
            self.assertEqual("unconfirmed", summary["status"])
            self.assertEqual("completed", summary["cleanup"])

    def test_no_reuse_of_prior_output(self):
        with tempfile.TemporaryDirectory() as directory:
            args = proof.parse_args(["--output", directory])
            (Path(directory) / "summary.json").write_text('{"failed":true}')
            with self.assertRaisesRegex(AssertionError, "fresh output"):
                proof.Proof(args).execute()
            self.assertEqual('{"failed":true}', (Path(directory) / "summary.json").read_text())


if __name__ == "__main__":
    unittest.main()
