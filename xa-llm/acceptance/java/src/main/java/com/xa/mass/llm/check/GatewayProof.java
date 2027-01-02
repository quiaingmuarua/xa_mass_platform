package com.xa.mass.llm.check;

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
import java.util.List;
import java.util.concurrent.TimeUnit;

import static com.xa.mass.llm.check.Main.require;
import static com.xa.mass.llm.check.NativeMessages.elapsed;

/** The proof owns the protocol and verdict. Its parent only provisions and tears down processes. */
final class GatewayProof {
    private final Path dir;
    private final JsonObject input, report, evidence = new JsonObject();
    private final HttpClient observer;
    private final String base, model, marker, deployment;
    private String worker;
    private final CodexTask task;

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
        deployment = value("deployment");
        task = new CodexTask(dir, input, this::stage, this::cool);
        if (!List.of("independent", "repair").contains(deployment))
            throw new Main.Unavailable("deployment");
        evidence.addProperty("deployment", deployment);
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

    private void admission() throws Exception {
        stage("admission");
        for (var key : new String[]{"invalid", "denied", "supplier"}) {
            try (var denied = new Messages(base, value(key), model, h -> {})) {
                NativeMessages.expectStatus(key.equals("invalid") ? 401 : 403,
                        () -> denied.json(denied.request("denied").maxTokens(1).build()));
            }
        }
        endpoint("/llm/v1/messages", null, "{}", 401);
        endpoint("/llm/v1/messages", value("supplier"), "{}", 403);
        require(workers().isEmpty(), "initial_supply");
    }

    private void run() throws Exception {
        if (deployment.equals("repair")) {
            repair();
            return;
        }
        admission();
        stage("registration");
        try (var origin = new Origin(dir.resolve("origin.p12"), model, value("messagesCredential"), marker)) {
            origin.responses(this.task);
            var ready = signal();
            ready.addProperty("port", origin.port());
            Main.write(dir.resolve("ready.json"), ready);
            awaitWorker();
            long before = Evidence.baseline(usage(), true);
            require(!origin.invalid && origin.requests.isEmpty(), "startup_inference");
            var workload = new NativeMessages(input, report, worker);
            try {
                workload.exercise(origin);
                stage("accounting");
                var global = settled(before, 10);
                var personal = JsonParser.parseString(endpoint("/llm/usage?scope=me",
                        value("login"), null, 200)).getAsJsonObject();
                Evidence.verifyConsumerRows(global, personal, input);
                workload.account(global);
                // This login can manage keys and read Usage, but cannot consume directly.
                try (var platform = new Messages(base, value("login"), model, h -> {})) {
                    NativeMessages.expectStatus(403, () -> platform.json(platform.request("denied").maxTokens(1).build()));
                }
                var denied = settled(before + 10, 1).get(0).getAsJsonObject();
                require(denied.get("gatewayStatus").getAsInt() == 403 && !denied.get("submitted").getAsBoolean(),
                        "platform_inference");
                report.addProperty("platformInferenceDenied", true);
                require(connected(), "lost_worker");
                require(!origin.invalid && origin.requests.size() == 9, "upstream_count");
                var shared = new JsonObject();
                shared.addProperty("messagesCredential", worker);
                responses(shared, global);
                stage("cleanup");
                Main.write(dir.resolve("done.json"), signal());
                var seal = await("sealed", 60);
                require(!origin.invalid && origin.requests.size() == 9, "late_inference");
                Evidence.sealed(seal, input, dir);
                report.add("redis", seal.getAsJsonObject("redis"));
                report.addProperty("cleanup", true);
            } finally {
                evidence.addProperty("upstreamCalls", origin.requests.size());
            }
        }
        stage("complete");
    }

    private void repair() throws Exception {
        stage("registration");
        try (var origin = new RepairOrigin(dir, input)) {
            origin.responses(this.task);
            var ready = signal();
            ready.addProperty("port", origin.port());
            Main.write(dir.resolve("ready.json"), ready);
            var seats = await("start", 60).getAsJsonObject("workers");
            var task = new RepairTask(dir, input, evidence, origin, seats, this::stage);
            task.verifyWorkers(workers());
            long before = Evidence.baseline(usage(), true);
            try {
                task.exercise(() -> observe("/runtime-view/worker-groups/chat-workers/pools:observe",
                        "{\"poolName\":\"chat-model-target\",\"sampleLimit\":16}"), this::switchGroup);
            } catch (Exception error) {
                if (origin.failure != null) throw new Main.Failure(origin.failure);
                throw error;
            }
            stage("accounting");
            var messages = settled(before, 7);
            task.account(messages);
            stage("instance-cooldown");
            cooldown(seats);
            require(Evidence.baseline(usage(), false) == before + 7, "cooldown_submitted_inference");
            responses(seats, messages);
            stage("cleanup");
            Main.write(dir.resolve("done.json"), signal());
            var seal = await("sealed", 60);
            origin.verify();
            Evidence.sealed(seal, input, dir);
            report.add("redis", seal.getAsJsonObject("redis"));
            report.addProperty("cleanup", true);
            stage("complete");
        }
    }

    private void responses(JsonObject workers, JsonArray messages) throws Exception {
        String token = value("consumer");
        stage("responses-protocol");
        var request = new JsonObject();
        request.addProperty("model", model);
        request.addProperty("stream", true);
        request.addProperty("store", false);
        request.addProperty("input", marker);
        if (deployment.equals("repair")) {
            // Y has the same actual model, but only a Messages endpoint.
            long baseline = Evidence.baseline(usage(), false);
            endpoint("/llm/v1/responses", value("alternate"), request.toString(), 403);
            var denied = settled(baseline, 1).get(0).getAsJsonObject();
            require(!denied.get("submitted").getAsBoolean()
                    && "protocol_mismatch".equals(denied.get("reason").getAsString()), "wrong_protocol_admitted");
        }
        long before = Evidence.baseline(usage(), false);
        if (deployment.equals("repair")) task.exercise();
        else {
            // The origin withholds the terminal until the user can read text through HTTPS.
            var post = HttpRequest.newBuilder(URI.create(base + "/v1/responses")).timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json").header("Authorization", "Bearer " + token)
                    .POST(HttpRequest.BodyPublishers.ofString(request.toString())).build();
            var reply = observer.send(post, HttpResponse.BodyHandlers.ofLines());
            try (var lines = reply.body()) {
                require(reply.statusCode() == 200, "release_responses");
                boolean completed = false;
                for (var it = lines.iterator(); it.hasNext();) {
                    String line = it.next();
                    if (!line.startsWith("data:")) continue;
                    var event = JsonParser.parseString(line.substring(5)).getAsJsonObject();
                    switch (event.get("type").getAsString()) {
                        case "response.output_text.delta" -> {
                            require("Responses ready.".equals(event.get("delta").getAsString()), "release_text");
                            task.textReceived.countDown();
                        }
                        case "response.completed" -> completed = true;
                    }
                }
                require(completed && task.textReceived.getCount() == 0, "release_responses");
            }
        }
        stage("responses-usage");
        var receipt = new JsonObject();
        report.add("responses", receipt);
        var responses = settled(before, task.count());
        task.verify(responses, receipt, workers);
        Evidence.sharedSupply(messages, responses, deployment.equals("repair") ? "x" : "metered");
        if (deployment.equals("repair")) receipt.addProperty("protocolIsolation", true);
        receipt.addProperty("sameKeyAndWorkers", true);
    }

    private void cool(String host, boolean stop) throws Exception {
        String path = "/llm/supply/cooldowns";
        var target = new JsonObject();
        target.addProperty("hostKey", host);
        target.addProperty("providerId", "p1");
        target.addProperty("builtIn", false);
        var current = observe(path + "/observe", target.toString());
        require(current.get("complete").getAsBoolean() && current.get("matched").getAsInt() == 1, "codex_selection");
        target.add("selection", current.get("selection"));
        if (stop) target.addProperty("cooldownUntil", System.currentTimeMillis() + 60_000);
        else target.add("cooldownUntil", com.google.gson.JsonNull.INSTANCE);
        require(observe(path, target.toString()).get("applied").getAsInt() == 1, "codex_cooldown");
    }

    private JsonObject await(String name, int seconds) throws Exception {
        Path file = dir.resolve(name + ".json");
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (!Files.isRegularFile(file)) {
            if (System.nanoTime() >= end) throw new Main.Unavailable(name + "_timeout");
            Thread.sleep(200);
        }
        var data = Main.read(file);
        if (!input.get("runId").equals(data.get("runId"))) throw new Main.Unavailable(name + "_identity");
        return data;
    }

    private JsonObject signal() {
        var signal = new JsonObject();
        signal.addProperty("runId", value("runId"));
        return signal;
    }

    private String endpoint(String path, String key, String body, int expected) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(value("url") + "/api/v1" + path)).timeout(Duration.ofSeconds(5));
        if (key != null) request.header("Authorization", "Bearer " + key);
        if (body != null) request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        var response = observer.send(request.build(), HttpResponse.BodyHandlers.ofString());
        require(response.statusCode() == expected, "management_status");
        if (expected == 401 || expected == 403)
            require(response.headers().allValues("X-XA-Message-Id").isEmpty(), "admission_message_id");
        return response.body();
    }

    private JsonObject observe(String path, String body) throws Exception {
        return JsonParser.parseString(endpoint(path, value("admin"), body, 200)).getAsJsonObject();
    }

    // A and B both have p1. A reverse lookup must never cool the other Host's replica.
    private void cooldown(JsonObject seats) throws Exception {
        String path = "/llm/supply/cooldowns";
        var target = new JsonObject();
        target.addProperty("hostKey", "repair-a");
        target.addProperty("providerId", "p1");
        target.addProperty("builtIn", false);
        var current = observe(path + "/observe", target.toString());
        require(current.get("complete").getAsBoolean() && current.get("matched").getAsInt() == 1,
                "cooldown_selection");
        var patch = target.deepCopy();
        patch.add("selection", current.get("selection"));
        long until = System.currentTimeMillis() + 3_600_000;
        patch.addProperty("cooldownUntil", until);
        var saved = observe(path, patch.toString());
        require(saved.get("complete").getAsBoolean() && saved.get("applied").getAsInt() == 1, "cooldown_write");
        require(observe(path, patch.toString()).get("unchanged").getAsInt() == 1, "cooldown_duplicate");
        var rows = workers();
        require(rows.size() == seats.size(), "cooldown_roster");
        for (var item : rows) {
            var row = item.getAsJsonObject();
            var value = row.getAsJsonObject("platformProperties").get("llm.cooldownUntil");
            require(row.get("workerId").equals(seats.get("a1")) ? value != null && value.getAsLong() == until
                    : value == null, "cooldown_scope");
        }
        patch.add("cooldownUntil", com.google.gson.JsonNull.INSTANCE);
        require(observe(path, patch.toString()).get("applied").getAsInt() == 1
                && observe(path + "/observe", target.toString()).get("cooling").getAsInt() == 0, "cooldown_clear");
        evidence.addProperty("isolatedInstanceCooldown", true);
    }

    private void switchGroup(String group) throws Exception {
        String path = "/llm/consumption/groups";
        var policy = observe(path, null);
        var body = new JsonObject();
        body.add("revision", policy.get("revision"));
        body.add("definitionRevision", policy.get("definitionRevision"));
        body.addProperty("userId", "consumer");
        body.addProperty("groupId", group);
        var review = observe(path + "/review", body.toString());
        require(review.get("boundKeys").getAsInt() == 2 && review.get("keys").getAsInt() == (group.equals("y") ? 1 : 0), "group_impact");
        body.add("confirmation", review.get("confirmation"));
        observe(path, body.toString());
        var owner = value("login");
        var access = JsonParser.parseString(endpoint("/llm/consumption", owner, null, 200)).getAsJsonObject();
        var keys = JsonParser.parseString(endpoint("/llm/keys", owner, null, 200)).getAsJsonArray();
        require(keys.size() == 2, "owner_keys");
        for (var element : keys) {
            var key = element.getAsJsonObject();
            var routes = key.getAsJsonObject("assignments");
            if (key.get("name").getAsString().equals("y")) {
                require(routes.get("example").getAsString().equals("y"), "unrelated_key_moved");
                continue;
            }
            require(group.equals("y") ? routes.size() == 0 : routes.get("example").getAsString().equals("y"),
                    "key_moved_without_consent");
            var configure = new JsonObject();
            configure.add("name", key.get("name"));
            configure.add("revision", key.get("revision"));
            configure.add("authorization", access.get("authorization"));
            var selection = new JsonObject();
            selection.addProperty("example", group);
            configure.add("assignments", selection);
            endpoint("/llm/keys/" + key.get("keyId").getAsString() + "/configure", owner, configure.toString(), 200);
        }
    }

    private JsonArray workers() throws Exception {
        return observe("/runtime-view/worker-groups/chat-workers/workers:preview", "16").getAsJsonArray("workers");
    }

    private boolean connected() throws Exception {
        var rows = workers();
        if (rows.size() != 1) return false;
        JsonObject row = null;
        for (var element : rows) {
            var candidate = element.getAsJsonObject();
            if (worker.equals(candidate.get("workerId").getAsString())) {
                if (row != null) return false;
                row = candidate;
            }
        }
        String manager = "runtime-websocket";
        if (row == null || !manager.equals(row.get("endpointManagerId").getAsString())) return false;
        var expected = new JsonArray();
        expected.add(model);
        for (String property : List.of("chat.models", "chat.messages.models", "chat.responses.models")) {
            var models = row.getAsJsonObject("workerProperties").get(property);
            if (models == null || !JsonParser.parseString(models.getAsString()).equals(expected)) return false;
        }
        var ids = new JsonArray();
        ids.add(worker);
        var state = observe("/runtime-view/endpoint-managers/" + manager + "/workers:network-observe",
                ids.toString()).getAsJsonObject("statesByWorkerId").get(worker);
        return state != null && "connected".equals(state.getAsString());
    }

    private void awaitWorker() throws Exception {
        long start = System.nanoTime();
        var status = dir.resolve("installed-host/messages-status.json");
        while (elapsed(start) < 35_000) {
            if (Files.isRegularFile(status)) {
                for (var replica : Main.read(status).getAsJsonArray("replicas")) {
                    var row = replica.getAsJsonObject();
                    if ("messages".equals(row.get("provider").getAsString()) && "socket_open".equals(row.get("state").getAsString())) {
                        worker = row.get("workerId").getAsString();
                        if (!worker.isBlank() && connected()) return;
                    }
                }
            }
            Thread.sleep(150);
        }
        throw new Main.Unavailable("worker_not_ready");
    }

    private JsonObject usage() throws Exception {
        return observe("/llm/usage?scope=global", null);
    }

    private JsonArray settled(long before, int count) throws Exception {
        long start = System.nanoTime();
        do {
            var window = Evidence.window(usage(), before, count);
            if (window != null) return window;
            Thread.sleep(100);
        } while (elapsed(start) < 10_000);
        throw new Main.Unavailable("usage_not_settled");
    }
}
