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
    private static final String PREFIX = "data: {\"choices\":[{\"delta\":{\"content\":\"你好\"}}]}\n\n";
    private static final String DONE = "data: [DONE]\n\n";
    private static final Map<String, Object> INPUT = Map.of("messages", List.of(Map.of("role", "user", "content", "test")));
    private final AtomicInteger requests = new AtomicInteger();
    private final OkHttpClient http = ChatProviderClient.http();
    private final ExecutorService connections = Executors.newVirtualThreadPerTaskExecutor();
    private HttpServer server;
    private URI url;
    private ChatStreamingHandler handler;

    @BeforeEach void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(connections);
        url = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions");
        handler = new ChatStreamingHandler(new ChatProviderClient(url, "qwen3-0.6b", "private", "provider-a"), http);
        server.start();
    }

    @AfterEach void stop() {
        ChatProviderClient.close(http);
        server.stop(0);
        connections.shutdownNow();
    }

    private void respond(int status, String body) {
        server.createContext("/v1/chat/completions", exchange -> {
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

    @Test void utf8MultilineEmptyDeltaAndDiagnosticBackpressure() throws Exception {
        respond(200, "data: {\"choices\":\ndata: [{\"delta\":{}}]}\n\n" + PREFIX + DONE);
        var execution = new Execution();
        handler.execute(INPUT, execution);
        assertEquals(List.of("你好"), execution.data);
        assertEquals(200, execution.trace.getLast().get("status"));
        assertFalse(execution.trace.toString().contains("private"));
    }

    @Test void noHttpReplayOrErrorBodyInDiagnostics() {
        respond(503, "private error");
        var execution = fails("http_status");
        assertTrue(execution.data.isEmpty());
        assertEquals(503, execution.trace.get(1).get("status"));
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
            assertEquals(List.of("你好"), execution.data);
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

    @Test void incompleteOutputRetainsOnlyItsPrefix() {
        respond(200, PREFIX);
        assertEquals(List.of("你好"), fails("upstream_eof").data);
        assertEquals(1, requests.get());
    }

    @Test void unexpectedContentAfterDoneFails() {
        respond(200, DONE + PREFIX);
        fails("invalid_sse");
    }

    @Test void malformedDeltaFails() {
        respond(200, "data: {\"private\":1}\n\n" + DONE);
        fails("invalid_sse");
    }

    private Execution fails(String cause) {
        var execution = new Execution();
        var error = assertThrows(ChatProviderClient.StreamFailure.class, () -> handler.execute(INPUT, execution));
        assertEquals(cause, error.cause);
        assertEquals(Map.of("provider", "provider-a", "stage", "worker_failure", "cause", cause),
                execution.trace.getLast());
        assertFalse(execution.trace.toString().contains("private"));
        return execution;
    }

    @Test void alreadyCancelledNeverOpensHttp() throws Exception {
        respond(200, PREFIX + DONE);
        var execution = new Execution();
        execution.cancelled = true;
        handler.execute(INPUT, execution);
        assertEquals(0, requests.get());
        assertTrue(execution.trace.isEmpty());
    }

    @Test void abortInterruptsOnlyItsOwnReadAndTheReplicaCanServeAgain() throws Exception {
        var release = new CountDownLatch(1);
        var peer = new ChatStreamingHandler(new ChatProviderClient(url, "qwen3-0.6b", "other-private", "provider-a"), http);
        server.createContext("/", exchange -> {
            try (exchange) {
                requests.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write(PREFIX.getBytes(StandardCharsets.UTF_8));
                exchange.getResponseBody().flush();
                try { release.await(8, TimeUnit.SECONDS); }
                catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
                exchange.getResponseBody().write(DONE.getBytes(StandardCharsets.UTF_8));
            }
        });
        var execution = new Execution();
        var other = new Execution();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var producer = executor.submit(() -> assertThrows(IOException.class, () -> handler.execute(INPUT, execution)));
            try {
                assertTrue(execution.first.await(4, TimeUnit.SECONDS));
                var concurrent = executor.submit(() -> { peer.execute(INPUT, other); return null; });
                assertTrue(other.first.await(4, TimeUnit.SECONDS));
                execution.cancelled = true;
                execution.abort.run();
                producer.get(3, TimeUnit.SECONDS);
                assertEquals(List.of("你好"), execution.data);
                assertEquals(2, requests.get());
                assertFalse(concurrent.isDone());
                release.countDown();
                concurrent.get(3, TimeUnit.SECONDS);
                assertEquals(List.of("你好"), other.data);
                var next = new Execution();
                handler.execute(INPUT, next);
                assertEquals(List.of("你好"), next.data);
                assertEquals(3, requests.get());
            } finally {
                release.countDown();
            }
        }
    }

    private static final class Execution implements WorkerStreamExecution {
        final List<String> data = new ArrayList<>();
        final List<Map<String, ?>> trace = new ArrayList<>();
        final CountDownLatch first = new CountDownLatch(1);
        volatile boolean cancelled;
        Runnable abort;
        private final String id = UUID.randomUUID().toString();
        public String streamId() { return id; }
        public long deadlineMillis() { return System.currentTimeMillis() + 5000; }
        public boolean isCancelled() { return cancelled; }
        public void emit(String text) { data.add(text); first.countDown(); }
        public void onCancel(Runnable action) { abort = action; if (cancelled) action.run(); }
        public boolean tryTrace(Map<String, ?> fields) { trace.add(Map.copyOf(fields)); return false; }
    }
}
