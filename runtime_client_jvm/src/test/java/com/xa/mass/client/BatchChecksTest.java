package com.xa.mass.client;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BatchChecksTest {
    private HttpServer server;
    private RuntimeClient client;
    private BatchChecks checks;
    private volatile int status;
    private volatile String body, path, contentType;
    private volatile String method, authorization;
    private volatile String response;

    @BeforeEach void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                path = exchange.getRequestURI().toASCIIString();
                method = exchange.getRequestMethod();
                authorization = exchange.getRequestHeaders().getFirst("Authorization");
                contentType = exchange.getRequestHeaders().getFirst("Content-Type");
                byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        client = new RuntimeClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "test-caller");
        checks = client.batchChecks();
        status = 200;
    }

    @AfterEach void close() {
        client.close();
        server.stop(0);
    }

    @Test void sendsNamedCreationAndKeepsOptionalCountrySeparateFromWorkerTarget() {
        status = 201;
        response = "{\"taskId\":\"created\"}";
        assertEquals("created", checks.create("stable", "md5", null, Map.of()));
        assertEquals(JsonParser.parseString("{\"requestId\":\"stable\",\"checkId\":\"md5\"}"), JsonParser.parseString(body));
        checks.create("phone", "registration", "CN", Map.of("country", List.of("US")));
        JsonObject request = JsonParser.parseString(body).getAsJsonObject();
        assertEquals("CN", request.get("country").getAsString());
        assertEquals(JsonParser.parseString("{\"country\":[\"US\"]}"), request.get("workerTarget"));
        assertFalse(request.has("userId"));
    }

    @Test void readsAndSavesTheCompleteConfigurationUsingTheSavedFingerprint() {
        String previous = "a".repeat(64);
        String next = "b".repeat(64);
        String effective = "{\"fingerprint\":\"" + previous + "\",\"configuration\":{\"checks\":{}}}";
        response = "{\"saved\":" + effective + ",\"effective\":" + effective + ",\"restartRequired\":false,\"checkTypes\":[]}";
        var view = checks.configuration();
        assertEquals("GET", method);
        assertEquals("/api/v1/batch-checks/configuration", path);
        assertEquals("Bearer test-caller", authorization);
        assertEquals(false, view.get("restartRequired"));

        var edited = Map.of("checks", Map.of("test", Map.of("label", "检查")));
        String saved = "{\"fingerprint\":\"" + next + "\",\"configuration\":{\"checks\":{\"test\":{\"label\":\"检查\"}}}}";
        response = "{\"saved\":" + saved + ",\"effective\":" + effective + ",\"restartRequired\":true,\"checkTypes\":[]}";
        var result = checks.saveConfiguration((String) ((Map<?, ?>) view.get("saved")).get("fingerprint"), edited);
        assertEquals("PUT", method);
        assertEquals("/api/v1/batch-checks/configuration", path);
        assertEquals("Bearer test-caller", authorization);
        assertEquals("application/json", contentType);
        assertEquals(JsonParser.parseString("{\"expectedFingerprint\":\"" + previous
                        + "\",\"configuration\":{\"checks\":{\"test\":{\"label\":\"检查\"}}}}"), JsonParser.parseString(body));
        assertEquals(Map.of("fingerprint", next, "configuration", edited), result.get("saved"));
        assertEquals(view.get("effective"), result.get("effective"));
        assertEquals(true, result.get("restartRequired"));

        response = "{\"saved\":" + saved + ",\"effective\":" + saved + ",\"restartRequired\":false,\"checkTypes\":[]}";
        var activated = checks.activateConfiguration(next);
        assertEquals("POST", method);
        assertEquals("/api/v1/batch-checks/configuration:activate", path);
        assertEquals("Bearer test-caller", authorization);
        assertEquals("application/json", contentType);
        assertEquals(JsonParser.parseString("{\"expectedFingerprint\":\"" + next + "\"}"), JsonParser.parseString(body));
        assertEquals(false, activated.get("restartRequired"));
        assertEquals(activated.get("saved"), activated.get("effective"));
    }

    @Test void preservesAConfigurationConflictAndDistinguishesReadFromUnconfirmedSave() {
        String expected = "a".repeat(64);
        status = 409;
        response = "{\"errorCode\":\"CONFIGURATION_CONFLICT\",\"message\":\"changed\"}";
        var conflict = assertThrows(RuntimeApiException.class, () -> checks.saveConfiguration(expected, Map.of()));
        assertEquals(409, conflict.status());
        assertEquals("CONFIGURATION_CONFLICT", conflict.details().get("errorCode"));
        assertFalse(conflict.outcomeUnconfirmed());
        var activateConflict = assertThrows(RuntimeApiException.class, () -> checks.activateConfiguration(expected));
        assertEquals(409, activateConflict.status());
        assertEquals("CONFIGURATION_CONFLICT", activateConflict.details().get("errorCode"));
        status = 400;
        response = "{\"errorCode\":\"ACTIVATION_DEPENDENCY_UNSATISFIED\",\"message\":\"missing event\"}";
        var dependencyError = assertThrows(RuntimeApiException.class, () -> checks.activateConfiguration(expected));
        assertEquals(400, dependencyError.status());
        assertEquals("ACTIVATION_DEPENDENCY_UNSATISFIED", dependencyError.details().get("errorCode"));
        assertFalse(dependencyError.outcomeUnconfirmed());
        status = 503;
        response = "{\"errorCode\":\"STORAGE_UNAVAILABLE\"}";
        assertTrue(assertThrows(RuntimeApiException.class, () -> checks.saveConfiguration(expected, Map.of())).outcomeUnconfirmed());
        assertFalse(assertThrows(RuntimeApiException.class, checks::configuration).outcomeUnconfirmed());
    }

    @Test void countsSeedsAndItemsIndependentlyAndReconcilesOriginalDebit() {
        response = """
                {"taskId":"t","inputCount":4,"duplicateCount":1,"emptyCount":0,"uniqueCount":3,
                 "itemCount":2,"addedCount":1,"existingCount":1}
                """;
        var receipt = checks.importSeeds("t", "一\n二\n二\n三");
        assertEquals(3L, receipt.uniqueCount());
        assertEquals(2L, receipt.itemCount());
        assertEquals(1L, receipt.existingCount());
        assertEquals("一\n二\n二\n三", body);
        assertTrue(contentType.startsWith("text/plain"));
        response = """
                {"taskId":"t","userId":"owner","unitPricePoints":"0.000007","itemCount":2,"seedCount":3,"amountPoints":"0.000021",
                 "balancePoints":"0.0000090000000001","status":"charged","requestId":"a/b","requestStatus":"applied"}
                """;
        var quote = checks.quote("t", "a/b");
        assertEquals("/api/v1/batch-checks/tasks/t/credits?requestId=a%2Fb", path);
        assertEquals("applied", quote.requestStatus());
        response = "{\"status\":\"unchanged\"}";
        checks.approve("t", receipt.itemCount(), "a/b", quote.seedCount(), quote.amount());
        assertEquals(JsonParser.parseString("""
                {"expectedItemCount":2,"credits":{"requestId":"a/b","expectedSeedCount":3,"expectedAmountPoints":"0.000021"}}
                """), JsonParser.parseString(body));
    }

    @Test void malformedWriteResponsesRetainUnknownOutcomeAndFailedReadsRemainReads() {
        response = "{}";
        status = 201;
        assertTrue(assertThrows(RuntimeApiException.class, () -> checks.create("id", "check", null, null)).outcomeUnconfirmed());
        status = 200;
        assertTrue(assertThrows(RuntimeApiException.class, () -> checks.importSeeds("t", "text")).outcomeUnconfirmed());
        assertTrue(assertThrows(RuntimeApiException.class, () -> checks.approve("t", 1, "debit", 1, 1)).outcomeUnconfirmed());
        assertFalse(assertThrows(RuntimeApiException.class, () -> checks.quote("t")).outcomeUnconfirmed());
    }
}
