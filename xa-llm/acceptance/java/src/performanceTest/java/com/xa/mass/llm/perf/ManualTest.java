package com.xa.mass.llm.perf;

import com.google.gson.*;
import java.util.*;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static com.xa.mass.llm.perf.Data.*;
import static com.xa.mass.llm.perf.ManualPlan.*;
import static com.xa.mass.llm.perf.Workload.*;

class ManualTest {
    @Test
    void baselinePreservesEveryLoadAndRepetition() {
        var old = WorkloadTest.old;
        for (boolean small : List.of(true, false)) {
            var cases = baseline(small);
            var plan = new StringBuilder();
            for (var c : cases) {
                plan.append(c.name() + "|" + c.seats() + "|" + c.warm() + "|" + c.seconds() + "|" + c.reps() + "|"
                        + c.percent() + "|" + (c.recovery() ? 1 : 0) + "\n");
                for (var l : c.loads())
                    plan.append(l.group() + "|" + l.model() + "|" + l.profile() + "|" + l.clients() + "|"
                            + (int) l.rate() + "|" + l.mode() + "|" + l.offset() + "|" + (l.once() ? 1 : 0)
                            + "\n");
            }
            assertEquals(str(old, small ? "smokeMatrix" : "baselineMatrix"), sha(plan.toString()));
            assertEquals(small ? 3 : 123, cases.stream().mapToInt(Case::reps).sum());
        }

        assertEquals(List.of("short-32", "arrival-32-85"),
                selection(false, "arrival-32-85", null).stream().map(Case::name).toList());
        assertEquals(7, selection(false, null, "reference").size());
        assertEquals(1800, selection(false, null, "soak").getFirst().seconds());
        var profiles = old.getAsJsonObject("profiles");
        assertEquals(profiles.keySet(), PROFILES.keySet());
        for (var e : PROFILES.entrySet()) {
            var p = e.getValue();
            assertEquals(profiles.get(e.getKey()),
                    JSON.toJsonTree(List.of(p.input(), p.first(), p.duration(), p.hz(), p.size(), p.count())),
                    e.getKey());
        }
    }

    @Test
    void fullScanDeduplicationAndRotations() {
        var expected = WorkloadTest.old.getAsJsonObject("scale");
        var full = scan("full");
        assertEquals(17, full.size());
        assertEquals(expected.keySet(), full.keySet());
        assertEquals(35, full.values().stream().mapToInt(List::size).sum());
        for (String k : full.keySet())
            assertEquals(expected.get(k), JSON.toJsonTree(setting(k).asMap().values()));
        assertEquals(List.of(500, 1000, 2000), full.get("A4"));
        assertEquals(List.of(500, 1000), scan("admission").get("A4"));
        assertEquals(List.of(1000, 2000), scan("supply").get("A4"));
        assertEquals(166500, 3 * 30 * RATES.stream().mapToInt(i -> i).sum());
        assertEquals(List.of(1500, 2000, 500, 1000), rotate(CONFIRM, 2));
        for (int shards : List.of(4, 8)) {
            var job = new Job(1000, 1, 0, 0, 1, shards, false, "nonce");
            for (int i = 0; i < shards; i++) {
                Set<Integer> models = new HashSet<>();
                for (var p : job.plan(true))
                    if (p.shard() == i)
                        models.add(p.index() % 2);
                assertEquals(Set.of(0, 1), models);
            }
            assertEquals("nonce00000010", job.plan(true).get(16).id());
        }
    }

    static JsonObject window(String point, int n, int score, String status) {
        return obj("case", "scan-" + point + "-" + n, "repetition", 1, "point", point, "settings", setting(point),
                "target", n, "phase", "scan", "status", status, "costs", obj("cpuMillisPerSuccess", 1), "metrics",
                obj("verifiedQps", score, "qps", score), "valid", !status.equals("invalid"), "reconciliation",
                obj("errors", obj()));
    }

    @Test
    void invalidWindowsNeverWin() {
        var best = window("B5", 1000, 1000, "achieved");
        var cheaper = window("A3", 1000, 950, "below_target");
        var invalid = window("C1", 2000, 2000, "invalid");
        assertEquals(List.of("A3", "B10"),
                choose(List.of(best, cheaper, invalid, window("B10", 2000, 1800, "saturated"))));
        assertEquals(List.of(), choose(List.of(invalid)));
        assertTrue(ManualReport.summarize(List.of(invalid, best)).get("medianQps").isJsonNull());
        assertEquals(975, d(ManualReport.summarize(List.of(cheaper, best, invalid)), "medianQps"));
        assertFalse(yes(ManualReport.summarize(List.of(best, best)), "stable"));
        assertTrue(yes(ManualReport.summarize(List.of(best, best, best)), "stable"));
        assertEquals("invalid", ManualMetrics.classify(1, 1, 0, true));
        assertEquals("saturated", ManualMetrics.classify(.8, .8, .1, false));
        assertEquals("below_target", ManualMetrics.classify(1, .999, 0, false));
        assertEquals("achieved", ManualMetrics.classify(.99, 1, 0, false));
    }

    @Test
    void resumeBindsConfigurationAndCleanWorld(@TempDir Path tmp) throws Exception {
        var p = new Performance(
                new String[] {"--suite", "scale", "--output", tmp.toString(), "--source-dir", "."});
        p.environment = obj("engine", Delivery.ENGINE, "cliSha256", "java-build");
        var m = new Manual(p);
        var scale = new Scale(m);
        var identity = read(tmp.resolve("workload.json"));
        Path prev = Files.createDirectory(tmp.resolve("prior"));
        write(prev.resolve("workload.json"), identity);
        var rows = new ArrayList<JsonObject>();
        rows.add(obj(
                "case", "direct-2-2500", "repetition", 1, "target", 2500, "status", "achieved", "direct", true));
        for (String label : List.of("sdk", "light"))
            rows.add(obj("case", label + "-control-2", "repetition", 1));
        for (int rate : List.of(500, 1000))
            rows.add(window("A0", rate, rate, "achieved"));
        for (var row : rows) {
            row.add("reconciliation", obj("errors", obj()));
            append(prev.resolve("cases.jsonl"), row);
            append(prev.resolve("timeline.jsonl"), obj("case", row.get("case"), "rep", 1));
        }

        var w = obj("point", "A0", "phase", "scan", "step", "complete", "rep", 1, "cleanup", true,
                "monitorDisabled", true, "redis",
                obj("complete", true, "positiveControl", true, "hitCounts", obj("input", 0)), "settings",
                setting("A0"), "rates", List.of(500, 1000), "probes", List.of(obj(), obj()), "digest",
                sha(JSON.toJson(rows)));
        write(prev.resolve("worlds.json"), List.of(w));
        assertEquals(Set.of("A0/1"), scale.resume(prev, null));
        assertEquals(5, m.results.size());
        w.addProperty("cleanup", false);
        write(prev.resolve("worlds.json"), List.of(w));
        assertThrows(Failure.class, () -> scale.resume(prev, null));
        identity.addProperty("digest", "other");
        write(prev.resolve("workload.json"), identity);
        assertThrows(Failure.class, () -> scale.resume(prev, null));
        var scan = obj("contract", "java", "results", rows, "digest", sha(JSON.toJson(rows)));
        assertEquals(rows, Scale.checkedScan(scan, "java"));
        assertThrows(Failure.class, () -> Scale.checkedScan(scan, "mixed"));
        scan.getAsJsonArray("results").remove(0);
        assertThrows(Failure.class, () -> Scale.checkedScan(scan, "java"));
    }

    @Test
    void launchArgsAndAuthority() {
        var plan = Delivery.plan(false, "baseline");
        var flags = new ArrayList<>(List.of("-XX:ActiveProcessorCount=2", "-Xmx2g",
                "--xa.mass.scenarios.llm.usage-enabled=true", "--server.tomcat.threads.max=640",
                "--xa.mass.scenarios.llm.max-queued-output-bytes=262144",
                "--xa.mass.kernel-pacer.assignment-batch-limit=200",
                "--xa.mass.scenarios.llm.max-active-sessions=512", "--xa.mass.scenarios.llm.candidate-count=256",
                "--spring.threads.virtual.enabled=true"));
        World.verifyArguments(flags, plan);
        assertEquals(3, World.availableCpus(List.of("[0.010s][info][gc,init] CPUs: 16 total, 3 available")));
        assertThrows(Failure.class, () -> World.availableCpus(List.of("missing")));
        for (var field : List.of("ActiveProcessorCount=2", "usage-enabled=true", "max-queued-output-bytes=262144",
                     "max-active-sessions=512", "candidate-count=256", "assignment-batch-limit=200")) {
            var altered = flags.stream().map(f -> f.replace(field, field + "0")).toList();
            assertThrows(Failure.class, () -> World.verifyArguments(altered, plan), field);
        }
        var nightly = Delivery.plan(false, "pooled");
        var active = new ArrayList<>(flags);
        active.set(0, "-XX:ActiveProcessorCount=3");
        active.set(4, "--xa.mass.scenarios.llm.max-queued-output-bytes=4194304");
        assertThrows(Failure.class, () -> World.verifyArguments(active, nightly));
        active.add("-XX:CompileThresholdScaling=0.1");
        World.verifyArguments(active, nightly);
        active.add("-XX:TieredStopAtLevel=1");
        assertThrows(Failure.class, () -> World.verifyArguments(active, nightly));
        flags.add(flags.get(2));
        assertThrows(Failure.class, () -> World.verifyArguments(flags, plan));
        flags.removeLast();
        flags.remove(2);
        assertThrows(Failure.class, () -> World.verifyArguments(flags, plan));
        assertThrows(Failure.class,
                ()
                        -> new Performance(
                                new String[] {"--suite", "delivery", "--release-dir", ".", "--output", "."}));
        assertThrows(Failure.class,
                ()
                        -> new Performance(new String[] {"--suite", "scale", "--source-dir", ".", "--scale-phase",
                                "confirmation", "--output", "."}));
        var w = EvidenceTest.world();
        var stats = obj("complete", true, "positiveControl", true, "hashWrites", 1, "hitCounts",
                obj("input", 0, "consumer", 0, "left", 0, "right", 0));
        w.privacy(stats);
        stats.getAsJsonObject("hitCounts").addProperty("left", 1);
        assertThrows(Failure.class, () -> w.privacy(stats));
    }
}
