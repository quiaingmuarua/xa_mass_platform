"""Deterministic checks only. Never start a load campaign or use external endpoints here."""

import asyncio
from collections import Counter
import hashlib
import io
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import zipfile

import yaml

from capacity import challenge, challenge_metrics as metrics, challenge_report as publication
from capacity import history, provider, report, source, stage_report, stream_load
from capacity.workload import payload


class FixedLoad(unittest.TestCase):
    def test_matrix_and_shards(self):
        main = [s for s in challenge.plan(3) if s["config"] == "challenge"]
        self.assertEqual(sum(sum(s["rates"]) * 30 for s in main), 166500)
        self.assertEqual(len({s["rates"][0] for s in main}), 3)
        self.assertEqual(len(challenge.plan(3)), 9)
        self.assertEqual(challenge.plan(1, "stream-1000")[0]["rates"], [1000])
        for rate in (*challenge.RATES, 1250):
            shards = [list(stream_load.arrivals(n, rate, 5, 30)) for n in range(4)]
            for shard in shards:
                counts = Counter(model for _, _, model in shard)
                self.assertLessEqual(abs(counts["model-a"] - counts["model-b"]), 1)
            rows = sorted(r for shard in shards for r in shard)
            self.assertEqual(len(rows), 30 * rate)
            for i, row in enumerate(rows):
                self.assertEqual(row, (i, 5 + i / rate, stream_load.MODELS[i % 2]))

    def test_late_is_accounted_without_resubmission(self):
        self.assertEqual(stream_load.refusal(0.101, 128), "late")
        self.assertEqual(stream_load.refusal(0.05, 128), "refused")
        self.assertIsNone(stream_load.refusal(0.01, 127))
        job = dict(start=1, end=2, nonce="x", index=1, loads=[dict(rate=100)])
        rows = asyncio.run(stream_load.batch(1, None, None, job))
        self.assertEqual(Counter(r["outcome"] for r in rows), {"late": 25})

    def test_payload_and_timing(self):
        p = provider.PROFILES[provider.SHORT_STREAM]
        self.assertEqual([p["firstMs"] + i * 1000 / p["hz"] for i in range(provider.count(p))], [1, 5])
        self.assertEqual(p["durationMs"], 8)
        b = payload("x" * 36, "model-a", provider.SHORT_STREAM, "normal")
        self.assertEqual(len(json.dumps(b, separators=(",", ":")).encode()), 1024)

    def test_stream_order_digest_and_truncation(self):
        text = lambda i: hashlib.sha256(f"test:{i}".encode()).hexdigest()
        frames = [
            provider.frame(
                "message_start",
                message=dict(id="msg_test", model="model-a", role="assistant", type="message"),
            ),
            provider.frame("content_block_start", index=0, content_block=dict(type="text", text="")),
            *(
                provider.frame("content_block_delta", index=0, delta=dict(type="text_delta", text=text(i)))
                for i in range(2)
            ),
            provider.frame("content_block_stop", index=0),
            provider.frame("message_delta", delta=dict(stop_reason="end_turn")),
            provider.frame("message_stop"),
        ]

        async def read(parts):
            content = asyncio.StreamReader()
            row = dict(model="model-a", cid="test", deltas=0, bytes=0, events=0, outcome="incomplete")
            task = asyncio.create_task(stream_load.stream(content, row))
            data = b"".join(parts).replace(b"\n", b"\r\n")
            for i in range(0, len(data), 13):
                content.feed_data(data[i : i + 13])
                await asyncio.sleep(0)
            content.feed_eof()
            await task
            return row["outcome"]

        self.assertEqual(asyncio.run(read(frames)), "complete")
        self.assertEqual(asyncio.run(read(frames[:-1])), "incomplete")
        self.assertEqual(asyncio.run(read(frames[:4] + [provider.frame("error", error={})])), "sse_error")
        for parts in (frames[1:], frames[:2] + frames[2:4][::-1] + frames[4:], frames + frames[-1:]):
            with self.assertRaises(ValueError):
                asyncio.run(read(parts))


class Evidence(unittest.TestCase):
    def test_provenance_and_receipt(self):
        row = dict(
            cid="a",
            mid="m",
            worker="w",
            input=1024,
            profile=provider.SHORT_STREAM,
            model="model-a",
            outcome="complete",
            events=7,
        )
        origin = dict(
            model="model-a", input=1024, provider="left", outcome="complete", concurrent=1, events=7, deltas=2
        )
        log = "Messages verified messageId=m model=model-a workerId=w upstreamStatus=200 bytes=1024\n"

        def check(rows, text=log, observed=origin):
            return report.reconcile(
                rows, {"a": observed}, text, {"w": ("left", 1, ["model-a"])}, challenge.TOPOLOGY
            )["errors"]

        self.assertFalse(check([row]))
        self.assertIn("missingReceipt", check([row], ""))
        self.assertIn("uncorrelatedReceipt", check([row], log + log))
        self.assertIn("duplicateMessage", check([row, dict(row, cid="b")]))
        self.assertIn("wrongProvider", check([row], observed=dict(origin, provider="right")))
        self.assertIn("wrongWorker", check([dict(row, worker="foreign")]))
        self.assertIn("overlapBeyondSlots", check([row], observed=dict(origin, concurrent=33)))
        self.assertIn("unmatchedUpstream", check([]))
        self.assertIn("duplicateCall", check([row, row]))

    def test_ingress_and_error_evidence(self):
        probes = metrics.ingress("a 429 - REJECTED\nb 429 429 PASSED\n- 200 200 -")
        for cid, cause in (("a", "gateway_429"), ("b", "runtime_429")):
            self.assertEqual(metrics.outcome(dict(outcome="http_429", gateway=probes[cid])), cause)
        with self.assertRaises(ValueError):
            metrics.ingress("a 200 200 PASSED\na 200 200 PASSED")
        self.assertEqual(metrics.outcome(dict(outcome="http_504", mid="m")), "http_504_no_binding_observed")
        self.assertEqual(metrics.outcome(dict(outcome="client_timeout")), "client_timeout")
        self.assertEqual(metrics.outcome(dict(outcome="incomplete", wireAt=1)), "unknown_submission")
        self.assertEqual(metrics.outcome(dict(outcome="incomplete", head=1)), "stream_eof")

    def test_window_includes_warmup_excludes_drain(self):
        def success(t, stop):
            return dict(
                cid=str(t),
                outcome="complete",
                events=7,
                deltas=2,
                bytes=128,
                planned=t,
                start=t,
                wireAt=t,
                stop=stop,
                end=stop,
            )

        rows = [
            success(0, 1),
            success(0.5, 1.2),
            success(1, 2),
            dict(cid="y", outcome="refused", start=1.5, planned=1.5),
        ]
        m = report.stats(rows, {}, 1, 2)
        metrics.bucket(rows, {}, 1, 2, m, False)
        self.assertEqual((m["planned"], m["verifiedQps"], m["complete"], m["afterWindow"]), (2, 2, 1, 1))
        self.assertEqual(m["completionByMs"]["1000"], 0.5)
        self.assertEqual(metrics.timeline(rows, {}, 1, 2)[0]["counts"]["complete"], 2)
        self.assertNotIn("admitted", m)

    def test_priority_and_missing_repetitions(self):
        m = dict(attainment=0.99, cohortSuccess=1, rejectRate=0)
        self.assertEqual(metrics.classify(m, {}, []), "achieved")
        self.assertEqual(metrics.classify(dict(m, attainment=0.989), {}, []), "below_target")
        self.assertEqual(metrics.classify(dict(m, cohortSuccess=0.99), {}, []), "below_target")
        m.update(rejectRate=0.1)
        self.assertEqual(metrics.classify(m, {}, []), "saturated")
        self.assertEqual(metrics.classify(m, {}, ["sampling"]), "invalid")
        self.assertEqual(metrics.classify(m, dict(duplicate=True), ["sampling"]), "failed")
        self.assertIsNone(publication.spread([3, None])["median"])
        self.assertEqual(publication.spread([1, 2, 3])["median"], 2)

    def test_mixed_coverage_cleanup_and_credentials(self):
        spec = dict(plan=[dict(config="challenge", rates=[1000], rep=1)])
        windows = [
            dict(case=s, repetition=1, status="achieved")
            for s in ("direct-1250", "light-control", "sdk-control", "stream-1000")
        ]
        world = dict(
            monitorDisabled=True,
            cleanup=True,
            probes=[{}],
            rates=[1000],
            workerDigests=list(range(64)),
            redis=dict(positiveControl=True, complete=True, hitCounts={"key": 0}),
        )
        publication.validate(spec, [world], windows)
        for w, cases in (
            (dict(world, cleanup=False), windows),
            (world, windows[:-1]),
            (world, windows + windows[-1:]),
        ):
            with self.assertRaises(ValueError):
                publication.validate(spec, [w], cases)
        world["redis"]["hitCounts"]["key"] = 1
        with self.assertRaises(ValueError):
            publication.validate(spec, [world], windows)


class Publication(unittest.TestCase):
    def test_history_identity_and_seven_run_limit(self):
        row = dict(valid=3, measures={"verifiedQps": {"median": 200}})
        item = dict(
            event="schedule",
            runId="current",
            eligible=True,
            schemaVersion=1,
            cases={"stream-100": row},
            settingsSha256="version",
            machine=dict(cpu="A"),
        )
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp)
            self.assertEqual(publication.compare(item, path)["available"], 0)
            for n in range(10):
                publication.save(path / f"{n}.json", dict(item, runId=str(n)))
            publication.save(path / "a.json", dict(item, machine=dict(cpu="B")))
            publication.save(path / "b.json", dict(item, settingsSha256="another"))
            publication.save(path / "c.json", dict(item, event="workflow_dispatch"))
            result = publication.compare(item, path)
            self.assertEqual(result["skipped"]["configurationOrRunner"], 3)
            self.assertEqual(result["byCase"]["stream-100"]["runIds"], list("9876543"))
        with self.assertRaises(history.BadZipFile):
            history.record(b"invalid", {})

    def test_publisher_never_copies_traces_or_secrets(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for name in stage_report.FILES:
                (root / name).write_text("{}\n")
            (root / "trace.jsonl").write_text("private")
            publication.save(root / "reconciliation.json", dict(cleanup=True, privacy=True))
            publication.save(root / "summary.json", dict(commit="a", windows=1))
            publication.save(root / "run-record.json", dict(commit="a"))
            (root / "cases.jsonl").write_text('{"case":"a","repetition":1,"seconds":1}\n')
            (root / "timeline.jsonl").write_text('{"case":"a","rep":1,"second":1}\n')
            stage_report.stage(root, root / "safe", "success", "a")
            self.assertEqual({p.name for p in (root / "safe").iterdir()}, set(stage_report.FILES))
            with self.assertRaises(ValueError):
                stage_report.stage(root, root / "stale", "success", "b")
            (root / "timeline.jsonl").write_text('{"case":"a","rep":1,"second":2}\n')
            with self.assertRaisesRegex(ValueError, "timeline"):
                stage_report.check_windows(root, dict(windows=1))
            (root / "cases.jsonl").write_text('{"prompt":"xak_example"}')
            with self.assertRaisesRegex(ValueError, "aggregate content"):
                stage_report.stage(root, root / "unsafe", "success", "a")
            self.assertFalse((root / "unsafe" / "cases.jsonl").exists())

    def test_mismatched_source_receipt(self):
        commit = "2" * 40
        with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ, GITHUB_SHA=commit):
            path = Path(tmp)
            publication.save(
                path / "candidate.json",
                dict(gitCommit=commit, version="1.2.3", archives={"sdk": dict(sha256="1" * 64)}),
            )
            with self.assertRaisesRegex(ValueError, "Unexpected candidate commit"):
                source.verify(path, path, "wrong")
            with patch.object(source, "validate_build", return_value=dict(sdk={"archiveSha256": "x"})):
                with self.assertRaisesRegex(ValueError, "Different SDK producer"):
                    source.verify(path, path, commit)

    def test_artifact_belongs_to_the_scheduled_run(self):
        record = dict(runId="12", attempt="2", event="schedule", commit="sha")
        archive = io.BytesIO()
        with zipfile.ZipFile(archive, "w") as z:
            z.writestr("run-record.json", json.dumps(record))
        run = dict(id=12, run_attempt=2, head_sha="sha")
        self.assertEqual(history.record(archive.getvalue(), run), record)
        for key in run:
            with self.assertRaises(ValueError):
                history.record(archive.getvalue(), dict(run, **{key: "changed"}))

    def test_independent_schedule(self):
        root = Path(__file__).resolve().parents[2]
        job = yaml.safe_load((root / ".github/workflows/xa-llm-streaming-performance.yml").read_text())
        triggers = job.get("on", job.get(True))
        self.assertEqual(set(triggers), {"schedule", "workflow_dispatch"})
        self.assertEqual(triggers["schedule"][0]["cron"], "23 21 * * *")
        self.assertIn("XA_LLM_STREAMING_PERFORMANCE_ENABLED", job["jobs"]["challenge"]["if"])
        self.assertIn("refs/heads/main", job["jobs"]["challenge"]["if"])
        self.assertFalse(job["concurrency"]["cancel-in-progress"])
        self.assertEqual(job["permissions"], {"contents": "read", "actions": "read"})
