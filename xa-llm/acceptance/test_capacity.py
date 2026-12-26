"""Deployment, source provenance and workflow checks. Measurement assertions live in Java."""

from contextlib import ExitStack
import io
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch
import zipfile

import yaml

from capacity import budget, history, source, usage
from capacity.world import Environment, endpoint, provider
from redis_witness import RedisWitness


class CapacityTests(unittest.TestCase):
    def test_mixed_budgets_distinguish_affinity_and_quota(self):
        available = [1, 3, 6, 7]
        layouts = json.loads((Path(__file__).parent / "capacity/profiles.json").read_text())["deliveryBudgets"]
        for name, scale in layouts.items():
            runtime, helpers, limits = budget.layout(available, scale)
            shared = name in {"shared", "elastic", "bounded", "compile", "pooled"}
            self.assertEqual(runtime, available if shared else [1, 3])
            self.assertEqual(helpers, available if shared else [6, 7])
            self.assertEqual(limits, dict(runtime=(3 if name in {"elastic", "bounded", "compile", "pooled"} else 2, 4096),
                                          host=(2, 2048), nginx=(1, 512)))
        with self.assertRaises(ValueError):
            budget.layout(available[:3], layouts["baseline"])
        with self.assertRaises(ValueError):
            budget.layout(available, dict(runtimeCpus=3, shared=False))

    def test_wait_for_rollup_separates_lag_from_loss(self):
        ready = dict(enabled=True, status="ready", pending=0, dropped=0, rollup=dict(status="ready"))
        delayed = {**ready, "rollup": dict(status="delayed")}
        with patch.object(usage, "storage", side_effect=[dict(ready, pending=1), delayed, ready]), \
                patch.object(usage.time, "sleep") as wait:
            self.assertEqual((ready, True), usage.wait_for_rollup(None))
            self.assertEqual(2, wait.call_count)
        with patch.object(usage, "storage", return_value=delayed), \
                patch.object(usage.time, "monotonic", side_effect=[0, 16]):
            self.assertEqual((delayed, False), usage.wait_for_rollup(None))
        dropped = dict(delayed, dropped=1)
        with patch.object(usage, "storage", return_value=dropped):
            self.assertEqual((dropped, False), usage.wait_for_rollup(None))

    def test_reject_out_of_order_or_stale_handoffs(self):
        with ExitStack() as stack:
            deployment = Environment(stack, Path.cwd())
            with self.assertRaisesRegex(ValueError, "Stale"):
                deployment.handle(dict(sequence=2, action="start"))
            with self.assertRaisesRegex(ValueError, "Unexpected"):
                deployment.handle(dict(sequence=2, action="unmonitor"))

    def test_capacity_uses_loopback_origins_and_keeps_the_remote_key_on_the_host(self):
        row = dict(url="http://127.0.0.1:18001", key="fixture-secret", seats=200, models=["model-a"])
        self.assertEqual("http://127.0.0.1:18001/v1/messages", endpoint(row))
        for invalid in ("http://127.0.0.1:0", "http://127.0.0.1:65536",
                        "http://127.0.0.1:80/path", "https://example.org"):
            with self.subTest(origin=invalid), self.assertRaises(ValueError):
                endpoint(dict(row, url=invalid))
        with tempfile.TemporaryDirectory() as folder:
            host = Path(folder)
            instance = provider(host, "remote", row)
            self.assertEqual(dict(apiProvider="origin", apiKeyFile="remote.key", models=["model-a"],
                                  maxParallel=200, awaitHealth=False), instance)
            key = host / instance["apiKeyFile"]
            self.assertEqual(row["key"], key.read_text())
            self.assertEqual(0o600, key.stat().st_mode & 0o777)

    def test_no_consumer_dependencies_in_launcher(self):
        subprocess.run([sys.executable, "-B", "-c",
                        "import sys,run_capacity,capacity.world; "
                        "assert not {'anthropic','aiohttp'} & sys.modules.keys()"],
                       cwd=Path(__file__).parent, check=True)

    def test_unavailable_history_is_explicit(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(history, "api", side_effect=OSError):
            dest = Path(tmp) / "records"
            history.download(dest)
            self.assertTrue((dest / "unavailable").is_file())

    def test_mismatched_source_receipt(self):
        commit = "2" * 40
        with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ, GITHUB_SHA=commit):
            path = Path(tmp)
            (path / "candidate.json").write_text(json.dumps(
                dict(gitCommit=commit, version="1.2.3", archives={"sdk": dict(sha256="1" * 64)}),
            ))
            with self.assertRaisesRegex(ValueError, "Unexpected candidate commit"):
                source.verify(path, path, "wrong")
            with patch.object(source, "validate_build", return_value=dict(sdk={"archiveSha256": "x"})):
                with self.assertRaisesRegex(ValueError, "Different SDK producer"):
                    source.verify(path, path, commit)

    def test_artifact_belongs_to_the_scheduled_run(self):
        record = dict(runId="12", attempt="2", event="schedule", commit="sha")
        archive = io.BytesIO()
        with zipfile.ZipFile(archive, "w") as z:
            z.writestr("run-record.json", json.dumps(record))
        run = dict(id=12, run_attempt=2, head_sha="sha")
        self.assertEqual(history.record(archive.getvalue(), run), record)
        for key in run:
            with self.assertRaises(ValueError):
                history.record(archive.getvalue(), dict(run, **{key: "changed"}))

    def test_independent_schedule(self):
        root = Path(__file__).resolve().parents[2]
        job = yaml.safe_load((root / ".github/workflows/xa-llm-streaming-performance.yml").read_text())
        triggers = job.get("on", job.get(True))
        self.assertEqual(set(triggers), {"schedule", "workflow_dispatch"})
        self.assertEqual(triggers["schedule"][0]["cron"], "23 21 * * *")
        self.assertIn("XA_LLM_STREAMING_PERFORMANCE_ENABLED", job["jobs"]["challenge"]["if"])
        self.assertIn("refs/heads/main", job["jobs"]["challenge"]["if"])
        self.assertFalse(job["concurrency"]["cancel-in-progress"])
        self.assertEqual(job["permissions"], {"contents": "read", "actions": "read"})
        workflow = job["jobs"]["challenge"]
        self.assertEqual(workflow["timeout-minutes"], 120)
        self.assertEqual(workflow["runs-on"], "ubuntu-24.04")
        self.assertNotIn("matrix", workflow.get("strategy", {}))
        measure, stage, upload, gate = workflow["steps"][-4:]
        self.assertEqual(measure["timeout-minutes"], 90)
        self.assertIn("--suite delivery", measure["run"])
        self.assertIn("run_capacity.py stage", stage["run"])
        self.assertIn("upload-artifact", upload["uses"])
        self.assertEqual(upload["with"]["if-no-files-found"], "error")
        self.assertIn("run_capacity.py gate build/streaming-public", gate["run"])
        for step in (stage, upload, gate):
            self.assertEqual(step["if"], "always()")
            self.assertFalse(step.get("continue-on-error", False))


    def test_early_monitor_close(self):
        summary = {}
        witness = RedisWitness(None, {}, summary)
        witness.monitor = object()
        witness.thread = SimpleNamespace(is_alive=lambda: False)
        witness.commands["HSET"] = 2
        witness.positive.set()
        witness.stopped.set()
        with patch.object(witness, "_close") as close:
            witness.finish()
            witness.__exit__(None, None, None)
            close.assert_called_once()
        self.assertTrue(summary["positiveControl"] and summary["complete"])
