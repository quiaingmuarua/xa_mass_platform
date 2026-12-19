"""No network, SSH or staging credentials in CI."""
from contextlib import nullcontext
import hashlib
import io
import json
from pathlib import Path
import sys
from types import SimpleNamespace
import unittest
import tempfile
import public_baseline as baseline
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

    def fleet(self):
        def machine(name, rows):
            return dict(version="v", commit="c", jarSha256="same", models={w: [m] for w, p, n, m in rows},
                        sources={w: [name, p, n] for w, p, n, m in rows})
        a = machine("reference", [("1", "provider-a", 1, A), ("2", "provider-a", 2, A),
                                  ("3", "provider-b", 1, B)])
        b = machine("llm-lab-magpie", [(digest(p), p, 1, m.actual) for p, m in baseline.EXTERNAL.items()])
        runtime = dict(version="v", commit="c", models=a["models"] | b["models"], sources=a["sources"] | b["sources"])
        return runtime, a, b

    def test_staging_mixed_pair_pins_each_jar_and_direct_coordinate(self):
        runtime, host, lab = self.fleet()
        runtime.update(version="4.23.0", commit="new", jarSha256="newjar", archiveSha256="runtime")
        pair = dict(runtime={k: runtime[k] for k in ("version", "commit", "jarSha256", "archiveSha256")},
                    host=dict(version="v", commit="c", jarSha256="same"))
        for n in (1, 2):
            for machine in (runtime, lab):
                machine["models"]["d" + str(n)] = ["deepseek-flash"]
                machine["sources"]["d" + str(n)] = ["llm-lab-magpie", "deepseek-direct", n]
        baseline.verify_fleet(runtime, host, lab, pair, ["deepseek-direct"])
        for machine in (runtime, lab, host):
            old = machine["jarSha256"]
            machine["jarSha256"] = "wrong"
            with self.assertRaises(ProofFailure):
                baseline.verify_fleet(runtime, host, lab, pair, ["deepseek-direct"])
            machine["jarSha256"] = old
        with self.assertRaises(ProofFailure):
            baseline.verify_fleet(runtime, host, lab, pair, ["opencode-go-direct"])

    def test_verified_union_and_coordinates(self):
        runtime, host, lab = self.fleet()
        baseline.verify_fleet(runtime, host, lab)
        for faulty in ("missing", "coordinate", "duplicate", "misreported", "jar"):
            runtime, host, lab = self.fleet()
            if faulty == "missing":
                runtime["models"].pop("2")
            elif faulty == "coordinate":
                host["sources"]["2"] = host["sources"]["1"]
            elif faulty == "duplicate":
                key = next(iter(lab["sources"]))
                for k in ("sources", "models"):
                    lab[k]["1"] = lab[k].pop(key)
            elif faulty == "misreported":
                runtime["sources"]["2"] = ["other", "provider-a", 2]
            else:
                lab["jarSha256"] = "different"
            with self.subTest(faulty=faulty), self.assertRaises(ProofFailure):
                baseline.verify_fleet(runtime, host, lab)

    def test_external_response_is_not_proof_of_upstream_request(self):
        _, _, lab = self.fleet()
        with tempfile.TemporaryDirectory() as tmp, patch("public_baseline.snapshot", return_value={"lab": lab}), \
                patch("public_baseline.sdk_measure") as send:
            args = SimpleNamespace(output=Path(tmp), external=["github-copilot"])
            send.return_value = dict(outcome="complete", workerId="github-copilot", responseModel="copilot/claude-haiku-4.5")
            result = dict(pending=[])
            baseline.external_turns(args, None, result)
            self.assertFalse(result["pending"])
            self.assertEqual(result["external"][0]["expectedActualModel"], "claude-haiku-4.5")
            self.assertIsNone(result["external"][0]["upstreamRequestModel"])

    def test_external_turn_uses_one_exact_worker_and_reserves_attempt(self):
        _, _, lab = self.fleet()
        with tempfile.TemporaryDirectory() as tmp, patch("public_baseline.snapshot", return_value={"lab":lab}), \
                patch("public_baseline.sdk_measure") as send:
            provider = "google-free"
            args = SimpleNamespace(output=Path(tmp), external=[provider])
            send.return_value = dict(outcome="complete", responseModel="other", workerId=provider)
            result = dict(pending=[])
            baseline.external_turns(args, None, result)
            self.assertTrue(result["pending"])
            self.assertEqual(send.call_args.args[1], "gemini-3.1-flash-lite")
            self.assertIsNone(result["external"][0]["upstreamRequestModel"])
            self.assertEqual(send.call_args.args[3], {digest(provider)})
            self.assertEqual(send.call_args.kwargs["max_tokens"], 64)
            with self.assertRaises(FileExistsError):
                baseline.external_turns(args, None, result)
            send.assert_called_once()
