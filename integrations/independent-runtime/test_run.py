"""Focused checks on the release consumer's archive, evidence and cleanup boundaries."""

import json
from pathlib import Path
import stat
import subprocess
import tempfile
import unittest
import uuid
from unittest.mock import Mock, patch
import zipfile

import run


class ConsumerRunnerTest(unittest.TestCase):
    def test_archives_are_verified_before_extraction(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            archive = root / "sdk.zip"
            folder = "xa-mass-worker-sdk-4.15.0"
            manifest = {"schemaVersion": 2, "repository": "repository", "version": "4.15.0", "gitCommit": "a" * 40}
            with zipfile.ZipFile(archive, "w") as sdk:
                sdk.writestr(folder + "/manifest.json", json.dumps(manifest))
            dest = root / "extracted"
            for commit, digest in [("b" * 40, run.file_hash(archive)), ("a" * 40, "0" * 64)]:
                with self.assertRaises(run.ProofFailure):
                    run.unpack(archive, dest, "worker-sdk", "4.15.0", commit, digest)
            self.assertFalse(dest.exists())
            with zipfile.ZipFile(archive, "a") as sdk:
                entry = zipfile.ZipInfo(folder + "/example")
                entry.external_attr = (stat.S_IFLNK | 0o777) << 16
                sdk.writestr(entry, "../other")
            with self.assertRaisesRegex(run.ProofFailure, "Unsafe"):
                run.unpack(archive, dest, "worker-sdk", "4.15.0", "a" * 40, run.file_hash(archive))
            self.assertFalse(dest.exists())

    def test_summary_exports_only_confirmed_fields(self):
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / "caller.log"
            channel = "rpc-" + "a" * 32
            expected = {"passed": True, "provisioned": True}
            log.write_text("private inputs\n" + json.dumps(expected | {"channelTaskId": channel, "opaque": "private"}))
            self.assertEqual(expected | {"channelTaskId": channel}, run.caller_evidence(log, expected))
            log.write_text('{"passed":1,"provisioned":true}\n')
            with self.assertRaises(run.ProofFailure):
                run.caller_evidence(log, expected)

    def test_routing_evidence_preserves_verified_ids_without_payload_or_unknown_fields(self):
        channel = "rpc-" + "0" * 32
        workers = {cohort: str(uuid.uuid4()) for cohort in ("blue", "amber")}
        rows = [{"messageId": msg, "cohort": cohort, "expectedWorkerId": workers[cohort],
                 "actualWorkerId": workers[cohort], "expectedTotal": total, "actualTotal": total}
                for msg, cohort, total in run.INVOICES]
        summary = {"passed": True, "channelTaskId": channel, "rejectedMessageId": "rejected-item", "routeChecks": rows}
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / "execute.log"
            log.write_text(json.dumps(summary | {"routeChecks": [r | {"requestBody": "private"} for r in rows]}))
            self.assertEqual(summary, run.caller_evidence(log, {"passed": True}, channel))
            with self.assertRaisesRegex(run.ProofFailure, "different channel"):
                run.caller_evidence(log, {"passed": True}, "rpc-" + "1" * 32)
            rows[0]["actualWorkerId"] = workers["amber"]
            log.write_text(json.dumps(summary))
            with self.assertRaisesRegex(run.ProofFailure, "identity mismatch"):
                run.caller_evidence(log, {"passed": True}, channel)

    def test_failure_diagnostics_do_not_publish_user_content(self):
        safe = {"stage": "execute", "operation": "invoice-verify", "completedChecks": 1,
                "httpStatus": 400, "code": 12001, "messageId": "invoice-amber-invoice", "channelTaskId": "rpc-" + "4" * 32}
        tail = "unsafe user info\nNIGHTLY_DIAGNOSTIC " + json.dumps(safe | {"exceptionMessage": "private"})
        self.assertEqual(safe, run.caller_diagnostic(tail, "execute"))
        self.assertIsNone(run.caller_diagnostic(tail, "provision"))
        self.assertIsNone(run.caller_diagnostic(tail.replace("invoice-verify", "private text"), "execute"))

    def test_only_valid_ready_witness_ids_survive_failure_cleanup(self):
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            witnesses = work / "witnesses"
            witnesses.mkdir()
            channel = "rpc-" + "1" * 32
            (work / "channel").write_text(channel)
            worker = str(uuid.uuid4())
            (witnesses / "blue-ready.json").write_text(json.dumps({"cohort": "blue", "workerId": worker, "extra": "private"}))
            (witnesses / "amber-ready.json").write_text('{"cohort":"amber","workerId":"private"}')
            self.assertEqual({"channelTaskId": channel, "readyWorkerIds": {"blue": worker}}, run.known_ids(work))

    def test_stop_distinguishes_graceful_shutdown_from_forced_termination(self):
        process = Mock(pid=1234)
        process.poll.return_value = None
        with patch("run.os.killpg") as send:
            self.assertEqual("terminated", run.stop(process))
            send.assert_called_once_with(1234, run.signal.SIGTERM)
        process.wait.side_effect = [subprocess.TimeoutExpired([], 12), 137]
        with patch("run.os.killpg") as send:
            self.assertEqual("killed", run.stop(process))
            self.assertEqual([run.signal.SIGTERM, run.signal.SIGKILL], [call.args[1] for call in send.call_args_list])

    def test_cleanup_verifies_the_exact_scope_after_unlink(self):
        scope = "test_independent_" + "a" * 32
        prefix = "xa_mass:" + scope + ":"
        responses = [["8", []], ["0", [prefix + "item"]], 1, ["0", []]]
        with patch("run.subprocess.run", side_effect=[
                subprocess.CompletedProcess([], 0, stdout=json.dumps(value)) for value in responses
        ]) as redis:
            result = run.clear_scope("redis://127.0.0.1:6379/0", scope, {})
        self.assertEqual(0, result["keysRemaining"])
        self.assertEqual(1, result["keysRemoved"])
        calls = [call.args[0][4:] for call in redis.call_args_list]
        self.assertEqual([
            ["SCAN", "0", "MATCH", prefix + "*", "COUNT", "100"],
            ["SCAN", "8", "MATCH", prefix + "*", "COUNT", "100"],
            ["UNLINK", prefix + "item"],
            ["SCAN", "0", "MATCH", prefix + "*", "COUNT", "100"],
        ], calls)
        with self.assertRaises(run.ProofFailure):
            run.clear_scope("redis://127.0.0.1:6379/0", "test_*", {})

    def test_private_state_is_discarded_on_failure(self):
        cleanup = {}
        with self.assertRaises(RuntimeError):
            with run.private_workdir(cleanup) as directory:
                (directory / "control-plane.sqlite").touch()
                raise RuntimeError
        self.assertFalse(directory.exists())
        self.assertTrue(cleanup["temporaryFilesRemoved"])


if __name__ == "__main__":
    unittest.main()
