"""Unit tests for distribution/server/verify_upgrade.py (offline, mocked HTTP)."""
from __future__ import annotations

from contextlib import closing
import importlib.util
import json
from pathlib import Path
import sqlite3
import tempfile
import unittest

DISTRIBUTION_SERVER = Path(__file__).resolve().parents[3]


def _load_module():
    spec = importlib.util.spec_from_file_location("verify_upgrade", DISTRIBUTION_SERVER / "verify_upgrade.py")
    module = importlib.util.module_from_spec(spec)
    assert spec and spec.loader
    spec.loader.exec_module(module)
    return module


mod = _load_module()


class VerifyUpgradeTest(unittest.TestCase):
    def _fake_requester(self, *, pool_status: int = 200, hot_count: int = 1000):
        def requester(url: str, *, method: str = "GET", headers: dict | None = None, body=None, timeout=10):
            auth = (headers or {}).get("Authorization", "")
            if url.endswith("/actuator/health/readiness"):
                return 200, json.dumps({"status": "UP"})
            if url.endswith("/actuator/prometheus"):
                if url.startswith("http://127.0.0.1"):
                    return 200, "xa_mass_pacer_rounds_total 42\n"
                return 404, "not found"
            if any(url.endswith(p) for p in ("/runtime/workers", "/runtime/tasks", "/storage/tasks", "/batch-checks")):
                return 200, "<html>ok</html>"
            if url.endswith("/api/v1/worker-groups"):
                return (200, "{}") if auth else (401, "unauthorized")
            if url.endswith("/api/v1/tasks/probe/rpc:prepare"):
                return 404, "not found"
            if url.endswith("/api/v1/runtime-view/worker-pools/summary"):
                if not auth:
                    return 401, "unauthorized"
                if auth == "Bearer op-key":
                    return 403, "forbidden"
                return pool_status, json.dumps(
                    {"processLocal": True, "budget": {"resident": 0}, "pools": [{"poolName": "any"}]}
                )
            if "/api/v1/worker-groups?limit=100" in url:
                return 200, json.dumps(
                    {
                        "groups": [
                            {"workerGroupId": "persistent-workers", "workerCounts": {"activeHot": hot_count}},
                            {"workerGroupId": "staging-java-workers", "workerCounts": {"activeHot": 200}},
                        ]
                    }
                )
            raise AssertionError(f"Unexpected URL: {url}")

        return requester

    def test_verify_upgrade_passes_when_all_contracts_hold(self):
        with tempfile.TemporaryDirectory() as tmp:
            db = Path(tmp) / "control-plane.sqlite"
            with closing(sqlite3.connect(db)) as conn:
                conn.execute("CREATE TABLE x (id INT)")
                conn.commit()
            report = mod.verify_upgrade(
                public_base_url="https://staging.xamass.net",
                loopback_base_url="http://127.0.0.1:18182",
                admin_key="admin-key",
                operator_key="op-key",
                sqlite_paths=[db],
                expected_groups={"persistent-workers": 1000, "staging-java-workers": 200},
                check_nginx=False,
                requester=self._fake_requester(),
            )
            self.assertTrue(report["passed"], report)
            self.assertEqual([], report["failures"])
            self.assertEqual(200, report["public"]["adminWorkerPoolsSummary"]["status"])
            self.assertEqual(403, report["public"]["operatorWorkerPoolsSummary"])
            self.assertEqual("ok", report["sqlite"]["control-plane.sqlite"]["quickCheck"])

    def test_two_sites_and_private_llm_reads(self):
        console = '<title>XA Mass · Worker Runtime</title><script src="/static/js/main-a.js"></script>'
        llm = '<title>XA LLM</title><script type="module" src="/static/js/llm-b.js"></script>'
        configuration = "/llm/configuration?include=supply"
        replies = {"/me": {"userId": "private-user"}, "/llm/catalog": {"enabled": True, "models": []},
                   "/llm/supply/hosts": {"enabled": False, "managers": []},
                   "/llm/v1/models": {"data": []}, "/llm/usage": {"enabled": True, "scope": "me"}}
        def get(url, *, headers=None, response_headers=None):
            if url.startswith("/api/v1"):
                if not headers:
                    return 401, ""
                if (fault != "cache" and not (fault == "supply-cache" and url.endswith(configuration))
                        and not (fault == "management-cache" and url.endswith("/supply/hosts"))):
                    response_headers["cache-control"] = "no-store"
                if url.endswith("usage") and fault == "usage":
                    return 404, ""
                return 200, json.dumps(replies[url[7:]])
            if url.startswith("/static/"):
                return 200, "app" if fault != "asset" else llm
            if url == "/llm/undeclared" or fault == url:
                return 404, ""
            return 200, console if url == "/" or fault == "shared" else llm

        for fault in ("shared", "/llm/usage", "/llm/keys", "/llm/providers?tab=instances", "/llm/scheduling", "/llm/configuration",
                      "/llm/providers?tab=hosts", "/llm/scheduling?tab=traces", "management-cache",
                      "asset", "usage", "cache", "supply-cache", "missing", "oversize", "too-small", "remote", None):
            with self.subTest(fault=fault):
                config = {"maxRequestBytes": 4194304, "maxInflightInputBytes": 33554432,
                          "builtInSupply": {"deployment": "built-in", "hostKey": "private-host"}}
                if fault == "missing":
                    del config["builtInSupply"]
                if fault == "oversize":
                    config["maxRequestBytes"] = 33554433
                    config["maxInflightInputBytes"] = 67108864
                if fault == "too-small":
                    config["maxInflightInputBytes"] = 262144
                if fault == "remote":
                    config["builtInSupply"]["deployment"] = "remote"
                replies[configuration] = config
                failures = []
                report = mod.verify_llm("", "private-key", get, failures)
                self.assertEqual(report["passed"], fault is None)
                self.assertNotIn("private-", json.dumps([report, failures]))
        self.assertTrue(report["builtInSupplyPresent"])
        for invalid in ({"enabled": True, "managers": []}, {"enabled": False, "managers": ["private-host"]}, {}):
            replies["/llm/supply/hosts"] = invalid
            failures = []
            rejected = mod.verify_llm("", "private-key", get, failures)
            self.assertFalse(rejected["passed"])
            self.assertNotIn("private-", json.dumps([rejected, failures]))
        replies["/llm/supply/hosts"] = {"enabled": False, "managers": []}
        config["builtInSupply"] = None
        report = mod.verify_llm("", "private-key", get, [])
        self.assertTrue(report["passed"])
        self.assertFalse(report["builtInSupplyPresent"])
        self.assertEqual((report["maxRequestBytes"], report["maxInflightInputBytes"]), (4194304, 33554432))
        for mode in (False, True, "false", None):
            with self.subTest(consumptionEnabled=mode):
                replies["/llm/catalog"]["consumptionEnabled"] = mode
                failures = []
                report = mod.verify_llm("", "private-key", get, failures)
                self.assertEqual(report["passed"], mode is False)
                self.assertNotIn("private-", json.dumps([report, failures]))

    def test_verify_upgrade_fails_when_pool_route_404_or_fleet_degraded(self):
        report = mod.verify_upgrade(
            public_base_url="https://staging.xamass.net",
            loopback_base_url="http://127.0.0.1:18182",
            admin_key="admin-key",
            operator_key="op-key",
            sqlite_paths=[],
            expected_groups={"persistent-workers": 1000},
            check_nginx=False,
            requester=self._fake_requester(pool_status=404, hot_count=950),
        )
        self.assertFalse(report["passed"])
        self.assertTrue(any("worker-pools/summary" in msg for msg in report["failures"]))
        self.assertTrue(any("persistent-workers" in msg for msg in report["failures"]))


if __name__ == "__main__":
    unittest.main()
