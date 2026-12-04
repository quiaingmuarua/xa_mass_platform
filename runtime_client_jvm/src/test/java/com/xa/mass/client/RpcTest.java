package com.xa.mass.client;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RpcTest {
    private final AtomicReference<String> reply = new AtomicReference<>("{}");
    private final AtomicReference<JsonObject> request = new AtomicReference<>();
    private final AtomicReference<String> path = new AtomicReference<>();
    private final AtomicReference<String> auth = new AtomicReference<>();
    private final AtomicInteger requests = new AtomicInteger();
    private HttpServer server;
    private URI base;
    private RuntimeClient admin;

    @BeforeEach void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                requests.incrementAndGet();
                path.set(exchange.getRequestURI().getRawPath());
                auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                request.set(JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes(),
                        StandardCharsets.UTF_8)).getAsJsonObject());
                byte[] bytes = reply.get().getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        admin = new RuntimeClient(base, "test-administrator");
    }

    @AfterEach void close() {
        admin.close();
        server.stop(0);
    }

    @Test void prepareDistinguishesHostDefaultsFromAnEmptySupplyAndCanAssignAnotherOwner() {
        reply.set("{\"taskId\":\"rpc-42\"}");
        assertEquals("rpc-42", admin.rpc().prepare("project", "group", null, null));
        assertEquals("/api/v1/tasks/rpc", path.get());
        assertEquals(JsonParser.parseString("{\"projectId\":\"project\",\"workerGroupId\":\"group\"}"), request.get());
        admin.rpc().prepare("project", "group", "u", List.of());
        assertEquals("u", request.get().get("ownerUserId").getAsString());
        assertEquals(0, request.get().getAsJsonArray("refill").size());
        assertEquals("Bearer test-administrator", auth.get());
    }

    @Test void callPreservesDuplicateInputsInOrderAndReturnsOneCorrelatedStatusPerId() {
        var selector = Map.<String, Object>of("executorName", "worker.any", "input", Map.of());
        var items = List.of(new Rpc.Item("m", "first", Map.of(), selector), new Rpc.Item("m", "second", Map.of(), selector));
        reply.set("{\"m\":{\"status\":\"succeeded\",\"opaqueResultPayload\":\"{}\"}}");
        try (var owner = new RuntimeClient(base, "test-owner")) {
            assertEquals(Map.of("m", new Rpc.Result("succeeded", "{}")),
                    owner.rpc().call("task 1", items, Duration.ofMillis(1)));
        }
        assertEquals("/api/v1/tasks/task%201/items:call", path.get());
        assertEquals("Bearer test-owner", auth.get());
        assertEquals(1, request.get().get("waitTimeoutMillis").getAsInt());
        var rows = request.get().getAsJsonArray("items");
        assertEquals(2, rows.size());
        assertEquals("first", rows.get(0).getAsJsonObject().get("eventCode").getAsString());
        assertEquals("second", rows.get(1).getAsJsonObject().get("eventCode").getAsString());
        assertThrows(IllegalArgumentException.class, () -> admin.rpc().call("t", items, Duration.ZERO));
        assertEquals(1, requests.get());
        admin.rpc().call("t", items, null);
        assertFalse(request.get().has("waitTimeoutMillis"));
    }

    @Test void invalidResponsesAfterSubmissionRemainUnconfirmedWithoutReplay() {
        reply.set("{}");
        var malformed = assertThrows(RuntimeApiException.class, () -> admin.rpc().prepare("p", "g", null, null));
        assertTrue(malformed.outcomeUnconfirmed());
        var items = List.of(new Rpc.Item("m", "e", Map.of(), Map.of("executorName", "worker.any", "input", Map.of())));
        for (String body : List.of("{}", "{\"m\":{\"status\":\"succeeded\"}}", "{\"m\":{\"status\":\"unknown\"}}")) {
            reply.set(body);
            var error = assertThrows(RuntimeApiException.class, () -> admin.rpc().call("t", items, Duration.ofMillis(2)));
            assertTrue(error.outcomeUnconfirmed());
        }
        assertEquals(4, requests.get());
    }

    @Test void derivedDeadlineIncludesTheFullServerWaitAndTheConfiguredTransportAllowance() {
        try (var client = new RuntimeClient(base, "test-owner", Duration.ofMillis(275))) {
            assertEquals(Duration.ofMillis(60_275), client.rpc().requestTimeout(null));
            assertEquals(Duration.ofMillis(775), client.rpc().requestTimeout(Duration.ofMillis(500)));
        }
    }
}
