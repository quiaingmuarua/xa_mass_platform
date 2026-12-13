"""No network, SSH or staging credentials in CI."""
from contextlib import nullcontext
import hashlib
import io
import json
from pathlib import Path
import sys
from types import SimpleNamespace
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "client/src"))
from xa_llm import Client, ProtocolError
from public_baseline import A, B, ProofFailure, digest, measure, parse_metrics, read_metrics, summarize, verify_activity


def response(worker="a", checksum=None, terminal="complete"):
    frames = [("trace", dict(stage="admitted", atMs=2)),
              ("trace", dict(stage="worker_bound", atMs=22, workerId=worker)),
              ("trace", dict(stage="upstream_started", atMs=41, workerId=worker, provider="provider-a")),
              ("data", dict(seq=1, data="秘密"))]
    if terminal == "complete":
        frames.append(("complete", dict(workerId=worker, lastSeq=1, bytes=6,
                       sha256=checksum or hashlib.sha256("秘密".encode()).hexdigest())))
    elif terminal:
        frames.append(("error", {"reason": terminal}))
    stream = io.BytesIO("".join(f"event: {kind}\ndata: {json.dumps(data)}\n\n" for kind, data in frames).encode())
    stream.headers = SimpleNamespace(get_content_type=lambda: "text/event-stream")
    stream.getheader = lambda name: "test-message"
    return stream


class PublicBaselineTest(unittest.TestCase):
    def test_metrics_never_reuse_an_expired_http_socket(self):
        with patch("public_baseline.http.client.HTTPConnection") as connect:
            for i in (1, 2):
                stream = io.BytesIO(b"llamacpp:prompt_tokens_total 42\nllamacpp:requests_processing 0\n"
                                    b"llamacpp:requests_deferred 0\n")
                stream.status = 200
                connect.return_value.getresponse.return_value = stream
                self.assertEqual(read_metrics(8080), (42, 0, 0))
                self.assertEqual(connect.call_count, i)
                self.assertEqual(connect.return_value.close.call_count, i)

    def execute(self, row, stream, stop=False):
        client = Client("https://example.invalid", "fixture-key")
        with patch.object(client, "_request", side_effect=[nullcontext(stream), nullcontext(None)]) as calls:
            measure(client, {digest("a"): A}, row, [{"role":"user", "content":"private"}], stop)
        if stop:
            self.assertEqual([c.args[0] for c in calls.call_args_list], ["POST", "DELETE"])
        for forbidden in ("fixture-key", "秘密", "private", '"a"'):
            self.assertNotIn(forbidden, json.dumps(row, ensure_ascii=False))

    def test_verified_binding_and_no_content(self):
        row = {"model": A}
        self.execute(row, response())
        self.assertEqual(row["bindingMillis"], 20)
        self.assertTrue(row["receiptVerified"])
        self.assertEqual(row["workerIdSha256"], digest("a"))

    def test_bad_receipt_disconnect_and_wrong_executor(self):
        for stream, error in ((response(checksum="0"*64), ProtocolError), (response(terminal=None), ProtocolError),
                              (response(worker="unexpected"), ProofFailure)):
            with self.assertRaises(error):
                self.execute({"model": A}, stream)

    def test_cancel_response_does_not_replace_actual_terminal(self):
        for reason in ("complete", "cancelled", "deadline"):
            row = {"model": A}
            self.execute(row, response(terminal=reason), stop=True)
            self.assertEqual(row["terminal"], reason)
            self.assertEqual(row["stopAfterBytes"], 6)

    def test_absent_and_interfering_metrics_cannot_prove_work(self):
        with self.assertRaises(ProofFailure):
            parse_metrics([b"llamacpp:prompt_tokens_total 1"])
        batch = {"turns": [dict(model=A, workerIdSha256="worker", provider="provider-a")]}
        for deltas, valid in (((0, 0), False), ((1, 1), False), ((1, 0), True), ((-1, 0), False)):
            verify_activity(batch, {A: 1, B: 0}, {A: 1+deltas[0], B: deltas[1]})
            self.assertEqual(batch["verifiedWork"], valid)

    def test_unbound_and_missing_first_data_keep_distinct_denominators(self):
        rows = [{"model": A, "admitted": False, "terminal": "rejected"},
                {"model": A, "admitted": True, "terminal": "execution", "stages":{"admitted":1}},
                {"model": A, "admitted": True, "workerIdSha256":"id", "firstDataMillis":123,
                 "receiptVerified":True, "terminal":"complete"}]
        stats = summarize([{"case":"short","turns":rows}])["short"][A]
        self.assertEqual(stats["admissionRate"], 2/3)
        self.assertEqual(stats["bindingRate"], .5)
        self.assertEqual(stats["completionRate"], .5)
        self.assertEqual(stats["firstDataMillis"], dict(n=1, p50=123, p95=123, max=123))
        self.assertEqual(stats["failures"]["admitted/execution"], 1)
