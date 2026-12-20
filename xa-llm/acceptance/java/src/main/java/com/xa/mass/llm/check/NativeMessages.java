package com.xa.mass.llm.check;

import com.anthropic.core.http.Headers;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.errors.SseException;
import com.anthropic.models.messages.Message;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static com.xa.mass.llm.check.Main.require;

/** One ordered Messages workload for each deployment, using the actual SDK and route headers. */
final class NativeMessages {
    private final JsonObject input, report, evidence;
    private final String worker, model, marker;
    private final Map<String, String> messages = new HashMap<>();

    NativeMessages(JsonObject input, JsonObject report, String worker) {
        this.input = input;
        this.report = report;
        this.worker = worker;
        evidence = report.getAsJsonObject("messages");
        evidence.addProperty("workerId", worker);
        model = input.get("model").getAsString();
        marker = input.get("input").getAsString();
    }

    private void stage(String phase) {
        report.addProperty("stage", phase);
        evidence.addProperty("stage", phase);
    }

    void account(JsonArray window) {
        Evidence.accounting(window, messages, worker, model, input);
        evidence.addProperty("usageRows", window.size());
    }

    private void route(Headers headers) {
        var ids = headers.values("X-XA-Message-Id");
        String phase = report.get("stage").getAsString();
        if (phase.equals("tools") && messages.containsValue("tools")) phase = "follow";
        require(ids.size() == 1 && !ids.getFirst().isBlank()
                && messages.putIfAbsent(ids.getFirst(), phase) == null, "message_id");
        require(headers.values("X-XA-Worker-Id").equals(List.of(worker)), "worker_id");
        require(headers.values("X-XA-Selection").equals(List.of("independent")), "selection");
    }

    void deploymentStream(Origin origin) {
        stage("deployment-stream");
        try (var client = new Messages(input.get("url").getAsString() + "/api/v1/llm",
                input.get("consumer").getAsString(), model, this::route)) {
            var reply = client.stream(client.request("deployment-" + marker).build(), text -> {
                require(text.equals("首段"), "deployment_prefix");
                origin.firstText.countDown();
            });
            Messages.answered(reply);
            require(origin.firstText.getCount() == 0 && reply.model().asString().equals(model)
                    && origin.requests.size() == 1, "deployment_stream");
        }
    }

    void checkDeployment(JsonArray rows) {
        var row = rows.get(0).getAsJsonObject();
        require(messages.containsKey(row.get("messageId").getAsString())
                && worker.equals(row.get("workerId").getAsString()) && model.equals(row.get("model").getAsString())
                && row.get("receiptVerified").getAsBoolean() && row.get("terminalWritten").getAsBoolean()
                && row.get("outcome").getAsString().equals("completed"), "deployment_receipt");
        Evidence.privateData(rows.toString(), input);
        evidence.addProperty("usageRows", rows.size());
    }

    void exercise(Origin origin) throws Exception {
        try (var client = new Messages(input.get("url").getAsString() + "/api/v1/llm",
                input.get("consumer").getAsString(), model, this::route)) {
            exercise(client, origin);
        }
    }

    private void exercise(Messages client, Origin origin) throws Exception {
        stage("json");
        long start = System.nanoTime();
        var answer = client.json(client.request("Review Python 'def add(a,b): return a-b'.").system("Review only").build());
        Messages.answered(answer);
        require(answer.model().asString().equals(model) && origin.requests.size() == 1
                && origin.requests.getFirst().get("system").getAsString().equals("Review only"), "json_request");
        evidence.add("json", observation(answer, start));

        stage("stream");
        long sent = System.nanoTime();
        long[] first = {-1};
        var stream = client.stream(client.request(marker).build(), text -> {
            require(text.equals("首段"), "stream_prefix");
            first[0] = elapsed(sent);
            origin.firstText.countDown();
        });
        Messages.answered(stream);
        require(first[0] >= 0 && elapsed(sent) > 10_000 && stream.model().asString().equals(model)
                && origin.requests.size() == 2, "stream_delivery");
        var stats = observation(stream, sent);
        stats.addProperty("firstMillis", first[0]);
        evidence.add("stream", stats);

        stage("tools");
        var tool = client.toolRoundTrip(marker, true);
        require(origin.requests.size() == 4, "tool_count");
        Evidence.tools(tool, origin.requests.get(2), origin.requests.get(3), marker);
        for (var name : new String[]{"toolRoundTrip", "thinkingRoundTrip", "nativeExtension", "cacheUsage", "statelessHistory"})
            evidence.addProperty(name, true);

        stage("errors");
        expectStatus(400, () -> client.json(client.request("wrong").model("not-declared").build()));
        require(origin.requests.size() == 4, "local_rejection_forwarded");
        expectStatus(429, () -> client.json(client.request("reject").build()));
        require(origin.requests.size() == 5, "rejected_replay");
        stage("eof");
        boolean[] prefix = {false};
        try {
            client.stream(client.request("eof").build(), text -> prefix[0] = text.equals("首段"));
            throw new Main.Failure("eof_accepted");
        } catch (SseException error) {
            require(error.statusCode() == 200, "wrong_stream_error");
        } catch (Main.Failure error) {
            if (!"missing_message_stop".equals(error.getMessage())) throw error;
        }
        require(prefix[0] && origin.requests.size() == 6, "eof_prefix");
        evidence.addProperty("incompleteRejected", true);

        stage("cancel");
        client.cancelAfterText(client.request("stop").maxTokens(32).build());
        require(origin.cancelled.await(5, TimeUnit.SECONDS), "upstream_still_open");
        stage("reuse");
        Messages.answered(client.json(client.request("again").build()));
        require(origin.requests.size() == 8, "cancel_count");
        evidence.addProperty("cancelAndReuse", true);

        stage("reported-name");
        var returned = client.stream(client.request("reported-name").maxTokens(32)
                .putAdditionalHeader("user-agent", "opencode/fixture")
                .putAdditionalHeader("x-opencode-session", marker).build(), text -> {});
        Messages.answered(returned);
        require(returned.model().asString().equals("origin-reported-name"), "reported_name");
        var name = new JsonObject();
        name.addProperty("requested", model);
        name.addProperty("response", "origin-reported-name");
        name.addProperty("sameName", false);
        evidence.add("reportedName", name);
        evidence.addProperty("nativeSessionForwarded", true);
    }

    private static JsonObject observation(Message message, long start) {
        var result = new JsonObject();
        result.addProperty("elapsedMillis", elapsed(start));
        result.addProperty("reason", message.stopReason().orElseThrow().asString());
        result.addProperty("responseModel", message.model().asString());
        result.addProperty("tokens", message.usage().outputTokens());
        return result;
    }

    static long elapsed(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    static void expectStatus(int expected, Runnable call) {
        try {
            call.run();
            throw new Main.Failure("rejection_missing");
        } catch (AnthropicServiceException e) {
            require(e.statusCode() == expected, "wrong_rejection");
            if (expected == 401 || expected == 403)
                require(e.headers().values("X-XA-Message-Id").isEmpty(), "admission_message_id");
        }
    }
}
