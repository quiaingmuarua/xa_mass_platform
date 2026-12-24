"""Fast cross-platform contract tests for the Operator Journey Interactive Lab."""

import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, patch

from operator_journey.client import BASE, DEFS, GROUPS, SUPPLY
from operator_journey.lab import FLASH, PRO, REASON, STAGES, seed_stage, write_lab_state
from run_operator_lab import parse_args


class LabSeederTest(unittest.TestCase):
    def _harness(self):
        state = {
            "def_rev": 0,
            "sup_rev": 0,
            "grp_rev": 0,
            "groups": [],
            "providers": {},
            "usage": {},
        }
        calls = []

        def gate_request(host, method, path, key=None, *, headers=None, body=None):
            payload = json.loads(body) if body else None
            calls.append((method, path, key, payload))

            if path == DEFS and method == "GET":
                return 200, json.dumps({"revision": state["def_rev"]}).encode(), {}
            if path.startswith(DEFS + "/") and method == "POST":
                state["def_rev"] += 1
                item_id = payload["id"]
                return (
                    201,
                    json.dumps(
                        {
                            "revision": state["def_rev"],
                            "apiProviders": {item_id: {"definitionRevision": 1}},
                        }
                    ).encode(),
                    {},
                )
            if path == SUPPLY and method == "GET":
                return 200, json.dumps({"revision": state["sup_rev"], "providers": state["providers"]}).encode(), {}
            if path == SUPPLY + "/channels/reference" and method == "POST":
                state["sup_rev"] += 1
                return 201, json.dumps({"revision": state["sup_rev"]}).encode(), {}
            if path == SUPPLY + "/instances" and method == "POST":
                state["sup_rev"] += 1
                state["providers"][payload["id"]] = {
                    "installedWorkers": 0,
                    "enabled": False,
                    "activeExecutions": 0,
                    "maxParallel": payload["maxParallel"],
                }
                return 201, json.dumps({"revision": state["sup_rev"]}).encode(), {}
            if path.startswith(SUPPLY + "/instances/") and path.endswith("/enable"):
                provider_id = path.split("/")[-2]
                state["sup_rev"] += 1
                p = state["providers"][provider_id]
                p["enabled"] = True
                p["installedWorkers"] = p["maxParallel"]
                return 200, json.dumps({"revision": state["sup_rev"]}).encode(), {}
            if path == GROUPS and method == "GET":
                return (
                    200,
                    json.dumps(
                        {
                            "revision": state["grp_rev"],
                            "definitionRevision": state["def_rev"],
                            "groups": state["groups"],
                        }
                    ).encode(),
                    {},
                )
            if path == GROUPS + "/review" and method == "POST":
                return 200, json.dumps({"confirmation": f"conf-{state['grp_rev']}"}).encode(), {}
            if path == GROUPS and method == "POST":
                state["grp_rev"] += 1
                return 200, json.dumps({"confirmation": payload["confirmation"]}).encode(), {}
            if path == "/api/v1/roles" and method == "POST":
                return 201, b"{}", {}
            if path == "/api/v1/users" and method == "POST":
                return 200, b"{}", {}
            if path == "/api/v1/users/manager/access-key" and method == "POST":
                return 200, json.dumps({"accessKey": "xak_manager_secret"}).encode(), {}
            if path == BASE + "/members" and method == "POST":
                user = payload["userId"]
                return 201, json.dumps({"accessKey": f"xak_{user}_secret"}).encode(), {}
            if path == BASE + "/consumption" and method == "GET":
                return (
                    200,
                    json.dumps(
                        {
                            "authorization": "auth-v1",
                            "channels": {
                                "subscription": {
                                    "displayName": "Subscription",
                                    "models": {FLASH: "fiction", PRO: "fiction"},
                                }
                            },
                        }
                    ).encode(),
                    {},
                )
            if path == BASE + "/keys" and method == "POST":
                return (
                    200,
                    json.dumps({"token": "xllm_alice_personal_secret", "key": {"keyId": "key-alice-1"}}).encode(),
                    {},
                )
            if path == BASE + "/v1/messages" and method == "POST":
                state["usage"]["msg-lab-1"] = [{"messageId": "msg-lab-1"}]
                return 200, json.dumps({"id": "native-1", "content": [{"text": "ok"}]}).encode(), {
                    "x-xa-message-id": "msg-lab-1"
                }
            if path.startswith(BASE + "/usage?messageId="):
                mid = path.split("=", 1)[1].split("&", 1)[0]
                return 200, json.dumps({"recent": state["usage"].get(mid, [])}).encode(), {}
            raise AssertionError(f"Unexpected request: {method} {path}")

        gate = Mock()
        gate.request.side_effect = gate_request
        gate.ca_file = Path("/tmp/ca.pem")
        api = Mock(key="xak_root_admin_secret")
        run = Mock(url="https://localhost:18443")

        def wait_for(predicate, _seconds, _desc):
            self.assertTrue(predicate(), _desc)

        run.wait_for.side_effect = wait_for
        run.workers.side_effect = lambda _group, limit=100: [
            {"workerId": f"w-{pid}-{i}", "workerProperties": {"llm.providerId": pid}}
            for pid, p in state["providers"].items()
            for i in range(p["installedWorkers"])
        ]
        run.observe.side_effect = lambda _path, ids: {w: "hot-score-overdue" for w in ids}
        witness = Mock()
        sim = Mock(url="http://127.0.0.1:19000")
        markers = {"pro-a": "sk-fake-pro-a", "pro-b": "sk-fake-pro-b", "prompt": "hello-lab"}
        return api, run, witness, gate, sim, markers, calls

    def test_empty_stage_performs_no_writes(self):
        api, run, witness, gate, sim, markers, calls = self._harness()
        seeded = seed_stage("empty", api, run, witness, gate, sim, markers)
        self.assertEqual(calls, [])
        self.assertEqual(seeded["credentials"], {"admin": "xak_root_admin_secret"})
        self.assertEqual(seeded["summary"]["stage"], "empty")

    def test_operator_stage_seeds_all_layers_via_http_only(self):
        api, run, witness, gate, sim, markers, calls = self._harness()
        seeded = seed_stage("operator", api, run, witness, gate, sim, markers)
        self.assertEqual(
            set(seeded["credentials"]),
            {"admin", "manager", "alice", "alice-personal", "guest"},
        )
        self.assertEqual(seeded["summary"]["channels"], ["subscription", "pro-route"])
        self.assertEqual(seeded["summary"]["instances"], ["pro-b", "pro-a"])
        self.assertEqual(seeded["summary"]["groups"], ["developer"])
        self.assertEqual(seeded["summary"]["sampleMessageId"], "msg-lab-1")
        paths = [p for _, p, _, _ in calls]
        self.assertIn(DEFS + "/channels", paths)
        self.assertIn(GROUPS + "/review", paths)
        self.assertIn(BASE + "/v1/messages", paths)
        defined_models = [body["id"] for m, p, _, body in calls if p == DEFS + "/models" and m == "POST"]
        self.assertEqual(defined_models, [FLASH, PRO, REASON])

    def test_manifest_keeps_secrets_out_of_json_and_flags_stale_runtime(self):
        api, run, witness, gate, sim, markers, _ = self._harness()
        seeded = seed_stage("authorization", api, run, witness, gate, sim, markers)
        with tempfile.TemporaryDirectory() as tmp:
            state_dir = Path(tmp) / "lab-state"
            with patch(
                "operator_journey.lab.detect_workspace_git_status",
                return_value=("new-head-sha", True),
            ):
                manifest_path = write_lab_state(
                    state_dir,
                    stage="authorization",
                    run=run,
                    gate=gate,
                    sim=sim,
                    proof={"runtime": {"version": "4.29.0", "gitCommit": "old-zip-sha"}},
                    seeded=seeded,
                    frontend_dist=Path(tmp) / "dist",
                )
            raw = manifest_path.read_text(encoding="utf-8")
            manifest = json.loads(raw)
            self.assertTrue(manifest["interactive"])
            self.assertFalse(manifest["proof"])
            self.assertTrue(manifest["staleRuntimeWarning"])
            self.assertTrue(manifest["openapiChangedSinceRuntime"])
            self.assertEqual(manifest["loginUrl"], "https://localhost:18443/llm/login")
            for secret in seeded["credentials"].values():
                self.assertNotIn(secret, raw)
            for name, secret in seeded["credentials"].items():
                key_path = Path(manifest["credentials"][name])
                self.assertEqual(key_path.read_text(encoding="utf-8").strip(), secret)

    def test_cli_arguments_and_stage_validation(self):
        parsed = parse_args(
            [
                "--runtime-zip",
                "/tmp/runtime.zip",
                "--state-dir",
                "/tmp/lab",
                "--frontend-dist",
                "frontend/dist",
                "--until",
                "playground",
            ]
        )
        self.assertEqual(parsed.until, "playground")
        self.assertEqual(parsed.frontend_dist, Path("frontend/dist"))
        self.assertEqual(STAGES, ("empty", "supply", "authorization", "playground", "operator"))


if __name__ == "__main__":
    unittest.main()
