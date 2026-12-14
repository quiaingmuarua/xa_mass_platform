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

from public_baseline import A, B, ProofFailure, digest, measure, parse_metrics, read_metrics, summarize, verify_activity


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

    def test_closed_reader_never_claims_a_worker_terminal(self):
        row = {"model": A}
        def observe(*args, **kwargs):
            kwargs["on_text"]("private")
            self.assertTrue(kwargs["stop"]())
            return dict(workerId="worker", outcome="closed", httpStatus=200, responseMillis=12,
                        firstDataMillis=18, elapsedMillis=19, chunks=1, bytes=7)
        with patch("public_baseline.sdk_measure", side_effect=observe):
            measure(None, {digest("worker"): [A]}, row, [], True)
        self.assertFalse(row["complete"])
        self.assertEqual(row["terminal"], "closed")
        self.assertEqual(row["workerIdSha256"], digest("worker"))
        self.assertNotIn("private", json.dumps(row))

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
                 "complete":True, "terminal":"complete"}]
        stats = summarize([{"case":"short","turns":rows}])["short"][A]
        self.assertEqual(stats["admissionRate"], 2/3)
        self.assertEqual(stats["bindingRate"], .5)
        self.assertEqual(stats["completionRate"], .5)
        self.assertEqual(stats["firstDataMillis"], dict(n=1, p50=123, p95=123, max=123))
        self.assertEqual(stats["failures"]["admitted/execution"], 1)
