from email.message import Message
import hashlib
import io
import json
import socket
from contextlib import ExitStack
from pathlib import Path
import sys
import tempfile
import time
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch
import zipfile

import consume_release
import gateway_process
import run_provider_proof
from adapter_relay import adapter_relay
from builtin_proof import verify_unbound
from run_provider_proof import LARGE_MODEL, ProofFailure, check_silent_loss, prompt_hash, provider_idle_gaps, recovery_pair
from candidate_host import digest as file_digest, stage
sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "providers"))
from local_providers import compose_environment


class UnboundRequestTest(unittest.TestCase):
    def check_outcome(self, status, outcome, reason, *, origin_calls=0, headers=None, **changes):
        row = dict(messageId="mid", model="flash", submitted=True, workerId=None, upstreamStatus=None,
                   gatewayStatus=status, durationMs=5000, outcome=outcome, reason=reason,
                   receiptVerified=False, terminalWritten=False, writeFailed=False)
        row.update(changes)
        api = Mock()
        api.http.side_effect = [{"recent": []}, {"recent": [row]}]

        def wait_for(predicate, seconds, description):
            self.assertFalse(predicate())
            self.assertTrue(predicate())

        run = SimpleNamespace(url="fixture", wait_for=wait_for)
        evidence = {}
        verify_unbound(run, api, "flash", status, {"X-XA-Message-Id": "mid"} if headers is None else headers,
                       origin_calls, evidence)
        api.http.assert_called_with("fixture", "/api/v1/llm/usage?scope=global&messageId=mid")
        self.assertEqual(evidence["http"], status)
        self.assertEqual(evidence["reason"], reason)

    def test_either_timer_can_end_an_unbound_request(self):
        self.check_outcome(504, "timeout", "binding")
        self.check_outcome(502, "execution_error", "execution")

    def test_status_alone_cannot_establish_isolation(self):
        for changes in (dict(origin_calls=1), dict(headers={}),
                        dict(headers={"x-xa-message-id": "mid", "x-xa-worker-id": "worker"}),
                        dict(messageId="other"), dict(model="other"), dict(submitted=False),
                        dict(workerId="worker"), dict(upstreamStatus=502), dict(durationMs=4999),
                        dict(gatewayStatus=504), dict(receiptVerified=True), dict(terminalWritten=True),
                        dict(writeFailed=True)):
            with self.subTest(changes=changes), self.assertRaises(RuntimeError):
                self.check_outcome(502, "execution_error", "execution", **changes)
        for args in ((502, "timeout", "binding"), (504, "timeout", "execution"),
                     (502, "execution_error", "protocol"), (503, "execution_error", "execution")):
            with self.subTest(args=args), self.assertRaises(RuntimeError):
                self.check_outcome(*args)


class GatewayProcessTest(unittest.TestCase):
    def test_standard_selection_is_explicit_and_release_still_uses_the_independent_entry(self):
        args = SimpleNamespace(checks=["repair"])
        with patch("repair_task.run_repair") as repair, patch.object(run_provider_proof, "run_gateway") as gateway:
            run_provider_proof.standard_checks(args, Path("work"), {}, None)
            repair.assert_called_once()
            gateway.assert_not_called()
            args.checks = ["gatewayOnly"]
            run_provider_proof.standard_checks(args, Path("work"), {}, None)
            gateway.assert_called_once()
        self.assertIs(consume_release.run_gateway, gateway_process.run_gateway)

    def test_missing_wrong_extra_and_duplicate_results_fail_closed(self):
        check = run_provider_proof.verify_checks
        valid = dict(passed=True, stage="complete", cleanup=True, messages=dict(deployment="repair"))
        for expected, actual in [(["repair"], {}), (["repair", "repair"], {"repair": valid}),
                                (["repair"], {"repair": valid, "members": {}}),
                                (["gatewayOnly"], {"gatewayOnly": valid}),
                                (["repair"], {"repair": dict(valid, cleanup=False)}),
                                (["members"], {"members": dict(passed=True, users=2, receipts=2)}),
                                (["personal"], {"personal": dict(stage="setup", upstreamCalls=5)})]:
            with self.subTest(expected=expected), self.assertRaises(run_provider_proof.ProofFailure):
                check(expected, actual)
        row = {"repair": valid}
        check(["repair"], row)
        self.assertEqual(["repair"], row["completed"])

    def test_java_exit_and_fresh_receipt_are_both_required(self):
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            process = Mock()
            process.wait.return_value = 0
            receipt = work / "result.json"
            with self.assertRaises(FileNotFoundError):
                gateway_process.finished(process, work, {}, "current", "independent")
            valid = dict(runId="current", passed=True, stage="complete", cleanup=True,
                         messages=dict(deployment="independent", stage="complete"))
            for code, changes in [(0, dict(runId="stale")), (1, {}), (2, {}), (0, dict(passed=False)),
                                  (0, dict(stage="accounting")), (0, dict(cleanup=False)), (0, dict(messages={})),
                                  (0, dict(messages=dict(deployment="mixed", stage="complete")))]:
                with self.subTest(code=code, changes=changes):
                    process.wait.return_value = code
                    gateway_process.private_json(receipt, dict(valid, **changes))
                    result = {}
                    with self.assertRaises(RuntimeError):
                        gateway_process.finished(process, work, result, "current", "independent")
                    self.assertFalse(result.get("passed"))
            gateway_process.private_json(receipt, valid)
            gateway_process.finished(process, work, {}, "current", "independent")

    def test_shared_origin_waits_for_one_execution_and_seals_only_on_clean_exit(self):
        for mode in ("skip", "repeat", "cleanup-failure", "success"):
            with self.subTest(mode=mode), tempfile.TemporaryDirectory() as directory, ExitStack() as stack:
                work = Path(directory)
                gate = SimpleNamespace(directory=work, admin_url="https://localhost", certificate=work/"server.pem")
                (work/"origin.p12").touch()
                args = SimpleNamespace(gateway_cli=Path(sys.executable))
                result = {"redis": {}}
                stack.enter_context(patch.object(gateway_process.subprocess, "run"))
                child = stack.enter_context(patch.object(gateway_process.subprocess, "Popen")).return_value
                child.poll.return_value = None
                child.wait.return_value = 0
                stack.enter_context(patch.object(gateway_process, "stop_process"))
                with self.assertRaises(RuntimeError) if mode != "success" else ExitStack():
                    with patch.object(gateway_process, "wait_signal", return_value={"port": 1234}), \
                            gateway_process.native_origin(args, work, gate, "builtin", "marker", "token", result) as (url, run):
                        self.assertEqual(url, "https://127.0.0.1:1234/v1/messages")
                        self.assertFalse((work/"start.json").exists())
                        if mode != "skip":
                            run(worker="local", api=SimpleNamespace(key="key"), consumer="user")
                            start = json.loads((work/"start.json").read_text())
                            self.assertEqual(start["workerId"], "local")
                            if mode == "repeat":
                                run()
                            if mode == "cleanup-failure":
                                raise RuntimeError("cleanup")
                            gateway_process.private_json(work/"result.json", dict(runId=start["runId"], passed=True,
                                cleanup=True, stage="complete", messages=dict(deployment="builtin", stage="complete")))
                self.assertEqual((work/"sealed.json").exists(), mode == "success")
                self.assertEqual(result["native"]["cleanup"], mode == "success")

    def test_host_exit_and_stale_signals_fail_even_if_file_exists(self):
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            gateway_process.private_json(work/"ready.json", dict(runId="other"))
            process, host = Mock(), Mock()
            process.poll.return_value = None
            host.poll.return_value = 1
            with self.assertRaisesRegex(RuntimeError, "Host exited"):
                gateway_process.wait_signal(process, work, "ready.json", "current", 1, host)
            with self.assertRaisesRegex(RuntimeError, "Unrelated"):
                gateway_process.wait_signal(process, work, "ready.json", "current", 1)

    def test_exit_before_shutdown_handoff_cannot_be_a_success(self):
        with tempfile.TemporaryDirectory() as directory:
            for code in (0, 1, -9):
                process = Mock()
                process.poll.return_value = code
                with self.assertRaises(RuntimeError):
                    gateway_process.wait_signal(process, Path(directory), "done.json", "run", 1)


class AdapterRelayTest(unittest.TestCase):
    def routes(self):
        resources = self.enterContext(ExitStack())
        listener = resources.enter_context(socket.socket())
        listener.bind(("127.0.0.1", 0))
        listener.listen()
        listener.settimeout(3)
        relay = resources.enter_context(adapter_relay(listener.getsockname()[1]))

        def connect():
            sender = resources.enter_context(socket.create_connection(relay.server_address, timeout=3))
            receiver = resources.enter_context(listener.accept()[0])
            receiver.settimeout(3)
            sender.sendall(b"a")
            self.assertEqual(receiver.recv(1), b"a")
            return sender, receiver

        selected, upstream = connect()
        relay.select_only()
        other, peer = connect()
        connect()
        return relay, selected, upstream, other, peer, connect

    def test_cut_is_physical_and_only_affects_the_selected_connection(self):
        relay, selected, upstream, other, peer, connect = self.routes()
        relay.disconnect()
        self.assertEqual(selected.recv(1), b"")
        self.assertEqual(upstream.recv(1), b"")
        peer.sendall(b"b")
        self.assertEqual(other.recv(1), b"b")
        relay.resume.set()
        connect()
        self.assertEqual(relay.connections, 4)

    def test_silent_loss_drains_bytes_without_closing_either_end(self):
        for mode in ("idle", "drop-downstream", "blackhole"):
            with self.subTest(mode=mode):
                relay, client, adapter, other, peer, connect = self.routes()
                relay.observe(mode)
                for endpoint in client, adapter:
                    endpoint.settimeout(.35)
                client.sendall(b"up")
                adapter.sendall(b"down")
                if mode == "blackhole":
                    self.assertRaises(socket.timeout, adapter.recv, 2)
                else:
                    self.assertEqual(adapter.recv(2), b"up")
                if mode != "idle":
                    self.assertRaises(socket.timeout, client.recv, 4)
                else:
                    self.assertEqual(client.recv(4), b"down")
                self.assertFalse(relay.ended.is_set())
                peer.sendall(b"a")
                self.assertEqual(other.recv(1), b"a")
                self.assertEqual(relay.evidence()["receivedBytes"], {"upstream": 2, "downstream": 4})
                self.assertEqual(relay.evidence()["droppedBytes"],
                                 {"upstream": 2 if mode == "blackhole" else 0, "downstream": 0 if mode == "idle" else 4})
                client.shutdown(socket.SHUT_WR)
                self.assertTrue(relay.ended.wait(2))
                self.assertEqual(relay.evidence()["firstEndFrom"], "gateway")
                if mode != "idle":
                    check_silent_loss(relay.evidence())
                relay.resume.set()
                connect()
                self.assertEqual(relay.connections, 4)

    def test_adapter_close_is_distinct_from_liveness_failure(self):
        relay, _, adapter, *_ = self.routes()
        relay.observe("blackhole")
        adapter.shutdown(socket.SHUT_WR)
        self.assertTrue(relay.ended.wait(2))
        self.assertEqual(relay.evidence()["firstEndFrom"], "adapter")
        with self.assertRaises(ProofFailure):
            check_silent_loss(relay.evidence())

    def test_silence_needs_bytes_in_the_affected_direction(self):
        relay, client, _, *_ = self.routes()
        relay.observe("drop-downstream")
        client.shutdown(socket.SHUT_WR)
        self.assertTrue(relay.ended.wait(2))
        with self.assertRaises(ProofFailure):
            check_silent_loss(relay.evidence())


class HostArtifactTest(unittest.TestCase):
    def test_cli_digest_checked_before_extraction_and_only_selected_launcher_used(self):
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            archive = work / "xa-llm-check.zip"
            with zipfile.ZipFile(archive, "w") as bundle:
                bundle.writestr("xa-llm-check/bin/xa-llm-check", b"test launcher")
            for path, digest in ((None, "a"*64), (archive, "b"*64)):
                with self.assertRaisesRegex(ValueError, "Java CLI"):
                    consume_release.install_cli(path, digest, work)
                self.assertFalse((work / "cli").exists())
            launcher = consume_release.install_cli(archive, file_digest(archive), work)
            self.assertEqual(launcher.read_bytes(), b"test launcher")
            self.assertTrue(launcher.stat().st_mode & 0o100)

    def test_bad_release_archive_leaves_only_a_safe_stage(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            args = SimpleNamespace(assets=root, output=root / "out", version="4.19.0", commit="a" * 40, phase="standalone")
            archive = root / consume_release.kit.host_name(args.version)
            archive.write_bytes(b"synthetic-private-input")
            sidecar = archive.with_name(archive.name + ".sha256")
            sidecar.write_text("invalid")
            with self.assertRaisesRegex(ValueError, "sidecar"):
                consume_release.consume(args)
            args.output = root / "bad-zip"
            sidecar.write_text(f"{consume_release.kit.file_hash(archive)}  {archive.name}")
            with self.assertRaises(zipfile.BadZipFile):
                consume_release.consume(args)
            self.assertEqual({"passed": False, "stage": "verify-release-assets"},
                             json.loads((args.output / "dual/summary.json").read_text()))
            self.assertFalse((args.output / "release-proof.json").exists())

    def test_install_precondition_failure_retains_diagnostics_without_exception_text(self):
        with tempfile.TemporaryDirectory() as temp:
            out = Path(temp)
            (out / "dual").mkdir()
            with patch.object(consume_release.kit, "need", side_effect=ValueError("synthetic-private-input")):
                with self.assertRaises(ValueError):
                    consume_release.installed_proof(SimpleNamespace(output=out), out, {})
            summary = json.loads((out / "dual/summary.json").read_text())
            self.assertEqual({"passed": False, "stage": "install", "providers": {}, "redis": {}}, summary)
            self.assertFalse((out / "release-proof.json").exists())

    def test_compose_uses_only_ports_and_slots_from_host_config(self):
        config = json.loads((Path(__file__).resolve().parents[1] / "worker-host/worker.example.json").read_text())
        config["providers"]["provider-a"].update(maxParallel=1, apiKeys="private")
        self.assertEqual({"CHAT_SMALL_PORT": "8080", "CHAT_SMALL_SLOTS": "1",
                         "CHAT_LARGE_PORT": "8081", "CHAT_LARGE_SLOTS": "1"}, compose_environment(config))

        instance = config["providers"]["provider-b"]
        expected = compose_environment(config)
        config["apiProviders"] = {"local": {"endpoint": instance.pop("endpoint")}}
        instance["apiProvider"] = "local"
        self.assertEqual(expected, compose_environment(config))
        instance["apiProvider"] = "missing"
        with self.assertRaises(ValueError):
            compose_environment(config)

    def test_candidate_copies_verified_bytes_and_checks_both_hashes(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            archive = root / "preview.zip"
            files = {"llm-worker.jar": b"candidate", "worker.example.json": b"{}"}
            hashes = {"chat-worker/" + name: hashlib.sha256(value).hexdigest() for name, value in files.items()}
            with zipfile.ZipFile(archive, "w") as bundle:
                prefix = "xa-mass-scenario-preview-0.1.0-preview/"
                bundle.writestr(prefix + "preview-manifest.json", json.dumps({"gitCommit": "a"*40, "sha256": hashes}))
                for name, value in files.items():
                    bundle.writestr(prefix + "chat-worker/" + name, value)
            receipt = root / "archive.json"
            receipt.write_text(json.dumps({"passed": True, "gitCommit": "a"*40, "archiveSha256": file_digest(archive), "producerAttempt": 2}))
            stage(archive, receipt, root / "candidate")
            origin = {"sha256": {n: hashes["chat-worker/" + n] for n in files}, "sdkProducerAttempt": 1,
                      "sdk": {"archiveSha256": "b"*64, "gitCommit": "a"*40}}
            receipt.write_text(json.dumps(dict(json.loads(receipt.read_text()), hostBuild=origin)))
            stage(archive, receipt, root / "from-sdk")
            identity = json.loads((root / "from-sdk/manifest.json").read_text())
            self.assertEqual((identity["sdkArchiveSha256"], identity["sdkProducerAttempt"]), ("b"*64, 1))
            for name, value in files.items():
                self.assertEqual(value, (root / "candidate" / name).read_bytes())
            with archive.open("ab") as stream:
                stream.write(b"tampered")
            with self.assertRaisesRegex(ValueError, "identity"):
                stage(archive, receipt, root / "reject")


class RecoveryEvidenceTest(unittest.TestCase):
    def test_error_and_reuse_need_distinct_matching_evidence(self):
        def exercise(*, status=503, worker="gamma", requests=1, message="next", outcome="complete"):
            def turn(model, messages, **kw):
                if "on_headers" not in kw:
                    return dict(workerId="gamma", messageId="first", httpStatus=status, chunks=0,
                                firstDataMillis=None, outcome="incomplete", reason="upstream_failed")
                fresh = dict(workerId=worker, messageId=message, textSha256=prompt_hash("新的执行。"), outcome=outcome)
                kw["on_headers"](fresh)
                return fresh

            chat = SimpleNamespace(turn=turn, worker_ids={LARGE_MODEL: {"gamma"}})
            original = dict(requests=requests, streamId="old")
            large = SimpleNamespace(plan=lambda *a, **kw: None, receipt=lambda _: original,
                                    await_state=lambda _, state: original if state == "error" else
                                    dict(requests=1, streamId="new"))
            small = SimpleNamespace(receipt=lambda _: {})
            return recovery_pair(chat, "synthetic", "http503", {}, control=(small, large))

        self.assertEqual(exercise()["httpStatus"], 503)
        for bad in (dict(status=502), dict(worker="other"), dict(requests=2),
                    dict(message="first"), dict(outcome="incomplete")):
            with self.subTest(bad=bad), self.assertRaises(ProofFailure):
                exercise(**bad)


class ProviderIdleGapsTest(unittest.TestCase):
    def test_separate_turns_and_deltas_without_retrying_observed_deadlines(self):
        evidence, prompts = {}, []
        clock = 0

        def sleep(seconds):
            nonlocal clock
            clock += seconds + .01

        def invoke(prompt):
            prompts.append(prompt)
            return dict(workerId="preview-worker", reason="deadline")

        counts = [value for step in range(9) for value in (step * 3, 17)]
        with patch("run_provider_proof.await_idle", side_effect=counts), \
                patch("run_provider_proof.time.monotonic", side_effect=lambda: clock), \
                patch("run_provider_proof.time.sleep", side_effect=sleep):
            provider_idle_gaps(evidence, {"a": "first", "b": "second"}, "a", {"preview-worker"},
                               "private-input", invoke)
        rows = evidence["providerIdleGaps"]["a"]
        self.assertEqual([0, 5500, 0, 6500, 0, 8000, 0, 11000], [r["plannedGapMillis"] for r in rows])
        self.assertEqual([0, 5510, 0, 6510, 0, 8010, 0, 11010], [r["actualGapMillis"] for r in rows])
        self.assertTrue(all(r["providerPromptTokens"] == 3 and r["reason"] == "deadline" for r in rows))
        self.assertEqual(8, len(prompts))
        self.assertEqual(8, len(set(prompts)))
        self.assertNotIn("private-input", json.dumps(evidence))

    def test_idle_gap_failures_keep_the_failed_sample(self):
        for cause, counts, worker, message in (
            ("upstream_io", [0, 0, 0, 0], "preview-worker", "Provider failure"),
            ("upstream_eof", [0, 0, 5, 0], "preview-worker", "Provider failure"),
            (None, [7, 0, 7, 0], "preview-worker", "No real Provider work"),
            (None, [7, 0, 8, 1], "preview-worker", "other Provider"),
            (None, [0, 0, 5, 0], "wrong", "binding"),
        ):
            with self.subTest(cause=cause, counts=counts, worker=worker):
                outcome = dict(workerId="preview-worker", reason="upstream_failed" if cause else None)
                evidence = {}
                with patch("run_provider_proof.await_idle", side_effect=counts), \
                        self.assertRaisesRegex(ProofFailure, message):
                    provider_idle_gaps(evidence, {"a": "first", "b": "second"}, "a", {worker}, "marker",
                                       lambda prompt: outcome, (0,))
                row, = evidence["providerIdleGaps"]["a"]
                self.assertEqual(outcome["reason"], row["reason"])
                self.assertEqual(counts[2] - counts[0], row["providerPromptTokens"])
