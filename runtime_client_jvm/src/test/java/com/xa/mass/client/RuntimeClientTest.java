package com.xa.mass.client;

import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RuntimeClientTest {
    private static final String KEY = "test-operator-credential";
    private HttpServer server;
    private URI base;
    private RuntimeClient client;

    @BeforeEach void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        client = new RuntimeClient(base, KEY);
    }

    @AfterEach void close() {
        server.stop(0);
        client.close();
    }

    @Test void meUsesOnlyTheSuppliedCredentialAndReturnsTheCurrentDirectoryRole() {
        var authorization = new AtomicReference<List<String>>();
        var claimedRole = new AtomicReference<String>();
        var role = new AtomicReference<>("operator");
        server.createContext("/api/v1/me", exchange -> {
            authorization.set(exchange.getRequestHeaders().get("Authorization"));
            claimedRole.set(exchange.getRequestHeaders().getFirst("X-Role"));
            respond(exchange, 200, """
                    {"userId":"1001","displayName":"Example","projectIds":["test-project"],"role":{
                    "id":"%s","permissions":["tasks.view"],"taskScope":"self","projectScope":"assigned"}}
                    """.formatted(role.get()));
        });
        assertEquals(new Identity("1001", "Example", "operator", List.of("tasks.view"), "self", "assigned",
                List.of("test-project")), client.me());
        role.set("admin");
        assertEquals("admin", client.me().roleId());
        assertEquals(List.of("Bearer " + KEY), authorization.get());
        assertNull(claimedRole.get());
    }

    @Test void unauthorizedForbiddenAndUnknownCodesKeepProtocolFields() {
        for (int status : List.of(401, 403, 418)) {
            String path = "/api/v1/case" + status;
            server.createContext(path, exchange -> respond(exchange, status,
                    "{\"code\":77777,\"requestId\":\"request\",\"taskId\":\"task\",\"message\":\"" + KEY + "\"}"));
            RuntimeApiException failure = assertThrows(RuntimeApiException.class,
                    () -> client.post(path, Map.of()));
            assertEquals(status, failure.status());
            assertEquals(77777, failure.code());
            assertEquals("request", failure.requestId());
            assertEquals("task", failure.taskId());
            assertFalse(failure.outcomeUnconfirmed());
            assertFalse(failure.toString().contains(KEY));
            assertFalse(failure.details().toString().contains(KEY));
        }
    }

    @Test void providerGrantIsReadAndWrittenIndependentlyOfProjectGrants() {
        server.createContext("/api/v1/me", exchange -> respond(exchange, 200, """
                {"userId":"1002","displayName":"Provider","projectIds":[],"workerProvider":true,"workerGroupIds":["chat-workers"],
                "role":{"id":"operator","permissions":[],"taskScope":"own","projectScope":"assigned"}}
                """));
        var identity = client.me();
        assertTrue(identity.workerProvider());
        assertTrue(identity.projectIds().isEmpty());
        var methods = new CopyOnWriteArrayList<String>();
        assertEquals(List.of("chat-workers"), identity.workerGroupIds());
        server.createContext("/api/v1/worker-provider-groups", exchange -> respond(exchange, 200, "[\"chat-workers\"]"));
        assertEquals(identity.workerGroupIds(), client.operations().providerGroups());
        var grants = new CopyOnWriteArrayList<String>();
        server.createContext("/api/v1/users", exchange -> {
            methods.add(exchange.getRequestMethod());
            var user = JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
            if (user.has("workerGroupIds")) grants.add(user.get("workerGroupIds").toString());
            assertFalse(user.has("workerProvider"));
            respond(exchange, 200, "{}");
        });
        client.operations().createUser("1002", "Provider", "operator", List.of());
        client.operations().replaceWorkerGroups("1002", List.of("chat-workers"));
        client.operations().updateUser("1002", "Provider", "operator", List.of());
        client.operations().replaceWorkerGroups("1002", List.of());
        assertEquals(List.of("POST", "PUT", "PUT", "PUT"), methods);
        assertEquals(List.of("[\"chat-workers\"]", "[]"), grants);
    }

    @Test void provisionsResourcesAndIssuesANewUsersFirstKeyWithNamedOperations() {
        var paths = new CopyOnWriteArrayList<String>();
        var bodies = new CopyOnWriteArrayList<String>();
        server.createContext("/api/v1/", exchange -> {
            paths.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getRawPath());
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 200, exchange.getRequestURI().getPath().endsWith("access-key")
                    ? "{\"userId\":\"1001\",\"accessKey\":\"issued-key\"}" : "{}");
        });
        var ops = client.operations();
        ops.registerWorkerGroup("test group", Map.of("region", "lab"), List.of("extension.worker.sum"));
        ops.createPool("blue", "ANY", null, List.of("test group"), Map.of());
        ops.createProject("accounts", List.of(Map.of("poolName", "blue", "workerGroupIds", List.of("test group"))), List.of());
        ops.updateProject("project A", List.of(Map.of("poolName", "blue", "workerGroupIds", List.of("test group"))),
                List.of(Map.of("workerGroupIds", List.of("test group"), "functions", List.of("workerId"))));
        ops.createUser("1001", "Accounts", "operator", List.of("accounts"));
        assertEquals("issued-key", ops.issueAccessKey("1001"));
        assertEquals(List.of("POST /api/v1/worker-groups/test%20group:register", "POST /api/v1/pools",
                "POST /api/v1/projects", "PUT /api/v1/projects/project%20A", "POST /api/v1/users", "POST /api/v1/users/1001/access-key"), paths);
        List<String> expected = List.of(
                "{\"attributes\":{\"region\":\"lab\"},\"eventCodes\":[\"extension.worker.sum\"]}",
                "{\"poolName\":\"blue\",\"type\":\"ANY\",\"workerGroupIds\":[\"test group\"],\"spec\":{}}",
                "{\"projectId\":\"accounts\",\"poolBindings\":[{\"poolName\":\"blue\",\"workerGroupIds\":[\"test group\"]}],\"targetedBindings\":[]}",
                """
                {"poolBindings":[{"poolName":"blue","workerGroupIds":["test group"]}],
                 "targetedBindings":[{"workerGroupIds":["test group"],"functions":["workerId"]}]}
                """,
                "{\"userId\":\"1001\",\"displayName\":\"Accounts\",\"role\":\"operator\",\"projectIds\":[\"accounts\"]}");
        for (int i = 0; i < expected.size(); i++) {
            assertEquals(JsonParser.parseString(expected.get(i)), JsonParser.parseString(bodies.get(i)));
        }
        assertEquals("", bodies.getLast());
    }

    @Test void readsResourceDescriptorsAndReplacesGroupMetadata() {
        var requests = new CopyOnWriteArrayList<String>();
        var bodies = new CopyOnWriteArrayList<String>();
        server.createContext("/api/v1/", exchange -> {
            requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getRawPath());
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 200, "{}");
        });
        var ops = client.operations();
        ops.workerGroups(List.of("provider group"));
        ops.pools();
        ops.updateWorkerGroup("provider group", Map.of("source", "fixture"), List.of("a", "b"));
        assertEquals(List.of("POST /api/v1/runtime-view/worker-groups:batch-get", "GET /api/v1/pools",
                "PUT /api/v1/worker-groups/provider%20group"), requests);
        assertEquals(JsonParser.parseString("[\"provider group\"]"), JsonParser.parseString(bodies.getFirst()));
        assertEquals("", bodies.get(1));
        assertEquals(JsonParser.parseString("{\"attributes\":{\"source\":\"fixture\"},\"eventCodes\":[\"a\",\"b\"]}"),
                JsonParser.parseString(bodies.getLast()));
    }

    @Test void takeConsumesOnlyOriginalIdsAndRejectsMissingResultsAsUnconfirmed() {
        var body = new AtomicReference<String>();
        var reply = new AtomicReference<>("""
                {"m":{"status":"succeeded","opaqueResultPayload":"answer"},"n":{"status":"not_observed"},
                 "f":{"status":"failed"}}
                """);
        server.createContext("/api/v1/tasks/rpc-channel/results:take", exchange -> {
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 200, reply.get());
        });
        var ids = List.of("m", "n", "f", "m");
        assertEquals(Map.of("m", new Rpc.Result("succeeded", "answer"), "n", new Rpc.Result("not_observed", null),
                "f", new Rpc.Result("failed", null)), client.rpc().take("rpc-channel", ids));
        assertEquals("[\"m\",\"n\",\"f\",\"m\"]", body.get());
        reply.set("{}");
        assertTrue(assertThrows(RuntimeApiException.class, () -> client.rpc().take("rpc-channel", ids)).outcomeUnconfirmed());
        assertThrows(IllegalArgumentException.class, () -> client.rpc().take("rpc-channel", List.of()));
    }

    @Test void fetchesTheBoundedRawTaskPreviewWithTheSuppliedCaller() {
        var method = new AtomicReference<String>();
        var rawPath = new AtomicReference<String>();
        var authorization = new AtomicReference<List<String>>();
        server.createContext("/api/v1/tasks/", exchange -> {
            method.set(exchange.getRequestMethod());
            rawPath.set(exchange.getRequestURI().getRawPath());
            authorization.set(exchange.getRequestHeaders().get("Authorization"));
            respond(exchange, 200, """
                    {"taskId":"task 1","results":[{"messageId":"item","item":{"eventCode":"extension.worker.test"}}],"truncated":true}
                    """);
        });
        Map<String, Object> preview = client.operations().previewResults("task 1");
        assertEquals("GET", method.get());
        assertEquals("/api/v1/tasks/task%201/results:preview", rawPath.get());
        assertEquals(List.of("Bearer " + KEY), authorization.get());
        assertEquals(true, preview.get("truncated"));
        assertEquals(List.of(Map.of("messageId", "item", "item", Map.of("eventCode", "extension.worker.test"))), preview.get("results"));
    }

    @Test void errorDetailsPreservePartialImportAndScopeTheUncertainOutcomeToMutations() {
        String path = "/api/v1/import";
        server.createContext(path, exchange -> {
            exchange.getResponseHeaders().set("X-Request-Id", "trace");
            respond(exchange, 503, """
                    {"taskId":"abc","confirmedAddedCount":8,"existingCount":2,"future":{"values":[1,null]}}
                    """);
        });
        var mutation = assertThrows(RuntimeApiException.class, () -> client.postText(path, "first\nsecond"));
        assertTrue(mutation.outcomeUnconfirmed());
        assertEquals("abc", mutation.taskId());
        assertEquals("trace", mutation.requestId());
        assertNull(mutation.code());
        assertEquals(8L, mutation.details().get("confirmedAddedCount"));
        assertEquals(2L, mutation.details().get("existingCount"));
        assertTrue(mutation.details().get("future") instanceof Map);
        var read = assertThrows(RuntimeApiException.class, () -> client.postRead(path, Map.of()));
        assertFalse(read.outcomeUnconfirmed());
    }

    @Test void schedulingObservationUsesTheBoundedCallerListAndReportsReadFailuresAsReads() {
        var method = new AtomicReference<String>();
        var path = new AtomicReference<String>();
        var payload = new AtomicReference<String>();
        var authorization = new AtomicReference<String>();
        server.createContext("/api/v1/runtime-view/", exchange -> {
            method.set(exchange.getRequestMethod());
            path.set(exchange.getRequestURI().getRawPath());
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            payload.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 503, "{}");
        });
        var error = assertThrows(RuntimeApiException.class, () -> client.operations().observeScheduling("g 1", List.of("a","b")));
        assertFalse(error.outcomeUnconfirmed());
        assertEquals("POST", method.get());
        assertEquals("/api/v1/runtime-view/worker-groups/g%201/workers:scheduling-observe", path.get());
        assertEquals("[\"a\",\"b\"]", payload.get());
        assertEquals("Bearer " + KEY, authorization.get());
    }

    @Test void lostMutationIsReportedOnceWithoutReplayingItsBody() {
        var attempts = new AtomicInteger();
        server.createContext("/api/v1/mutate", exchange -> {
            exchange.getRequestBody().readAllBytes();
            attempts.incrementAndGet();
            exchange.close();
        });
        var failure = assertThrows(RuntimeApiException.class, () -> client.post("/api/v1/mutate", Map.of("id", "1")));
        assertEquals(0, failure.status());
        assertTrue(failure.outcomeUnconfirmed());
        assertEquals(1, attempts.get());
    }

    @Test void transportRetryCannotSendMutationBodiesTwice() throws Exception {
        String classpath = Stream.of(MutationReplayWitness.class, RuntimeClient.class, com.google.gson.Gson.class)
                .map(type -> type.getProtectionDomain().getCodeSource().getLocation())
                .map(url -> Path.of(URI.create(url.toString())).toString())
                .collect(Collectors.joining(File.pathSeparator));
        String java = ProcessHandle.current().info().command().orElseThrow();
        var child = new ProcessBuilder(java, "-Djdk.httpclient.enableAllMethodRetry=true", "-cp", classpath,
                MutationReplayWitness.class.getName()).redirectErrorStream(true).start();
        try {
            assertTrue(child.waitFor(25, TimeUnit.SECONDS), "Replay witness timed out");
            assertEquals(0, child.exitValue(), () -> {
                try { return new String(child.getInputStream().readAllBytes(), StandardCharsets.UTF_8); }
                catch (IOException error) { throw new AssertionError(error); }
            });
        } finally {
            child.destroyForcibly();
        }
    }

    @Test void timedOutReadDoesNotImplyAnUnconfirmedMutation() {
        var release = new CountDownLatch(1);
        server.createContext("/api/v1/observe", exchange -> {
            // A peer can send its status line on time and stall while streaming the body.
            exchange.sendResponseHeaders(200, 2);
            exchange.getResponseBody().write('{');
            exchange.getResponseBody().flush();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        try {
            var timeout = assertTimeout(Duration.ofSeconds(4), () -> assertThrows(RuntimeApiException.class,
                    () -> client.postRead("/api/v1/observe", Map.of(), Duration.ofMillis(200))));
            assertEquals(0, timeout.status());
            assertFalse(timeout.outcomeUnconfirmed());
        } finally {
            release.countDown();
        }
    }

    @Test void redirectsDoNotReceiveASecondRequestOrAnAccessKey() {
        var forwarded = new AtomicInteger();
        server.createContext("/api/v1/redirect", exchange -> {
            exchange.getResponseHeaders().set("Location", base + "/receive");
            respond(exchange, 307, "redirect");
        });
        server.createContext("/receive", exchange -> {
            forwarded.incrementAndGet();
            respond(exchange, 200, "{}");
        });
        var failure = assertThrows(RuntimeApiException.class, () -> client.post("/api/v1/redirect", Map.of()));
        assertEquals(307, failure.status());
        assertEquals(0, forwarded.get());
    }

    @Test void prefixAndEncodedIdentifiersStayUnderTheConfiguredRuntime() {
        var observed = new AtomicReference<URI>();
        server.createContext("/gateway/api/v1/items/", exchange -> {
            observed.set(exchange.getRequestURI());
            respond(exchange, 200, "{}");
        });
        try (var prefixed = new RuntimeClient(base.resolve("/gateway/"), KEY)) {
            prefixed.get("/api/v1/items/" + RuntimeClient.segment("中 文/+?"));
        }
        assertEquals("/gateway/api/v1/items/%E4%B8%AD%20%E6%96%87%2F%2B%3F", observed.get().getRawPath());
        assertNull(observed.get().getRawQuery());
        assertThrows(IllegalArgumentException.class, () -> RuntimeClient.segment(".."));
        assertThrows(IllegalArgumentException.class, () -> new RuntimeClient(base.resolve("/?token=hidden"), KEY));
        assertThrows(IllegalArgumentException.class, () -> new RuntimeClient(base, "\r\n"));
    }

    @Test void malformedSuccessAfterSubmissionCannotBeTreatedAsAConfirmedMutation() {
        server.createContext("/api/v1/broken", exchange -> respond(exchange, 200, "<html>gateway</html>"));
        var failure = assertThrows(RuntimeApiException.class, () -> client.post("/api/v1/broken", Map.of()));
        assertTrue(failure.outcomeUnconfirmed());
        assertFalse(failure.toString().contains("gateway"));
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (var output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }
}
