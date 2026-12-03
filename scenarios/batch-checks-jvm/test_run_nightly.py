"""Unit tests for the Batch Checks 1k-Worker Nightly scenario runner contracts."""
from __future__ import annotations

import hashlib
import importlib.util
import json
from pathlib import Path
import unittest

SCENARIO = Path(__file__).resolve().parent


def load_module():
    spec = importlib.util.spec_from_file_location("batch_checks_run_nightly", SCENARIO / "run_nightly.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class RunNightlyContractTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.nightly = load_module()

    def test_default_arguments_target_1k_workers_and_binding_window(self):
        args = self.nightly.parse_args([])
        self.nightly.validate_args(args)
        self.assertEqual(1000, args.workers_per_group)
        self.assertEqual(30000, args.window_millis)
        self.assertEqual(4, args.window_max_count)
        self.assertEqual(12000, args.registration_count)
        self.assertEqual(10000, args.demo_seed_count)
        self.assertEqual(6000, args.perturbation_count)
        self.assertEqual(100, args.perturbation_stop_workers)

    def test_validate_args_rejects_invalid_bounds(self):
        for bad_argv in (
            ["--port", "0"],
            ["--port", "65532"],
            ["--workers-per-group", "1"],
            ["--window-millis", "500"],
            ["--window-max-count", "0"],
            ["--perturbation-stop-workers", "1000", "--workers-per-group", "1000"],
            ["--perturbation-stop-workers", "-1"],
            ["--phase-timeout", "10"],
        ):
            with self.subTest(bad_argv=bad_argv):
                args = self.nightly.parse_args(bad_argv)
                with self.assertRaises(ValueError):
                    self.nightly.validate_args(args)

    def test_seed_generators_preserve_uniqueness_and_exact_count(self):
        phones = self.nightly.phone_seeds(13800000000, 250)
        self.assertEqual(250, len(phones))
        self.assertEqual(250, len(set(phones)))
        self.assertTrue(all(p.startswith("+86") for p in phones))

        carriers = self.nightly.carrier_seeds(350)
        self.assertEqual(350, len(carriers))
        self.assertEqual(350, len(set(carriers)))

        texts = self.nightly.md5_seeds(120)
        self.assertEqual(120, len(texts))
        self.assertEqual(120, len(set(texts)))
        self.assertIn("中文", texts)

    def test_simulation_oracle_matches_known_fixed_vector(self):
        # Fixed vector documented in scenarios/batch-checks-jvm/README.md:
        # worker-a / fixed-salt / +8613800000001 -> bucket 258, delay [2000, 5000] -> 3920ms
        self.assertEqual(258, self.nightly.hash_value("outcome", "worker-a", "fixed-salt", "+8613800000001") % 1000)
        ranges = {"registered": [0, 500], "unregistered": [500, 900], "failed": [900, 1000]}
        self.nightly.verify_simulation_row(
            worker_id="worker-a",
            salt="fixed-salt",
            seed="+8613800000001",
            ranges=ranges,
            delay_ms=[2000, 5000],
            matched=True,
            registered=True,
            simulated_delay_millis=3920,
        )
        with self.assertRaises(AssertionError):
            self.nightly.verify_simulation_row(
                worker_id="worker-a",
                salt="fixed-salt",
                seed="+8613800000001",
                ranges=ranges,
                delay_ms=[2000, 5000],
                matched=False,
                registered=False,
                simulated_delay_millis=3920,
            )

    def test_nightly_server_overrides_injects_window_and_seed_without_mutating_repo_file(self):
        app_a = {"ranges": {"registered": [0, 500], "unregistered": [500, 900], "failed": [900, 1000]}, "delayMs": [10, 50]}
        app_b = {"ranges": {"registered": [0, 500], "unregistered": [500, 1000], "failed": [1000, 1000]}, "delayMs": [10, 50]}
        with self.nightly.nightly_server_overrides(
            window_millis=15000,
            window_max_count=4,
            app_a_parameters=app_a,
            app_b_parameters=app_b,
        ) as overrides:
            self.assertEqual(15000, overrides["xa.mass.worker-assembly.target-pools.pools.batch-check-target.fixed-window.window-millis"])
            self.assertEqual(4, overrides["xa.mass.worker-assembly.target-pools.pools.batch-check-target.fixed-window.max-count"])
            self.assertEqual(15000, overrides["xa.mass.worker-assembly.feedback-projections.groups.app-a-sim.assignment-windows[0].window-millis"])
            self.assertNotIn("xa.mass.worker-assembly.feedback-projections.groups.app-a-sim.assignment-windows[0].max-count", overrides)
            seed_uri = overrides["xa.mass.scenarios.batch-checks.configuration.seed"]
            self.assertTrue(seed_uri.startswith("file:///"))
            # Resolve file URI back to local path and confirm overrides landed.
            from urllib.parse import urlparse
            from urllib.request import url2pathname
            seed_data = json.loads(Path(url2pathname(urlparse(seed_uri).path)).read_text(encoding="utf-8"))
            self.assertEqual(app_a, seed_data["checks"]["app-a-registration"]["parameters"])
            self.assertEqual(app_b, seed_data["checks"]["app-b-registration"]["parameters"])

    def test_stop_workers_chunks_at_host_limit_100(self):
        calls = []

        def fake_http(base, path, body, timeout=30):
            calls.append((path, len(body)))
            return {"acceptedCount": len(body)}

        targets = [{"workerGroupId": "app-a-sim", "labWorkerKey": f"w-{i}"} for i in range(250)]
        accepted = self.nightly.stop_workers_in_batches(fake_http, "http://127.0.0.1:18664", targets)
        self.assertEqual(250, accepted)
        self.assertEqual([("/lab/v1/workers:stop", 100), ("/lab/v1/workers:stop", 100), ("/lab/v1/workers:stop", 50)], calls)

    def test_markdown_summary_renders_clean_table_without_raw_seeds(self):
        report = {
            "passed": True,
            "workersPerGroup": 1000,
            "totalWorkers": 3000,
            "windowMillis": 15000,
            "windowMaxCount": 4,
            "elapsedSeconds": 120.5,
            "phases": {
                "readiness": {"readySeconds": 12.3, "groupCounts": {"app-a-sim": 1000, "app-b-sim": 1000, "demo-sim": 1000}},
                "windowSaturation": {
                    "tasks": {
                        "app-a-registration": {"succeeded": 11988, "failed": 12, "total": 12000, "executionSeconds": 48.2},
                        "app-b-registration": {"succeeded": 12000, "failed": 0, "total": 12000, "executionSeconds": 48.2},
                    },
                    "propertiesAfter": {"app-b-sim": {"maxWindowAssignmentCount": 4}},
                },
                "demoBatch": {
                    "tasks": {
                        "original-carrier": {"seeds": 10000, "items": 1000, "executionSeconds": 9.1},
                        "md5-prefix": {"seeds": 10000, "items": 1000, "executionSeconds": 9.1},
                    }
                },
                "networkPerturbation": {"stoppedWorkers": 100, "succeeded": 5994, "failed": 6, "total": 6000, "executionSeconds": 25.0, "reconnectedWorkers": 100},
            },
            "resources": {
                "serverRssPeakMiB": 512.0,
                "serverMaxFds": 3200,
                "hostRssPeakMiB": 640.0,
                "hostMaxFds": 3100,
                "redisUsedMemoryPeakMiB": 64.5,
                "redisPingMillis": {"median": 0.4, "p95": 1.2, "max": 3.5},
            },
        }
        md = self.nightly.render_markdown_summary(report)
        self.assertIn("PASS", md)
        self.assertIn("1000", md)
        self.assertIn("Fixed-Window Saturation", md)
        self.assertIn("Mid-Batch Network Perturbation", md)
        self.assertNotIn("+86138", md)


if __name__ == "__main__":
    unittest.main()
