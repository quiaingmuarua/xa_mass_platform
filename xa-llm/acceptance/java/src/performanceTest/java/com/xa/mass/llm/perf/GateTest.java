package com.xa.mass.llm.perf;

import com.google.gson.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static com.xa.mass.llm.perf.Data.*;

class GateTest {
    static List<JsonObject> rows(int vector) {
        return resource("verdict.json")
                .getAsJsonArray("vectors")
                .get(vector)
                .getAsJsonObject()
                .getAsJsonArray("rows")
                .asList()
                .stream()
                .map(JsonElement::getAsJsonObject)
                .toList();
    }

    @Test
    void frozenPythonVerdictsAndIndependentWindows() {
        for (int i = 0; i <= 1; i++) {
            var expected =
                    resource("verdict.json").getAsJsonArray("vectors").get(i).getAsJsonObject().get("expected");
            var rows = rows(i);
            assertEquals(expected, Gate.verdict(rows, false));
            rows.get(1).addProperty("additionalFirstP99", .501);
            rows.get(1).add("failures", JSON.toJsonTree(Delivery.quality(rows.get(1), false)));
            assertEquals(expected, Gate.verdict(rows, false));
            rows.get(1).getAsJsonArray("issues").add("generatorLag");
            assertEquals("invalid", str(Gate.verdict(rows, false), "status"));
            var combined = new ArrayList<>(rows(1 - i).subList(0, 4));
            combined.addAll(rows.subList(4, 7));
            var result = Gate.verdict(combined, false);
            assertEquals("miss", str(result, "status"));
            var phases = result.getAsJsonObject("experiments");
            assertEquals(i == 1 ? "passed" : "miss", str(phases, "tasks"));
            assertEquals(i == 1 ? "miss" : "passed", str(phases, "short"));
            assertThrows(Failure.class, () -> Gate.verdict(combined.subList(1, 7), false));
        }
    }

    @Test
    void exactThresholds() {
        var row = obj("case", "main", "planned", 18000, "successful", 17982, "issues", List.of(),
                "additionalFirstP99", .5, "usefulSeconds", 204000);
        assertEquals("up", Delivery.branch(row, false));
        for (var bad : List.of(obj("successful", 17981), obj("usefulSeconds", 203999),
                     obj("additionalFirstP99", .500001), obj("additionalFirstP99", null))) {
            var copy = row.deepCopy();
            bad.entrySet().forEach(e -> copy.add(e.getKey(), e.getValue()));
            assertEquals("down", Delivery.branch(copy, false));
        }

        row.getAsJsonArray("issues").add("generatorLag");
        assertNull(Delivery.branch(row, false));
        row.addProperty("case", "recovery");
        row.add("paths", obj("remote", 1));
        assertEquals(List.of("recoveryPaths"), Delivery.quality(row, false));
        var q = obj("case", "short-1", "seconds", 30, "completeInside", 30000, "inside90", 90000);
        assertTrue(Delivery.quality(q, false).isEmpty());
        q.addProperty("completeInside", 29999);
        q.addProperty("inside90", 89999);
        assertEquals(List.of("shortCarry", "shortQps"), Delivery.quality(q, false));
        var probe = obj("offered", 5400, "complete", 5400, "senderMs", obj("p99", 100), "lagMs", obj("p99", 100));
        assertTrue(Delivery.calibrated(probe));
        for (String k : List.of("senderMs", "lagMs")) {
            var copy = probe.deepCopy();
            copy.getAsJsonObject(k).addProperty("p99", 100.001);
            assertFalse(Delivery.calibrated(copy));
        }

        probe.addProperty("complete", 5399);
        assertFalse(Delivery.calibrated(probe));
    }

    @Test
    void invalidDenominatorsAndMissingGuards() {
        for (String field : List.of("sent", "unsent", "blocked", "successful", "plannedCalls", "rep", "carryIn",
                     "seconds", "planned")) {
            var rows = rows(0);
            rows.getFirst().addProperty(field, num(rows.getFirst(), field) + 1);
            assertThrows(Failure.class, () -> Gate.verdict(rows, false), field);
        }

        var rows = rows(0);
        rows.getFirst().getAsJsonObject("integrity").getAsJsonObject("guards").add("after", obj());
        assertThrows(Failure.class, () -> Gate.verdict(rows, false));
        var other = rows(0);
        other.getLast().addProperty("inside90", 90901);
        assertThrows(Failure.class, () -> Gate.verdict(other, false));
    }

    @Test
    void loadIdentity() {
        assertThrows(Failure.class, () -> Delivery.spec(false, true));
        var spec = Delivery.spec(false, false);
        assertEquals(256, num(spec, "candidates"));
        assertEquals(200, num(spec, "assignmentBatch"));
        assertEquals(512, num(spec, "sessions"));
        assertEquals(256, num(spec, "perShard"));
        assertEquals(List.of(2, 4096).toString().replace(" ", ""),
                spec.getAsJsonObject("resourceLimits").get("runtime").toString());
        assertEquals(1010, num(spec.getAsJsonObject("tasks").getAsJsonObject("short"), "rate"));
        assertEquals(obj("answer", List.of(4285, 10262), "coding", List.of(33096, 35487, 39022), "investigation",
                             List.of(131400, 134111, 137592, 142928, 149023)),
                Delivery.templates());
    }

    @Test
    void timelineCannotDiscardAnEmptySecond() {
        var window = obj("case", "main", "seconds", 2, "planned", 1, "completeInside", 1, "successful", 1,
                "usefulSeconds", .2, "busySeconds", .3);
        var a = obj("case", "main", "rep", 1, "second", 1, "counts",
                obj("planned", 1, "completed", 1, "successfulCohort", 1, "usefulSeconds", .2, "busySeconds", .3));
        var b = obj("case", "main", "rep", 1, "second", 2, "counts", obj());
        Publication.timeline(List.of(window), List.of(a, b));
        for (var points : List.of(List.of(a), List.of(a, a), List.of(a, b, b), List.of(b))) {
            assertThrows(Failure.class, () -> Publication.timeline(List.of(window), points));
        }

        b.getAsJsonObject("counts").addProperty("usefulSeconds", .01);
        assertThrows(Failure.class, () -> Publication.timeline(List.of(window), List.of(a, b)));
    }

    @Test
    void onlyScheduledValidComparableHistory(@TempDir Path dir) throws Exception {
        var rec = Gate.verdict(rows(1), false);
        rec.addProperty("event", "schedule");
        rec.addProperty("eligible", true);
        rec.addProperty("smoke", false);
        rec.addProperty("engine", Delivery.ENGINE);
        var spec = Delivery.spec(false, false);
        assertEquals(str(spec.getAsJsonObject("tasks"), "version"), str(spec, "version"));
        rec.addProperty("workload", str(spec, "version"));
        rec.add("calibration", obj("workload", "cpu", "parallelThreads", 4, "calibrationJarSha256", "fixture"));
        rec.addProperty("assignmentBatch", 200);
        assertTrue(Publication.eligible(rec));
        for (String key :
                List.of("event", "status", "engine", "workload", "assignmentBatch", "machine", "settingsSha256", "sdk")) {
            var old = rec.deepCopy();
            old.addProperty(key, key.equals("status") ? "invalid" : "different");
            assertFalse(Publication.comparable(old, rec));
        }

        for (int i = 10; i < 19; i++) {
            rec.addProperty("runId", i + "");
            write(dir.resolve(i + ".json"), rec);
        }

        rec.addProperty("runId", "42");
        var history = Publication.history(rec, dir);
        assertEquals(7, history.getAsJsonObject("byCase").getAsJsonObject("main").getAsJsonArray("runIds").size());
        rec.addProperty("smoke", true);
        assertFalse(Publication.eligible(rec));
    }

    @Test
    void unsafeOrPartialEvidenceOnlyStagesDiagnostics(@TempDir Path tmp) throws Exception {
        var input = Files.createDirectory(tmp.resolve("private"));
        Files.writeString(input.resolve("trace.jsonl"), "private");
        for (String f : Publication.FILES)
            Files.writeString(input.resolve(f), "{}");
        var file = input.resolve("summary.md");
        Files.writeString(file, "{\"apiKey\":\"sentinel\"}");
        var dest = tmp.resolve("failed");
        assertThrows(Failure.class, () -> Publication.stage(input, dest));
        try (var files = Files.list(dest)) {
            assertEquals(Set.of("run-record.json", "summary.json", "summary.md"),
                    Set.copyOf(files.map(f -> f.getFileName().toString()).toList()));
        }

        assertFalse(yes(read(dest.resolve("run-record.json")), "eligible"));
        assertFalse(Files.readString(dest.resolve("summary.md")).contains("sentinel"));
        Files.delete(file);
        Files.createSymbolicLink(file, input.resolve("trace.jsonl"));
        assertThrows(Failure.class, () -> Publication.verify(input));
        assertThrows(Failure.class, () -> Publication.gate(dest));
    }
}
