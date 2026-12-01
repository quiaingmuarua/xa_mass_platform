"""Unit tests for distribution/server/staging_canary.py (no live network)."""
from __future__ import annotations

from datetime import datetime, timezone
import hashlib
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest

DISTRIBUTION_SERVER = Path(__file__).resolve().parents[3]


def load_canary():
    spec = importlib.util.spec_from_file_location("staging_canary", DISTRIBUTION_SERVER / "staging_canary.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class FakeStagingClient:
    def __init__(self, *, persistent_hot=1000, staging_java_hot=200, initial_balance=50, tamper_rpc=False):
        self.persistent_hot = persistent_hot
        self.staging_java_hot = staging_java_hot
        self.balance = initial_balance
        self.tamper_rpc = tamper_rpc
        self.seeds: list[str] = []
        self.adjustments: list[int] = []
        self.approved = False

    def request_json(self, method, path, body=None, *, timeout=30):
        if method == "GET" and path == "/api/v1/worker-groups?limit=50":
            return {
                "groups": [
                    {
                        "workerGroupId": "persistent-workers",
                        "workerCounts": {"total": 1000, "activeHot": self.persistent_hot, "recovery": 1000 - self.persistent_hot},
                    },
                    {
                        "workerGroupId": "staging-java-workers",
                        "workerCounts": {"total": 200, "activeHot": self.staging_java_hot, "recovery": 200 - self.staging_java_hot},
                    },
                ]
            }
        if method == "POST" and path.endswith("/items:call"):
            result = {}
            for item in body["items"]:
                seed = item["payload"]["value"]
                digest = "0" * 32 if self.tamper_rpc else hashlib.md5(seed.encode("utf-8")).hexdigest()
                result[item["messageId"]] = {
                    "status": "succeeded",
                    "opaqueResultPayload": json.dumps({"input": seed, "valid": True, "md5": digest}),
                }
            return result
        if method == "POST" and path == "/api/v1/app-checks/tasks":
            return {"taskId": "task-canary-1"}
        if method == "GET" and path == "/api/v1/projects/app-checks/tasks/task-canary-1":
            return {
                "scoreBand": "terminal" if self.approved else "pre_review",
                "task": {"metadata": {"userId": "accept4"}},
            }
        if method == "GET" and path == "/api/v1/app-checks/tasks/task-canary-1/credits":
            return {"seedCount": len(self.seeds), "itemCount": len(self.seeds), "unitPrice": 1, "amount": len(self.seeds)}
        if method == "GET" and path == "/api/v1/users/accept4/credits":
            return {"balance": self.balance}
        if method == "POST" and path == "/api/v1/users/accept4/credits/adjustments":
            self.adjustments.append(body["delta"])
            self.balance += body["delta"]
            return {"status": "applied"}
        if method == "POST" and path == "/api/v1/tasks/task-canary-1/approve":
            self.approved = True
            self.balance -= body["credits"]["expectedAmount"]
            return {"status": "applied"}
        if method == "POST" and path == "/api/v1/projects/app-checks/tasks:stats":
            return {
                "task-canary-1": {
                    "total": len(self.seeds),
                    "countsByTag": {"1": 0, "5": 0, "6": len(self.seeds), "7": 0, "8": 0, "9": 0},
                }
            }
        raise AssertionError(f"Unexpected request: {method} {path}")

    def post_text_json(self, path, text, *, timeout=60):
        self.seeds = text.splitlines()
        return {"uniqueCount": len(self.seeds), "addedCount": len(self.seeds), "itemCount": len(self.seeds)}

    def export_csv(self, path, *, timeout=60):
        header = ["种子", "判定", "检查类型", "执行配置", "MD5 摘要"]
        rows = []
        for s in self.seeds:
            digest = hashlib.md5(s.encode("utf-8")).hexdigest()
            matched = digest.startswith("0")
            if "filter=matched" in path and not matched:
                continue
            if "filter=unmatched" in path and matched:
                continue
            rows.append([s, "满足" if matched else "不满足", "MD5 前缀命中（演示）", "Java MD5 prefix (demo)", digest])
        return len(rows), header, rows


class StagingCanaryTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.canary = load_canary()

    def test_validate_args_and_key_loading(self):
        args = self.canary.parse_args([])
        self.canary.validate_args(args)
        self.assertEqual(1000, args.app_checks_seeds)
        self.assertEqual(100, args.rpc_items)
        self.assertEqual(3, args.rpc_rounds)
        self.assertEqual(950, args.min_persistent_hot)
        self.assertEqual(190, args.min_staging_java_hot)

        with self.assertRaises(ValueError):
            self.canary.load_access_key("MISSING_KEY", {})
        self.assertEqual("secret-val", self.canary.load_access_key("K", {"K": "  secret-val  "}))

        for bad in (
            ["--runtime-url", "ftp://staging.xamass.net"],
            ["--app-checks-seeds", "0"],
            ["--rpc-items", "101"],
            ["--rpc-rounds", "0"],
            ["--min-persistent-hot", "-1"],
            ["--timeout-seconds", "5"],
        ):
            with self.subTest(bad=bad):
                with self.assertRaises(ValueError):
                    self.canary.validate_args(self.canary.parse_args(bad))

    def test_execute_canary_succeeds_tops_up_shortfall_and_writes_safe_summary(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            args = self.canary.parse_args([
                "--runtime-url", "https://staging.xamass.net",
                "--app-checks-seeds", "40",
                "--rpc-items", "5",
                "--rpc-rounds", "2",
                "--output", str(out),
            ])
            client = FakeStagingClient(initial_balance=10)
            report = self.canary.execute_canary(
                args,
                client=client,
                sleep_fn=lambda _: None,
                now_utc_fn=lambda: datetime(2026, 12, 1, 10, 15, tzinfo=timezone.utc),
            )
            self.assertTrue(report["passed"])
            self.assertEqual([30], client.adjustments)
            self.assertEqual(0, client.balance)
            self.assertEqual(10, report["checks"]["rpc"]["verified"])
            self.assertEqual(2, report["checks"]["rpc"]["rounds"])
            self.assertEqual(40, report["checks"]["appChecks"]["succeeded"])
            md = (out / "summary.md").read_text(encoding="utf-8")
            self.assertIn("**PASS**", md)
            self.assertIn("1000/1000 activeHot", md)
            self.assertIn("200/200 activeHot", md)
            self.assertIn("10/10", md)
            self.assertIn("40/40", md)

    def test_execute_canary_fails_when_standing_fleet_below_threshold(self):
        args = self.canary.parse_args(["--min-staging-java-hot", "190"])
        client = FakeStagingClient(staging_java_hot=120)
        with self.assertRaisesRegex(AssertionError, "staging-java-workers activeHot 120 < 190"):
            self.canary.execute_canary(args, client=client, sleep_fn=lambda _: None)

    def test_execute_canary_rejects_tampered_rpc_digest(self):
        args = self.canary.parse_args(["--rpc-items", "3"])
        client = FakeStagingClient(tamper_rpc=True)
        with self.assertRaisesRegex(AssertionError, "RPC MD5 digest mismatch"):
            self.canary.execute_canary(args, client=client, sleep_fn=lambda _: None)


if __name__ == "__main__":
    unittest.main()
