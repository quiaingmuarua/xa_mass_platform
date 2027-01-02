"""Operation-bound decisions, price reconciliation and irreversible call boundaries."""

import json
from pathlib import Path
import sys
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch
from uuid import uuid4

ROOT = Path(__file__).resolve().parents[5]
sys.path[:0] = [
    str(ROOT / p)
    for p in (
        "distribution/server",
        "xa-llm/deployment",
        "xa-llm/acceptance",
        "scenarios/batch-checks-jvm/deployment",
    )
]
from deployment import business, database
import xa_llm_member as acceptance
import batch_checks_upgrade as batch
from deployment.common import Problem, canonical, digest


class Decisions(unittest.TestCase):
    def setUp(self):
        self.cfg = SimpleNamespace(
            id="preview",
            identity={"tag": "v5.5.0", "payload": "d" * 64},
            models={"json-model": "flash", "sse-model": "pro", "channel": "remote-a"},
            member={"user-id": "smoke", "group": "lab"},
            standing={},
        )
        self.prior = dict(operationId="old")
        self.inputs = business.plan(self.cfg, self.prior, None, True)["inputTemplate"]
        self.inputs["acceptance"]["authorized"] = True

    def test_explicit_authority_is_exact_and_never_carries_forward(self):
        check = lambda doc: business.plan(self.cfg, self.prior, doc, True)
        self.assertTrue(check(self.inputs)["ready"])
        for change in (
            dict(deploymentId="other"),
            dict(sourceOperationId="new"),
            dict(targetPayload="wrong"),
            dict(wallet={"fund": "1"}),
        ):
            with self.subTest(change=change), self.assertRaises(Problem):
                check(dict(self.inputs, **change))
        for change in (
            dict(authorized=1),
            dict(userId="other"),
            dict(group="admin"),
            dict(channel="commercial"),
            dict(requests=[]),
            dict(authorized=False),
        ):
            with self.assertRaisesRegex(Problem, "CALL_AUTHORIZATION"):
                check(dict(self.inputs, acceptance=dict(self.inputs["acceptance"], **change)))
        op = dict(
            inputs=self.inputs, inputSha256=digest(canonical(self.inputs)), policy=business.policies(self.cfg)
        )
        business.check_decisions(op, None, self.cfg)
        with self.assertRaisesRegex(Problem, "INPUT_DRIFT"):
            business.check_decisions(op, dict(self.inputs, sourceOperationId="changed"), self.cfg)

    def test_dry_run_grant_and_definition_cannot_change_before_drain(self):
        doc = business.plan(self.cfg, self.prior, None, True, grant="grant-v1")["inputTemplate"]
        doc["acceptance"]["authorized"] = True
        self.assertTrue(business.plan(self.cfg, self.prior, doc, True, grant="grant-v1")["ready"])
        for current in ("grant-v2", None):
            with self.assertRaisesRegex(Problem, "INPUT_BINDING"):
                business.plan(self.cfg, self.prior, doc, True, grant=current)

    def test_legacy_prices_must_be_explicit_and_cover_only_the_old_checks(self):
        batch = dict(common={}, checks={"demo": dict(unitPrice=20)})
        required = business.plan(self.cfg, self.prior, None, False, batch)
        self.assertFalse(required["ready"])
        doc = required["inputTemplate"]
        for price in [0, "0", "0.0000001", "9007199254.740992", "1e4", None]:
            doc["batchChecks"]["pricesPoints"]["demo"] = price
            with self.assertRaisesRegex(Problem, "BATCH_PRICE"):
                business.plan(self.cfg, self.prior, doc, False, batch)
        doc["batchChecks"]["pricesPoints"]["demo"] = "0.000001"
        self.assertTrue(business.plan(self.cfg, self.prior, doc, False, batch)["ready"])
        batch["checks"]["demo"]["unitPrice"] = 99
        with self.assertRaisesRegex(Problem, "BATCH_PRICE_SCOPE"):
            business.plan(self.cfg, self.prior, doc, False, batch)

    def test_save_response_loss_and_live_activation(self):
        old = dict(common={}, checks={"x": {"unitPricePoints": "", "label": "fixed"}})
        op = dict(batchShape=batch.shape(old), inputs={"batchChecks": {"pricesPoints": {"x": "0.000001"}}})
        view = {"saved": {"configuration": old, "fingerprint": "old"}, "effective": {"fingerprint": "old"}}
        actions = []

        def api(svc, path, body=None, **kw):
            if path.endswith("catalog"):
                self.fail("The single live catalog read belongs to Verify")
            if kw.get("method") == "PUT":
                actions.append("save")
                self.assertEqual(body["expectedFingerprint"], "old")
                view["saved"] = {"configuration": body["configuration"], "fingerprint": "new"}
                raise TimeoutError
            if path.endswith(":activate"):
                self.assertEqual(body["expectedFingerprint"], "new")
                actions.append("activate")
                view["effective"] = view["saved"]
            return view

        with patch.object(batch, "api", api):
            with self.assertRaises(TimeoutError):
                batch.apply_prices(None, op, Mock())
            batch.apply_prices(None, op, Mock())
            batch.apply_prices(None, op, Mock())
        self.assertEqual(actions, ["save", "activate"])
        self.assertEqual(view["saved"]["configuration"]["checks"]["x"]["label"], "fixed")
        self.assertEqual(op["priceFingerprint"], "new")
        self.assertEqual(
            batch.check_catalog(view, {"checks": [dict(checkId="x", unitPricePoints="0.000001")]}),
            {"x": "0.000001"},
        )
        with self.assertRaisesRegex(Problem, "BATCH_EFFECTIVE"):
            batch.check_catalog(view, {"checks": [dict(checkId="x", unitPricePoints="1")]})

    def test_send_intent_survives_client_death_and_no_receipt_never_replays(self):
        state = {"keyId": "123", "calls": {}}
        selection = self.inputs["acceptance"]
        svc = Mock()
        svc.request.side_effect = KeyboardInterrupt
        args = (
            svc,
            selection,
            state,
            selection["requests"][0],
            "2025-01-01T00:00:00Z",
            Mock(),
            "login",
            "personal",
        )
        with self.assertRaises(KeyboardInterrupt):
            acceptance.call(*args)
        self.assertEqual(state["calls"]["json"]["status"], "sent_or_unknown")
        with (
            patch.object(acceptance, "wait_for", lambda fn, _: fn()),
            patch.object(acceptance, "api", return_value={"rows": []}),
        ):
            with self.assertRaisesRegex(Problem, "BUSINESS_EVIDENCE"):
                acceptance.call(*args)
        self.assertEqual(1, svc.request.call_count)
        self.assertNotIn("personal", json.dumps(state))
        with (
            patch.object(acceptance, "wait_for", lambda fn, _: fn()),
            patch.object(
                acceptance, "api", return_value={"rows": [dict(call=dict(entrypoint="native",streaming=False))] * 2}
            ),
        ):
            with self.assertRaisesRegex(Problem, "CALL_AMBIGUOUS"):
                acceptance.call(*args)
        self.assertEqual(1, svc.request.call_count)

    def receipt(self):
        selection = self.inputs["acceptance"]
        state = dict(
            keyId="id",
            calls={"json": dict(status="sent_or_unknown")},
            upstream={"flash": "out"},
            makers={"flash": "general"},
            definitionRevision=1,
        )
        row = dict(
            entrypoint="native",
            userId="smoke",
            consumptionKeyId="id",
            requestedApiProvider="remote-a",
            actualApiProvider="remote-a",
            app="chat",
            model="flash",
            modelProvider="general",
            upstreamModel="out",
            upstreamRequestModel="out",
            appliedDefinitionRevision=1,
            provider="a",
            workerId="1",
            startedAt=10,
            finishedAt=20,
            outcome="completed",
            gatewayStatus=200,
            upstreamStatus=200,
            writeFailed=False,
            submitted=True,
            terminalWritten=True,
            receiptVerified=True,
            streaming=False,
            tokens={"input": 1, "output": 2},
            messageId="mid",
        )
        line = dict(
            callId=str(uuid4()), debitStatus="observation_only", debitedPoints="0", pricing="unpriced", call=row
        )
        return state, line

    def test_resume_exact_completed_receipt_and_reject_wrong_identity(self):
        selection = self.inputs["acceptance"]
        state, line = self.receipt()
        row = line["call"]
        request = selection["requests"][0]
        since = "1970-01-01T00:00:00Z"
        for change in (
            dict(userId="notme"),
            dict(receiptVerified=False),
            dict(consumptionKeyId="replaced"),
            dict(actualApiProvider="remote-b"),
            dict(terminalWritten=False),
            dict(streaming=True),
            dict(entrypoint="playground"),
        ):
            with self.assertRaisesRegex(Problem, "CALL_MISMATCH"):
                acceptance.verify_row(dict(line, call=dict(row, **change)), request, selection, state, since)
        # Observation-only delivery may lack metering. A debit is never authorized.
        partial = dict(line, pricing="incomplete", call=dict(row, tokens={"input": 1}))
        self.assertEqual(line["callId"], acceptance.verify_row(partial, request, selection, state, since))
        for delta in (dict(debitedPoints="0.000001"), dict(debitStatus="charged")):
            with self.assertRaisesRegex(Problem, "CALL_MISMATCH"):
                acceptance.verify_row(dict(partial, **delta), request, selection, state, since)
        with patch.object(acceptance, "api", return_value={"rows": [line]}) as api:
            for _ in range(2):
                self.assertEqual(
                    line["callId"], acceptance.call(None, selection, state, request, since, Mock(), "", "")
                )
            self.assertEqual(api.call_count, 1)

        state["calls"] = {}
        svc = Mock()
        received = {}

        def reply(path, **options):
            options["response_headers"]["message"] = row["messageId"]
            return 200, '{"content":["answer"]}'

        svc.request.side_effect = reply
        with patch.object(acceptance, "api", return_value={"rows": [line]}) as query:
            acceptance.call(
                svc, selection, state, request, since, Mock(), "login", "personal", received=received
            )
        query.assert_called_once_with(svc, "llm/usage/history?scope=global&limit=10&messageId=mid")
        self.assertEqual(received, {line["callId"]: line})
        self.assertEqual(state["calls"]["json"]["evidence"], "live_and_committed")

    def test_recovery_point_checks_only_original_binding_and_applied_migration_prefix(self):
        old = dict(deployment="preview", scope="test_trial", validatedRank=2, history=[[1, "a"], [2, "b"]])
        cp = database.checkpoint(old)
        new = dict(old, validatedRank=3, history=old["history"] + [[3, "c"]])
        self.assertEqual("preserved", database.continuity(cp, new)["migrationHistory"])
        for delta in [
            dict(scope="test_other"),
            dict(deployment="other"),
            dict(history=[[1, "changed"], [2, "b"]]),
            dict(validatedRank=1),
        ]:
            with self.assertRaisesRegex(Problem, "DATABASE_DRIFT"):
                database.continuity(cp, dict(new, **delta))

    def test_cleanup_resumes_without_login_even_after_the_last_secret_is_gone(self):
        proof = dict(callIds=["one", "two"], historySha256="accepted", inventory={})
        op = dict(
            operationId=uuid4().hex,
            inputs=self.inputs,
            memberJourney=dict(verified=proof, cleanup="required", calls={}),
        )
        journey = acceptance.MemberJourney(Mock(), op, Mock())

        def finish():
            journey.mark(cleanup="done")

        with (
            patch.object(journey, "prepare", side_effect=AssertionError("must not issue credentials")),
            patch.object(journey, "cleanup", side_effect=finish),
            patch.object(acceptance, "history", return_value="accepted") as history,
        ):
            self.assertEqual(proof, journey.run(None, {}))
            self.assertEqual("done", journey.state["cleanup"])
            history.return_value = "drifted"
            with self.assertRaisesRegex(Problem, "RECEIPT_DRIFT"):
                journey.run(None, {})

    def test_absent_receipt_does_not_require_a_replacement_login_or_another_model_call(self):
        op = dict(
            operationId=uuid4().hex,
            inputs=self.inputs,
            activatedAt="unused",
            memberJourney=dict(
                keyId="id", cleanup="required", calls={"json": {"status": "sent_or_unknown"}}
            ),
        )
        journey = acceptance.MemberJourney(Mock(), op, Mock())
        with (
            patch.object(journey, "prepare", side_effect=AssertionError("must not issue credentials")),
            patch.object(acceptance, "wait_for", lambda fn, _: fn()),
            patch.object(acceptance, "api", return_value={"rows": []}),
        ):
            with self.assertRaisesRegex(Problem, "BUSINESS_EVIDENCE"):
                journey.run(None, {})
        journey.svc.request.assert_not_called()

    def test_first_success_and_pending_second_keep_the_ability_to_resume(self):
        state = dict(cleanup="required", calls={"json": dict(status="verified", callId="first")})
        op = dict(operationId=uuid4().hex, inputs=self.inputs, activatedAt="unused", memberJourney=state)
        journey = acceptance.MemberJourney(Mock(), op, Mock())
        with (
            patch.object(journey, "prepare", side_effect=Problem("BUSINESS_EVIDENCE", "Wait")),
            patch.object(journey, "cleanup") as cleanup,
        ):
            with self.assertRaisesRegex(Problem, "BUSINESS_EVIDENCE"):
                journey.run(None, {})
        cleanup.assert_not_called()
        self.assertEqual(list(state["calls"]), ["json"])
        journey.svc.request.assert_not_called()

    def test_only_prior_process_receipts_need_a_fresh_read(self):
        read = Mock()
        records = [{"callId": "first", "tokens": 1}, {"callId": "second", "tokens": 2}]
        ids = [r["callId"] for r in records]
        expected = digest(canonical(records))
        self.assertEqual(expected, acceptance.history(read, ids, dict(zip(ids, records))))
        read.assert_not_called()
        read.return_value = dict(rows=[records[0]])
        self.assertEqual(expected, acceptance.history(read, ids, {"second": records[1]}))
        read.assert_called_once_with("/llm/usage/history?scope=global&callId=first")

    def test_definitive_http_failure_stops_and_cleans_owned_authority(self):
        op = dict(operationId=uuid4().hex, inputs=self.inputs, activatedAt="unused")
        svc = Mock()
        svc.request.return_value = (403, "")
        journey = acceptance.MemberJourney(svc, op, Mock())
        journey.state["keyId"] = "dedicated"
        with (
            patch.object(journey, "prepare", return_value=("login", "personal")),
            patch.object(journey, "cleanup") as cleanup,
        ):
            with self.assertRaisesRegex(Problem, "CALL_RESPONSE"):
                journey.run(None, {})
            cleanup.assert_called_once()
        self.assertEqual(journey.state["calls"]["json"]["status"], "failed")
        self.assertEqual(1, svc.request.call_count)

    def test_only_confirm_existing_pair_after_clean_http_failure(self):
        state, line = self.receipt()
        state["upstream"]["pro"] = "out"
        state["makers"]["pro"] = "general"
        state.update(cleanup="done", grant="group", cleanedAt="1970-01-01T00:00:00Z")
        op = dict(operationId=uuid4().hex, inputs=self.inputs, memberJourney=state)
        journey = acceptance.MemberJourney(Mock(), op, Mock())
        mids = ["native-ok", "play-ok"]
        rows = [
            dict(
                line,
                groupId="lab",
                callId=str(uuid4()),
                call=dict(
                    line["call"],
                    entrypoint=entry,
                    model=model,
                    streaming=stream,
                    nativeStop=stream,
                    consumptionKeyId="other",
                    messageId=mid,
                ),
            )
            for entry, model, stream, mid in (
                ("native", "flash", False, mids[0]),
                ("native", "pro", True, mids[1]),
            )
        ]
        read = Mock(side_effect=lambda route: {"rows": [rows[mids.index(route.split("=")[-1])]]})
        with patch.object(
            acceptance, "inspect_member", return_value=({"enabled": False}, None, None, "group")
        ):
            with self.assertRaisesRegex(Problem, "INPUT_CONFLICT"):
                journey.confirm_existing(read, {}, mids)
            read.assert_not_called()
            state["calls"]["json"].update(status="failed", httpStatus=504)
            self.assertFalse(acceptance.can_confirm(dict(state, cleanup="pending")))
            self.assertFalse(
                acceptance.can_confirm(
                    dict(state, calls=dict(state["calls"], sse={"status": "sent_or_unknown"}))
                )
            )
            for change in (
                dict(startedAt=-1),
                dict(userId="outsider"),
                dict(consumptionKeyId="stray"),
                dict(actualApiProvider="different"),
                dict(messageId="wrong"),
            ):
                with patch.dict(rows[1]["call"], change), self.assertRaisesRegex(Problem, "CALL_MISMATCH"):
                    journey.confirm_existing(read, {}, mids)
            proof = journey.confirm_existing(read, {}, mids)
            self.assertEqual([r["callId"] for r in rows], proof["callIds"])
            self.assertEqual(mids, proof["confirmedMessages"])
            self.assertEqual(504, state["calls"]["json"]["httpStatus"])
            self.assertFalse(acceptance.can_confirm(state))
            journey.svc.request.assert_not_called()

    def test_worker_sample_at_limit_cannot_prove_complete_inventory(self):
        rows = [
            dict(workerId=str(i), workerGroupId="java", endpointManagerId="runtime-websocket")
            for i in range(1000)
        ]

        def api(_, path, data):
            if path.endswith(":preview"):
                return dict(workers=rows, sampledCount=len(rows), unreadableCount=0)
            self.assertLessEqual(len(data), 100)
            state = "connected" if path.endswith("network-observe") else "held-hot"
            return {"statesByWorkerId": dict.fromkeys(data, state)}

        with patch.object(business, "api", api):
            summary = business.standing(None, {"java": 950})
            self.assertEqual("sample_limit", summary["java"]["coverage"])
            self.cfg.standing_ids = {"java": sorted(digest(str(i).encode()) for i in range(1000))}
            svc = SimpleNamespace(cfg=self.cfg)
            reviewed = business.standing(svc, {"java": 950}, summary, wait=True)["java"]
            self.assertEqual(
                (1000, "reviewed_inventory", "sample_limit"),
                (reviewed["matched"], reviewed["registrationSource"], reviewed["coverage"]),
            )
            rows[-1]["workerId"] = "replacement"
            with self.assertRaisesRegex(Problem, "WORKER_INVENTORY"):
                business.standing(svc, {"java": 950})
            with self.assertRaisesRegex(Problem, "WORKER_DRIFT"):
                business.standing(None, {"java": 950}, summary)


if __name__ == "__main__":
    unittest.main()
