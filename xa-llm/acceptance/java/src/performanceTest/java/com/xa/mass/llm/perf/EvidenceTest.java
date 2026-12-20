package com.xa.mass.llm.perf;

import com.google.gson.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.xa.mass.llm.perf.Data.*;
import static com.xa.mass.llm.perf.Workload.*;

class EvidenceTest {
    static Attempt request(String cid, double due, String worker) {
        var r = Attempt.single(cid, A, due, SHORT, "normal", "A");
        r.mid = "m-" + cid;
        r.worker = worker;
        r.input = 1024;
        r.http = 200;
        r.start = due;
        r.wire = due + .001;
        r.first = due + .002;
        r.stop = due + .011;
        r.end = r.stop;
        r.events = 7;
        r.outcome = "complete";
        return r;
    }

    static OriginServer.Observation origin(double start, double end, String provider) {
        var o = new OriginServer.Observation();
        o.at = start;
        o.first = start + .001;
        o.end = end;
        o.model = A;
        o.provider = provider;
        o.input = 1024;
        o.events = 7;
        o.deltas = 2;
        o.outcome = "complete";
        o.concurrent = 1;
        return o;
    }

    static World world() {
        var w = new World(
                null, new World.Plan(ManualPlan.pair(2, 2, false), obj(), 32, null, false, false), null, obj());
        w.workers.put("a", new World.Worker("left", 1, List.of(A), false));
        w.workers.put("b", new World.Worker("left", 2, List.of(A), false));
        w.workers.put("c", new World.Worker("right", 1, List.of(B), false));
        return w;
    }

    static String receipt(String key) {
        return "Messages verified messageId=m-" + key + " model=model-a workerId=a upstreamStatus=200\n";
    }

    @Test
    void requireOneMatchingReceiptAndPhysicalExecution() {
        var call = request("1", 1, "a");
        var execution = origin(1, 1.008, "left");
        var batch = new Batch(List.of(call), Map.of("1", execution), 1, 0, 1, false);
        String ingress = "1 200 200 PASSED m-1 a\n";
        batch.reconcile(world(), receipt("1"), ingress);
        assertEquals(1, num(batch.proof, "complete"));
        for (String line : List.of("", receipt("2"), receipt("1") + receipt("1"),
                     receipt("1").replace("workerId=a", "workerId=b"))) {
            var fresh = new Batch(List.of(request("1", 1, "a")), batch.calls, 1, 0, 1, false);
            assertThrows(Failure.class, () -> fresh.reconcile(world(), line, ingress));
        }

        for (String line :
                List.of("", ingress + ingress, ingress.replace("m-1", "m-3"), ingress.replace("200", "429"))) {
            assertThrows(Failure.class, () -> batch.reconcile(world(), receipt("1"), line));
        }

        execution.concurrent = 3;
        assertThrows(Failure.class, () -> batch.reconcile(world(), receipt("1"), ingress));
        execution.concurrent = 1;
        execution.provider = "right";
        assertThrows(Failure.class, () -> batch.reconcile(world(), receipt("1"), ingress));
        execution.provider = "left";
        call.stop = 0;
        assertThrows(Failure.class, () -> batch.reconcile(world(), receipt("1"), ingress));
    }

    @Test
    void incompleteWriteAndNoOverlappingWorker() {
        var first = request("1", 1, "a");
        first.outcome = "incomplete";
        first.stop = 0;
        var origins = Map.of("1", origin(1, 2, "left"), "2", origin(1.5, 2.5, "left"));
        var b = new Batch(List.of(first, request("2", 1.5, "a")), origins, 1, 0, 2, false);
        String log = receipt("1") + receipt("2");
        String access = "1 200 200 PASSED\n2 200 200 PASSED\n";
        assertThrows(Failure.class, () -> b.reconcile(world(), log, access));
        origins.get("2").at = 2;
        b.reconcile(world(), log, access);
        assertEquals(1, num(b.proof, "complete"));
        assertEquals(2, num(b.proof, "receipts"));
    }

    @Test
    void distinguishRefusalsTimeoutAndLateHeaders() {
        var row = request("1", 1, "a");
        row.outcome = "http_429";
        row.http = 429;
        row.limiter = "REJECTED";
        assertEquals("gateway_429", row.classification());
        row.limiter = "PASSED";
        row.upstream = "429";
        assertEquals("runtime_429", row.classification());
        row.http = 504;
        row.outcome = "http_504";
        assertEquals("http_504_bound", row.classification());
        row.worker = null;
        assertEquals("http_504_no_binding_observed", row.classification());
        row.start = 1.005;
        row.wire = 1.115;
        assertEquals(.115, Metrics.p99(Metrics.lag(List.of(row))), 1e-9);
        row.wait = .1;
        assertEquals(.015, Metrics.p99(Metrics.lag(List.of(row))), 1e-9);
    }

    @Test
    void noPartialTaskCreditAndDurationIsCapped() {
        var calls = new ArrayList<Attempt>();
        var origins = new HashMap<String, OriginServer.Observation>();
        int[] at = {0, 2, 5, 14};
        for (int i = 0; i < 3; i++) {
            String id = "one-1-0.1." + i + ".1";
            var r = new Attempt(id, "task", "chat", A, 0, i, profile(id), "normal", "a");
            r.outcome = "complete";
            r.worker = "a";
            r.selection = i == 0 ? "initial" : "reused";
            r.end = r.stop = 10 + i;
            r.planned = i;
            r.wire = i + .1;
            r.first = i + .2;
            calls.add(r);
            origins.put(id, origin(at[i], at[i + 1], "left"));
        }

        var batch = new Batch(calls, origins, 1, 0, 12, false);
        batch.sessions = List.of();
        var score = Metrics.score(world(), batch, "main", 1, 13, 60, new Metrics.Timeline(1, 13));
        assertEquals(12, d(score, "busySeconds"));
        assertEquals(11, d(score, "usefulSeconds"));
        assertEquals(1, num(score, "carryIn"));
        assertEquals(0, num(score, "successful"));
        for (boolean late : List.of(true, false)) {
            if (!late)
                calls.getLast().outcome = "stream_eof";
            var row = Metrics.score(world(), batch, "main", 0, 13, late ? 11 : 60, new Metrics.Timeline(0, 13));
            assertEquals(0, d(row, "usefulSeconds"));
            assertEquals(13, d(row, "failedSeconds"));
            assertEquals(0, num(row, "successful"));
        }
    }

    @Test
    void arrivalAndStopWindowsAreDistinct() {
        var early = request("1", .995, "a");
        var late = request("2", 1.995, "a");
        var b = new Batch(List.of(early, late),
                Map.of("1", origin(.996, 1.005, "left"), "2", origin(1.996, 2.005, "left")), 1, 0, 1, false);
        var m = ManualMetrics.stats(b.rows, b, 1, 2);
        assertEquals(1, num(m, "afterWindow"));
        assertEquals(1, num(m, "windowCompletions"));
        assertEquals(1, num(m, "planned"));
        assertNull(Metrics.ratio(1, 0));
        assertFalse(Metrics.inside(2, 1, 2));
        assertTrue(Metrics.inside(1, 1, 2));
    }

    @Test
    void occupancyIntersectsActualSharedSlots() {
        var calls = new ArrayList<Attempt>();
        var origins = new HashMap<String, OriginServer.Observation>();
        for (int i = 0; i < 4; i++) {
            var r = Attempt.single("b" + i, B, 0, "long", "normal", "B");
            calls.add(r);
            origins.put(r.cid, origin(0, 10, "right"));
        }

        for (int i : List.of(2, 8)) {
            var r = Attempt.single("c" + i, C, i, "short", "normal", "C");
            r.start = i;
            r.end = i + 5;
            r.http = 504;
            r.outcome = "http_504";
            calls.add(r);
        }

        var b = new Batch(calls, origins, 1, 0, 10, false);
        var c = ManualMetrics.contention(b).getAsJsonObject("C");
        assertEquals(2, num(c, "failures"));
        assertEquals(9, d(c, "allSlotsBusyWithBSeconds"));
        assertEquals(1, num(c, "failuresOverlappingFullMoreThan4800ms"));
        origins.remove("b3");
        assertEquals(0, d(ManualMetrics.contention(b).getAsJsonObject("C"), "allSlotsBusyWithBSeconds"));
    }

    @Test
    void twoWorkersCanReuseOneProvider() {
        var rows = new ArrayList<Attempt>();
        for (int i = 0; i < 4; i++) {
            var r = new Attempt("r" + i, "task", "session", A, 1, i, PROFILES.get(SHORT), "normal", "a");
            r.worker = List.of("a", "b", "c", "a").get(i);
            r.selection = List.of("initial", "reused", "borrowed", "reused").get(i);
            r.planned = i;
            r.outcome = "complete";
            rows.add(r);
        }

        var result = Metrics.affinity(rows, world().workers, 0, 5);
        assertEquals(1, num(result, "returned"));
        assertEquals(2. / 3, d(result, "reuseRatio"));
        rows.getLast().worker = "c";
        assertThrows(Failure.class, () -> Metrics.affinity(rows, world().workers, 0, 5));
    }

    @Test
    void guardedWindowsKeepTheExactGenerationClock() {
        double base = 500.000000003;
        for (int guard : List.of(60, 15, 0)) {
            var job = new Job(1, 5, guard, 0, 1, 4, guard == 60, "fixture");
            var calls = new ArrayList<Attempt>();
            var parents = new HashMap<Integer, String>();
            for (var p : job.plan()) {
                if (!job.multi()) {
                    calls.add(Attempt.single(p.id(), A, base + p.due(), SHORT, "normal", A));
                    continue;
                }
                if (p.kind() == 0)
                    parents.put(p.index(), p.id());
                String parent = parents.get(p.parent());
                String key = parent == null ? p.id() : parent + "/" + p.id();
                for (int step = 0; step < rounds(p.kind()); step++) {
                    String id = key + "." + p.kind() + "." + step + ".1";
                    calls.add(new Attempt(id, p.id(), parent == null ? p.id() : parent, A, base + p.due(),
                            step, profile(id), "normal", A));
                }
            }
            var batch = new Batch(calls, Map.of(), base, guard, job.seconds(), false);
            assertEquals(base + guard, batch.start);
            assertEquals(base + guard + job.seconds(), batch.end);
            if (guard > 0)
                assertNotEquals(base, batch.start - guard);
            batch.verifyPlan(job);
        }
    }

    @Test
    void positionDiagnosticsDistinguishIdTimeAndSessionWithoutWeakeningEquality() {
        var job = new Job(1, 1, 0, 0, 1, 4, false, "fixture");
        String task = job.plan().getFirst().id();
        for (String reason : List.of("wrong_request_id", "wrong_due", "wrong_session")) {
            var call = new Attempt(reason.equals("wrong_request_id") ? "private" : task, task,
                    reason.equals("wrong_session") ? "private" : null, A,
                    reason.equals("wrong_due") ? Math.nextUp(1.0) : 1, 0, PROFILES.get(SHORT), "normal", A);
            var batch = new Batch(List.of(call), Map.of(), 1, 0, 1, false);
            assertEquals(reason, assertThrows(Failure.class, () -> batch.verifyPlan(job)).getMessage());
            assertEquals(0, num(batch.proof, "position"));
            assertEquals(0, num(batch.proof, "step"));
            assertEquals(reason.equals("wrong_due") ? Math.ulp(1.0) * 1e9 : 0, d(batch.proof, "dueDeltaNs"));
            assertFalse(batch.proof.toString().contains("private"));
        }
    }

    @Test
    void missingPositionOrContinuingAfterFailure() {
        var job = new Job(1, 5, 0, 0, 10, 4, true, "example");
        var calls = new ArrayList<Attempt>();
        for (var p : job.plan())
            for (int i = 0; i < rounds(p.kind()); i++) {
                String cid = p.id() + "." + p.kind() + "." + i + ".10";
                calls.add(new Attempt(cid, p.id(), p.id(), A, 1 + p.due(), i, profile(cid), "normal", "a"));
            }
        new Batch(calls, Map.of(), 1, 0, 5, false).verifyPlan(job);
        assertThrows(Failure.class,
                () -> new Batch(calls.subList(0, calls.size() - 1), Map.of(), 1, 0, 5, false).verifyPlan(job));
        calls.stream().filter(c -> c.step == 1).findFirst().orElseThrow().outcome = "complete";
        assertThrows(Failure.class, () -> new Batch(calls, Map.of(), 1, 0, 5, false));
    }

    @Test
    void totalPlatformCostIncludesIdleAndExcludesTheFixture() {
        var samples = new ArrayList<Resources.Sample>();
        for (int i = 0; i < 5; i++) {
            var roles = Map.of("runtime", obj("cpuSeconds", i, "rssBytes", 300), "redis",
                    obj("cpuSeconds", i * .25, "rssBytes", 10, "commands", i * 100), "load",
                    obj("cpuSeconds", i * 3, "rssBytes", 500));
            samples.add(new Resources.Sample(
                    i, roles, Map.of("idle", (long) i, "pswpin", 0L, "pswpout", 0L, "total", 4L * i)));
        }

        var idle = obj("platformCores", .25, "redisOps", 10);
        var result = Resources.analyze(samples, 5, idle, 0, 0, true);
        assertEquals(1.25, d(result, "platformCores"));
        assertEquals(310, d(result, "simultaneousPeakMiB") * 1048576);
        assertTrue(result.get("perTask").isJsonNull());
        assertTrue(result.get("perEffectiveSecond").isJsonNull());
        var score = Resources.analyze(samples, 5, idle, 10, 5, true);
        assertEquals(500, d(score.getAsJsonObject("perEffectiveSecond"), "extraCpuMs"));
        assertEquals(100, d(score.getAsJsonObject("perTask"), "redisCommands"));
        assertThrows(Failure.class, () -> Resources.analyze(samples, 7, idle, 0, 0, true));
        assertThrows(Failure.class, () -> Resources.analyze(List.of(), 1, idle, 0, 0, true));
    }
}
