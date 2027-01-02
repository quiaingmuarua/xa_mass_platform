package com.xa.mass.llm.check;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.*;

import static com.xa.mass.llm.check.Main.require;
import static com.xa.mass.llm.check.Origin.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** A scripted model. Identify the actual supplier from its private credential, independently of Usage. */
final class RepairOrigin implements AutoCloseable {
    static final String OLD = "total // page_size + 1";
    static final String FIX = "(total + page_size - 1) // page_size";
    static final String FILE = "pagination.py";
    private static final Gson JSON = new Gson();
    private final HttpsServer server;
    private final JsonObject markers;
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private final String model;
    final Map<String, String> received = new ConcurrentHashMap<>();
    final CountDownLatch jsonReceived = new CountDownLatch(1), finishJson = new CountDownLatch(1);
    final CountDownLatch finishEdit = new CountDownLatch(1), disconnected = new CountDownLatch(1);
    volatile String readResult, editResult, failure;

    RepairOrigin(Path work, JsonObject input) throws Exception {
        markers = input.getAsJsonObject("markers");
        model = input.get("model").getAsString();
        var tls = tls(work.resolve("origin.p12"));
        server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        server.setHttpsConfigurator(new HttpsConfigurator(tls));
        server.setExecutor(threads);
        server.createContext("/v1/messages", this::handle);
        server.start();
    }

    void responses(CodexTask task) { server.createContext("/v1/responses", task::handle); }

    int port() { return server.getAddress().getPort(); }

    String marker(String name) { return markers.get(name).getAsString(); }

    static void history(JsonObject body, int offset, String name, String expected) {
        var turns = body.getAsJsonArray("messages");
        var assistant = turns.get(offset).getAsJsonObject();
        var result = turns.get(offset + 1).getAsJsonObject();
        var actions = assistant.getAsJsonArray("content");
        var replies = result.getAsJsonArray("content");
        var action = actions.get(0).getAsJsonObject();
        var reply = replies.get(0).getAsJsonObject();
        require(actions.size() == 1 && replies.size() == 1
                && assistant.get("role").getAsString().equals("assistant") && result.get("role").getAsString().equals("user")
                && action.get("type").getAsString().equals("tool_use") && action.get("name").getAsString().equals(name)
                && action.get("id").getAsString().equals("tool_" + name)
                && action.get("input").equals(JSON.toJsonTree(arguments(name)))
                && reply.get("type").getAsString().equals("tool_result")
                && action.get("id").equals(reply.get("tool_use_id"))
                && expected != null && expected.equals(reply.get("content").getAsString()), "tool_history");
    }

    private static Map<String, String> arguments(String name) {
        return name.equals("read") ? Map.of("path", FILE) : Map.of("path", FILE, "old", OLD, "replacement", FIX);
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            var headers = exchange.getRequestHeaders();
            String seat = RepairTask.SEATS.stream().filter(s ->
                    ("Bearer " + marker(s)).equals(headers.getFirst("Authorization"))).findFirst()
                    .orElseThrow(() -> new Main.Failure("origin_auth"));
            var body = JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes(), UTF_8)).getAsJsonObject();
            require(exchange.getRequestMethod().equals("POST") && !headers.containsKey("x-xa-session-id")
                    && !headers.containsKey("x-api-key") && ((RepairTask.Y.contains(seat) ? "y/" : "x/") + model).equals(body.get("model").getAsString()), "origin_request");
            var turns = body.getAsJsonArray("messages");
            String prompt = turns.get(0).getAsJsonObject().get("content").getAsString();
            String phase = switch (prompt) {
                case "inspect" -> "hold";
                case "standalone" -> "json";
                case "draft" -> "truncate";
                default -> {
                    require(prompt.equals("Fix pagination.py " + marker("input")), "unexpected_request");
                    yield switch (turns.size()) {
                        case 1 -> "read";
                        case 3 -> "edit";
                        case 5 -> "final";
                        default -> throw new Main.Failure("turn_count");
                    };
                }
            };
            boolean alternate = phase.equals("truncate") || phase.equals("json");
            require(alternate == RepairTask.Y.contains(seat) && received.putIfAbsent(phase, seat) == null, "origin_channel_or_replay");
            if (phase.equals("edit") || phase.equals("final")) history(body, 1, "read", readResult);
            if (phase.equals("final")) history(body, 3, "edit", editResult);
            if (alternate) require(turns.size() == 1 && !body.toString().contains(marker("input"))
                    && !body.toString().contains(marker("tool")) && !body.toString().contains(marker("source")), "cross_channel");
            boolean json = phase.equals("json");
            require(!json == (body.has("stream") && body.get("stream").getAsBoolean()), "origin_stream");
            exchange.getResponseHeaders().set("Content-Type", json ? "application/json" : "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            var message = JsonParser.parseString("""
                    {"type":"message","id":"msg_task","role":"assistant","content":[],"stop_reason":null,
                    "stop_sequence":null,"usage":{"input_tokens":2,"output_tokens":1}}
                    """).getAsJsonObject();
            message.addProperty("model", model);
            var out = exchange.getResponseBody();
            if (json) {
                // The input has reached its authorized origin. Hold only the response.
                jsonReceived.countDown();
                require(finishJson.await(55, TimeUnit.SECONDS), "json_barrier_timeout");
                message.addProperty("stop_reason", "end_turn");
                message.getAsJsonArray("content").add(JSON.toJsonTree(Map.of("type", "text", "text", "OK")));
                out.write(message.toString().getBytes(UTF_8));
                return;
            }
            send(out, "message_start", Map.of("message", message));
            respond(out, phase);
        } catch (Main.Failure e) {
            failure = e.getMessage();
        } catch (Exception e) {
            failure = "origin_invalid";
        }
    }

    private void respond(OutputStream out, String phase) throws Exception {
        boolean tool = !phase.equals("hold") && !phase.equals("final");
        if (tool) {
            var name = phase.equals("read") ? "read" : "edit";
            send(out, "content_block_start", Map.of("index", 0, "content_block",
                    Map.of("type", "tool_use", "name", name, "id", "tool_" + name, "input", Map.of())));
            var args = JSON.toJson(arguments(name));
            delta(out, 0, "input_json_delta", "partial_json", args.substring(0, 4));
            delta(out, 0, "input_json_delta", "partial_json", args.substring(4));
        } else {
            send(out, "content_block_start", Map.of("index", 0, "content_block", Map.of("type", "text", "text", "")));
            delta(out, 0, "text_delta", "text", phase.equals("hold") ? "首段" : "Fixed " + marker("answer"));
            if (phase.equals("hold")) {
                for (int i = 0; i < 700; i++) {
                    Thread.sleep(50);
                    try {
                        send(out, "ping", Map.of());
                    } catch (IOException closed) {
                        disconnected.countDown();
                        return;
                    }
                }
                throw new Main.Failure("cancel_timeout");
            }
        }
        send(out, "content_block_stop", Map.of("index", 0));
        if (phase.equals("truncate")) return;
        if (phase.equals("edit")) require(finishEdit.await(35, TimeUnit.SECONDS), "edit_timeout");
        send(out, "message_delta", Map.of("delta", Map.of("stop_reason", tool ? "tool_use" : "end_turn"),
                "usage", Map.of("output_tokens", 1)));
        send(out, "message_stop", Map.of());
    }

    void verify() {
        if (failure != null) throw new Main.Failure(failure);
        require(received.keySet().equals(Set.of("read", "truncate", "json", "hold", "edit", "final")), "origin_count");
    }

    @Override public void close() {
        finishJson.countDown();
        finishEdit.countDown();
        server.stop(0);
        threads.shutdownNow();
    }
}
