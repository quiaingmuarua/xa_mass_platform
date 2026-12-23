package com.xa.mass.llm.check;

import com.anthropic.errors.AnthropicException;
import com.anthropic.errors.AnthropicServiceException;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class MessagesTest {
    private static final String MESSAGE = """
            {"type":"message","id":"msg","role":"assistant","model":"fixture","content":[],
             "stop_reason":null,"usage":{"input_tokens":1,"output_tokens":0}}
            """.strip().replace("\n", "");
    private static final String START = "event: message_start\ndata: {\"type\":\"message_start\",\"message\":"
            + MESSAGE + "}\n\n";
    private static final String TEXT = """
            event: content_block_start
            data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}

            event: content_block_delta
            data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"hello"}}

            """;
    private static final String TOOL = """
            event: content_block_start
            data: {"type":"content_block_start","index":0,"content_block":{"type":"tool_use","name":"read","id":"abc","input":{}}}

            event: content_block_delta
            data: {"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\\"n\\":"}}

            event: content_block_delta
            data: {"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"1}"}}

            """;
    private static final String END = """
            event: content_block_stop
            data: {"type":"content_block_stop","index":0}

            event: message_delta
            data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":2}}

            event: message_stop
            data: {"type":"message_stop"}

            """;
    private final List<JsonObject> bodies = new CopyOnWriteArrayList<>();
    private volatile String stream = START + TEXT + END;
    private volatile int status = 200;
    private HttpServer server;
    private String base;
    private Messages client;

    @BeforeEach void open() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        listen(server);
        base = "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1/llm";
        client = new Messages(base, "consumer", "fixture", h -> {});
    }

    private void listen(HttpServer server) {
        server.createContext("/api/v1/llm/v1/messages", exchange -> {
            try (exchange) {
                if (!"Bearer consumer".equals(exchange.getRequestHeaders().getFirst("Authorization"))
                        || exchange.getRequestHeaders().containsKey("x-api-key")) {
                    exchange.sendResponseHeaders(403, -1);
                    return;
                }
                var body = JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes(), UTF_8)).getAsJsonObject();
                bodies.add(body);
                if (status == 0) {
                    try { Thread.sleep(1500); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    return;
                }
                boolean streaming = body.has("stream") && body.get("stream").getAsBoolean();
                exchange.getResponseHeaders().set("X-XA-Worker-Id", "one");
                exchange.getResponseHeaders().set("X-XA-Message-Id", "message-" + bodies.size());
                exchange.getResponseHeaders().set("Content-Type", streaming ? "text/event-stream" : "application/json");
                var bytes = (streaming ? stream : MESSAGE.replace("null", "\"end_turn\"")
                        .replace("[]", "[{\"type\":\"text\",\"text\":\"test-value\"}]")).getBytes(UTF_8);
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
    }

    @AfterEach void close() {
        client.close();
        server.stop(0);
    }

    @Test void completionAndToolAvailabilityAreIndependent() {
        var count = new AtomicInteger();
        Messages.answered(client.stream(client.request("hello").build(), text -> count.incrementAndGet()));
        assertEquals(1, count.get());
        var absent = assertThrows(Main.Unavailable.class, () -> client.toolRoundTrip("test-value", false));
        assertEquals("tool_not_observed", absent.getMessage());
        assertEquals(2, bodies.size());
    }

    @Test void carriesCompleteToolAndMatchingResult() {
        stream = START + TOOL + END.replace("end_turn", "tool_use");
        client.toolRoundTrip("test-value", false);
        assertEquals(2, bodies.size());
        var history = bodies.getLast().getAsJsonArray("messages");
        assertEquals(3, history.size());
        var action = history.get(1).getAsJsonObject().getAsJsonArray("content").get(0).getAsJsonObject();
        assertEquals("abc", action.get("id").getAsString());
        assertEquals(1, action.getAsJsonObject("input").get("n").getAsInt());
        var result = history.get(2).getAsJsonObject().getAsJsonArray("content").get(0).getAsJsonObject();
        assertEquals("abc", result.get("tool_use_id").getAsString());
        assertEquals("test-value", result.get("content").getAsString());
    }

    @Test void neverDispatchesUnrecognizedTools() {
        stream = START + TOOL.replace("\"read\"", "\"shell\"") + END.replace("end_turn", "tool_use");
        assertThrows(Main.Failure.class, () -> client.toolRoundTrip("test-value", false));
        assertEquals(1, bodies.size());
    }

    @Test void endOfBodyIsNotCompletion() {
        stream = START + TEXT;
        var failure = assertThrows(Main.Failure.class, () -> client.stream(client.request("hello").build(), s -> {}));
        assertEquals("missing_message_stop", failure.getMessage());
        stream = START + TEXT + END.replace("\"end_turn\"", "null");
        assertThrows(Main.Failure.class, () -> client.stream(client.request("hello").build(), s -> {}));
        stream = START + TEXT + END.replace("end_turn", "max_tokens");
        assertThrows(Main.Failure.class, () -> Messages.answered(client.stream(client.request("hello").build(), s -> {})));
    }

    @Test void preAdmissionDenialsCannotCarryAnExecutionId() {
        for (int code : List.of(401, 403)) {
            status = code;
            var error = assertThrows(Main.Failure.class, () -> NativeMessages.expectStatus(code,
                    () -> client.json(client.request("denied").build())));
            assertEquals("admission_message_id", error.getMessage());
        }
        status = 429;
        NativeMessages.expectStatus(429, () -> client.json(client.request("reject").build()));
    }

    @Test void noRetryOnRejection() {
        status = 429;
        assertEquals(429, assertThrows(AnthropicServiceException.class,
                () -> client.json(client.request("no").build())).statusCode());
        assertEquals(1, bodies.size());
    }

    @Test void timeoutIsNotAnExpectedTruncation() {
        status = 0;
        try (var limited = new Messages(base, "consumer", "fixture", h -> {}, Duration.ofMillis(350))) {
            assertThrows(AnthropicException.class, () -> limited.stream(limited.request("slow").build(), s -> {}));
            assertEquals(1, bodies.size());
        }
    }

    @Test void installedConsumerNeedsOnlyOrdinaryCredentials(@TempDir Path work) throws Exception {
        var store = work.resolve("fixture.p12");
        var javaHome = Path.of(System.getProperty("java.home"));
        var keytool = new ProcessBuilder(javaHome.resolve("bin/keytool").toString(), "-genkeypair",
                "-alias", "test", "-keyalg", "EC", "-dname", "CN=localhost", "-ext", "SAN=IP:127.0.0.1",
                "-keystore", store.toString(), "-storepass", "changeit", "-storetype", "PKCS12").start();
        assertEquals(0, keytool.waitFor());
        var https = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        https.setHttpsConfigurator(new HttpsConfigurator(Origin.tls(store)));
        listen(https);
        try {
            var url = "https://127.0.0.1:" + https.getAddress().getPort() + "/api/v1/llm";
            Files.writeString(work.resolve("key"), "consumer");
            for (var mode : List.of("check", "tools")) {
                if (mode.equals("tools")) stream = START + TOOL + END.replace("end_turn", "tool_use");
                var launcher = Path.of(System.getProperty("check.install"), "bin",
                        java.io.File.separatorChar == '\\' ? "xa-llm-check.bat" : "xa-llm-check");
                var command = new ProcessBuilder(launcher.toString(), mode, "--base-url", url, "--key-file", "key",
                        "--model", "fixture", "--output", "summary.json").directory(work.toFile());
                var env = command.environment();
                env.clear();
                env.put("PATH", System.getenv("PATH"));
                env.put("JAVA_HOME", javaHome.toString());
                env.put("JAVA_OPTS", "-Djavax.net.ssl.trustStore=fixture.p12 -Djavax.net.ssl.trustStorePassword=changeit");
                var process = command.start();
                try {
                    assertTrue(process.waitFor(30, TimeUnit.SECONDS));
                    assertEquals(0, process.exitValue());
                } finally {
                    process.destroyForcibly();
                }
                var summary = Main.read(work.resolve("summary.json"));
                assertTrue(summary.get("passed").getAsBoolean());
                assertEquals(mode.equals("check") ? "not_tested" : "passed", summary.get("tools").getAsString());
                assertFalse(summary.toString().contains("consumer"));
            }
            assertEquals(3, bodies.size());
        } finally {
            https.stop(0);
        }
    }
}
