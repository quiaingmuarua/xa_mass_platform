"""Offline controls for the public evaluator. Never contact staging or any upstream."""
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import uuid

import httpx2 as httpx

from evaluation_report import DEPLOYMENT, FLASH, QWEN, Ledger, aggregate, cache, digest, initial, publish, usage, utc_hour
from evaluation_stream import StreamObserver, offline_transport, validate_identity
from evaluation_tasks import ARMS, Case, CODE, SPECS, allowed, schedule
from run_evaluation import BUILTIN_BASELINE, execute, hourly_credential, public_workers, sdk


class EvaluationTest(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.path = self.root / "ledger"
        # A real fsync can cross an hour between creating the ledger and the first reservation.
        self.clock = self.enterContext(patch("evaluation_report.time"))
        self.clock.time.return_value = 7199.999
        self.ledger = Ledger(self.path, "hourly", utc_hour())

    def test_reservations_precede_submission_and_never_reopen(self):
        self.ledger.reserve(FLASH, "task", 1, 2048)
        with self.assertRaises(FileExistsError):
            Ledger(self.path, "hourly", utc_hour())
        with self.assertRaises(ValueError):
            self.ledger.reserve(FLASH, "task", 1, 2048)
        for model, cap in [(FLASH, 2049), (QWEN[0], 33), ("other", 1)]:
            with self.assertRaises(ValueError):
                self.ledger.reserve(model, "other", 1, cap)
        for i in range(7):
            self.ledger.reserve(FLASH, str(i), 1, 2048)
        for model in QWEN:
            self.ledger.reserve(model, model, 1, 32)
        for model in (FLASH, *QWEN):
            with self.assertRaises(ValueError):
                self.ledger.reserve(model, "extra", 1, 1)
        self.assertEqual(len(self.path.read_text().splitlines()), 11)

    def test_hour_boundary_refuses_reservation_without_spending_or_appending(self):
        self.assertEqual(self.ledger.hour, 1)
        self.ledger.reserve(FLASH, "task", 1, 2048)
        before = self.path.read_bytes(), self.ledger.summary()
        self.clock.time.return_value = 7200
        with self.assertRaisesRegex(ValueError, "Expired hourly slot"):
            self.ledger.reserve(FLASH, "task", 2, 2048)
        self.assertEqual((self.path.read_bytes(), self.ledger.summary()), before)

    def test_experiment_balance_and_target_sizes(self):
        matrix = list(schedule(True, 42))
        self.assertEqual(len(matrix)*2, 36)
        self.assertEqual(len({tuple(r[2] for r in matrix[i:i+3]) for i in range(0, 18, 3)}), 6)
        for arm in ARMS:
            self.assertEqual(sum(c == arm for a, b, c in matrix), 6)
        self.assertEqual(len(list(schedule(False, 42))), 4)
        for name, (_, _, original, fixed) in SPECS.items():
            self.assertTrue(allowed(fixed))
            self.assertNotEqual(fixed, original)
        for invalid in ["open('x')", "n.__class__", "n**k", "n\nreturn k", "'hi'", "n; k"]:
            self.assertFalse(allowed(invalid))

    def test_fixture_verification_rejects_partials_and_wrong_data(self):
        case = Case(CODE[0], 123, "natural", "a")
        with patch("evaluation_tasks.run_tests", return_value=[0, 0, 0]):
            case.prepare(None)
        self.assertEqual(case.verdict(None, {"expression": "exec('x')"}), "expression_rejected")
        with patch("evaluation_tasks.run_tests", return_value=[1, 2, 3]):
            self.assertEqual(case.verdict(None, {"expression": "1"}), "public_test_failed")
        with patch("evaluation_tasks.run_tests", return_value=[-(-n//k) for n, k in case.inputs[:3]]):
            self.assertEqual(case.verdict(None, {"expression": "1"}), "hidden_test_failed")
        case = Case("duplicate-events", 10, "natural", "a")
        case.prepare(None)
        self.assertEqual(case.verdict(None, case.answer), "passed")
        self.assertEqual(case.verdict(None, dict(case.answer, unique_events=4)), "incorrect_answer")

    def test_weighted_cache_missing_cost_and_failure_spend(self):
        tasks = [dict(id="a", outcome="passed"), dict(id="b", outcome="test_failed")]
        a, b = [dict(model=FLASH, turn=2, terminal="complete", task=t) for t in "ab"]
        usage(a, dict(input_tokens=10, output_tokens=10, cache_read_input_tokens=90, cache_creation_input_tokens=0))
        usage(b, dict(input_tokens=900, output_tokens=20, cache_read_input_tokens=0, cache_creation_input_tokens=0))
        self.assertEqual(cache([a, b])["hit"], .09)
        cost = aggregate(tasks, [a, b])["cost"]
        self.assertEqual(cost["perSuccessCny"], .0020636)
        self.assertEqual(cost["failedCny"], .00196)
        self.assertIsNone(aggregate(tasks[1:], [b])["cost"]["perSuccessCny"])
        for incomplete in (dict(input_tokens=5), dict(input_tokens=5, cache_read_input_tokens=0,
                                                       output_tokens=2, cache_creation_input_tokens=7)):
            usage(b, incomplete)
            cost = aggregate(tasks, [a, b])["cost"]
            self.assertIsNone(cost["totalCny"])
            self.assertEqual(cost["usageCoverage"]["numerator"], 1)
        usage(a, {})
        self.assertIsNone(cache([a])["hit"])

    def test_least_authority(self):
        me = dict(userId="llmci", role=dict(id="example",permissions=["chat.use"]), workerProvider=False, projectIds=["chat"])
        models = [FLASH, *QWEN]
        catalog = dict(models=models, playgroundModels=models, enabled=True, consumptionEnabled=True)
        validate_identity(me, catalog, set(models))
        for change in (dict(role=dict(id="privileged",permissions=["chat.use","projects.manage"])), dict(userId="1000"), dict(workerProvider=True),
                       dict(projectIds=["chat", "other"])):
            with self.assertRaises(ValueError):
                validate_identity({**me, **change}, catalog, set(models))
        with self.assertRaises(ValueError):
            validate_identity(me, dict(catalog, models=models+["other"]), set(models))

        with self.assertRaises(ValueError):
            validate_identity(me, dict(catalog, consumptionEnabled=False), set(models))

    def test_hourly_credential_lifecycle(self):
        models = [FLASH, *QWEN]
        owner = dict(userId="llmci", role=dict(id="example",permissions=["chat.use"]), workerProvider=False, projectIds=["chat"])
        catalog = dict(enabled=True, consumptionEnabled=True, models=models, playgroundModels=models)
        routes = {"deepseek-direct": {"models": {FLASH: "DeepSeek"}},
                  "qwen-host": {"models": dict.fromkeys(QWEN, "Qwen")}}
        secret = "xllm_" + "x" * 43
        other = dict(keyId=str(uuid.uuid4()), name="another-run", revision=1)

        def handler(req):
            self.assertEqual(req.headers["Authorization"], "Bearer login")
            path = req.url.path
            if req.method == "GET":
                if path == "/llm/configuration":
                    return httpx.Response(403)
                values = {"/me": owner, "/llm/catalog": catalog, "/llm/keys": keys,
                          "/llm/consumption": dict(enabled=scenario != "disabled", channels=routes, authorization="reviewed")}
                return httpx.Response(200, json=values[path])
            self.assertEqual(req.method, "POST")
            writes.append(path)
            if path == "/llm/keys":
                self.assertEqual(len(writes), 1)
                body = json.loads(req.content)
                self.assertEqual(body["authorization"], "reviewed")
                self.assertEqual(body["assignments"], {"Qwen": "qwen-host", "DeepSeek": "deepseek-direct"})
                key = dict(keyId=kid, name=body["name"], revision=1)
                keys.append(key)
                if scenario == "lost":
                    raise httpx.ReadTimeout("response lost")
                if scenario == "malformed":
                    return httpx.Response(200, json=dict(key=other, token="login"))
                return httpx.Response(200, json=dict(key=key, token=secret))
            self.assertEqual(path, f"/llm/keys/{kid}/revoke")
            self.assertEqual(json.loads(req.content), {"revision": 1})
            if scenario != "still-active":
                keys.pop()
            return httpx.Response(204)

        def run():
            with hourly_credential(client, report) as issued:
                self.assertEqual(issued, secret)
                if scenario == "failure":
                    raise RuntimeError("task interrupted")

        for scenario, error in (("normal", None), ("failure", RuntimeError), ("lost", httpx.ReadTimeout),
                                ("malformed", ValueError), ("still-active", ValueError),
                                ("disabled", ValueError), ("wrong-route", ValueError)):
            report, keys, writes, kid = {"utcHour": 33}, [other], [], str(uuid.uuid4())
            if scenario == "wrong-route":
                routes["other"] = routes.pop("qwen-host")
            with self.subTest(scenario=scenario), httpx.Client(base_url="https://example.invalid/",
                    headers={"Authorization": "Bearer login"}, transport=httpx.MockTransport(handler)) as client:
                if error:
                    with self.assertRaises(error):
                        run()
                else:
                    run()
                if scenario in ("disabled", "wrong-route"):
                    self.assertFalse(writes)
                else:
                    self.assertEqual(writes, ["/llm/keys", f"/llm/keys/{kid}/revoke"])
                    self.assertEqual(report["personalKey"], "unconfirmed" if scenario == "still-active" else "revoked")
                self.assertEqual(keys[0], other)
                self.assertEqual(len(keys), 2 if scenario == "still-active" else 1)
                self.assertNotIn(secret, json.dumps(report))
                self.assertNotIn(kid, json.dumps(report))

    def test_hourly_deployment(self):
        report = {}
        workers = public_workers(report)
        self.assertEqual(report["expectedDeployment"]["runtime"], "5.0.0")
        self.assertEqual(report["expectedDeployment"]["commit"], "7e578dbed96211d0c4867a347d0573f648a5fa7d")
        self.assertEqual(report["expectedDeployment"]["host"], "5.0.0")
        self.assertEqual(report["expectedDeployment"]["workerIdentities"], 403)
        self.assertEqual(len(workers), 403)
        for model, host, provider, count in (
            (FLASH, "llm-lab-magpie", "deepseek-direct", 200),
            (FLASH, "runtime-main", "deepseek-direct-01", 100),
            (FLASH, "runtime-main", "deepseek-direct-02", 100),
            (QWEN[0], "chat-reference-gcp-clone", "provider-a", 2),
            (QWEN[1], "chat-reference-gcp-clone", "provider-b", 1),
        ):
            self.assertEqual(sorted(w["replica"] for w in workers.values()
                                    if (w["model"], w["host"], w["provider"]) == (model, host, provider)),
                             list(range(1, count + 1)))

        current = json.loads(DEPLOYMENT.read_text())
        with patch("run_evaluation.DEPLOYMENT", self.path):
            for key, change in (("runtime", {"commit": "0"*40}), ("workerHost", {"commit": "0"*40}),
                                ("runtime", {"personalConsumption": False}), ("workerHost", {"authenticationMode": "basic"}),
                                ("runtime", {"jarSha256": "0"*64}), ("workerHost", {"jarSha256": "0"*64})):
                self.path.write_text(json.dumps({**current, key: {**current[key], **change}}))
                with self.assertRaisesRegex(ValueError, "Invalid deployment baseline"):
                    public_workers({})

            ids = current["hourly"]["deepseek-direct"]["workerIdSha256"]
            for bad in (ids[:-1], ids[:-1]+[ids[0]], ids[:-1]+["malformed"]):
                current["hourly"]["deepseek-direct"]["workerIdSha256"] = bad
                self.path.write_text(json.dumps(current))
                with self.assertRaises(ValueError):
                    public_workers({})

    def test_builtin_baseline_cannot_overlap_or_expand_model_access(self):
        data = json.loads(BUILTIN_BASELINE.read_text())
        remote = json.loads(DEPLOYMENT.read_text())["hourly"]["deepseek-direct"]["workerIdSha256"]
        first, second = (data["providers"][p] for p in ("deepseek-direct-01", "deepseek-direct-02"))
        with patch("run_evaluation.BUILTIN_BASELINE", self.path):
            for change in (dict(hostKey="other"), dict(model="deepseek-pro"), dict(adapter="runtime-websocket"),
                           dict(providers={"deepseek-direct-02": second})):
                self.path.write_text(json.dumps({**data, **change}))
                with self.assertRaises(ValueError):
                    public_workers({})
            for bad in (second[:-1], second[:-1] + [first[0]], second[:-1] + [remote[0]], second[:-1] + ["bad"]):
                data["providers"]["deepseek-direct-02"] = bad
                self.path.write_text(json.dumps(data))
                with self.assertRaises(ValueError):
                    public_workers({})

    def test_both_builtin_instances_are_accepted_only_for_flash(self):
        snapshot = json.loads(BUILTIN_BASELINE.read_text())
        for provider, ids in snapshot["providers"].items():
            ids[1] = digest("fixture-" + provider)
        self.path.write_text(json.dumps(snapshot))
        with patch("run_evaluation.BUILTIN_BASELINE", self.path):
            observer = StreamObserver(None, public_workers({}), self.ledger, [])
        for provider in snapshot["providers"]:
            def response():
                return httpx.Response(200, headers={"X-XA-Message-Id": str(uuid.uuid4()),
                                                    "X-XA-Worker-Id": "fixture-" + provider})
            row = dict(model=FLASH)
            observer.headers(row, response())
            self.assertEqual((row["host"], row["provider"], row["replica"]), ("runtime-main", provider, 2))
            for wrong in (*QWEN, "deepseek-pro"):
                row = dict(model=wrong)
                with self.assertRaisesRegex(ValueError, "Unexpected Worker"):
                    observer.headers(row, response())
                self.assertEqual(row["bindingError"], "model_mismatch")
                self.assertNotIn("workerIdSha256", row)
                self.assertNotIn("provider", row)

    def observe(self, transport):
        client = self.enterContext(sdk("https://example.invalid", "secret", transport=transport))
        return StreamObserver(client, {digest("w"): dict(model=FLASH)}, self.ledger, [])

    def test_bad_binding_is_fatal_even_with_a_200(self):
        worker = str(uuid.uuid4())
        observer = self.observe(httpx.MockTransport(lambda req: httpx.Response(200, headers={
            "X-XA-Message-Id": str(uuid.uuid4()), "X-XA-Worker-Id": worker})))
        with self.assertRaises(ValueError):
            observer.call("a", 1, FLASH, [dict(role="user", content="a")])
        row = observer.executions[0]
        self.assertEqual(row["terminal"], "evidence_invalid")
        self.assertEqual(row["bindingError"], "unknown_worker")
        self.assertEqual(row["unverifiedWorkerIdSha256"], digest(worker))
        self.assertNotIn("workerIdSha256", row)
        self.assertNotIn("provider", row)
        report = initial("hourly")
        public_workers(report)
        publish(self.root, report, observer.executions)
        self.assertEqual(report["bindingErrors"], {"unknown_worker": 1})
        self.assertEqual(report["flash"]["workers"], {})
        self.assertIn("unknown_worker", (self.root / "summary.md").read_text())
        self.assertNotIn(worker, (self.root / "executions.jsonl").read_text())

    def test_missing_terminal_and_no_retry(self):
        def broken(request):
            return httpx.Response(200, text="", headers={"Content-type": "text/event-stream",
                "X-XA-Message-Id": str(uuid.uuid4()), "X-XA-Worker-Id": "w"})
        observer = self.observe(httpx.MockTransport(broken))
        observer.call("a", 1, FLASH, [dict(role="user", content="a")])
        self.assertEqual(observer.executions[0]["terminal"], "incomplete_stream")
        calls = []
        def unavailable(req):
            calls.append(1)
            return httpx.Response(503)
        observer = self.observe(httpx.MockTransport(unavailable))
        observer.call("b", 1, FLASH, [dict(role="user", content="b")])
        self.assertEqual(calls, [1])
        self.assertEqual(observer.executions[0]["terminal"], "binding_failed")

    def test_report_is_safe_and_recomputable(self):
        report = initial("controlled")
        rows = []
        case = Case("partial-refund", 10, "natural", "never-upload")
        case.prepare(None)
        with sdk("https://example.invalid", "never-upload", transport=offline_transport({case.identifier: case})) as client:
            observer = StreamObserver(client, {digest("fixture"): dict(model=FLASH)}, self.ledger, rows, simulated=True)
            task = dict(id="T", family="reconciliation", arm=case.arm, name=case.name)
            for turn in (1, 2):
                execute(case, task, turn, observer, None, None)
        self.assertEqual(task["outcome"], "passed")
        self.assertEqual(rows[1]["input_tokens"], 50)  # initial 10 not added
        self.assertEqual(rows[1]["totalInput"], 114)
        report.update(tasks=[task], budget=self.ledger.summary())
        publish(self.root, report, rows)
        for f in self.root.iterdir():
            self.assertNotIn("never-upload", f.read_text())
            self.assertNotIn(case.ticket, f.read_text())
        saved = json.loads((self.root/"summary.json").read_text())
        self.assertEqual(saved["flash"], aggregate([task], rows))
        self.assertIn("1/1", (self.root/"summary.md").read_text())
