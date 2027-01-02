"""Unit tests for distribution/server/verify_upgrade.py (offline, mocked HTTP)."""
from __future__ import annotations

import importlib.util
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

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
        def requester(url: str, *, method: str = "GET", headers: dict | None = None, body=None, timeout=10, response_headers=None):
            auth = (headers or {}).get("Authorization", "")
            if url.endswith("/actuator/health/readiness"):
                return 200, json.dumps({"status": "UP"})
            if url.endswith("/actuator/prometheus"):
                if url.startswith("http://127.0.0.1"):
                    return 200, "xa_mass_pacer_rounds_total 42\n"
                return 404, "not found"
            if any(url.endswith(p) for p in ("/runtime/workers", "/runtime/tasks", "/storage/tasks", "/batch-checks")):
                self.assertEqual(headers, {"If-Modified-Since": "Fri, 01 Feb 1980 00:00:00 GMT"})
                response_headers["cache-control"] = "no-store"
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

    @patch.object(mod.xa_mass_db,"check",lambda: {"ready":True, "running":True})
    def test_verify_upgrade_passes_when_all_contracts_hold(self):
        with tempfile.TemporaryDirectory() as tmp:
            report = mod.verify_upgrade(
                public_base_url="https://staging.xamass.net",
                loopback_base_url="http://127.0.0.1:18182",
                admin_key="admin-key",
                operator_key="op-key",

                expected_groups={"persistent-workers": 1000, "staging-java-workers": 200},
                check_nginx=False,
                requester=self._fake_requester(),
            )
            self.assertTrue(report["passed"], report)
            self.assertEqual([], report["failures"])
            self.assertEqual(200, report["public"]["adminWorkerPoolsSummary"]["status"])
            self.assertEqual(403, report["public"]["operatorWorkerPoolsSummary"])
            self.assertTrue(report["postgresql"]["running"])

    def test_two_sites_and_private_llm_reads(self):
        console = '<title>XA Mass · Worker Runtime</title><script src="/static/js/main-a.js"></script>'
        llm = '<title>XA LLM</title><script src="/static/js/llm-b.js"></script>'
        configuration = "/llm/configuration?include=supply"
        catalog = dict(enabled=True, consumptionEnabled=True, requireQualifiedChannels=True, models=["a"])
        target = dict(hostKey="private-host", providerUserId="private-supplier")
        channel = "private-channel"
        route = dict(scope="selected", models=["a"])
        team = dict(id="private-team", enabled=True, channels={channel: route})
        manager = dict(enabled=True, managers=[dict(**target, workerId="private-worker")], truncated=False)
        approval = dict(**target, apiProvider="local", definitionId=channel, review=dict(definitionId=channel, fingerprint="v1:"+"a"*64))
        config = {"maxRequestBytes": 4194304, "maxInflightInputBytes": 33554432,
                  "builtInSupply": {"deployment": "built-in", "hostKey": "private-host"}}
        member = dict(userId="private-user", role="member", effectivePermissions=["chat.use"], projectIds=["chat"], hasAccessKey=False, enabled=True)
        supplier = dict(userId=target["providerUserId"], workerProvider=True, workerGroupIds=["chat-workers", "llm-host-managers"], hasAccessKey=False, enabled=True)
        policy = dict(groups=[team], members=[dict(id=member["userId"], groupId=team["id"])])
        definitions = dict(schemaVersion=3, actualModels={"a": dict(modelProvider="maker")},
                           apiProviders={channel: dict(protocols={"anthropic_messages":dict(modelMapping={"a": "private/upstream"})})})
        replies = {"/me": dict(userId="private-admin", role=dict(id="admin",permissions=["platform.manage"])),
                   "/roles": [dict(id="member",permissions=["chat.use"]),dict(id="admin",permissions=["projects.manage","chat.use"])], "/users": [member, supplier],
                   "/llm/catalog": catalog, "/llm/supply/hosts": manager, configuration: config,
                   "/llm/supply": dict(available=True, requireQualifiedChannels=True, providers={"one": {}}),
                   "/llm/supply/definitions": definitions, "/llm/supply/approvals": dict(approvals=[approval]),
                   "/llm/keys": [], "/llm/consumption": dict(enabled=False, channels={}, defaults={}),
                   "/llm/consumption/groups": policy, "/llm/usage": dict(enabled=True, scope="me")}
        calls = ["private-native", "private-playground"]
        for entry, mid in zip(("native", "playground"), calls):
            row = dict(userId=member["userId"], messageId=mid, entrypoint=entry, model="a", modelProvider="maker",
                       upstreamRequestModel="private/upstream", upstreamModel="private-response",
                       appliedDefinitionRevision=1, consumptionKeyId="private-personal", requestedApiProvider=channel, actualApiProvider=channel,
                       provider="private-account", workerId="private-worker", gatewayStatus=200, upstreamStatus=200,
                       startedAt=1735689600000, finishedAt=1735689600050, submitted=True, receiptVerified=True,
                       terminalWritten=True, writeFailed=False, streaming=entry=="playground",
                       nativeStop=entry=="playground", outcome="completed")
            replies["/llm/usage?scope=global&messageId=" + mid] = dict(
                enabled=True, scope="global", snapshotAt=1735689600060, recent=[row])

        def get(url, *, headers=None, response_headers=None):
            if url.startswith("/api/v1"):
                if not headers:
                    return 401, ""
                self.assertEqual(headers["Authorization"], "Bearer private-login")
                if url.endswith("/v1/models"):
                    return (200 if fault=="platform-discovery" else 403), ""
                if fault == url[7:]:
                    return 404, ""
                if fault != "cached:" + url[7:]:
                    response_headers["cache-control"] = "no-store"
                return 200, json.dumps(replies[url[7:]])
            if url.startswith("/static/"):
                return 200, "<html>" if fault == "asset" else "application"
            if url == "/llm/undeclared" or url == fault:
                return 404, ""
            self.assertEqual(headers, {"If-Modified-Since": "Fri, 01 Feb 1980 00:00:00 GMT"})
            if fault == "stale:" + url:
                return 304, ""
            if fault != "cacheable-page:" + url:
                response_headers["cache-control"] = "no-store"
            return 200, console if url == "/" or fault == "shared" else llm

        required = ["managed-supply", "remote-supply", "remote-management"]

        def check(passed=False, ids=calls, features=required, persistent=False):
            failures = []
            report = mod.verify_llm("", "private-login", get, failures, calls=ids, llm_checks=features,
                                    activated_at="2025-01-01T00:00:00Z", persistent=persistent)
            self.assertNotIn("private", json.dumps([report, failures]))
            self.assertEqual(report["passed"], passed, failures)
            self.assertEqual(not failures, passed)
            return report

        for fault in ("shared", "asset", "stale:/llm/keys", "cacheable-page:/", "platform-discovery", "/llm/usage", "/llm/keys",
                      "/llm/providers?tab=model-groups", "/llm/providers?tab=consumer-grants",
                      "/llm/providers?tab=remote-approvals", "/llm/providers?tab=instances",
                      "/llm/providers?tab=hosts", "/llm/configuration", "/llm/scheduling?tab=traces",
                      "/llm/consumption/groups", "/llm/supply/approvals", "/llm/supply",
                      "cached:/me", "cached:/users", "cached:/roles", "cached:/llm/supply/hosts",
                      "cached:/llm/usage", "cached:" + configuration):
            with self.subTest(fault=fault):
                check()
        fault = None
        report = check(True)
        self.assertEqual(report["verifiedCalls"], ["native", "playground"])
        self.assertEqual(report["registeredManagers"], 1)
        self.assertTrue(report["reviewedSupply"])
        # In-memory evidence alone cannot satisfy the deployment command.
        for i,mid in enumerate(calls):
            call, = replies["/llm/usage?scope=global&messageId="+mid]["recent"]
            call["tokens"] = dict(input=31,output=47)
            stored = dict(callId=f"11111111-2222-4333-8444-00000000000{i}",call=call.copy(),
                          pricing="estimated",valuePoints="0.0001")
            history = replies["/llm/usage/history?scope=global&messageId="+mid] = dict(rows=[stored])
        self.assertEqual(len(check(True,persistent=True)["callIds"]),2)
        with patch.dict(history,rows=[]):
            check(persistent=True)
        with patch.dict(stored["call"],workerId="other"):
            check(persistent=True)
        with patch.dict(stored,pricing="unpriced"):
            check(persistent=True)
        with patch.dict(stored,callId="invalid"):
            check(persistent=True)
        # Only a separately deployed Manager is registered. No per-Host ACL or join.
        with patch.dict(manager["managers"][0], dict(hostKey="another", providerUserId="other")):
            check(True)
        with patch.dict(supplier, dict(workerGroupIds=[], workerProvider=False)):
            check(True)
        with patch.dict(manager, dict(enabled=False, managers=[])):
            remote = check(True, features=["remote-supply"])
            self.assertNotIn("/llm/supply", remote["reads"])
            self.assertNotIn("/llm/supply/hosts", remote["reads"])
            self.assertNotIn("registeredManagers", remote)
            self.assertTrue(remote["reviewedSupply"])
            check(features=required)
        with patch.dict(approval, dict(review=None)):
            local = check(True, features=["managed-supply"])
            self.assertNotIn("/llm/supply/approvals", local["reads"])
            self.assertNotIn("/llm/supply/hosts", local["reads"])
            self.assertIn("/llm/supply", local["reads"])
            check(features=["built-in-file"])
        with patch.dict(config, dict(builtInSupply=None)):
            check(features=["built-in-file"])
            check(True, features=["remote-supply"])
        for features in (None, [], ["unknown"], ["remote-management"]):
            check(features=features)
        self.assertEqual(report["maxRequestBytes"], 4194304)
        self.assertTrue(report["builtInSupplyPresent"])
        for ids in (None, calls[::-1], [calls[0]]*2, ["invalid?x", calls[1]]):
            check(ids=ids)
        for obj, change in (
                (catalog, dict(consumptionEnabled=False)), (catalog, dict(consumptionEnabled="true")),
                (catalog, dict(requireQualifiedChannels=False)), (config, dict(maxRequestBytes=33554433)),
                (config, dict(maxInflightInputBytes=100)), (config, dict(builtInSupply=dict(deployment="remote"))),
                (manager, dict(enabled=False)), (manager, dict(truncated=True)), (manager, dict(managers=[])),
                (approval, dict(review=None)), (approval, dict(providerUserId="another")),
                (team, dict(enabled=False)), (route, dict(models=["b"])), (team, dict(channels={"other": route})), (route, dict(scope="unknown")),
                (member, dict(role="admin")), (member, dict(effectivePermissions=[])),
                (member, dict(effectivePermissions=["chat.use", "runtime.view"])),
                (member, dict(effectivePermissions=["chat.use", "batch-checks.configuration"])),
                (member, dict(effectivePermissions=["chat.use", "batch-checks.diagnostics"])),
                (policy, dict(members=[])), (row, dict(receiptVerified=False)),
                (row, dict(terminalWritten=False)), (row, dict(writeFailed=True)), (row, dict(startedAt=0)),
                (row, dict(nativeStop=False)), (row, dict(actualApiProvider="other")),
                (row, dict(upstreamRequestModel="other")), (row, dict(consumptionKeyId="other")),
                (row, dict(appliedDefinitionRevision=0)), (row, dict(gatewayStatus=504)), (row, dict(outcome="timeout"))):
            with self.subTest(change=change), patch.dict(obj, change):
                check()
        del catalog["consumptionEnabled"]
        check()

    @patch.object(mod.xa_mass_db,"check",lambda: {"ready":True, "running":True})
    def test_verify_upgrade_fails_when_pool_route_404_or_fleet_degraded(self):
        report = mod.verify_upgrade(
            public_base_url="https://staging.xamass.net",
            loopback_base_url="http://127.0.0.1:18182",
            admin_key="admin-key",
            operator_key="op-key",

            expected_groups={"persistent-workers": 1000},
            check_nginx=False,
            requester=self._fake_requester(pool_status=404, hot_count=950),
        )
        self.assertFalse(report["passed"])
        self.assertTrue(any("worker-pools/summary" in msg for msg in report["failures"]))
        self.assertTrue(any("persistent-workers" in msg for msg in report["failures"]))


if __name__ == "__main__":
    unittest.main()
