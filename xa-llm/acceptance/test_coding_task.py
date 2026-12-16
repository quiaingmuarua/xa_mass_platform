"""Offline controls. No remote credentials, Docker, deployments or subscription calls in CI."""
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

from coding_budget import Budget, event
from coding_host import MODELS
import coding_project as project
from run_coding_task import main, verify_workers


class CodingTest(unittest.TestCase):
    def setUp(self):
        self.work = Path(self.enterContext(tempfile.TemporaryDirectory()))

    def body(self, case, message, **kwargs):
        obj = dict(model=MODELS[case], stream=True, messages=[message], thinking={"type": "disabled"}, max_tokens=512)
        return json.dumps(dict(obj, **kwargs)).encode()

    def test_pi_has_a_separate_single_session_budget(self):
        case = "claude-code"
        ledger = Budget(self.work, case, pi=True)
        headers = {"user-agent": "claude-cli/2", "x-claude-code-session-id": "test-session"}
        for i in range(24):
            ledger.reserve(self.body(case, i), headers)
            ledger.busy -= 1
            if i == 0:
                with self.assertRaises(ValueError):
                    ledger.reserve(self.body(case, 1), {**headers, "x-claude-code-session-id": "other"})
        with self.assertRaises(ValueError):
            ledger.reserve(self.body(case, 25), headers)
        with self.assertRaises(FileExistsError):
            Budget(self.work, case, pi=True)
        self.assertNotIn("test-session", ledger.journal.read_text())

    def test_flash_public_limit_and_parallelism_are_distinct_from_isolated_proof(self):
        case = "deepseek-tools"
        b = Budget(self.work, case, public=True)
        with self.assertRaises(ValueError):
            b.reserve(self.body(case, "denied", max_tokens=2049), {})
        for n in range(20):
            b.reserve(self.body(case, n, max_tokens=2048), {})
            if n == 1:
                with self.assertRaises(ValueError):
                    b.reserve(self.body(case, "third"), {})
            if n:
                b.busy -= 1
        b.busy = 0
        with self.assertRaises(ValueError):
            b.reserve(self.body(case, "extra"), {})
        self.assertEqual(b.summary()["remaining"], 0)

    def test_reservation_survives_unknown_response_and_new_output(self):
        case = "deepseek-tools"
        first = Budget(self.work, case)
        first.reserve(self.body(case, "input-not-for-logs"), {})
        with self.assertRaises(FileExistsError):
            Budget(self.work, case)
        with self.assertRaises(ValueError):
            first.reserve(self.body(case, "next"), {})
        self.assertNotIn("input-not-for-logs", first.journal.read_text())
        self.assertEqual(first.summary()["reserved"], 1)

    def test_distinct_models_retry_and_hard_limits(self):
        headers = {"user-agent": "real-client", "x-claude-code-session-id": "fixture"}
        for case, limit in (("deepseek-tools", 2), ("claude-code", 8)):
            b = Budget(self.work, case)
            for opts in (dict(model="another"), dict(stream=False)):
                with self.assertRaises(ValueError):
                    b.reserve(self.body(case, "denied", **opts), headers)
            with self.assertRaises(ValueError):
                b.reserve(self.body(case, "retry"), dict(headers, **{"x-stainless-retry-count": "1"}))
            if case == "deepseek-tools":
                for opts in [dict(max_tokens=513), dict(thinking={"type": "enabled"})]:
                    with self.assertRaises(ValueError):
                        b.reserve(self.body(case, "denied", **opts), headers)
            else:
                with self.assertRaises(ValueError):
                    b.reserve(self.body(case, "missing-session"), {})
            for i in range(limit):
                b.reserve(self.body(case, i), headers)
                b.busy = False
                with self.assertRaises(ValueError):
                    b.reserve(self.body(case, i), headers)
            with self.assertRaises(ValueError):
                b.reserve(self.body(case, "overflow"), headers)
            self.assertEqual(b.summary()["reserved"], limit)

    def test_stop_reason_is_not_message_stop_or_verified_receipt(self):
        b = Budget(self.work, "deepseek-tools")
        row = b.reserve(self.body(b.case, 1), {})
        event(row, {"type": "content_block_delta", "delta": {"partial_json": "{}"}}, 9)
        event(row, {"type": "message_delta", "delta": {"stop_reason": "tool_use"},
                    "usage": {"output_tokens": 2}}, 15)
        self.assertEqual(row["firstDeltaMillis"], 9)
        self.assertIsNone(row["firstTextMillis"])
        self.assertFalse(row["messageStop"])
        event(row, {"type": "message_stop"}, 17)
        self.assertTrue(row["messageStop"])
        self.assertFalse(row["receiptVerified"])

    def test_tamper_check_and_independent_oracle(self):
        folder = self.work / "task"
        project.project(folder)
        def execute(*args, **kwargs):
            actual = []
            # Only exercise the two known constants below, never model output.
            src = project.source(folder)
            for n, s in json.loads(args[-1]):
                actual.append(n // s + 1 if src == project.SOURCE else (n+s-1)//s)
            return json.dumps([src != project.SOURCE, actual])
        with patch("coding_project.container"), patch("coding_project.docker", side_effect=execute):
            broken, failure = project.test_project(folder)
            self.assertFalse(broken["hidden"])
            self.assertNotEqual(failure["expected"], failure["actual"])
            file = folder / "pagination.py"
            file.write_text(project.SOURCE.replace("total // page_size + 1", "(total + page_size - 1) // page_size"))
            fixed, _ = project.test_project(folder)
            self.assertTrue(fixed["public"] and fixed["hidden"])
            (folder / "test_pagination.py").write_text("")
            with self.assertRaisesRegex(ValueError, "tampered"):
                project.test_project(folder)

    def test_duplicate_worker_rejected(self):
        rows = [dict(provider="deepseek-direct", ordinal=i, models=["deepseek-flash"], workerId="duplicate")
                for i in (1, 2)]
        rows.append(dict(provider="opencode-go-direct", ordinal=1, models=["claude-haiku-5-5"], workerId="third"))
        with self.assertRaisesRegex(ValueError, "Duplicate worker IDs"):
            verify_workers(rows, None)

    def test_replay_after_failed_stream_stays_blocked(self):
        case = "deepseek-tools"
        journal = Budget(self.work, case)
        journal.reserve(self.body(case, "first"), {})
        journal.busy = False
        journal.failed = True
        with self.assertRaises(ValueError):
            journal.reserve(self.body(case, "new request"), {})
        self.assertEqual(journal.summary()["reserved"], 1)

    def test_live_requires_approval_before_start(self):
        argv = ["coding", "--release-dir", str(self.work), "--output", str(self.work / "output"),
                "--case", "claude-code", "--live", "--host-ssh", "fixture", "--budget", str(self.work)]
        with patch.object(sys, "argv", argv), patch.dict("os.environ", {}, clear=True), \
                patch("sys.stderr"), self.assertRaises(SystemExit):
            main()
        self.assertFalse((self.work / "output").exists())
