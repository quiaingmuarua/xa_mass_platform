"""Deterministic checks only. Never start a load campaign or use external endpoints here."""

import asyncio
from collections import Counter, defaultdict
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
        workflow = job["jobs"]["challenge"]
        self.assertEqual(workflow["timeout-minutes"], 120)
        self.assertEqual(workflow["runs-on"], "ubuntu-24.04")
        self.assertNotIn("matrix", workflow.get("strategy", {}))
        measure, stage, upload, gate = workflow["steps"][-4:]
        self.assertEqual(measure["timeout-minutes"], 90)
        self.assertIn("--suite delivery", measure["run"])
        self.assertIn("capacity.stage_report", stage["run"])
        self.assertIn("upload-artifact", upload["uses"])
        self.assertEqual(upload["with"]["if-no-files-found"], "error")
        self.assertIn("--gate build/streaming-public", gate["run"])
        for step in (stage, upload, gate):
            self.assertEqual(step["if"], "always()")
            self.assertFalse(step.get("continue-on-error", False))


class MixedDelivery(unittest.TestCase):
    def test_pinned_budget_and_launch_arguments(self):
        from capacity import mixed, delivery

        spec = delivery.workload(False)
        self.assertEqual(spec["resourceLimits"]["runtime"], (2, 4096))
        self.assertEqual(spec["assignmentBatch"], 200)
        self.assertEqual(spec["candidates"], 256)
        self.assertEqual(spec["sessions"], 512)
        self.assertEqual(spec["tasks"]["short"]["rate"], 1010)
        command = [
            "-XX:ActiveProcessorCount=2",
            "-Xmx2g",
            "--xa.mass.kernel-pacer.assignment-batch-limit=200",
            "--xa.mass.scenarios.llm.max-active-sessions=512",
            "--xa.mass.scenarios.llm.candidate-count=256",
            "--spring.threads.virtual.enabled=true",
        ]
        with patch.object(Path, "read_bytes") as read:
            read.return_value = "\0".join(command).encode()
            mixed.verify_launch(1, spec)
            for args in (
                command[:2] + command[3:],
                command + [command[2]],
                [x.replace("limit=200", "limit=100") for x in command],
            ):
                read.return_value = "\0".join(args).encode()
                with self.assertRaisesRegex(ValueError, "assignment-batch"):
                    mixed.verify_launch(1, spec)

    def test_child_imports_leave_the_sdk_in_the_controller(self):
        import subprocess
        import sys

        subprocess.run(
            [
                sys.executable,
                "-B",
                "-c",
                "import sys,run_capacity,capacity.journey; assert 'anthropic' not in sys.modules",
            ],
            check=True,
            cwd=Path(__file__).parent,
        )

    def test_planned_tasks_are_open_loop_and_causal(self):
        from capacity import journey as j, delivery_metrics as dm

        job = dict(
            start=0,
            end=600,
            kind="multi",
            speed=1,
            seconds=600,
            guard=0,
            rate=30,
            recovery=0,
            processes=4,
            nonce="test-1",
        )
        plan = [t for i in range(4) for t in j.schedule(dict(job, index=i))]
        self.assertEqual(len({t[0] for t in plan}), 18000)
        self.assertEqual(Counter(t[2] for t in plan), {0: 3600, 1: 10800, 2: 3600})
        self.assertEqual(sum(len(j.TASKS[t[2]]["rounds"]) for t in plan), 54000)
        self.assertEqual(sum(sum(j.TASKS[t[2]]["rounds"]) for t in plan), 216000)
        self.assertEqual(Counter(int(t[1]) for t in plan), {i: 30 for i in range(600)})
        self.assertEqual(j.profile("marker-123-5-1.1.0.1"), j.profile("different-7-5-1.1.0.1"))
        job.update(end=1, seconds=1, rate=5)
        rows = []
        for task, due, kind, _, _ in j.schedule(dict(job, index=0)):
            for n, cid in enumerate(j.rounds(task, kind, 1)):
                rows.append(
                    dict(
                        cid=cid,
                        task=task,
                        due=due,
                        kind=kind,
                        session=task,
                        outcome="blocked" if n else "http_429",
                    )
                )
        self.assertEqual(len(dm.verify_plan(job, rows)), 5)
        with self.assertRaises(ValueError):
            dm.verify_plan(job, rows[:-1])
        with self.assertRaises(ValueError):
            dm.verify_plan(job, rows + rows[:1])
        next(r for r in rows if r["outcome"] == "blocked")["outcome"] = "complete"
        with self.assertRaisesRegex(ValueError, "Continuation"):
            dm.verify_plan(job, rows)

    def test_approved_tools_and_history_are_bound_to_the_task(self):
        from capacity import journey as j

        first, second, final = j.rounds("a-1-2", 1, 1)
        history = [j.initial("a-1-2", 1)]
        for cid in [first, second]:
            block = j.answer(cid, j.profile(cid))
            history.extend(j.tool_history(block))
        body = dict(metadata={"user_id": final}, messages=history)
        self.assertEqual(j.check_input(body)[0], final)
        history[-1]["content"][0]["tool_use_id"] = "other"
        with self.assertRaisesRegex(ValueError, "history"):
            j.check_input(body)

    def test_no_credit_for_partial_task_or_slow_origin(self):
        from capacity.delivery_metrics import occupancy

        group = [
            dict(cid=str(i), kind=1, serviceSeconds=s, stop=10 + i, due=0, outcome="complete")
            for i, s in enumerate((2, 3, 7))
        ]
        calls = {"0": dict(at=0, end=2), "1": dict(at=2, end=5), "2": dict(at=5, end=14)}
        score = occupancy([group], calls, 1, 13, 60)
        self.assertEqual(score["busySeconds"], 12)
        self.assertEqual(score["usefulSeconds"], 11)
        self.assertEqual(occupancy([group], calls, 1, 10, 60)["completedEquivalent"], 0)
        self.assertEqual(occupancy([group], calls, 1, 13, 11)["effective"], 0)
        group[-1]["outcome"] = "stream_eof"
        score = occupancy([group], calls, 1, 13, 60)
        self.assertEqual((score["effective"], score["busySeconds"]), (0, 12))

    def test_no_rounding_or_median_at_the_gate(self):
        from capacity.delivery_metrics import branch, quality

        row = dict(
            case="main",
            issues=[],
            planned=18000,
            successful=17982,
            usefulSeconds=204000,
            additionalFirstP99=0.5,
        )
        self.assertEqual(branch(row), "up")
        for bad in [dict(successful=17981), dict(usefulSeconds=203999), dict(additionalFirstP99=0.500001)]:
            self.assertEqual(branch(dict(row, **bad)), "down")
        self.assertIsNone(branch(dict(row, issues=["generatorLag"])))
        self.assertFalse(
            quality(dict(row, case="down", planned=15000, successful=14985, usefulSeconds=179900))
        )
        q = dict(case="short-2", seconds=30, completeInside=30000, inside90=90000)
        self.assertFalse(quality(q))
        for n in (29999, 29700):
            self.assertIn("shortQps", quality(dict(q, completeInside=n)))
        self.assertIn("shortCarry", quality(dict(q, inside90=89999)))

    def test_reuse_and_borrow_use_provider_not_worker(self):
        from capacity.delivery_metrics import affinity

        workers = {"a": ("west", 1, []), "b": ("west", 2, []), "c": ("east", 1, [])}
        steps = [("a", "initial"), ("b", "reused"), ("c", "borrowed"), ("a", "reused")]
        group = [
            dict(worker=w, selection=s, session="one", due=1, planned=i, outcome="complete")
            for i, (w, s) in enumerate(steps)
        ]
        score = affinity([group], workers, 0, 5)
        self.assertEqual(score["returned"], 1)
        self.assertEqual(score["reuseRatio"], 2 / 3)
        group[-1]["worker"] = "c"
        with self.assertRaisesRegex(ValueError, "selection"):
            affinity([group], workers, 0, 5)

    def test_conflicting_receipts_are_not_lost_in_a_set(self):
        from capacity.report import reconcile

        rows = [dict(mid="m", cid="c", model="x", outcome="incomplete")]
        log = "".join(
            f"Messages verified messageId=m model=x workerId={wid} upstreamStatus=200\n" for wid in "ab"
        )
        r = reconcile(rows, {}, log, {w: ("p", 1, ["x"]) for w in "ab"}, {})
        self.assertEqual(r["errors"]["duplicateReceipt"], 1)

    def test_tool_stream_and_truncation(self):
        from capacity import journey as j

        cid = "user-10-2.1.0.10"
        spec = j.profile(cid)
        block = j.answer(cid, spec)
        frames = [
            provider.frame(
                "message_start", message=dict(id="msg_" + cid, model="a", role="assistant", type="message")
            ),
            provider.frame("content_block_start", index=0, content_block=dict(block, input={})),
            *(
                provider.frame(
                    "content_block_delta", index=0, delta=dict(type="input_json_delta", partial_json=s)
                )
                for s in provider.fragments(cid, spec)
            ),
            provider.frame("content_block_stop", index=0),
            provider.frame("message_delta", delta=dict(stop_reason="tool_use")),
            provider.frame("message_stop"),
        ]

        async def read(data):
            reader = asyncio.StreamReader()
            reader.feed_data(b"".join(data))
            reader.feed_eof()
            row = dict(cid=cid, events=0, gap=0, model="a", outcome="incomplete")
            return await j.read_turn(reader, row), row["outcome"]

        self.assertEqual(asyncio.run(read(frames)), (block, "complete"))
        self.assertEqual(asyncio.run(read(frames[:-1])), (None, "incomplete"))
        for bad in (
            frames[:1] + frames[2:],
            [f.replace(cid.encode(), b"wrong") for f in frames],
            frames[:1] + [frames[1].replace(b"tool_", b"wrong")] + frames[2:],
            frames + frames[-1:],
        ):
            with self.assertRaises(ValueError):
                asyncio.run(read(bad))
        with self.assertRaisesRegex(ValueError, "history"):
            j.check_input(dict(metadata=dict(user_id=cid), messages=[j.initial("another-session", 1)]))
        sizes = j.precheck("model-a")
        self.assertEqual(list(map(len, sizes.values())), [2, 3, 5])
        for lengths in sizes.values():
            self.assertEqual(sorted(lengths), lengths)
            self.assertLess(max(lengths), 262144)

    def test_same_worker_overlap_and_missing_terminal(self):
        from types import SimpleNamespace
        from capacity import delivery_metrics as dm

        w = SimpleNamespace(probes="", workers={"a": ("remote", 1, ["x"])}, topology={"remote": (2, ["x"])})
        rows = [
            dict(model="x", kind=None, worker="a", input=1024, mid=str(i), cid=str(i), outcome="incomplete")
            for i in range(2)
        ]
        origins = {
            r["cid"]: dict(
                model="x", provider="remote", at=1, end=2, concurrent=2, input=1024, outcome="complete"
            )
            for r in rows
        }
        log = "".join(
            f"Messages verified messageId={i} model=x workerId=a upstreamStatus=200\n" for i in range(2)
        )
        with patch.object(dm, "verify_plan", return_value=[[r] for r in rows]):
            _, proof = dm.reconcile(w, {}, (rows, origins, log, 0, 2))
        self.assertEqual(proof["complete"], 0)
        self.assertEqual(proof["receipts"], 2)
        self.assertEqual(proof["errors"], {"overlappingWorker": 1})

    def test_no_zero_cost_and_no_samples(self):
        from capacity import delivery_metrics as dm

        samples = [
            dict(
                t=i,
                runtime=dict(cpuSeconds=i, rssBytes=300),
                redis=dict(cpuSeconds=i / 4, commands=100 * i, rssBytes=10),
                load0=dict(cpuSeconds=3 * i, rssBytes=500),
                machine=dict(cpuJiffies={"idle": i}, swap=0, network={}),
            )
            for i in range(5)
        ]
        idle = dm.cpu(samples, 0, 5, None, 0, 0)
        cost = dm.cpu(samples, 0, 5, idle, 0, 0)
        self.assertEqual(cost["platformCores"], 1.25)
        self.assertIsNone(cost["perTask"])
        self.assertIsNone(cost["perEffectiveSecond"])
        cost = dm.cpu(samples, 0, 5, idle, 10, 5)
        self.assertEqual(cost["perTask"]["cpuMs"], 1250)
        self.assertEqual(cost["perEffectiveSecond"]["extraCpuMs"], 0)
        self.assertEqual(cost["perEffectiveSecond"]["redisCommands"], 50)
        with self.assertRaisesRegex(ValueError, "coverage"):
            dm.cpu(samples[:2], 0, 5, idle, 10, 5)


class DeliveryGate(unittest.TestCase):
    @staticmethod
    def evidence(main_pass, short_pass=True):
        from capacity.delivery_metrics import quality

        rows = []
        for case, rate, seconds in [
            ("main", 30, 600),
            ("up", 32, 600) if main_pass else ("down", 25, 600),
            ("overload", 40, 60),
            ("recovery", 10, 120),
            *[(f"short-{i}", 1010, 30) for i in range(1, 4)],
        ]:
            n = rate * seconds
            short = case.startswith("short")
            stops = 29999 if not short_pass and case == "short-2" else n
            useful = 203999 if case == "main" and not main_pass else n * (0.008 if short else 12)
            calls = n * (1 if short else 3)
            row = dict(
                case=case,
                rep=1,
                seconds=seconds,
                planned=n,
                plannedCalls=calls,
                sent=calls,
                blocked=0,
                unsent=0,
                successful=stops,
                completedAfter=0,
                carryIn=0,
                completeInside=stops,
                warmCarry90=0,
                missingFirst=0,
                noBindingObserved=0,
                failedSeconds=0,
                completedEquivalent=useful / seconds,
                inside90=90900 if short_pass else 90599,
                taskOutcomes={"complete": stops, "runtime_429": n - stops},
                outcomes={"complete": calls - n + stops, "runtime_429": n - stops},
                integrity={"errors": {}},
                issues=[],
                paths=dict(local=stops // 2, remote=calls - n + stops - stops // 2),
                effective=useful / seconds,
                busy=useful / seconds,
                busySeconds=useful,
                usefulSeconds=useful,
                additionalFirstP99=0.2,
                timing=defaultdict(dict, additionalFirstMs={"p99": 200}),
                resources=dict(
                    roles={"runtime": {"cpuCores": 1}},
                    platformCores=1,
                    simultaneousPeakMiB=42,
                    perTask=None,
                    perEffectiveSecond=None,
                ),
                affinity=dict(reuseRatio=None),
                inFlightStart=0,
                inFlightEnd=0,
                workerCount=400,
            )
            if case in ("main", "down", "up") or short:
                guard = rate * (15 if short else 60 * 3)
                row["integrity"].update(
                    guards=dict(before=dict(complete=guard), after=dict(complete=guard)),
                    offered=(3 if short else 1) * calls + 2 * guard,
                )
            row["failures"] = quality(row)
            rows.append(row)
        return rows

    def test_guard_losses_and_late_followups_remain_visible(self):
        from capacity.delivery_metrics import guard_outcomes
        from capacity.delivery_report import verdict

        guards = guard_outcomes(
            [
                dict(due=9, planned=11, outcome="http_429", gateway={"upstream": "429"}),
                dict(due=10, planned=10, outcome="complete"),
                dict(due=20, planned=20, outcome="late"),
            ],
            10,
            20,
        )
        self.assertEqual(guards, dict(before={"runtime_429": 1}, after={"late": 1}))
        rows = self.evidence(True)
        rows[0]["integrity"]["guards"]["after"].clear()
        with self.assertRaisesRegex(ValueError, "tail cohort"):
            verdict(rows, False)

    def test_main_and_short_are_independent(self):
        from capacity.delivery_report import verdict
        from capacity.delivery import workload

        with self.assertRaisesRegex(ValueError, "fault injection"):
            workload(False, True)
        from capacity.delivery_metrics import quality

        for main in [False, True]:
            for short in [False, True]:
                rows = self.evidence(main, short)
                rows[1]["additionalFirstP99"] = 0.501
                rows[1]["failures"] = quality(rows[1])
                result = verdict(rows, False)
                self.assertEqual(result["branch"], "up" if main else "down")
                self.assertEqual(result["status"], "passed" if main and short else "miss")
                self.assertEqual(result["experiments"]["short"], "passed" if short else "miss")
                self.assertEqual(result["experiments"]["tasks"], "passed" if main else "miss")
                with self.assertRaisesRegex(ValueError, "adaptive"):
                    verdict(rows[:1] + rows[2:], False)
                rows[0]["issues"] = ["generatorLag"]
                invalid = verdict(rows[:1] + rows[-3:], False)
                self.assertIsNone(invalid["branch"])
                self.assertEqual(invalid["status"], "invalid")
        rows = self.evidence(True)
        recovery = rows[3]
        recovery["paths"] = {"local": 3600}
        recovery["failures"] = quality(recovery)
        self.assertEqual(verdict(rows, False)["missed"], ["recovery/recoveryPaths"])
        with self.assertRaisesRegex(ValueError, "carry"):
            rows[-1]["inside90"] -= 1
            verdict(rows, False)

    def test_valid_miss_is_published_and_compared_then_fails(self):
        from capacity import delivery, delivery_report as dr
        from capacity.publication import read

        with (
            tempfile.TemporaryDirectory() as tmp,
            patch.dict(os.environ, GITHUB_EVENT_NAME="schedule", GITHUB_RUN_ID="12", GITHUB_RUN_ATTEMPT="1"),
        ):
            root = Path(tmp)
            source = root / "raw"
            source.mkdir()
            spec = delivery.workload(False)
            publication.save(source / "workload.json", spec)
            calibration = dict(workload="test", parallelThreads=4, calibrationJarSha256="sha")
            publication.save(
                source / "environment.json",
                dict(
                    cpu="cpu",
                    affinity=[0, 1, 2, 3],
                    limits={},
                    nofile=50000,
                    calibration=calibration,
                    releases={},
                    commit="abc",
                ),
            )
            worlds = [
                dict(
                    name=name,
                    assignmentBatch=spec["assignmentBatch"],
                    verifiedReceipts=254000,
                    cleanup=True,
                    redis=dict(complete=True, positiveControl=True, hitCounts={}),
                    monitorDisabled=True,
                    workerDigests=list(range(400)),
                    startupSeconds=3,
                    eligibleAtStart=400,
                    eligibleAfterDrain=400,
                    idle={},
                    budget=dict(
                        limits=spec["resourceLimits"], runtimeCPUs=[0, 1], helperCPUs=[2, 3], redisMiB=1024
                    ),
                    precheck=dict(paths={"local": 10, "remote": 5}),
                    direct=dict(rate=rate, offered=n, complete=n, lagMs=dict(p99=1), senderMs=dict(p99=1)),
                    drained=dict(reservedSlots=0, queuedBytes=0, active=0),
                )
                for name, rate, n in [("tasks", 40, 5400), ("short", 1250, 25000)]
            ]
            cases = self.evidence(False)
            for case in cases:
                # Materialize empty bins too, including any seconds with no deliveries.
                for key in (
                    "senderLagMs",
                    "originLagMs",
                    "toOriginMs",
                    "firstForwardMs",
                    "streamGapMs",
                    "terminalMs",
                    "taskMs",
                ):
                    case["timing"][key] = {}
                report.append(source / "cases.jsonl", case)
                for i in range(case["seconds"]):
                    k = case["planned"] // case["seconds"]
                    s = case["usefulSeconds"] / case["seconds"]
                    report.append(
                        source / "timeline.jsonl",
                        dict(
                            case=case["case"],
                            rep=1,
                            second=i + 1,
                            counts=dict(
                                planned=k, completed=k, successfulCohort=k, usefulSeconds=s, busySeconds=s
                            ),
                        ),
                    )
            dr.publish(source, spec, cases, worlds, None)
            stage_report.stage(source, root / "public", "success", "abc")
            record = read(root / "public/run-record.json")
            self.assertTrue(record["eligible"])
            self.assertEqual(record["status"], "miss")
            with self.assertRaisesRegex(SystemExit, "did not pass"):
                dr.gate(root / "public")
            history = root / "history"
            history.mkdir()
            publication.save(history / "1.json", record)
            publication.save(history / "2.json", dict(record, event="workflow_dispatch"))
            publication.save(history / "3.json", dict(record, status="invalid"))
            publication.save(history / "4.json", dict(record, machine={}))
            self.assertEqual(dr.history_of(record, history)["available"], 1)
            for name in ["cases.jsonl", "reconciliation.json", "summary.md"]:
                file = source / name
                data = file.read_text()
                file.write_text(data + " ")
                with self.assertRaises(ValueError):
                    stage_report.stage(source, root / ("tampered-" + name), "success", "abc")
                file.write_text(data)
            timeline = source / "timeline.jsonl"
            timeline.write_text("".join(timeline.read_text().splitlines(keepends=True)[60:]))
            with self.assertRaisesRegex(ValueError, "timeline"):
                stage_report.stage(source, root / "missing", "success", "abc")
            worlds[0]["redis"]["hitCounts"] = {"probe": 1}
            with self.assertRaisesRegex(ValueError, "privacy"):
                dr.publish(source, spec, cases, worlds, None)
