"""Local deterministic checks only. No released or remote services required."""

import asyncio
import json
from pathlib import Path
from types import SimpleNamespace
import tempfile
import time
import unittest
from unittest.mock import patch

from capacity import matrix, measurement, provider, publication, report, workload
from capacity.world import child, receive
from redis_witness import RedisWitness


class CapacityTests(unittest.TestCase):
    def test_scale_idle_and_window_use_the_same_verified_world(self):
        from capacity.scale import idle_sample_peaks
        from capacity.scale_report import resource_table

        samples = [{"t": i, "host-a": dict(nativeThreads=a, openFileDescriptors=3),
                    "host-b": dict(nativeThreads=b, openFileDescriptors=4)}
                   for i, (a, b) in enumerate(((20, 4), (5, 30), (100, 100)))]
        peaks = idle_sample_peaks(samples, 0, 2, 2)
        self.assertEqual(peaks, {"nativeThreads": 35, "openFileDescriptors": 7})
        self.assertFalse(idle_sample_peaks(samples, 0, 2, 3))
        world = dict(phase="scan", point="B5", rep=1, verified=256, properties=256, hosts={"a": {}, "b": {}},
                     step="complete", cleanup=True, settings=dict(workers=256, hosts=2),
                     idleTotals=dict(hostThreads=50, hostFds=7, hostRssMiB=123, hostCores=0.0123),
                     idleSamplePeaks=peaks)
        row = dict(phase="scan", point="B5", repetition=1, target=1000, status="saturated",
                   metrics=dict(verifiedQps=782), costs=dict(cpuMillisPerSuccess=2))
        def render(w, r):
            return list(resource_table([w], [r]))[-1]

        self.assertIn("|256|2|50 / 35|123.00|7 / 7|0.0123|saturated|782.00|2.00|", render(world, row))
        self.assertIn("50 / —", render(dict(world, idleSamplePeaks={}), row))
        self.assertIn("|invalid|—|—|", render(world, dict(row, status="invalid")))
        self.assertIn("|missing|—|—|", render(world, dict(row, repetition=2)))
        self.assertIn("|unverified|—|—|", render(dict(world, properties=255), row))
        self.assertIn("|cleanup unconfirmed|—|—|", render(dict(world, cleanup=False), row))
        self.assertIn("|incomplete start|—|—|", render(dict(world, step="start"), row))

    def test_cold_timeout_cannot_satisfy_recovery_or_mask_an_integrity_failure(self):
        from capacity import scale
        rows = [dict(cid=m, model=m, mid=m, start=0, end=5, outcome="http_504")
                for m in (scale.A, scale.B)]
        world = SimpleNamespace(workers={}, topology={}, qualified=lambda: True,
                                batch=lambda *args: (rows, {}, "", 0, 1))
        cold = dict(step="precheck", point="B10")
        with patch.object(scale.time, "sleep"), patch("builtins.print"):
            self.assertEqual(scale.probe(world, cold, cold=True)["complete"], 0)
            self.assertTrue(cold["coldTimeout"])
            recovery = dict(step="recover-1000", point="B10")
            with self.assertRaises(TimeoutError):
                scale.probe(world, recovery)
            attempts = recovery["checks"][0]["attempts"]
            self.assertEqual(len(attempts), 6)
            self.assertTrue(all(p["evidence"]["complete"] == 0 for p in attempts))
            rows[0]["mid"] = rows[1]["mid"]
            with self.assertRaisesRegex(ValueError, "Invalid recovery"):
                scale.probe(world, cold, cold=True)

    def test_confirmation_uses_only_valid_measurements(self):
        from capacity.scale_report import aggregate
        def row(rep, status, throughput):
            return dict(phase="confirmation", point="A0", target=500, settings={}, repetition=rep,
                        status=status, costs={}, participating=64, sessionBatch={"peak":64}, drainSeconds=0,
                        metrics=dict(verifiedQps=throughput,e2eMs={},rejectRate=0,timeoutRate=0,cohortSuccess=1))
        valid = [row(1,"achieved",501), row(2,"achieved",499)]
        group, = aggregate(valid + [row(3,"invalid",5000)])
        self.assertEqual(group["verifiedQps"], 500)
        self.assertFalse(group["stable"])
        self.assertTrue(aggregate(valid + [row(3,"achieved",500)])[0]["stable"])
        self.assertIsNone(aggregate(valid[:1])[0]["verifiedQps"])

    def test_scan_identity_rejects_a_mixed_or_partial_resume(self):
        from capacity import scale
        with tempfile.TemporaryDirectory() as tmp:
            d=Path(tmp)
            rows=[dict(phase="scan",point=p,target=t,settings=scale.configuration(p))
                  for p,rates in scale.scan(None).items() for t in rates]
            def store(items):
                (d/"scan.json").write_text(json.dumps(dict(contract="agreed",digest=scale.fingerprint(items),
                                                           results=items)))
            store(rows)
            self.assertEqual(len(scale.load_scan([d],"agreed")),35)
            with self.assertRaises(ValueError):
                scale.load_scan([d],"other")
            store(rows[:-1])
            with self.assertRaisesRegex(ValueError,"Incomplete scan"):
                scale.load_scan([d],"agreed")

    def test_scale_sweep_and_confirmation_priorities(self):
        from capacity import scale
        plan = scale.scan(None)
        self.assertEqual(len(plan), 17)
        self.assertEqual(plan["A4"], [500, 1000, 2000])
        self.assertEqual(scale.configuration("B10")["candidates"], 1000)
        for name in plan:
            conf = scale.configuration(name)
            hosts = scale.topology(conf)
            self.assertEqual(len(hosts), conf["hosts"])
            for model in ("model-a", "model-b"):
                self.assertEqual(sum(n for n, names in hosts.values() if model in names), conf["workers"]//2)
        def case(point, target, qps, status="saturated"):
            return dict(point=point, phase="scan", target=target, status=status,
                        settings=scale.configuration(point), metrics=dict(verifiedQps=qps),
                        costs=dict(cpuMillisPerSuccess=1))
        rows = [case("A0",1000,300), case("A2",1000,960), case("A4",1000,990),
                case("B10",1000,1000), case("B7",2000,1300), case("C3",2000,1900,"invalid")]
        self.assertEqual(scale.choose(rows), ["A0","A2","B7","B10"])
        self.assertEqual(scale.choose(rows[-1:]), [])
        self.assertEqual(scale.sample("LLM sessions {reservedSlots=0, rejectedSessions=15}\n"),
                         [dict(reservedSlots=0, rejectedSessions=15)])

    def test_large_observation_is_chunked_and_properties_accumulate(self):
        from capacity import scale
        from standard_runtime import StandardRuntime
        ids = [str(i) for i in range(1024)]
        batches = []
        def http(url, path, batch):
            batches.append(batch)
            return {"statesByWorkerId":dict.fromkeys(batch, "connected")}
        run = StandardRuntime(None, SimpleNamespace(http=http,gate=SimpleNamespace(admin_url="fixture")), {})
        self.assertTrue(run.network_connected(ids))
        self.assertEqual([len(b) for b in batches],[100]*10+[24])
        expected = {wid:("h",i+1,["a"]) for i,wid in enumerate(ids)}
        def row(wid):
            return dict(workerId=wid,workerProperties={"chat.models":'["a"]',"llm.hostKey":"capacity-h",
                        "llm.providerId":"h","llm.replica":str(int(wid)+1)})
        seen = set()
        scale.verify_properties(list(map(row,ids[:1000])),expected,seen)
        self.assertEqual(len(seen),1000)
        scale.verify_properties(list(map(row,ids[900:])),expected,seen)
        self.assertEqual(seen,set(ids))
        with self.assertRaises(ValueError):
            scale.verify_properties([row("1024")],expected,seen)
        with self.assertRaises(ValueError):
            scale.verify_properties([dict(row("1"),workerId="3")],expected,seen)

    def test_scale_sharding_reaches_both_models_and_all_origins(self):
        from capacity import stream_load
        from collections import Counter
        combined = []
        for shard in range(8):
            rows = list(stream_load.arrivals(shard,2000,0,1,8))
            self.assertEqual({r[2] for r in rows},set(stream_load.MODELS))
            combined.extend(rows)
        counts=Counter((m,i//2%4) for i,_,m in combined)
        self.assertEqual(list(counts.values()),[250]*8)
        self.assertIsNone(stream_load.refusal(.01,255,256))
        self.assertEqual(stream_load.refusal(.01,256,256),"refused")

    def test_stalled_consumer_closes_without_draining_the_buffer(self):
        with child(provider.start, ["model-a"], "fixture") as (_, pipe, url):
            async def scenario():
                async with workload.client(url, "fixture", None, True) as sdk:
                    row = dict(cid="stall", mode="stall", model="model-a", profile="pressure")
                    await asyncio.wait_for(workload.call(sdk, row), 5)
                    return row
            with patch.object(workload, "INTERFERENCE_SECONDS", 0.2):
                row = asyncio.run(scenario())
            self.assertEqual(row["outcome"], "stall_close")
            self.assertEqual(row["deltas"], 1)
            self.assertGreaterEqual(row["close"] - row["first"], 0.19)

    def test_profile_totals_and_boundaries(self):
        for name, p in provider.PROFILES.items():
            body = workload.payload("1" * 36, "model-b", name, "normal")
            self.assertEqual(len(json.dumps(body, separators=(",", ":")).encode()), p["inputKiB"] * 1024)
            self.assertLess(p["inputKiB"], 256)
            self.assertGreater(p["durationMs"], p["firstMs"] + (provider.count(p) - 1) * 1000 / p["hz"])
        for name in ("low", "medium", "high"):
            p = provider.PROFILES[name]
            self.assertEqual(8192, sum(map(len, provider.fragments("abc", p))))
        self.assertIn("value", json.loads("".join(provider.fragments("unique", provider.PROFILES["agent"]))))

    def test_isolated_endpoint_only(self):
        with self.assertRaises(ValueError):
            workload.client("https://example.com", "fixture", None, False)

    def test_closed_open_and_shared_topologies(self):
        cases = matrix.plan()
        self.assertEqual(len(cases), len({c["name"] for c in cases}))
        for case in cases:
            self.assertEqual(case["size"], sum(n for n, _ in matrix.topology(case).values()))
        reference, case = matrix.select(None, "arrival-64-120")
        self.assertEqual(reference["name"], "short-64")
        self.assertEqual(case["percent"], 120)
        self.assertEqual(matrix.select(None, "shared-14")[0]["loads"][2]["clients"], 14)
        self.assertEqual(sum(provider.CONFIG["mix"].values()), 100)

    def test_local_origin_uses_exact_sdk_stream_and_close(self):
        with child(provider.start, ["model-a"], "fixture") as (_, pipe, url):

            async def scenario():
                async with workload.client(url, "fixture", None, False) as sdk:

                    async def request(mode):
                        row = dict(cid=mode, mode=mode, model="model-a", profile="short")
                        await workload.call(sdk, row)
                        return row

                    return await asyncio.gather(*(request(m) for m in ("normal", "cancel", "reject")))

            rows = asyncio.run(scenario())
            for _ in range(30):
                pipe.send("collect")
                data = receive(pipe, 3)
                if isinstance(data, tuple):
                    break
                time.sleep(0.02)
            origins, errors = data
            self.assertFalse(errors)
            self.assertEqual([r["outcome"] for r in rows], ["complete", "cancel", "http_429"])
            self.assertEqual(origins["cancel"]["outcome"], "disconnected")
            self.assertEqual(origins["normal"]["events"], rows[0]["events"])
            self.assertEqual(origins["normal"]["input"], 4096)
            self.assertGreaterEqual(origins["normal"]["first"] - origins["normal"]["at"], 0.045)
            self.assertGreaterEqual(origins["normal"]["end"] - origins["normal"]["at"], 0.245)
            self.assertGreaterEqual(max(x["concurrent"] for x in origins.values()), 2)

    def test_open_generation_does_not_queue_beyond_cap(self):
        async def hold(client, row):
            row["outcome"] = "done"
            await asyncio.sleep(0.15)

        with patch.object(workload, "call", hold):
            at = time.monotonic()
            job = dict(start=at, end=at + 0.08, nonce="x", loads=[matrix.paced(2000)])
            rows = asyncio.run(workload.batch(0, None, None, job))
            self.assertEqual(32, sum(r["outcome"] == "done" for r in rows))
            self.assertGreaterEqual(sum(r["outcome"] == "refused" for r in rows), 7)

    def test_window_boundaries_and_zero_denominators(self):
        self.assertEqual(report.percentiles([]), {"n": 0})
        self.assertEqual(report.percentiles([0.003, 0.001, 0.002])["p50"], 2)
        calls = [dict(at=1, end=8, concurrent=1), dict(at=5, end=10, concurrent=2)]
        self.assertEqual(report.utilization(calls, 3, 9, 2)["busySeconds"], 9)
        rows = [
            dict(planned=0, outcome="complete", stop=2, events=7, bytes=2, deltas=2, cid="old"),
            dict(planned=2, outcome="refused", cid="new", start=2.1),
        ]
        s = report.stats(rows, {}, 1, 3)
        self.assertEqual((s["offered"], s["complete"], s["qps"]), (1, 0, 0.5))
        self.assertEqual(s["generatorMs"]["p99"], 100)
        self.assertEqual(measurement.resources([], 1, 2), {})

    def test_join_requires_all_three_sources(self):
        row = dict(
            cid="x", mid="m", model="a", worker="w", input=4096, events=9, profile="short", outcome="complete"
        )
        calls = dict(
            x=dict(model="a", provider="p", concurrent=1, input=4096, events=9, deltas=4, outcome="complete")
        )
        log = "Messages verified messageId=m model=a workerId=w upstreamStatus=200 bytes=100"

        def verify(rows, text=log):
            return report.reconcile(rows, calls, text, {"w": ("p", 1, ["a"])}, {"p": (1, ["a"])})["errors"]

        self.assertFalse(verify([row]))
        self.assertIn("wrongWorker", verify([dict(row, worker="other")]))
        self.assertIn("content", verify([dict(row, outcome="corrupt")]))
        self.assertIn("missingReceipt", verify([row], ""))
        self.assertIn("duplicateCall", verify([row, row]))
        self.assertIn("unmatchedUpstream", verify([]))
        calls["x"]["concurrent"] = 2
        self.assertIn("overlapBeyondSlots", verify([row]))

    def test_timeout_and_early_monitor_close(self):
        with self.assertRaises(TimeoutError):
            receive(SimpleNamespace(poll=lambda _: False), 0.001)
        summary = {}
        witness = RedisWitness(None, {}, summary)
        witness.monitor = object()
        witness.thread = SimpleNamespace(is_alive=lambda: False)
        witness.commands["HSET"] = 2
        witness.positive.set()
        witness.stopped.set()
        with patch.object(witness, "_close") as close:
            witness.finish()
            witness.__exit__(None, None, None)
            close.assert_called_once()
        self.assertTrue(summary["positiveControl"] and summary["complete"])

    def test_shared_supply_uses_real_intersections_including_warmup(self):
        rows = [dict(group="B", origin=dict(provider="right", at=0, end=10)) for _ in range(4)]
        rows.extend(
            [
                dict(group="C", origin=None, planned=start, start=start, end=start + 5, outcome="http_504")
                for start in (2, 8)
            ]
        )
        case = {"start": 1, "seconds": 10}
        c = publication.contention(case, rows)["C"]
        self.assertEqual((c["failures"], c["failuresOverlappingFullMoreThan4800ms"]), (2, 1))
        self.assertEqual(c["allSlotsBusyWithBSeconds"], 9)
        rows.pop(0)
        self.assertEqual(publication.contention(case, rows)["C"]["allSlotsBusyWithBSeconds"], 0)

    def test_invalid_windows_do_not_improve_reference(self):
        group = [dict(case="x", metrics=dict(qps=1000), status="invalid")]
        row = publication.summarize(group)["x"]
        self.assertIsNone(row["median"]["qps"])
        self.assertEqual(row["qpsRuns"], [1000])

    def test_unfinished_or_unsealed_world_cannot_be_published(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp)
            for key, data in [
                ("environment", {}),
                ("worlds", [{"cleanup": False}]),
                ("workload", dict(cases=[dict(name="x", repetitions=1)])),
            ]:
                (path / (key + ".json")).write_text(json.dumps(data))
            (path / "cases.jsonl").write_text('{"case":"x"}\n')
            with self.assertRaises(ValueError):
                publication.publish(path)

    def test_mixed_capacity_requires_the_entire_roster_and_real_remote_routes(self):
        from capacity import mixed

        topology = mixed.topology(False)
        rows, remote = [], {}
        for name, (size, models) in topology.items():
            local = name in mixed.LOCAL
            for i in range(1, size + 1):
                wid = f"{name}-{i}"
                if not local:
                    remote[wid] = name, i, models
                props = {
                    "llm.providerId": name,
                    "llm.replica": str(i),
                    "llm.hostKey": "runtime-main" if local else "capacity-" + name,
                    "chat.models": json.dumps(models),
                }
                rows.append(dict(workerId=wid, workerProperties=props,
                                 endpointManagerId="system-builtin" if local else "network"))
        self.assertEqual((len(rows), len(remote)), (400, 200))
        run = SimpleNamespace(workers=lambda group, count: rows[:count],
                              network_connected=lambda ids: set(ids) == set(remote))
        w = SimpleNamespace(run=run, workers=remote.copy(), topology=topology)
        self.assertTrue(mixed.qualified(w))
        self.assertEqual(len(w.workers), 400)
        run.network_connected = lambda ids: False
        self.assertFalse(mixed.qualified(w))
        run.workers = lambda *args: rows[:100]
        self.assertFalse(mixed.qualified(w))
        run.workers = lambda *args: rows
        rows[-1]["workerProperties"]["llm.replica"] = "1"
        with self.assertRaisesRegex(ValueError, "identity"):
            mixed.qualified(w)

    def test_mixed_shutdown_rechecks_late_receipts_and_log_disclosure(self):
        from capacity.mixed import verify_final_log

        with tempfile.TemporaryDirectory() as tmp:
            log = Path(tmp) / "runtime.log"
            w = SimpleNamespace(log=log, marker="test-marker", keys=["key-one", "key-two"],
                                supply="supplier", providers={}, receipts=1, identity={})
            line = "Messages verified messageId=m model=x workerId=w upstreamStatus=200\n"
            log.write_text(line)
            verify_final_log(w)
            self.assertEqual(w.identity["verifiedReceipts"], 1)
            log.write_text(line * 2)
            with self.assertRaisesRegex(ValueError, "receipt"):
                verify_final_log(w)
            log.write_text(line + "key-two")
            with self.assertRaisesRegex(ValueError, "marker"):
                verify_final_log(w)
