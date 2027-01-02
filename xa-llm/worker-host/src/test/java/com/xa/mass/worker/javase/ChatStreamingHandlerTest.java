package com.xa.mass.worker.javase;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import com.xa.mass.worker.execution.WorkerStreamExecution;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ChatStreamingHandlerTest {
    private static final String PREFIX = "event: message_start\ndata: {\"type\":\"message_start\"}\n\n";
    private static final String DONE = "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n";
    private static final Map<String, Object> INPUT = Map.of("messagesBody", "{\"model\":\"qwen3-0.6b\",\"stream\":true}", "headers", Map.of());
    private final AtomicInteger requests = new AtomicInteger();
    private final OkHttpClient http = MessagesProvider.http();
    private final ExecutorService connections = Executors.newVirtualThreadPerTaskExecutor();
    private HttpServer server;
    private URI url;
    private ChatStreamingHandler handler;
    private final ChatStreamingHandler.Calls calls = new ChatStreamingHandler.Calls();

    @BeforeEach void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(connections);
        url = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/messages");
        handler = new ChatStreamingHandler(new MessagesProvider(List.of("qwen3-0.6b"), url, "bearer", "private"), http, calls);
        server.start();
    }

    @AfterEach void stop() {
        MessagesProvider.close(http);
        server.stop(0);
        connections.shutdownNow();
    }

    private void respond(int status, String body) {
        server.createContext("/v1/messages", exchange -> {
            try (exchange) {
                requests.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                if (status == 503) exchange.getResponseHeaders().add("Retry-After", "0");
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
    }

    @Test void nativeStreamArrivesAfterReliableMetadata() throws Exception {
        respond(200, PREFIX + DONE);
        var execution = new Execution();
        handler.execute(INPUT, execution);
        assertEquals("{\"status\":200,\"upstreamRequestModel\":\"qwen3-0.6b\"}", execution.data.getFirst());
        assertEquals(PREFIX + DONE, String.join("", execution.data.subList(1, execution.data.size())));
    }

    @Test void fragmentBoundaryCannotSplitAnEmojiOrSilentlyReplaceInvalidUtf8() throws Exception {
        // The Worker emits at most 8191 UTF-16 units plus a possible trailing low surrogate.
        String payload = "x".repeat(8190) + "🌍你好" + DONE;
        server.createContext("/v1/messages", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                var body = exchange.getResponseBody();
                body.write(payload.getBytes(StandardCharsets.UTF_8));
                if (requests.incrementAndGet() > 1) body.write(0xe5);
            }
        });
        var execution = new Execution();
        handler.execute(INPUT, execution);
        var fragments = execution.data.subList(1, execution.data.size());
        assertTrue(fragments.size() > 1);
        assertEquals(payload, String.join("", fragments));
        for (String fragment : fragments) assertTrue(StandardCharsets.UTF_8.newEncoder().canEncode(fragment));
        fails("upstream_io");
        assertEquals(2, requests.get());
    }

    @Test void noHttpReplayOrErrorBodyInDiagnostics() throws Exception {
        respond(503, "private error");
        var execution = new Execution();
        handler.execute(INPUT, execution);
        assertEquals(List.of("{\"status\":503,\"upstreamRequestModel\":\"qwen3-0.6b\"}"), execution.data);
        assertEquals(1, requests.get());
    }

    @Test void completedTurnsDoNotReuseAnIdleConnectionEvenWhenServerAllowsIt() throws Exception {
        var peers = ConcurrentHashMap.<InetSocketAddress>newKeySet();
        server.createContext("/", exchange -> {
            try (exchange) {
                requests.incrementAndGet();
                peers.add(exchange.getRemoteAddress());
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().add("Connection", "keep-alive");
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                byte[] bytes = (PREFIX + DONE).getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        for (int i = 0; i < 2; i++) {
            var execution = new Execution();
            handler.execute(INPUT, execution);
            assertTrue(String.join("", execution.data).contains(PREFIX));
        }
        assertEquals(2, requests.get());
        assertEquals(2, peers.size(), "The second turn reused the first turn's HTTP connection");
        assertEquals(0, http.connectionPool().idleConnectionCount());
    }

    @Test void connectionLostAfterSubmissionNeverReplaysTheRequest() {
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                requests.incrementAndGet();
                // Close without response headers. The server may already have started inference.
            }
        });
        assertTrue(fails("upstream_io").data.isEmpty());
        assertEquals(1, requests.get());
    }

    private Execution fails(String cause) {
        var execution = new Execution();
        var error = assertThrows(IOException.class, () -> handler.execute(INPUT, execution));
        assertEquals(cause, error.getMessage());
        assertFalse(error.getMessage().contains("private"));
        return execution;
    }

    @Test void throttleIsOneFailedAttempt() throws Exception {
        respond(429, "private error");
        handler.execute(INPUT, new Execution());
        assertEquals(1L, calls.snapshot().get("startedCalls"));
        assertEquals(1L, calls.snapshot().get("failedCalls"));
        assertEquals(1L, calls.snapshot().get("upstream429"));
        assertEquals(0L, calls.snapshot().get("activeCalls"));
    }

    @Test void alreadyCancelledNeverOpensHttp() throws Exception {
        respond(200, PREFIX + DONE);
        var execution = new Execution();
        execution.cancelled = true;
        handler.execute(INPUT, execution);
        assertEquals(0, requests.get());
        assertEquals(0L, calls.snapshot().get("startedCalls"));
    }

    @Test void cancellingResponsesClosesOnlyThatHttpCallAndTheReplicaCanServeAgain() throws Exception {
        var release = new CountDownLatch(1);
        var closed = new CountDownLatch(1);
        var channel = new ApiProviderConfig("local", url.resolve("/v1/responses"), "bearer",
                Map.of("qwen3-0.6b", "qwen3-0.6b"), "test", 1L);
        var responses = new ChatStreamingHandler(
                new MessagesProvider(List.of("qwen3-0.6b"), channel, "private", "host", "one", null), http, calls);
        var input = Map.<String,Object>of("protocol", ApiProviderConfig.RESPONSES, "responsesBody",
                "{\"model\":\"qwen3-0.6b\",\"stream\":true,\"store\":false,\"input\":\"read\"}");
        String start = "data: {\"type\":\"response.created\",\"sequence_number\":0}\n\n";
        var peer = new ChatStreamingHandler(new MessagesProvider(List.of("qwen3-0.6b"), url, "bearer", "other-private"), http, calls);
        server.createContext("/", exchange -> {
            try (exchange) {
                requests.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                boolean nativeResponse = exchange.getRequestURI().getPath().equals("/v1/responses");
                var output = exchange.getResponseBody();
                output.write((nativeResponse ? start : PREFIX).getBytes(StandardCharsets.UTF_8));
                output.flush();
                try { release.await(8, TimeUnit.SECONDS); }
                catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
                if (nativeResponse && requests.get() == 2) {
                    // Probe the actual peer after the cancellation, before the next call.
                    var block = new byte[8192];
                    try {
                        for (int i = 0; i < 16; i++) { output.write(block); output.flush(); }
                    } catch (IOException disconnected) { closed.countDown(); }
                } else output.write((nativeResponse ? "data: {\"type\":\"response.completed\"}\n\n" : DONE)
                        .getBytes(StandardCharsets.UTF_8));
            }
        });
        var execution = new Execution();
        var other = new Execution();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var producer = executor.submit(() -> assertThrows(IOException.class, () -> responses.execute(input, execution)));
            try {
                assertTrue(execution.first.await(4, TimeUnit.SECONDS));
                var concurrent = executor.submit(() -> { peer.execute(INPUT, other); return null; });
                assertTrue(other.first.await(4, TimeUnit.SECONDS));
                execution.cancelled = true;
                execution.abort.run();
                producer.get(3, TimeUnit.SECONDS);
                assertTrue(String.join("", execution.data).contains(start));
                assertEquals(2, requests.get());
                assertFalse(concurrent.isDone());
                release.countDown();
                concurrent.get(3, TimeUnit.SECONDS);
                assertTrue(String.join("", other.data).contains(PREFIX));
                assertTrue(closed.await(3, TimeUnit.SECONDS));
                var next = new Execution();
                responses.execute(input, next);
                assertTrue(String.join("", next.data).contains("response.completed"));
                assertEquals(3, requests.get());
                assertEquals(Map.of("startedCalls", 3L, "activeCalls", 0L, "peakActiveCalls", 2L,
                        "completedCalls", 2L, "failedCalls", 0L, "cancelledCalls", 1L, "upstream429", 0L),
                        calls.snapshot());
            } finally {
                release.countDown();
            }
        }
    }

    private static final class Execution implements WorkerStreamExecution {
        final List<String> data = new ArrayList<>();
        final CountDownLatch first = new CountDownLatch(1);
        volatile boolean cancelled;
        Runnable abort;
        private final String id = UUID.randomUUID().toString();
        public String streamId() { return id; }
        public long deadlineMillis() { return System.currentTimeMillis() + 5000; }
        public boolean isCancelled() { return cancelled; }
        public void emit(String text) { data.add(text); if (data.size() > 1) first.countDown(); }
        public void onCancel(Runnable action) { abort = action; if (cancelled) action.run(); }
        public boolean tryTrace(Map<String, ?> fields) { return false; }
    }
}
