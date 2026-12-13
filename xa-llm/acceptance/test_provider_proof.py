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
from unittest.mock import patch
import zipfile

import consume_release
from adapter_relay import adapter_relay
from run_provider_proof import (ProofFailure, check_chat_events, check_provider_stream, check_silent_loss,
                                frames as sse_frames, provider_idle_gaps)
from candidate_host import digest as file_digest, stage
sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "providers"))
from local_providers import compose_environment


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
    def test_bad_release_archive_leaves_only_a_safe_stage(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            args = SimpleNamespace(assets=root, output=root / "out", version="4.19.0", commit="a" * 40)
            (root / consume_release.kit.host_name(args.version)).write_bytes(b"synthetic-private-input")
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


class Stream(io.BytesIO):
    status = 200

    def __init__(self, *frames):
        super().__init__("\n\n".join((*frames, "")).encode("utf-8") + b"\n")
        self.headers = Message()
        self.headers["Content-Type"] = "text/event-stream"
        self.headers["X-XA-Message-Id"] = "proof-item"


def chat_frame(event, payload):
    return f"event: {event}\ndata: {json.dumps(payload, ensure_ascii=False)}"


ADMITTED = chat_frame("trace", {"stage": "admitted", "atMs": 1})
BOUND = chat_frame("trace", {"stage": "worker_bound", "atMs": 2, "workerId": "preview-worker"})


def verified_chat(*frames):
    events = ((kind, json.loads(raw)) for kind, raw in sse_frames(Stream(ADMITTED, BOUND, *frames)))
    return check_chat_events(events, {"preview-worker"}, time.monotonic(), provider_id="provider-a")


class ProviderIdleGapsTest(unittest.TestCase):
    def test_separate_turns_and_deltas_without_retrying_observed_deadlines(self):
        evidence, prompts = {}, []
        clock = 0

        def sleep(seconds):
            nonlocal clock
            clock += seconds + .01

        def invoke(prompt):
            prompts.append(prompt)
            return verified_chat(chat_frame("error", {"reason": "deadline"}))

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
            ("upstream_io", [0, 0, 0, 0], "preview-worker", "transport"),
            ("upstream_eof", [0, 0, 5, 0], "preview-worker", "transport"),
            (None, [7, 0, 7, 0], "preview-worker", "No real Provider work"),
            (None, [7, 0, 8, 1], "preview-worker", "other Provider"),
            (None, [0, 0, 5, 0], "wrong", "binding"),
        ):
            with self.subTest(cause=cause, counts=counts, worker=worker):
                failure = {"stage": "worker_failure", "atMs": 3, "workerId": "preview-worker",
                           "provider": "provider-a", "cause": cause}
                frames = [chat_frame("trace", failure)] if cause else []
                outcome = verified_chat(*frames, chat_frame("error", {"reason": "upstream_failed"}))
                evidence = {}
                with patch("run_provider_proof.await_idle", side_effect=counts), \
                        self.assertRaisesRegex(ProofFailure, message):
                    provider_idle_gaps(evidence, {"a": "first", "b": "second"}, "a", {worker}, "marker",
                                       lambda prompt: outcome, (0,))
                row, = evidence["providerIdleGaps"]["a"]
                self.assertEqual("upstream_failed", row["reason"])
                self.assertEqual(counts[2] - counts[0], row["providerPromptTokens"])


class ProviderProofTest(unittest.TestCase):
    def test_provider_stream_requires_both_text_and_a_terminal_marker(self):
        delta = 'data: {"choices":[{"delta":{"content":"hello"}}]}'
        self.assertEqual(1, check_provider_stream(Stream(": ping", delta, "data: [DONE]")))
        for stream in (Stream(delta), Stream("data: [DONE]")):
            with self.subTest(stream=stream.getvalue()), self.assertRaisesRegex(ProofFailure, "text and DONE"):
                check_provider_stream(stream)

    def test_chat_completion_checks_utf8_bytes_sha256_and_preview_worker(self):
        data = chat_frame("data", {"seq": 1, "data": "你好"})
        content = "你好".encode("utf-8")
        receipt = {"lastSeq": 1, "bytes": len(content), "sha256": hashlib.sha256(content).hexdigest(),
                   "workerId": "preview-worker"}
        verdict = verified_chat(data, chat_frame("complete", receipt))
        self.assertEqual(("complete", 1, 6, "preview-worker"),
                         (verdict["outcome"], verdict["chunks"], verdict["bytes"], verdict["workerId"]))
        for field, bad_value in (("lastSeq", 2), ("bytes", 2), ("sha256", "0" * 64), ("workerId", "other-worker")):
            with self.subTest(field=field), self.assertRaisesRegex(ProofFailure, "receipt disagrees"):
                verified_chat(data, chat_frame("complete", dict(receipt, **{field: bad_value})))

    def test_chat_distinguishes_observed_incomplete_turn_from_bad_stream(self):
        data = chat_frame("data", {"seq": 1, "data": "prefix"})
        for reason in ("deadline", "upstream_failed"):
            with self.subTest(reason=reason):
                verdict = verified_chat(data, chat_frame("error", {"reason": reason}))
                self.assertEqual(("incomplete", reason, 1), (verdict["outcome"], verdict["reason"], verdict["chunks"]))
        with self.assertRaisesRegex(ProofFailure, "without a terminal event"):
            verified_chat(data)
        with self.assertRaisesRegex(ProofFailure, "out of sequence"):
            verified_chat(chat_frame("data", {"seq": 3, "data": "prefix"}))
        with self.assertRaisesRegex(ProofFailure, "Unexpected Chat terminal other"):
            verified_chat(data, chat_frame("error", {"reason": "receipt"}))

    def test_chat_failure_trace_keeps_status_without_counting_it_as_content(self):
        response = {"stage": "upstream_response", "atMs": 20, "workerId": "preview-worker",
                    "provider": "provider-a", "status": 503}
        failure = {"stage": "worker_failure", "atMs": 20, "workerId": "preview-worker",
                   "provider": "provider-a", "cause": "http_status"}
        terminal = chat_frame("error", {"reason": "upstream_failed"})
        result = verified_chat(chat_frame("trace", response), chat_frame("trace", failure), terminal)
        self.assertEqual((0, 503, "http_status"),
                         (result["chunks"], result["trace"]["upstream_response"]["status"],
                          result["trace"]["worker_failure"]["cause"]))
        for field, bad_value in (("provider", "provider-b"), ("workerId", "other-worker")):
            with self.subTest(field=field), self.assertRaisesRegex(ProofFailure, "different Worker or Provider"):
                verified_chat(chat_frame("trace", dict(response, **{field: bad_value})), terminal)
        with self.assertRaisesRegex(ProofFailure, "malformed or duplicate"):
            verified_chat(chat_frame("trace", dict(response, streamId="private-token")), terminal)


if __name__ == "__main__":
    unittest.main()
