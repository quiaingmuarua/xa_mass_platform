package com.xa.mass.llm.check;

import com.anthropic.models.messages.Message;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static com.xa.mass.llm.check.Main.require;

/** Cross-check independent observers. No raw conversation, secret or upstream error is reported. */
final class Evidence {
    private Evidence() {}

    static void tools(Message tool, JsonObject first, JsonObject follow, String marker) {
        require(first.get("system").equals(JsonParser.parseString("""
                [{"type":"text","text":"Fixture system","cache_control":{"type":"ephemeral"}}]"""))
                && first.get("tools").equals(JsonParser.parseString("""
                [{"name":"read","input_schema":{"type":"object"}}]"""))
                && first.get("thinking").equals(JsonParser.parseString("""
                {"type":"enabled","budget_tokens":1024}"""))
                && first.get("tool_choice").equals(JsonParser.parseString("""
                {"type":"auto"}"""))
                && first.get("fixture_extension").equals(JsonParser.parseString("""
                {"v":29}""")), "tool_request");
        var blocks = tool.content();
        require(blocks.size() == 2 && blocks.getFirst().isThinking() && blocks.getLast().isToolUse(),
                "tool_blocks");
        var thought = blocks.getFirst().asThinking();
        var call = blocks.getLast().asToolUse();
        require(thought.thinking().equals("fixture thought") && thought.signature().equals("signed_fixture")
                && call.id().equals("tool_1"), "tool_response");
        var usage = tool.usage();
        require(usage.inputTokens() == 2 && usage.outputTokens() == 1 && usage.cacheReadInputTokens().orElse(-1L) == 128
                && usage.cacheCreationInputTokens().orElse(-1L) == 32, "tool_usage");
        history(first, follow, marker);
    }

    static void history(JsonObject first, JsonObject follow, String marker) {
        for (String field : Set.of("system", "tools", "thinking"))
            require(first.get(field).equals(follow.get(field)), "tool_context");
        var history = follow.getAsJsonArray("messages");
        require(history.size() == 3 && history.get(0).equals(first.getAsJsonArray("messages").get(0))
                && history.get(1).getAsJsonObject().get("role").getAsString().equals("assistant")
                && history.get(2).getAsJsonObject().get("role").getAsString().equals("user"), "tool_history");
        var content = history.get(1).getAsJsonObject().getAsJsonArray("content");
        var results = history.get(2).getAsJsonObject().getAsJsonArray("content");
        require(content.size() == 2 && results.size() == 1, "history_length");
        var thinking = content.get(0).getAsJsonObject();
        var action = content.get(1).getAsJsonObject();
        var result = results.get(0).getAsJsonObject();
        require("thinking".equals(string(thinking, "type")) && "signed_fixture".equals(string(thinking, "signature"))
                && "fixture thought".equals(string(thinking, "thinking"))
                && "tool_use".equals(string(action, "type")) && "read".equals(string(action, "name"))
                && "tool_1".equals(string(action, "id"))
                && action.get("input").equals(JsonParser.parseString("{\"n\":1}"))
                && "tool_result".equals(string(result, "type")) && "tool_1".equals(string(result, "tool_use_id"))
                && marker.equals(string(result, "content")), "tool_correlation");
    }

    private static String string(JsonObject row, String field) {
        var value = row.get(field);
        return value == null || value.isJsonNull() ? "" : value.getAsString();
    }

    static long baseline(JsonObject page, boolean isolated) {
        var summary = page.getAsJsonObject("summary");
        long finished = summary.get("finished").getAsLong();
        var rows = page.getAsJsonArray("recent");
        require(summary.get("active").getAsInt() == 0 && (!isolated || finished == 0)
                && (finished == 0 ? rows.isEmpty() : !rows.isEmpty()
                && rows.get(0).getAsJsonObject().get("sequence").getAsLong() == finished), "usage_baseline");
        return finished;
    }

    // The observer increments totals before publishing history. Never assume an idle page is complete.
    static JsonArray window(JsonObject page, long before) {
        return window(page, before, 10);
    }

    static JsonArray window(JsonObject page, long before, int count) {
        var summary = page.getAsJsonObject("summary");
        long delta = summary.get("finished").getAsLong() - before;
        require(delta >= 0 && delta <= count, "usage_total");
        var recent = new JsonArray();
        long last = Long.MAX_VALUE;
        for (var element : page.getAsJsonArray("recent")) {
            long sequence = element.getAsJsonObject().get("sequence").getAsLong();
            require(sequence < last && sequence <= before + count, "usage_sequence");
            last = sequence;
            if (sequence > before) recent.add(element);
        }
        if (summary.get("active").getAsInt() != 0 || delta != count || recent.size() != count) return null;
        return recent;
    }

    /** Match actual execution receipts even if both callers accidentally selected equivalent accounts. */
    static void sharedSupply(JsonArray messages, JsonArray responses, String channel) {
        var keys = new HashSet<String>();
        var workers = new HashSet<String>();
        for (var entry : messages) {
            var row = entry.getAsJsonObject();
            if (channel.equals(string(row, "actualApiProvider")) && "completed".equals(string(row, "outcome"))) {
                keys.add(string(row, "consumptionKeyId"));
                workers.add(string(row, "workerId"));
            }
        }
        require(keys.size() == 1 && !keys.contains("") && !workers.contains("") && !responses.isEmpty(),
                "missing_shared_evidence");
        for (var entry : responses) {
            var row = entry.getAsJsonObject();
            require(keys.contains(string(row, "consumptionKeyId")) && workers.contains(string(row, "workerId"))
                    && channel.equals(string(row, "actualApiProvider")), "protocol_supply_split");
        }
    }

    // This isolated workload starts with empty histories and has a single admitted caller.
    static void verifyConsumerRows(JsonArray global, JsonObject personal, JsonObject input) {
        var rows = window(personal, 0, global.size());
        require(rows != null, "consumer_usage");
        privateData(global.toString(), input);
        for (int i = 0; i < global.size(); i++) {
            var operator = global.get(i).getAsJsonObject();
            var expected = operator.deepCopy();
            if (!string(operator, "workerId").isEmpty()) {
                require("messages-proof/messages".equals(string(operator, "provider"))
                        && !operator.has("preferredProvider") && !string(operator, "consumptionKeyId").isEmpty()
                        && "metered".equals(string(operator, "requestedApiProvider"))
                        && "metered".equals(string(operator, "actualApiProvider")), "independent_provider");
            }
            for (var field : Set.of("taskId", "workerId", "provider", "preferredProvider", "apiProvider", "usageType")) {
                require(!rows.get(i).getAsJsonObject().has(field), "provider_disclosure");
                expected.remove(field);
            }
            require(expected.equals(rows.get(i)), "usage_projection");
        }
    }

    static void accounting(JsonArray rows, Map<String, String> delivered, String worker, String model, JsonObject input) {
        require(rows.size() == 10 && delivered.size() == 8, "usage_count");
        int local = 0, rejected = 0, tools = 0, renamed = 0;
        var seen = new HashSet<String>();
        for (var element : rows) {
            var row = element.getAsJsonObject();
            String outcome = string(row, "outcome");
            if (outcome.equals("rejected") && string(row, "model").isEmpty()) {
                local++;
                continue;
            }
            var id = string(row, "messageId");
            require(!id.isEmpty() && seen.add(id) && worker.equals(string(row, "workerId"))
                    && model.equals(string(row, "model")), "usage_route");
            if (outcome.equals("upstream_error") && row.get("upstreamStatus").getAsInt() == 429) {
                rejected++;
                require(!delivered.containsKey(id), "usage_rejection");
                continue;
            }
            var phase = delivered.get(id);
            require(phase != null, "usage_message");
            if (phase.equals("eof") || phase.equals("cancel")) {
                require(!outcome.equals("completed") && !row.get("terminalWritten").getAsBoolean(), "false_completion");
            } else {
                require(outcome.equals("completed") && row.get("receiptVerified").getAsBoolean()
                        && row.get("terminalWritten").getAsBoolean(), "missing_receipt");
            }
            if ("origin-reported-name".equals(string(row, "upstreamModel"))) {
                require(phase.equals("reported-name"), "usage_model");
                renamed++;
            }
            if ("tool_use".equals(string(row, "stopReason"))) {
                require(phase.equals("tools"), "usage_tool_id");
                tools++;
                require(row.get("tokens").equals(JsonParser.parseString("""
                        {"input":2,"output":1,"cacheRead":128,"cacheCreation":32}"""))
                        && string(row, "firstTextMs").isEmpty(), "usage_tool");
            }
        }
        require(local == 1 && rejected == 1 && tools == 1 && renamed == 1, "usage_outcomes");
        privateData(rows.toString(), input);
    }

    static void privateData(String text, JsonObject input) {
        for (var key : Set.of("admin", "input", "consumer", "messagesCredential"))
            require(!text.contains(input.get(key).getAsString()), "private_data");
        if (input.has("markers"))
            for (var marker : input.getAsJsonObject("markers").entrySet())
                require(!text.contains(marker.getValue().getAsString()), "private_marker");
        for (var key : Set.of("denied", "supplier", "alternate", "login"))
            if (input.has(key)) require(!text.contains(input.get(key).getAsString()), "private_data");
        require(!text.contains("signed_fixture") && !text.contains("fixture thought"), "private_thinking");
    }

    static void sealed(JsonObject seal, JsonObject input, Path dir) throws IOException {
        if (!input.get("runId").equals(seal.get("runId")) || !seal.get("cleaned").getAsBoolean())
            throw new Main.Unavailable("cleanup_invalid");
        var redis = seal.getAsJsonObject("redis");
        if (!redis.get("positiveControl").getAsBoolean() || !redis.get("complete").getAsBoolean()
                || redis.get("hashWrites").getAsLong() <= 0 || redis.get("observedCommands").getAsLong() <= 0)
            throw new Main.Unavailable("redis_incomplete");
        var hits = redis.getAsJsonObject("hitCounts");
        var expected = new HashSet<>(Set.of("input", "administrator", "trusted", "consumer"));
        String deployment = string(input, "deployment");
        if (deployment.equals("repair")) {
            expected.addAll(RepairTask.SEATS);
            expected.addAll(Set.of("session", "tool", "answer", "source",
                    "suppliera", "supplierb", "x", "y"));
        } else {
            expected.addAll(Set.of("messagesCredential", "denied", "provider", "personal"));
        }
        if (!hits.keySet().equals(expected)) throw new Main.Unavailable("redis_categories");
        for (var hit : hits.entrySet()) require(hit.getValue().getAsLong() == 0, "redis_leak");
        var logs = deployment.equals("repair") ? Set.of("server.log", "installed-host/host.log", "second/installed-host/host.log")
                : Set.of("server.log", "installed-host/host.log");
        for (var path : logs) {
            try (var lines = Files.lines(dir.resolve(path))) {
                lines.forEach(line -> privateData(line, input));
            }
        }
    }
}
