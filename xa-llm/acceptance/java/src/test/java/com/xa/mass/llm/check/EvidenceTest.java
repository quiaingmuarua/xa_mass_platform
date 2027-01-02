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

    @Test void equivalentChannelsCannotHideSeparateWorkersOrKeys() {
        var messages = new JsonArray();
        var x = object("""
                {"actualApiProvider":"x","outcome":"completed","workerId":"one","consumptionKeyId":"same"}""");
        messages.add(x);
        var responses = new JsonArray();
        responses.add(x.deepCopy());
        Evidence.sharedSupply(messages, responses, "x");
        for (var field : List.of("workerId", "consumptionKeyId", "actualApiProvider")) {
            var other = x.deepCopy();
            other.addProperty(field, "different");
            responses.set(0, other);
            assertThrows(Main.Failure.class, () -> Evidence.sharedSupply(messages, responses, "x"));
        }
    }

    @Test void usageWindowRequiresAllTenNewRowsEvenWhenAlreadyIdle() {
        var page = object("""
                {"summary":{"active":0,"finished":2},"recent":[{"sequence":2},{"sequence":1}]}""");
        assertThrows(Main.Failure.class, () -> Evidence.baseline(page, true));
        long before = Evidence.baseline(page, false);
        assertEquals(2, before);
        var summary = page.getAsJsonObject("summary");
        summary.addProperty("finished", 12);
        var rows = new JsonArray();
        for (int i = 12; i >= 1; i--) {
            var row = new JsonObject();
            row.addProperty("sequence", i);
            rows.add(row);
        }
        page.add("recent", rows);
        assertEquals(10, Evidence.window(page, before).size());
        summary.addProperty("active", 1);
        assertNull(Evidence.window(page, before));
        summary.addProperty("active", 0);
        var missing = rows.remove(0);
        assertNull(Evidence.window(page, before));
        rows.set(0, missing);
        assertNull(Evidence.window(page, before));
        rows.set(1, missing);
        assertThrows(Main.Failure.class, () -> Evidence.window(page, before));
        summary.addProperty("finished", 13);
        assertThrows(Main.Failure.class, () -> Evidence.window(page, before));
    }

    @Test void independentProviderIsVisibleOnlyToTheRuntimeObserver() {
        var global = new JsonArray();
        var row = object("""
                {"sequence":1,"messageId":"m","workerId":"one","provider":"messages-proof/messages","taskId":"t"}""");
        global.add(row);
        var personal = object("""
                {"summary":{"active":0,"finished":1},"recent":[{"sequence":1,"messageId":"m"}]}""");
        var call = personal.getAsJsonArray("recent").get(0).getAsJsonObject();
        for (var item : List.of(row, call)) {
            item.addProperty("consumptionKeyId", "key-1");
            item.addProperty("requestedApiProvider", "metered");
            item.addProperty("actualApiProvider", "metered");
        }
        Runnable verify = () -> Evidence.verifyConsumerRows(global, personal, input);
        verify.run();
        for (var field : List.of("provider", "preferredProvider", "apiProvider", "usageType", "taskId", "workerId")) {
            call.addProperty(field, "internal");
            assertThrows(Main.Failure.class, verify::run);
            call.remove(field);
        }
        for (var item : List.of(row, call)) item.addProperty("actualApiProvider", "other");
        assertThrows(Main.Failure.class, verify::run);
        for (var item : List.of(row, call)) item.addProperty("actualApiProvider", "metered");
        call.addProperty("messageId", "other");
        assertThrows(Main.Failure.class, verify::run);
        call.addProperty("messageId", "m");
        row.addProperty("provider", "wrong/messages");
        assertThrows(Main.Failure.class, verify::run);
    }

    @Test void missingOrReplayedUsageCannotPassWithCorrectTotals() {
        var delivered = new HashMap<String, String>();
        var rows = new JsonArray();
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
        Runnable verify = () -> Evidence.accounting(rows, delivered, "one", "test", input);
        verify.run();
        var missing = rows.remove(1);
        assertThrows(Main.Failure.class, verify::run);
        rows.add(rows.get(0).deepCopy());
        assertThrows(Main.Failure.class, verify::run);
        rows.set(rows.size()-1, missing);
        missing.getAsJsonObject().addProperty("workerId", "other");
        assertThrows(Main.Failure.class, verify::run);
        missing.getAsJsonObject().addProperty("workerId", "one");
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
        var signature = follow.getAsJsonArray("messages").get(1).getAsJsonObject()
                .getAsJsonArray("content").get(0).getAsJsonObject();
        signature.remove("signature");
        assertThrows(Main.Failure.class, () -> Evidence.history(first, follow, "marker"));
        signature.addProperty("signature", "signed_fixture");
        var result = follow.getAsJsonArray("messages").get(2).getAsJsonObject()
                .getAsJsonArray("content").get(0).getAsJsonObject();
        result.addProperty("tool_use_id", "other");
        assertThrows(Main.Failure.class, () -> Evidence.history(first, follow, "marker"));
    }

    @Test void repairSealCoversBothHostsAndEveryCredential(@TempDir Path work) throws Exception {
        for (var log : List.of("server.log", "installed-host/host.log", "second/installed-host/host.log")) {
            Files.createDirectories(work.resolve(log).getParent());
            Files.createFile(work.resolve(log));
        }
        input.addProperty("deployment", "repair");
        var seal = object("""
                {"runId":"test","cleaned":true,"redis":{"positiveControl":true,"complete":true,"hashWrites":2,
                "observedCommands":10,"hitCounts":{"administrator":0,"trusted":0,"consumer":0,"input":0,
                "a1":0,"a2":0,"b1":0,"b2":0,"session":0,"tool":0,"answer":0,"source":0,"suppliera":0,"supplierb":0,"x":0,"y":0}}}""");
        Evidence.sealed(seal, input, work);
        var hits = seal.getAsJsonObject("redis").getAsJsonObject("hitCounts");
        var marker = hits.remove("a2");
        assertThrows(Main.Unavailable.class, () -> Evidence.sealed(seal, input, work));
        hits.add("a2", marker);
        Files.writeString(work.resolve("second/installed-host/host.log"), "a-private");
        assertThrows(Main.Failure.class, () -> Evidence.sealed(seal, input, work));
        seal.getAsJsonObject("redis").getAsJsonObject("hitCounts").remove("b2");
        assertThrows(Main.Unavailable.class, () -> Evidence.sealed(seal, input, work));
    }

    @Test void sealRequiresPositiveControlCompleteWindowAndCleanLogs(@TempDir Path work) throws Exception {
        Files.createFile(work.resolve("server.log"));
        var log = Files.createFile(Files.createDirectory(work.resolve("installed-host")).resolve("host.log"));
        var seal = object("""
                {"runId":"test","cleaned":true,"redis":{"positiveControl":true,"complete":true,"hashWrites":2,
                "observedCommands":10,"hitCounts":{"administrator":0,"trusted":0,"messagesCredential":0,
                "input":0,"consumer":0,"denied":0,"provider":0,"personal":0}}}""");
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
