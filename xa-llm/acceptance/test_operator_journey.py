"""Fast contract tests for the journey driver. No Runtime, keys, browser or network."""

from contextlib import redirect_stdout
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock

from operator_journey.client import BASE, GROUPS, ManagementClient, RequestFailure, SupplyChanges
from operator_journey.evidence import (
    Report,
    fingerprint,
    reconcile,
    require_browser,
    verify_denial,
    verify_recovery,
    verify_success,
)


class IdentityTest(unittest.TestCase):
    def setUp(self):
        self.gate = Mock()
        self.client = ManagementClient(self.gate, "private-user")
        self.admin = SupplyChanges(self.client.request)

    def test_no_implicit_administrator_or_alternate_origin(self):
        for absent in (None, "", "  "):
            with self.assertRaises(ValueError):
                ManagementClient(self.gate, absent)
        for target in (
            "https://other.example/api/v1/me",
            "//other.example/api",
            "/api/v1/../me",
            "/api/v1/%2f",
        ):
            with self.assertRaises(ValueError):
                self.client.request(target)
        self.gate.request.assert_not_called()
        self.gate.request.return_value = (200, b"{}", {})
        self.client.request("/api/v1/me")
        self.assertEqual(self.gate.request.call_args.args, ("localhost", "GET", "/api/v1/me", "private-user"))
        self.assertNotIn("private-user", repr(self.client))

    def test_preview_and_apply_are_distinct_and_conflicts_are_not_replayed(self):
        self.gate.request.side_effect = [
            (200, b'{"revision":2,"definitionRevision":7}', {}),
            (200, b'{"confirmation":"reviewed"}', {}),
            (409, b"private-response", {}),
        ]
        draft, impact = self.admin.review(userId="alice", groupId="basic")
        self.assertEqual(self.gate.request.call_count, 2)
        self.assertEqual(self.gate.request.call_args.args[2], GROUPS + "/review")
        with self.assertRaises(ValueError):
            self.admin.apply(draft, {})
        with self.assertRaises(RequestFailure) as failure:
            self.admin.apply(draft, impact)
        self.assertEqual(failure.exception.status, 409)
        self.assertNotIn("private-response", str(failure.exception))
        self.assertEqual(self.gate.request.call_count, 3)
        self.assertEqual(
            json.loads(self.gate.request.call_args.kwargs["body"]),
            dict(revision=2, definitionRevision=7, userId="alice", groupId="basic", confirmation="reviewed"),
        )

    def test_ambiguous_issuance_and_http_failures(self):
        for failure in (
            TimeoutError("private-user"),
            (503, b"private-response", {}),
            (200, b"private-response", {}),
        ):
            self.gate.reset_mock()
            self.gate.request.side_effect = [failure]
            with self.assertRaises(RequestFailure) as err:
                self.client.request(BASE + "/keys", {"name": "new"})
            self.gate.request.assert_called_once()
            self.assertNotIn("private", str(err.exception))


class EvidenceTest(unittest.TestCase):
    def setUp(self):
        self.expected = dict(
            mid="gateway",
            native="origin",
            user="alice",
            key="key-one",
            model="lab-flash",
            channel="subscription",
            account="pro-a",
            worker="worker-one",
        )
        self.row = dict(
            messageId="gateway",
            userId="alice",
            consumptionKeyId="key-one",
            model="lab-flash",
            requestedModel="lab-flash",
            requestedApiProvider="subscription",
            actualApiProvider="subscription",
            workerId="worker-one",
            outcome="completed",
            submitted=True,
            upstreamStatus=200,
            gatewayStatus=200,
            receiptVerified=True,
            terminalWritten=True,
            writeFailed=False,
            upstreamRequestModel="fake-flash",
        )
        self.event = dict(id="origin", model="fake-flash", account="pro-a", charged=1, result="completed")

    def test_missing_receipt_mismatched_identity_route_or_debit(self):
        personal = {k: v for k, v in self.row.items() if k != "workerId"}
        verify_success(self.row, personal, self.event, **self.expected)
        with self.assertRaises(ValueError):
            verify_success(self.row | dict(workerId="worker-two"), personal, self.event, **self.expected)
        for change in (
            dict(receiptVerified=False),
            dict(terminalWritten=False),
            dict(writeFailed=True),
            dict(consumptionKeyId="key-two"),
            dict(actualApiProvider="economy"),
            dict(userId="bob1"),
            dict(workerId="worker-two"),
            dict(consumer="bad", messageId="wrong"),
        ):
            with self.subTest(change=change), self.assertRaises(ValueError):
                verify_success(self.row, personal | change, self.event, **self.expected)
        for change in (dict(id="other"), dict(charged=2), dict(account="pro-b"), dict(result="after_error")):
            with self.assertRaises(ValueError):
                verify_success(self.row, personal, self.event | change, **self.expected)

    def test_duplicate_debit_or_orphan_execution(self):
        # Same HTTP failure can follow different supplier admissions.
        records = [
            dict(upstream=fingerprint(k), message=k, result=k, charged=i, account="pro-b")
            for i, k in enumerate(("before_error", "after_error"))
        ]
        state = dict(
            stats=dict(active=0, executed=1, charged=1),
            recent=[dict(id=r["result"], account="pro-b", charged=r["charged"]) for r in records],
        )
        self.assertEqual(reconcile(records, state)["charged"], 1)
        for wrong in (
            [dict(records[0], charged=1), dict(records[1], charged=0)],
            records[:1],
            records + [records[1]],
            [records[0], records[0]],
            [records[0], dict(records[1], charged=0)],
            [records[0], dict(records[1], message="before_error")],
        ):
            with self.assertRaises(ValueError):
                reconcile(wrong, state)

    def test_browser_cannot_be_substituted(self):
        require_browser(0, 3)
        for writes, grants in ((1, 3), (0, 2), (0, 4)):
            with self.assertRaises(ValueError):
                require_browser(writes, grants)

    def test_denial_with_side_effects_and_repair_during_restart(self):
        with self.assertRaises(ValueError):
            verify_denial(403, 403, None, {}, dict(received=1))
        with self.assertRaises(ValueError):
            verify_denial(403, 403, "admitted", {}, {})
        snap = dict(revision=2, keys=["old"])
        for change, writes in ((dict(revision=1), 0), (dict(keys=["new"]), 0), ({}, 1)):
            with self.assertRaises(ValueError):
                verify_recovery(snap, snap | change, writes)

    def test_failure_private_and_missing_stages_never_pass(self):
        with tempfile.TemporaryDirectory() as tmp, redirect_stdout(io.StringIO()) as output:
            report = Report(Path(tmp))
            try:
                with report.stage("deployment"):
                    raise ValueError("private-response")
            except ValueError as e:
                self.assertFalse(report.finish(e))
            self.assertEqual(report.stages["deployment"]["status"], "FAILED")
            self.assertEqual(report.stages["supply"]["status"], "BLOCKED")
            for file in Path(tmp).iterdir():
                self.assertNotIn("private-response", file.read_text(encoding="utf-8"))
            self.assertNotIn("private-response", output.getvalue())
            unrun = Report(Path(tmp) / "incomplete")
            self.assertFalse(unrun.finish())
