package com.xa.mass.llm.check;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;

/** Loopback-only Messages fixture. Its observations are independent of SDK serialization. */
final class Origin implements AutoCloseable {
    private static final Gson JSON = new Gson();
    private final HttpsServer server;
    private final String model, token, marker;
    final List<JsonObject> requests = new CopyOnWriteArrayList<>();
    final CountDownLatch firstText = new CountDownLatch(1);
    final CountDownLatch cancelled = new CountDownLatch(1);
    volatile boolean invalid;

    Origin(Path store, String model, String token, String marker) throws Exception {
        this.model = model;
        this.token = token;
        this.marker = marker;
        var context = tls(store);
        server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        server.setHttpsConfigurator(new HttpsConfigurator(context));
        server.createContext("/", this::handle);
        server.start();
    }

    static SSLContext tls(Path store) throws Exception {
        char[] password = "changeit".toCharArray();
        var keys = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(store)) {
            keys.load(input, password);
        }
        var managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(keys, password);
        var context = SSLContext.getInstance("TLS");
        context.init(managers.getKeyManagers(), null, null);
        return context;
    }

    void responses(CodexTask task) { server.createContext("/v1/responses", task::handle); }

    int port() { return server.getAddress().getPort(); }

    @Override public void close() { server.stop(0); }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            var body = JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes(), UTF_8))
                    .getAsJsonObject();
            requests.add(body);
            var turns = body.getAsJsonArray("messages");
            var content = turns.get(turns.size() - 1).getAsJsonObject().get("content");
            String prompt = content.isJsonPrimitive() ? content.getAsString() : "follow";
            var headers = exchange.getRequestHeaders();
            boolean tool = prompt.equals("tool");
            if (!exchange.getRequestMethod().equals("POST")
                    || !exchange.getRequestURI().toString().equals(tool ? "/v1/messages?beta=true" : "/v1/messages")
                    || !("Bearer " + token).equals(headers.getFirst("Authorization"))
                    || headers.containsKey("x-api-key") || !headers.containsKey("anthropic-version")
                    || headers.containsKey("x-xa-session-id") || headers.containsKey("x-claude-code-session-id")
                    || !Objects.equals(headers.getFirst("x-opencode-session"), prompt.equals("reported-name") ? marker : null)
                    || !model.equals(body.get("model").getAsString())
                    || tool && !"fixture".equals(headers.getFirst("anthropic-beta"))) {
                invalid = true;
                exchange.sendResponseHeaders(403, -1);
                return;
            }
            if (prompt.equals("reject")) {
                exchange.sendResponseHeaders(429, -1);
                return;
            }
            boolean stream = body.has("stream") && body.get("stream").getAsBoolean();
            exchange.getResponseHeaders().set("Content-Type", stream ? "text/event-stream" : "application/json");
            exchange.getResponseHeaders().set("request-id", "req_fixture");
            exchange.sendResponseHeaders(200, 0);
            var out = exchange.getResponseBody();
            var message = JsonParser.parseString("""
                    {"type":"message","id":"msg_fixture","role":"assistant","content":[],
                    "stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":2,"output_tokens":0}}
                    """).getAsJsonObject();
            message.addProperty("model", prompt.equals("reported-name") ? "origin-reported-name" : model);
            if (!stream) {
                message.addProperty("stop_reason", "end_turn");
                message.getAsJsonArray("content").add(JSON.toJsonTree(Map.of("type", "text", "text", "OK")));
                out.write(message.toString().getBytes(UTF_8));
                return;
            }
            if (tool) {
                message.getAsJsonObject("usage").addProperty("cache_read_input_tokens", 128);
                message.getAsJsonObject("usage").addProperty("cache_creation_input_tokens", 32);
            }
            send(out, "message_start", Map.of("message", message));
            if (tool) {
                send(out, "content_block_start", Map.of("index", 0, "content_block",
                        Map.of("type", "thinking", "thinking", "", "signature", "")));
                delta(out, 0, "thinking_delta", "thinking", "fixture thought");
                delta(out, 0, "signature_delta", "signature", "signed_fixture");
                send(out, "content_block_stop", Map.of("index", 0));
                send(out, "content_block_start", Map.of("index", 1, "content_block",
                        Map.of("type", "tool_use", "name", "read", "id", "tool_1", "input", Map.of())));
                delta(out, 1, "input_json_delta", "partial_json", "{\"n\":");
                delta(out, 1, "input_json_delta", "partial_json", "1}");
            } else {
                send(out, "content_block_start", Map.of("index", 0, "content_block",
                        Map.of("type", "text", "text", "")));
                delta(out, 0, "text_delta", "text", "首段");
                if (prompt.equals("eof")) return;
                if (prompt.equals("stop")) {
                    for (int i = 0; i < 200; i++) {
                        Thread.sleep(50);
                        try {
                            send(out, "ping", Map.of());
                        } catch (IOException peerClosed) {
                            cancelled.countDown();
                            return;
                        }
                    }
                    return;
                }
                if (prompt.equals(marker)) {
                    if (!firstText.await(4, TimeUnit.SECONDS)) return;
                    Thread.sleep(10_500);
                }
            }
            send(out, "content_block_stop", Map.of("index", tool ? 1 : 0));
            send(out, "message_delta", Map.of("delta", Map.of("stop_reason", tool ? "tool_use" : "end_turn"),
                    "usage", Map.of("output_tokens", 1)));
            send(out, "message_stop", Map.of());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            invalid = true;
        } catch (RuntimeException | IOException e) {
            invalid = true;
            throw e;
        }
    }

    static void delta(OutputStream out, int index, String type, String field, String value) throws IOException {
        send(out, "content_block_delta", Map.of("index", index, "delta", Map.of("type", type, field, value)));
    }

    static void send(OutputStream out, String name, Map<String, ?> payload) throws IOException {
        var data = JSON.toJsonTree(payload).getAsJsonObject();
        data.addProperty("type", name);
        byte[] bytes = ("event: " + name + "\r\ndata: " + data + "\r\n\r\n").getBytes(UTF_8);
        out.write(bytes, 0, 11);
        out.flush();
        out.write(bytes, 11, bytes.length - 11);
        out.flush();
    }
}
