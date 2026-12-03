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
REPO_ROOT = DISTRIBUTION_SERVER.parents[1]


def load_canary():
    spec = importlib.util.spec_from_file_location("staging_canary", DISTRIBUTION_SERVER / "staging_canary.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class FakeStagingClient:
    """Simulates operator-only Server endpoints; rejects any admin-only endpoint."""

    def __init__(
        self,
        *,
        user_id="canary",
        role="operator",
        persistent_hot=1000,
        staging_java_hot=200,
        initial_balance=5000,
        tamper_rpc=False,
    ):
        self.user_id = user_id
        self.role = role
        self.persistent_hot = persistent_hot
        self.staging_java_hot = staging_java_hot
        self.balance = initial_balance
        self.tamper_rpc = tamper_rpc
        self.seeds: list[str] = []
        self.approved = False
        self.observe_batch_sizes: list[int] = []

    def request_json(self, method, path, body=None, *, timeout=30):
        if method == "GET" and path == "/api/v1/me":
            return {
                "userId": self.user_id,
                "displayName": "Staging Hourly Canary",
                "role": {
                    "id": self.role,
                    "label": "Operator" if self.role == "operator" else "Admin",
                    "permissions": ["credits.view"],
                    "taskScope": "own" if self.role == "operator" else "all",
                    "projectScope": "assigned" if self.role == "operator" else "all",
                    "home": "/batch-checks",
                },
                "projectIds": ["default", "batch-checks"],
            }
        if method == "POST" and path.startswith("/api/v1/runtime-view/worker-groups/") and path.endswith("/workers:preview"):
            assert isinstance(body, int) and 1 <= body <= 1000
            group_id = path.split("/")[5]
            total = 1000 if group_id == "persistent-workers" else 200
            workers = [{"workerId": f"{group_id}-w-{i:04d}"} for i in range(min(total, body))]
            return {
                "workerGroupId": group_id,
                "sampleLimit": body,
                "sampledCount": len(workers),
                "returnedCount": len(workers),
                "unreadableCount": 0,
                "workers": workers,
            }
        if method == "POST" and path.startswith("/api/v1/runtime-view/worker-groups/") and path.endswith("/workers:scheduling-observe"):
            assert isinstance(body, list) and 1 <= len(body) <= 100
            self.observe_batch_sizes.append(len(body))
            group_id = path.split("/")[5]
            hot_limit = self.persistent_hot if group_id == "persistent-workers" else self.staging_java_hot
            states = {}
            for worker_id in body:
                idx = int(worker_id.rsplit("-", 1)[1])
                if idx < hot_limit:
                    states[worker_id] = "hot-score-overdue" if idx % 10 == 0 else "held-hot"
                else:
                    states[worker_id] = "recovery"
            return {"workerGroupId": group_id, "statesByWorkerId": states}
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
        if method == "POST" and path == "/api/v1/batch-checks/tasks":
            return {"taskId": "task-canary-1"}
        if method == "GET" and path == "/api/v1/projects/batch-checks/tasks/task-canary-1":
            return {
                "scoreBand": "terminal" if self.approved else "pre_review",
                "task": {"metadata": {"userId": self.user_id}},
            }
        if method == "GET" and path == "/api/v1/batch-checks/tasks/task-canary-1/credits":
            return {"seedCount": len(self.seeds), "itemCount": len(self.seeds), "unitPrice": 1, "amount": len(self.seeds)}
        if method == "GET" and path == f"/api/v1/users/{self.user_id}/credits":
            return {"balance": self.balance}
        if method == "POST" and path == "/api/v1/tasks/task-canary-1/approve":
            self.approved = True
            self.balance -= body["credits"]["expectedAmount"]
            return {"status": "applied"}
        if method == "POST" and path == "/api/v1/projects/batch-checks/tasks:stats":
            return {
                "task-canary-1": {
                    "total": len(self.seeds),
                    "countsByTag": {"1": 0, "5": 0, "6": len(self.seeds), "7": 0, "8": 0, "9": 0},
                }
            }
        raise AssertionError(f"Unexpected or forbidden (non-operator) request: {method} {path}")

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
        args = self.canary.parse_args(["--rpc-task-id", "rpc-canary-1"])
        self.canary.validate_args(args)
        self.assertEqual("operator", args.require_role)
        self.assertEqual("rpc-canary-1", args.rpc_task_id)
        self.assertEqual(1000, args.batch_checks_seeds)
        self.assertEqual(100, args.rpc_items)
        self.assertEqual(3, args.rpc_rounds)
        self.assertEqual(950, args.min_persistent_hot)
        self.assertEqual(190, args.min_staging_java_hot)

        with self.assertRaises(ValueError):
            self.canary.load_access_key("MISSING_KEY", {})
        self.assertEqual("secret-val", self.canary.load_access_key("K", {"K": "  secret-val  "}))

        for bad in (
            ["--runtime-url", "ftp://staging.xamass.net", "--rpc-task-id", "rpc-1"],
            ["--rpc-task-id", ""],
            ["--rpc-task-id", "rpc-1", "--batch-checks-seeds", "0"],
            ["--rpc-task-id", "rpc-1", "--rpc-items", "101"],
            ["--rpc-task-id", "rpc-1", "--rpc-rounds", "0"],
            ["--rpc-task-id", "rpc-1", "--min-persistent-hot", "-1"],
            ["--rpc-task-id", "rpc-1", "--timeout-seconds", "5"],
        ):
            with self.subTest(bad=bad):
                with self.assertRaises(ValueError):
                    self.canary.validate_args(self.canary.parse_args(bad))

    def test_execute_canary_succeeds_with_operator_only_endpoints_and_writes_safe_summary(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            args = self.canary.parse_args([
                "--runtime-url", "https://staging.xamass.net",
                "--rpc-task-id", "rpc-canary-1",
                "--batch-checks-seeds", "40",
                "--rpc-items", "5",
                "--rpc-rounds", "2",
                "--output", str(out),
            ])
            client = FakeStagingClient(initial_balance=500)
            report = self.canary.execute_canary(
                args,
                client=client,
                sleep_fn=lambda _: None,
                now_utc_fn=lambda: datetime(2026, 12, 1, 10, 15, tzinfo=timezone.utc),
            )
            self.assertTrue(report["passed"])
            self.assertEqual("canary", report["caller"]["userId"])
            self.assertEqual("operator", report["caller"]["role"])
            self.assertEqual(460, client.balance)
            self.assertEqual(460, report["checks"]["batchChecks"]["creditsRemaining"])
            self.assertEqual(10, report["checks"]["rpc"]["verified"])
            self.assertEqual(2, report["checks"]["rpc"]["rounds"])
            self.assertEqual(40, report["checks"]["batchChecks"]["succeeded"])
            # 1000 persistent + 200 staging-java observed in 100-worker chunks = 12 batches
            self.assertEqual([100] * 12, client.observe_batch_sizes)
            md = (out / "summary.md").read_text(encoding="utf-8")
            self.assertIn("**PASS**", md)
            self.assertIn("`canary` (`operator`)", md)
            self.assertIn("1000/1000 activeHot", md)
            self.assertIn("200/200 activeHot", md)
            self.assertIn("10/10", md)
            self.assertIn("40/40", md)
            self.assertIn("credits remaining=`460`", md)

    def test_rejects_admin_key_under_default_operator_guard(self):
        args = self.canary.parse_args(["--rpc-task-id", "rpc-canary-1"])
        client = FakeStagingClient(user_id="1000", role="admin")
        with self.assertRaisesRegex(AssertionError, "Expected caller role 'operator', got 'admin'"):
            self.canary.execute_canary(args, client=client, sleep_fn=lambda _: None)

    def test_fails_fast_when_operator_credits_insufficient_without_self_funding(self):
        args = self.canary.parse_args([
            "--rpc-task-id", "rpc-canary-1",
            "--batch-checks-seeds", "50",
            "--rpc-items", "2",
            "--rpc-rounds", "1",
        ])
        client = FakeStagingClient(initial_balance=10)
        with self.assertRaisesRegex(AssertionError, "Insufficient credits for operator 'canary': balance=10 < required=50"):
            self.canary.execute_canary(args, client=client, sleep_fn=lambda _: None)

    def test_execute_canary_fails_when_standing_fleet_below_threshold(self):
        args = self.canary.parse_args(["--rpc-task-id", "rpc-canary-1", "--min-staging-java-hot", "190"])
        client = FakeStagingClient(staging_java_hot=120)
        with self.assertRaisesRegex(AssertionError, "staging-java-workers activeHot 120 < 190"):
            self.canary.execute_canary(args, client=client, sleep_fn=lambda _: None)

    def test_execute_canary_rejects_tampered_rpc_digest(self):
        args = self.canary.parse_args(["--rpc-task-id", "rpc-canary-1", "--rpc-items", "3"])
        client = FakeStagingClient(tamper_rpc=True)
        with self.assertRaisesRegex(AssertionError, "RPC MD5 digest mismatch"):
            self.canary.execute_canary(args, client=client, sleep_fn=lambda _: None)

    def test_workflow_enforces_operator_role_and_env_rpc_task_id(self):
        workflow = (REPO_ROOT / ".github/workflows/staging-hourly-canary.yml").read_text(encoding="utf-8")
        self.assertIn("STAGING_CANARY_RPC_TASK_ID: ${{ vars.STAGING_CANARY_RPC_TASK_ID }}", workflow)
        self.assertIn("--require-role operator", workflow)
        self.assertNotIn("preview-accept4-rpc-persistent-workers", workflow)


if __name__ == "__main__":
    unittest.main()
