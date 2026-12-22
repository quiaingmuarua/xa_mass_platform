package com.xa.mass.llm.check;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RepairTaskTest {
    @Test void reuseNeedsOneFullSnapshotWhileBorrowingNeedsOnlyThePeer() throws Exception {
        var identities = Map.of("a1", "workerA", "b1", "workerB", "a2", "occupied", "b2", "workerY");
        var expiredY = stock("workerA", "workerB", "workerY");
        expiredY.getAsJsonArray("samples").get(2).getAsJsonObject().addProperty("expiredPending", true);
        var deferredB = stock("workerA", "workerB", "workerY");
        deferredB.getAsJsonArray("samples").get(1).getAsJsonObject().addProperty("ready", false);
        var samples = new ArrayDeque<>(List.of(
                stock("workerA"), stock("workerA", "workerB"), stock("workerY"),
                expiredY, deferredB, stock("workerA", "workerB", "occupied"), stock("workerA", "workerB", "workerY")));
        assertEquals("a2", RepairTask.spare("b2"));
        assertThrows(Main.Failure.class, () -> RepairTask.spare("b1"));
        RepairTask.awaitReady(samples::remove, identities, new JsonObject(), "a1", "b1", RepairTask.spare("a2"));
        assertTrue(samples.isEmpty());
        RepairTask.awaitReady(() -> stock("workerB"), identities, new JsonObject(), "b1");
    }

    private static JsonObject stock(String... ids) {
        var result = JsonParser.parseString("{\"samples\":[]}").getAsJsonObject();
        for (var id : ids) {
            var sample = new JsonObject();
            sample.addProperty("workerId", id);
            sample.addProperty("ready", true);
            sample.addProperty("expiredPending", false);
            result.getAsJsonArray("samples").add(sample);
        }
        return result;
    }

    @Test void editIsConfinedToOneUniqueOccurrenceInTheOnlyWritableSource() {
        var args = Map.of("path", "pagination.py", "old", "broken", "replacement", "fixed");
        var changed = RepairTask.apply("return broken", args);
        assertEquals("return fixed", changed);
        for (var source : new String[]{changed, "broken broken"})
            assertThrows(Main.Failure.class, () -> RepairTask.apply(source, args));
        for (var path : new String[]{"test_pagination.py", "../pagination.py", "/pagination.py"})
            assertThrows(Main.Failure.class, () -> RepairTask.apply("broken",
                    Map.of("path", path, "old", "broken", "replacement", "fixed")));
    }

    @Test void aBorrowingOriginNeedsBothTheToolIdAndTheExactOriginalReport() {
        String turns = """
            {"messages":[{},{"role":"assistant","content":[{"id":"tool_read","type":"tool_use",
            "name":"read","input":{"path":"pagination.py"}}]},
            {"role":"user","content":[{"type":"tool_result","tool_use_id":"tool_read","content":"report"}]}]}
            """;
        RepairOrigin.history(JsonParser.parseString(turns).getAsJsonObject(), 1, "read", "report");
        for (String broken : new String[]{turns.replace("report", "unrelated"), turns.replace("tool_result", "text"),
                turns.replace("pagination.py", "other"), turns.replace("\"tool_read\",\"content\"", "\"wrong\",\"content\"")})
            assertThrows(Main.Failure.class, () ->
                    RepairOrigin.history(JsonParser.parseString(broken).getAsJsonObject(), 1, "read", "report"));
    }

    @Test void noFallbackNeedsAnAdmittedUnboundCallAndTheCorrectStatusReasonPair() {
        var row = JsonParser.parseString("""
                {"gatewayStatus":504,"submitted":true,"durationMs":5000,"workerId":null,"upstreamStatus":null,
                 "receiptVerified":false,"terminalWritten":false,"writeFailed":false,"outcome":"timeout","reason":"binding"}
                """).getAsJsonObject();
        RepairTask.unbound(row, 504);
        assertThrows(Main.Failure.class, () -> RepairTask.unbound(row, 502));
        row.addProperty("gatewayStatus", 502);
        row.addProperty("outcome", "execution_error");
        row.addProperty("reason", "execution");
        RepairTask.unbound(row, 502);
        for (String name : new String[]{"receiptVerified", "terminalWritten", "writeFailed", "submitted"}) {
            var changed = row.deepCopy();
            changed.addProperty(name, !changed.get(name).getAsBoolean());
            assertThrows(Main.Failure.class, () -> RepairTask.unbound(changed, 502));
        }
        row.addProperty("workerId", "unapproved");
        assertThrows(Main.Failure.class, () -> RepairTask.unbound(row, 502));
        row.add("workerId", com.google.gson.JsonNull.INSTANCE);
        row.addProperty("durationMs", 4999);
        assertThrows(Main.Failure.class, () -> RepairTask.unbound(row, 502));
    }
}
