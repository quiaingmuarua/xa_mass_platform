package com.xa.mass.llm.check;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class EvidenceTest {
    private final JsonObject input = object("""
            {"runId":"test","admin":"a-private","input":"b-private","consumer":"c-private",
             "supplier":"d-private","denied":"e-private","messagesCredential":"f-private"}
            """);

    private static JsonObject object(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    @Test void missingOrReplayedUsageCannotPassWithCorrectTotals() {
        var delivered = new HashMap<String, String>();
        var page = new JsonObject();
        var rows = new JsonArray();
        page.add("recent", rows);
        for (String phase : List.of("json", "stream", "tools", "follow", "cancel", "reuse", "eof", "reported-name")) {
            boolean success = !phase.equals("cancel") && !phase.equals("eof");
            var row = object("""
                    {"model":"test","workerId":"one","receiptVerified":true}
                    """);
            row.addProperty("outcome", success ? "completed" : "execution_error");
            row.addProperty("terminalWritten", success);
            row.addProperty("messageId", "id-" + phase);
            delivered.put("id-" + phase, phase);
            if (phase.equals("reported-name")) row.addProperty("upstreamModel", "origin-reported-name");
            if (phase.equals("tools")) {
                row.addProperty("stopReason", "tool_use");
                row.add("tokens", object("""
                        {"input":2,"output":1,"cacheRead":128,"cacheCreation":32}"""));
            }
            rows.add(row);
        }
        rows.add(object("""
                {"model":"test","workerId":"one","messageId":"429","outcome":"upstream_error","upstreamStatus":429}"""));
        rows.add(object("""
                {"outcome":"rejected"}"""));
        Runnable verify = () -> Evidence.accounting(page, delivered, "one", "test", input);
        verify.run();
        var missing = rows.remove(1);
        assertThrows(Main.Failure.class, verify::run);
        rows.add(rows.get(0).deepCopy());
        assertThrows(Main.Failure.class, verify::run);
        rows.set(rows.size()-1, missing);
        missing.getAsJsonObject().addProperty("receiptVerified", false);
        assertThrows(Main.Failure.class, verify::run);
        missing.getAsJsonObject().addProperty("receiptVerified", true);
        verify.run();
        rows.get(5).getAsJsonObject().addProperty("terminalWritten", true);
        assertThrows(Main.Failure.class, verify::run);
    }

    @Test void resultMustReferenceTheOriginalSignedToolCall() {
        var first = object("""
                {"system":[],"tools":[],"thinking":{},"messages":[{"role":"user","content":"tool"}]}""");
        var follow = object("""
                {"system":[],"tools":[],"thinking":{},"messages":[{"role":"user","content":"tool"},
                {"role":"assistant","content":[{"type":"thinking","signature":"signed_fixture","thinking":"fixture thought"},
                {"type":"tool_use","name":"read","id":"tool_1","input":{"n":1}}]},
                {"role":"user","content":[{"type":"tool_result","tool_use_id":"tool_1","content":"marker"}]}]}""");
        Evidence.history(first, follow, "marker");
        var result = follow.getAsJsonArray("messages").get(2).getAsJsonObject()
                .getAsJsonArray("content").get(0).getAsJsonObject();
        result.addProperty("tool_use_id", "other");
        assertThrows(Main.Failure.class, () -> Evidence.history(first, follow, "marker"));
    }

    @Test void sealRequiresPositiveControlCompleteWindowAndCleanLogs(@TempDir Path work) throws Exception {
        Files.createFile(work.resolve("server.log"));
        var log = Files.createFile(Files.createDirectory(work.resolve("installed-host")).resolve("host.log"));
        var seal = object("""
                {"runId":"test","cleaned":true,"redis":{"positiveControl":true,"complete":true,"hashWrites":2,
                "observedCommands":10,"hitCounts":{"administrator":0,"trusted":0,"messagesCredential":0,
                "input":0,"consumer":0,"denied":0,"provider":0}}}""");
        Evidence.sealed(seal, input, work);
        var redis = seal.getAsJsonObject("redis");
        for (String field : List.of("positiveControl", "complete")) {
            redis.addProperty(field, false);
            assertThrows(Main.Unavailable.class, () -> Evidence.sealed(seal, input, work));
            redis.addProperty(field, true);
        }
        redis.getAsJsonObject("hitCounts").addProperty("input", 1);
        assertThrows(Main.Failure.class, () -> Evidence.sealed(seal, input, work));
        redis.getAsJsonObject("hitCounts").addProperty("input", 0);
        Files.writeString(log, "leaked c-private");
        var failure = assertThrows(Main.Failure.class, () -> Evidence.sealed(seal, input, work));
        assertEquals("private_data", failure.getMessage());
    }
}
