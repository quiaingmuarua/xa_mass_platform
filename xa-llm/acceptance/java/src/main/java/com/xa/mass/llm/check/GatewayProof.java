package com.xa.mass.llm.check;

import com.anthropic.core.http.Headers;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.errors.SseException;
import com.anthropic.models.messages.Message;
import com.google.gson.JsonObject;
import com.google.gson.JsonArray;
import com.google.gson.JsonParser;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static com.xa.mass.llm.check.Main.require;

/** The proof owns the protocol and verdict. Its parent only provisions and tears down processes. */
final class GatewayProof {
    private final Path dir;
    private final JsonObject input, report, evidence = new JsonObject();
    private final HttpClient observer;
    private final String base, model, marker;
    private final Map<String, String> messages = new HashMap<>();
    private String worker;

    static void run(Path dir, JsonObject report) throws Exception {
        try (var observer = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .version(HttpClient.Version.HTTP_1_1).build()) {
            new GatewayProof(dir, report, observer).run();
        }
    }

    private GatewayProof(Path dir, JsonObject report, HttpClient observer) throws Exception {
        this.dir = dir;
        this.report = report;
        this.observer = observer;
        input = Main.read(dir.resolve("input.json"));
        base = value("url") + "/api/v1/llm";
        model = value("model");
        marker = value("input");
        report.addProperty("runId", value("runId"));
        report.add("messages", evidence);
        evidence.addProperty("sdk", com.anthropic.core.Properties.getPackageVersion());
        evidence.addProperty("sdkLanguage", "java");
        evidence.addProperty("live", false);
        evidence.addProperty("model", model);
    }

    private String value(String field) { return input.get(field).getAsString(); }

    private void stage(String name) {
        report.addProperty("stage", name);
        evidence.addProperty("stage", name);
    }

    private void run() throws Exception {
        stage("admission");
        for (var key : new String[]{"invalid", "denied", "supplier"}) {
            try (var denied = new Messages(base, value(key), model, h -> {})) {
                expectStatus(key.equals("invalid") ? 401 : 403,
                        () -> denied.json(denied.request("denied").maxTokens(1).build()));
            }
        }
        endpoint("/llm/v1/messages", null, "{}", 401);
        endpoint("/llm/v1/messages", value("supplier"), "{}", 403);
        require(workers().isEmpty(), "initial_supply");
        stage("registration");
        try (var origin = new Origin(dir.resolve("origin.p12"), model, value("messagesCredential"), marker)) {
            var ready = signal();
            ready.addProperty("port", origin.port());
            Main.write(dir.resolve("ready.json"), ready);
            awaitWorker();
            evidence.addProperty("workerId", worker);
            try (var client = new Messages(base, value("consumer"), model, this::route)) {
                exercise(client, origin);
                stage("accounting");
                var page = settled();
                Evidence.accounting(page, messages, worker, model, input);
                require(connected(), "lost_worker");
                require(!origin.invalid && origin.requests.size() == 9, "upstream_count");
                evidence.addProperty("usageRows", page.getAsJsonArray("recent").size());
            } finally {
                evidence.addProperty("upstreamCalls", origin.requests.size());
            }
        }
        // The observation window includes Runtime shutdown and scoped Redis cleanup.
        stage("cleanup");
        Main.write(dir.resolve("done.json"), signal());
        Path sealed = dir.resolve("sealed.json");
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (!Files.isRegularFile(sealed)) {
            if (System.nanoTime() >= end) throw new Main.Unavailable("cleanup_timeout");
            Thread.sleep(50);
        }
        var seal = Main.read(sealed);
        Evidence.sealed(seal, input, dir);
        report.add("redis", seal.getAsJsonObject("redis"));
        report.addProperty("cleanup", true);
        stage("complete");
    }

    private JsonObject signal() {
        var signal = new JsonObject();
        signal.addProperty("runId", value("runId"));
        return signal;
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

    private static long elapsed(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    private static void expectStatus(int expected, Runnable call) {
        try {
            call.run();
            throw new Main.Failure("rejection_missing");
        } catch (AnthropicServiceException e) {
            require(e.statusCode() == expected, "wrong_rejection");
        }
    }

    private String endpoint(String path, String key, String body, int expected) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(value("url") + "/api/v1" + path)).timeout(Duration.ofSeconds(5));
        if (key != null) request.header("Authorization", "Bearer " + key);
        if (body != null) request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        var response = observer.send(request.build(), HttpResponse.BodyHandlers.ofString());
        require(response.statusCode() == expected, "management_status");
        return response.body();
    }

    private JsonObject observe(String path, String body) throws Exception {
        return JsonParser.parseString(endpoint(path, value("admin"), body, 200)).getAsJsonObject();
    }

    private JsonArray workers() throws Exception {
        return observe("/runtime-view/worker-groups/chat-workers/workers:preview", "16").getAsJsonArray("workers");
    }

    private boolean connected() throws Exception {
        var rows = workers();
        if (rows.size() != 1) return false;
        var row = rows.get(0).getAsJsonObject();
        if (!worker.equals(row.get("workerId").getAsString())) return false;
        var models = row.getAsJsonObject("workerProperties").get("chat.models");
        var expected = new JsonArray();
        expected.add(model);
        if (models == null || !JsonParser.parseString(models.getAsString()).equals(expected)) return false;
        var ids = new JsonArray();
        ids.add(worker);
        var state = observe("/runtime-view/endpoint-managers/runtime-websocket/workers:network-observe",
                ids.toString()).getAsJsonObject("statesByWorkerId").get(worker);
        return state != null && "connected".equals(state.getAsString());
    }

    private void awaitWorker() throws Exception {
        long start = System.nanoTime();
        var status = dir.resolve("installed-host/messages-status.json");
        while (elapsed(start) < 35_000) {
            if (Files.isRegularFile(status)) {
                var row = Main.read(status).getAsJsonArray("replicas").get(0).getAsJsonObject();
                if ("socket_open".equals(row.get("state").getAsString())) {
                    worker = row.get("workerId").getAsString();
                    if (!worker.isBlank() && connected()) return;
                }
            }
            Thread.sleep(150);
        }
        throw new Main.Unavailable("worker_not_ready");
    }

    private JsonObject settled() throws Exception {
        long start = System.nanoTime();
        do {
            var page = observe("/llm/usage?scope=global", null);
            if (page.getAsJsonObject("summary").get("active").getAsInt() == 0) return page;
            Thread.sleep(100);
        } while (elapsed(start) < 10_000);
        throw new Main.Unavailable("usage_not_settled");
    }
}
