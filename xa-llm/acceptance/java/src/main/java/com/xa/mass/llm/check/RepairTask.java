package com.xa.mass.llm.check;

import com.anthropic.core.http.Headers;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.errors.SseException;
import com.anthropic.models.messages.*;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

import static com.xa.mass.llm.check.Main.require;
import static java.util.concurrent.TimeUnit.SECONDS;

/** A single user, two keys selecting independent channels in the same user group, and a real edit between three Messages calls. */
final class RepairTask {
    static final Set<String> SEATS = Set.of("a1", "a2", "b1", "b2");
    static final Set<String> Y = Set.of("a2", "b2");
    interface Pool { JsonObject read() throws Exception; }

    private final Path work, file;
    private final JsonObject input, evidence;
    private final RepairOrigin origin;
    private final Consumer<String> stage;
    private final Map<String, String> workers = new HashMap<>();
    private final Map<String, String> messageIds = new ConcurrentHashMap<>();
    private final String model, prompt;
    private int blockedStatus;
    private String home, peer, spareY;

    RepairTask(Path work, JsonObject input, JsonObject evidence, RepairOrigin origin, JsonObject seats,
               Consumer<String> stage) {
        this.work = work;
        this.file = work.resolve("project/pagination.py");
        this.input = input;
        this.evidence = evidence;
        this.origin = origin;
        this.stage = stage;
        model = input.get("model").getAsString();
        prompt = "Fix pagination.py " + origin.marker("input");
        require(seats.keySet().equals(SEATS), "seat_identity");
        for (var s : SEATS) workers.put(s, seats.get(s).getAsString());
        require(new HashSet<>(workers.values()).size() == SEATS.size(), "duplicate_worker");
    }

    private static String provider(String seat) { return "repair-" + seat.charAt(0) + "/p" + seat.charAt(1); }

    void verifyWorkers(JsonArray rows) {
        require(rows.size() == SEATS.size(), "roster_size");
        var seen = new HashSet<String>();
        for (var element : rows) {
            var row = element.getAsJsonObject();
            var p = row.getAsJsonObject("workerProperties");
            var id = row.get("workerId").getAsString();
            require(seen.add(id) && row.get("endpointManagerId").getAsString().equals("runtime-websocket")
                    && workers.entrySet().stream().anyMatch(e -> e.getValue().equals(id)
                    && p.has("chat.messages.models") && p.has("chat.responses.models") != Y.contains(e.getKey())
                    && provider(e.getKey()).equals(p.get("llm.hostKey").getAsString() + "/" + p.get("llm.providerId").getAsString())),
                    "worker_identity");
        }
    }

    private void ready(Pool pool, String... seats) throws Exception {
        awaitReady(pool, workers, evidence, seats);
    }

    // Never count the in-flight Y origin as the free alternative.
    static String spare(String occupied) {
        require(Y.contains(occupied), "json_seat");
        return occupied.equals("a2") ? "b2" : "a2";
    }

    static void awaitReady(Pool pool, Map<String, String> workers, JsonObject evidence, String... seats) throws Exception {
        require(seats.length > 0, "empty_ready_set");
        Collection<String> required = List.of(seats);
        long end = System.nanoTime() + SECONDS.toNanos(10);
        List<String> missing;
        do {
            missing = missingSeats(pool.read(), workers, required);
            if (missing.isEmpty()) return;
            Thread.sleep(80);
        } while (System.nanoTime() < end);
        evidence.addProperty("missingSeats", String.join(",", missing));
        throw new Main.Unavailable("ready_timeout");
    }

    private static List<String> missingSeats(JsonObject observation, Map<String, String> workers, Collection<String> seats) {
        var ready = new HashSet<String>();
        for (var item : observation.getAsJsonArray("samples")) {
            var row = item.getAsJsonObject();
            if (row.get("ready").getAsBoolean() && !row.get("expiredPending").getAsBoolean())
                ready.add(row.get("workerId").getAsString());
        }
        return seats.stream().filter(s -> !ready.contains(workers.get(s))).sorted().toList();
    }

    private void headers(String phase, Headers headers) {
        var ids = headers.values("X-XA-Message-Id");
        require(ids.size() == 1 && !ids.getFirst().isBlank() && messageIds.putIfAbsent(phase, ids.getFirst()) == null,
                "message_identity");
        require(headers.values("X-XA-Provider").isEmpty() && headers.values("X-XA-Preferred-Provider").isEmpty(),
                "private_provider");
        if (phase.equals("blocked")) {
            require(headers.values("X-XA-Worker-Id").isEmpty(), "unauthorized_binding");
            return;
        }
        var seat = origin.received.get(phase);
        if (seat != null) {
            evidence.addProperty(phase + "Provider", provider(seat));
            var selection = headers.values("X-XA-Selection");
            if (selection.size() == 1 && Set.of("initial", "borrowed", "reused", "independent").contains(selection.getFirst()))
                evidence.addProperty(phase + "Selection", selection.getFirst());
        }
        require(seat != null && headers.values("X-XA-Worker-Id").equals(List.of(workers.get(seat)))
                && headers.values("X-XA-Selection").equals(List.of(choice(phase))), "route_" + phase);
    }

    private static String choice(String phase) {
        return switch (phase) {
            case "edit" -> "borrowed";
            case "hold", "final" -> "reused";
            default -> "initial";
        };
    }

    private Messages client(String phase) {
        var key = phase.equals("truncate") ? "alternate" : "consumer";
        return new Messages(input.get("url").getAsString() + "/api/v1/llm", input.get(key).getAsString(), model,
                h -> headers(phase, h));
    }

    private MessageCreateParams.Builder request(Messages client, String text) {
        return client.request(text).putAdditionalHeader("X-XA-Session-Id", origin.marker("session"));
    }

    private MessageCreateParams.Builder tools(Messages client, String text) {
        var builder = request(client, text);
        for (var name : List.of("read", "edit"))
            builder.addTool(Tool.builder().name(name).inputSchema(Tool.InputSchema.builder().build()).build());
        return builder;
    }

    private static ContentBlockParam result(String id, String text) {
        return ContentBlockParam.ofToolResult(ToolResultBlockParam.builder().toolUseId(id).content(text).build());
    }

    private static ToolUseBlock tool(Message message, String name) {
        require(message.stopReason().orElseThrow().equals(StopReason.TOOL_USE)
                && message.content().size() == 1 && message.content().getFirst().isToolUse(), "tool_terminal");
        var call = message.content().getFirst().asToolUse();
        require(call.id().equals("tool_" + name) && call.name().equals(name), "tool_identity");
        return call;
    }

    static String apply(String source, Map<?, ?> args) {
        require(args.keySet().equals(Set.of("path", "old", "replacement"))
                && "pagination.py".equals(args.get("path")) && args.get("old") instanceof String
                && args.get("replacement") instanceof String, "edit_scope");
        String old = (String) args.get("old"), replacement = (String) args.get("replacement");
        require(!old.isBlank() && !old.equals(replacement) && source.indexOf(old) >= 0
                && source.indexOf(old) == source.lastIndexOf(old), "edit_match");
        return source.replace(old, replacement);
    }

    private JsonObject judge(boolean fixed) throws Exception {
        return judge(input, file.getParent(), fixed);
    }

    static JsonObject judge(JsonObject input, Path project, boolean fixed) throws Exception {
        var process = new ProcessBuilder(input.get("python").getAsString(), "-B", input.get("judge").getAsString(),
                project.toString()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            require(process.waitFor(45, SECONDS) && process.exitValue() == 0, "judge_execution");
            var report = JsonParser.parseString(process.inputReader().readLine()).getAsJsonObject();
            require(report.get("public").getAsBoolean() == fixed && report.get("hidden").getAsBoolean() == fixed
                    && report.getAsJsonObject("exact").get("actual").getAsInt() == (fixed ? 2 : 3), "judge_verdict");
            return report;
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    // A complete tool block alone never authorizes a write. Both edit streams use this exact path.
    private Message edit(Messages client, MessageCreateParams request, String source, CountDownLatch arguments)
            throws Exception {
        var reply = client.read(request, ignored -> {}, false, arguments::countDown);
        var patch = tool(reply, "edit")._input().convert(Map.class);
        require(source.equals(Files.readString(file)), "stale_source");
        Files.writeString(file, apply(source, patch));
        return reply;
    }

    private void truncate(String source) throws Exception {
        var prefix = new CountDownLatch(1);
        try (var client = client("truncate")) {
            try {
                edit(client, tools(client, "draft").build(), source, prefix);
                throw new Main.Failure("accepted_truncation");
            } catch (SseException e) {
                require(e.statusCode() == 200, "truncation_status");
            } catch (Main.Failure e) {
                if (!"missing_message_stop".equals(e.getMessage())) throw e;
            }
            require(prefix.getCount() == 0, "truncation_without_tool");
        }
    }

    private void probe() {
        try (var client = client("blocked")) {
            var read = ToolUseBlockParam.builder().id("control").name("read")
                    .input(ToolUseBlockParam.Input.builder().build()).build();
            client.json(tools(client, "probe-" + origin.marker("tool"))
                    .addAssistantMessageOfContentBlockParams(List.of(ContentBlockParam.ofToolUse(read)))
                    .addUserMessageOfContentBlockParams(List.of(result("control", "synthetic"))).build());
            throw new Main.Failure("channel_fallback");
        } catch (AnthropicServiceException e) {
            blockedStatus = e.statusCode();
            require(blockedStatus == 502 || blockedStatus == 504, "binding_status");
            headers("blocked", e.headers());
        }
    }

    private void untilBlock(CountDownLatch visible, Future<?> stream) throws Exception {
        long deadline = System.nanoTime() + SECONDS.toNanos(10);
        while (!visible.await(100, TimeUnit.MILLISECONDS)) {
            if (origin.failure != null) throw new Main.Failure(origin.failure);
            if (stream.isDone()) {
                try {
                    stream.get();
                } catch (ExecutionException exception) {
                    if (exception.getCause() instanceof Main.Failure failure) throw failure;
                    throw new Main.Failure("stream_failed");
                }
                throw new Main.Failure("missing_block");
            }
            require(System.nanoTime() < deadline, "block_timeout");
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            require(latch.await(30, SECONDS), "barrier_timeout");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Main.Failure("interrupted");
        }
    }

    private Message borrowed(Pool pool, Message first, String source) throws Exception {
        var held = new CountDownLatch(1);
        var close = new CountDownLatch(1);
        var argsReceived = new CountDownLatch(1);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                var holder = threads.submit(() -> {
                    try (var client = client("hold")) {
                        client.read(request(client, "inspect").build(), text -> {
                            require(text.equals("首段"), "prefix");
                            held.countDown();
                            await(close);
                        }, true, () -> {});
                    }
                });
                untilBlock(held, holder);
                require(home.equals(origin.received.get("hold")), "home_busy");
                stage.accept("peer-ready");
                ready(pool, peer);
                stage.accept("borrow");
                var edit = threads.submit(() -> {
                    try (var client = client("edit")) {
                        return edit(client, tools(client, prompt).addMessage(first)
                                .addUserMessageOfContentBlockParams(List.of(result("tool_read", origin.readResult))).build(),
                                source, argsReceived);
                    }
                });
                untilBlock(argsReceived, edit);
                require(peer.equals(origin.received.get("edit")) && !edit.isDone(), "borrowed_seat");
                stage.accept("channel-isolation");
                ready(pool, spareY);
                probe();
                require(!edit.isDone() && !holder.isDone() && origin.disconnected.getCount() == 1
                        && source.equals(Files.readString(file)), "early_write_or_release");
                stage.accept("cancel");
                close.countDown();
                holder.get(5, SECONDS);
                require(origin.disconnected.await(5, SECONDS), "origin_open");
                ready(pool, home);
                origin.finishEdit.countDown();
                return edit.get(8, SECONDS);
            } finally {
                close.countDown();
                origin.finishEdit.countDown();
            }
        }
    }

    interface Membership { void change(String group) throws Exception; }

    void exercise(Pool pool, Membership membership) throws Exception {
        stage.accept("reproduce");
        var before = judge(false);
        stage.accept("read");
        Message first;
        try (var client = client("read")) {
            first = client.stream(tools(client, prompt).build(), ignored -> {});
        }
        var action = tool(first, "read");
        require(action._input().convert(Map.class).equals(Map.of("path", "pagination.py")), "read_scope");
        String source = Files.readString(file);
        origin.readResult = origin.marker("tool") + "\n" + source + "\n" + before.get("hash") + "\n" + before.get("exact");
        home = origin.received.get("read");
        peer = home.equals("a1") ? "b1" : "a1";
        evidence.addProperty("home", provider(home));
        stage.accept("alternate");
        membership.change("y");
        truncate(source);
        require(source.equals(Files.readString(file)), "truncated_write");
        // PARK_WHEN_IDLE stops refill. Keep this existing call active until final
        // selection, with a separate idle Y seat to challenge channel isolation.
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var json = threads.submit(() -> {
                try (var client = client("json")) {
                    Messages.answered(client.json(request(client, "standalone").build()));
                }
            });
            try {
                stage.accept("json-delivery");
                untilBlock(origin.jsonReceived, json);
                spareY = spare(origin.received.get("json"));
                evidence.addProperty("spareY", provider(spareY));
                membership.change("x");
                repair(pool, first, source, before);
                require(!json.isDone(), "json_released_early");
            } finally {
                origin.finishJson.countDown();
            }
            json.get(8, SECONDS);
        }
        origin.verify();
    }

    private void repair(Pool pool, Message first, String source, JsonObject before) throws Exception {
        stage.accept("hold-ready");
        ready(pool, home, peer, spareY);
        stage.accept("hold");
        var edit = borrowed(pool, first, source);
        stage.accept("verify-repair");
        var after = judge(true);
        require(!before.get("hash").equals(after.get("hash")), "unchanged");
        evidence.addProperty("publicTests", true);
        evidence.addProperty("hiddenTests", true);
        origin.editResult = "applied " + after.get("hash") + " public tests passed";
        stage.accept("return");
        ready(pool, home, peer, spareY);
        try (var client = client("final")) {
            var answer = client.stream(tools(client, prompt).addMessage(first)
                    .addUserMessageOfContentBlockParams(List.of(result("tool_read", origin.readResult)))
                    .addMessage(edit).addUserMessageOfContentBlockParams(List.of(result("tool_edit", origin.editResult)))
                    .build(), ignored -> {});
            Messages.answered(answer);
            require(answer.content().getFirst().asText().text().equals("Fixed " + origin.marker("answer")), "final_text");
        }
        require(home.equals(origin.received.get("final")), "preference_overwritten");
    }

    void account(JsonArray rows) {
        var remaining = new HashSet<>(messageIds.values());
        require(remaining.size() == 7 && rows.size() == 7, "usage_count");
        for (var item : rows) {
            var row = item.getAsJsonObject();
            String id = row.get("messageId").getAsString();
            require(remaining.remove(id) && row.get("submitted").getAsBoolean()
                    && row.get("model").getAsString().equals(model) && row.get("userId").getAsString().equals("consumer"),
                    "usage_identity");
            var phase = messageIds.entrySet().stream().filter(e -> id.equals(e.getValue())).findFirst().orElseThrow().getKey();
            evidence.addProperty(phase + "Outcome", row.get("outcome").getAsString());
            if (phase.equals("blocked")) {
                unbound(row, blockedStatus);
                continue;
            }
            var seat = origin.received.get(phase);
            String channel = Y.contains(seat) ? "y" : "x";
            boolean ok = !phase.equals("hold") && !phase.equals("truncate");
            require(row.get("consumptionKeyName").getAsString().equals(phase.equals("truncate") ? "y" : "x")
                    && row.get("workerId").getAsString().equals(workers.get(seat))
                    && row.get("provider").getAsString().equals(provider(seat))
                    && row.get("selection").getAsString().equals(choice(phase))
                    && row.get("apiProvider").getAsString().equals(channel)
                    && row.get("requestedApiProvider").getAsString().equals(channel)
                    && row.get("actualApiProvider").getAsString().equals(channel)
                    && row.get("upstreamRequestModel").getAsString().equals(channel + "/" + model), "usage_placement");
            if (!choice(phase).equals("initial"))
                require(row.get("preferredProvider").getAsString().equals(provider(home)), "usage_preference");
            require(row.get("terminalWritten").getAsBoolean() == ok
                    && row.get("outcome").getAsString().equals("completed") == ok
                    && (!ok || row.get("receiptVerified").getAsBoolean()), "usage_delivery");
        }
        Evidence.privateData(rows.toString(), input);
        evidence.addProperty("usageRows", rows.size());
        evidence.addProperty("upstreamCalls", origin.received.size());
        evidence.addProperty("borrowed", provider(peer));
        evidence.addProperty("returned", provider(home));
        evidence.addProperty("upstreamClosed", true);
        evidence.addProperty("blockedStatus", blockedStatus);
    }

    static void unbound(JsonObject row, int status) {
        require((status == 502 || status == 504) && status == row.get("gatewayStatus").getAsInt()
                && row.get("submitted").getAsBoolean() && row.get("durationMs").getAsDouble() >= 5000
                && !row.has("workerId")
                && row.get("upstreamStatus").isJsonNull() && !row.get("receiptVerified").getAsBoolean()
                && !row.get("terminalWritten").getAsBoolean() && !row.get("writeFailed").getAsBoolean()
                && row.get("outcome").getAsString().equals(status == 504 ? "timeout" : "execution_error")
                && row.get("reason").getAsString().equals(status == 504 ? "binding" : "execution"), "unbound");
    }
}
