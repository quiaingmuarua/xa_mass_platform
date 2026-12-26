package com.xa.mass.llm.perf;

import java.nio.file.*;
import java.util.*;
import com.google.gson.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;
import static com.xa.mass.llm.perf.Data.*;

/** Pass and miss are generated from the old verdict vectors, without deploying services. */
class PublicationTest {
    @Test
    void failedMeasurementKeepsOnlyCurrentRunAggregates(@TempDir Path dir) throws Exception {
        var cli = new Performance(
                new String[] {"--suite", "delivery", "--source-dir", ".", "--output", dir.toString()});
        var delivery = new Delivery(cli);
        var world = deployment(Delivery.spec(false, false), true);
        delivery.worlds.add(world);
        delivery.cases.add(obj("case", "main", "successful", 17982, "planned", 18000, "trace", "private"));
        delivery.checkpoint("up");
        var path = dir.resolve("progress.json");
        assertEquals("incomplete", str(read(path), "reason"));
        delivery.current = obj("position", 4, "step", 1, "dueDeltaNs", -0.0000568, "offered", 99, "receipts", 85,
                "sessionId", "private");
        delivery.snapshot(new Failure("wrong_due"));
        var snapshot = read(path);
        assertFalse(snapshot.toString().contains("private"));
        snapshot.addProperty("secret", "private");
        snapshot.getAsJsonObject("batch").addProperty("workerId", "private");
        snapshot.getAsJsonObject("batch").addProperty("complete", "private");
        write(path, snapshot);
        var dest = dir.resolve("failed");
        assertThrows(Failure.class, () -> Publication.stage(dir, dest));
        var record = read(dest.resolve("run-record.json"));
        assertFalse(Publication.eligible(record));
        assertFalse(record.has("diagnostics"));
        var data = read(dest.resolve("summary.json")).getAsJsonObject("diagnostics");
        assertEquals("up", str(data, "phase"));
        assertEquals("tasks", str(data, "experiment"));
        assertEquals("wrong_due", str(data, "reason"));
        assertEquals(85, num(data.getAsJsonObject("batch"), "receipts"));
        assertEquals(-0.0000568, d(data.getAsJsonObject("batch"), "dueDeltaNs"));
        assertEquals(50, num(data.getAsJsonObject("calibration").getAsJsonObject("senderMs"), "p99"));
        assertEquals(17982, num(data.getAsJsonArray("windows").get(0).getAsJsonObject(), "successful"));
        assertTrue(Files.readString(dest.resolve("summary.md")).contains("wrong_due"));
        for (String name : List.of("summary.json", "run-record.json", "summary.md"))
            assertFalse(Files.readString(dest.resolve(name)).contains("private"));
        assertThrows(Failure.class, () -> Publication.gate(dest));

        snapshot.getAsJsonObject("run").addProperty("attempt", "previous");
        write(path, snapshot);
        var stale = dir.resolve("stale");
        assertThrows(Failure.class, () -> Publication.stage(dir, stale));
        assertFalse(read(stale.resolve("summary.json")).has("diagnostics"));
        Files.delete(path);
        Files.createSymbolicLink(path, dest.resolve("summary.json"));
        var linked = dir.resolve("linked");
        assertThrows(Failure.class, () -> Publication.stage(dir, linked));
        assertFalse(read(linked.resolve("summary.json")).has("diagnostics"));
    }

    static JsonObject deployment(JsonObject spec, boolean tasks) {
        var counters = obj();
        for (String role : List.of("runtime", "host", "nginx", "redis"))
            counters.add(role, obj("swapBytes", 0, "oom", 0));
        int n = tasks ? 5400 : 25000;
        return obj("name", tasks ? "tasks" : "short", "seats", 400, "topology", spec.get("topology"), "properties",
                400, "gateway", spec.get("ingress"), "eligibleAtStart", 400, "eligibleAfterDrain", 400,
                "assignmentBatch", 200, "cleanup", true, "monitorDisabled", true, "clockErrorMs", .01, "redis",
                obj("hashWrites", 2, "positiveControl", true, "complete", true, "hitCounts",
                        obj("consumer", 0, "input", 0, "local-01", 0, "local-02", 0, "remote", 0,
                                "personal", 0, "peer1", 0, "peerKey", 0, "provider", 0)),
                "budget",
                obj("final", counters, "limits", spec.get("resourceLimits"), "runtimeCPUs", List.of(0, 1),
                        "helperCPUs", List.of(2, 3), "redisMiB", 1024),
                "drained", obj("active", 0, "queuedBytes", 0, "reservedSlots", 0), "idle", obj("samples", 20),
                "precheck", obj("offered", 150, "paths", obj("remote", 75, "local", 75)), "warmup",
                obj("offered", 600), "calibrated", true, "direct",
                obj("rate", tasks ? 40 : 1250, "offered", n, "complete", n, "senderMs", obj("p99", 50), "lagMs",
                        obj("p99", 10)));
    }
    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void onlyFullPassOpensTheGate(int vector, @TempDir Path dir) throws Exception {
        var cli = new Performance(
                new String[] {"--suite", "delivery", "--source-dir", ".", "--output", dir.toString()});
        var spec = Delivery.spec(false, false);
        write(dir.resolve("workload.json"), spec);
        var env = obj("commit", Publication.env("GITHUB_SHA", "1".repeat(40)), "engine", Delivery.ENGINE,
                "cliSha256", "0".repeat(64), "calibration", obj(), "releases", obj(), "sdk", "3.25.0");
        write(dir.resolve("environment.json"), env);
        var rows = GateTest.rows(vector);
        var timeline = new StringBuilder();
        for (var row : rows) {
            row.add("withoutUpstreamStatus", obj());
            row.getAsJsonObject("affinity").addProperty("observed", 0);
            var timing = row.getAsJsonObject("timing");
            timing.add("originLagMs", obj());
            timing.add("senderLagMs", obj());
            var res = row.getAsJsonObject("resources");
            res.addProperty("maxGap", 1);
            res.addProperty("samples", num(row, "seconds"));
            for (String role : List.of("host-remote", "nginx", "redis", "load", "origin"))
                res.getAsJsonObject("roles").add(role, obj("cpuCores", 0));
            append(dir.resolve("cases.jsonl"), row);
            var counts = obj("planned", row.get("planned"), "completed", row.get("completeInside"),
                    "successfulCohort", row.get("successful"), "busySeconds", row.get("busySeconds"),
                    "usefulSeconds", row.get("usefulSeconds"));
            for (int i = 1; i <= num(row, "seconds"); i++)
                timeline.append(JSON.toJson(obj("case", row.get("case"), "rep", 1, "second", i, "counts",
                                        i == 1 ? counts : obj())))
                        .append('\n');
        }

        Files.writeString(dir.resolve("timeline.jsonl"), timeline);
        Files.writeString(dir.resolve("trace.jsonl"), "private");
        var tasks = deployment(spec, true);
        var shortRun = deployment(spec, false);
        Publication.publish(cli, spec, List.of(tasks, shortRun), rows);
        var stage = dir.resolve("safe");
        Publication.stage(dir, stage);
        try (var paths = Files.list(stage)) {
            assertEquals(Set.copyOf(Publication.FILES),
                    Set.copyOf(paths.map(p -> p.getFileName().toString()).toList()));
        }

        if (vector == 0)
            Publication.gate(stage);
        else
            assertThrows(Failure.class, () -> Publication.gate(stage));
        var record = read(stage.resolve("run-record.json"));
        record.addProperty("status", "forged");
        write(stage.resolve("run-record.json"), record);
        assertThrows(Failure.class, () -> Publication.verify(stage));
        var proof = read(dir.resolve("reconciliation.json"));
        for (String key : List.of("eligibleAfterDrain", "properties", "seats")) {
            var copy = proof.deepCopy();
            copy.getAsJsonArray("worlds").get(0).getAsJsonObject().addProperty(key, 399);
            assertThrows(Failure.class, () -> Gate.verifyWorlds(copy, rows, spec));
        }

        var missing = proof.deepCopy();
        missing.getAsJsonArray("worlds").get(0).getAsJsonObject()
                .getAsJsonObject("redis").getAsJsonObject("hitCounts").remove("peerKey");
        assertThrows(Failure.class, () -> Gate.verifyWorlds(missing, rows, spec));
        tasks.getAsJsonObject("redis").getAsJsonObject("hitCounts").addProperty("consumer", 1);
        assertThrows(Failure.class, () -> Gate.deployment(tasks));
        Files.writeString(dir.resolve("cases.jsonl"), "\n", StandardOpenOption.APPEND);
        assertThrows(Exception.class, () -> Publication.verify(dir));
    }
}
