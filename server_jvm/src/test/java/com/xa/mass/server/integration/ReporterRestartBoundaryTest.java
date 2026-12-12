package com.xa.mass.server.integration;

import com.xa.mass.server.testsupport.RedisTestScope;
import com.xa.mass.server.testsupport.ServerTestConfiguration;
import com.xa.mass.server.testing.TaskCallers;
import com.xa.mass.transport.client.TextMessageReconnectPolicy;
import com.xa.mass.transport.client.WorkerTransportType;
import com.xa.mass.worker.execution.WorkerEventDefinition;
import com.xa.mass.worker.execution.WorkerEventParameterResolvers;
import com.xa.mass.worker.execution.WorkerOutcomeReporter;
import com.xa.mass.worker.javase.JavaWorker;
import com.xa.mass.worker.runtime.WorkerConnectionOptions;
import com.xa.mass.workerdelivery.json.Jsons;
import io.lettuce.core.RedisClient;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import static com.xa.mass.server.testsupport.ServerIntegrationProfile.REDIS_URL;
import static org.assertj.core.api.Assertions.assertThat;

@Tag("runtime-boundary")
class ReporterRestartBoundaryTest {
    @TempDir Path work;
    private final RedisTestScope scope = RedisTestScope.create("reporter_restart");
    private static final String BASE = "/api/v1/";
    private static final String ADAPTER = "restart-ws", GROUP = "restart-workers";
    private static final String EVENT = "extension.worker.restart.original";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private URI url;
    private Process server;
    private HttpClient http;

    public static void main(String[] args) { SpringApplication.run(ServerTestConfiguration.class, args); }

    @Test void restartPreservesUnclaimedResultAndOriginalReporterCanPublishAgain() throws Exception {
        var redis = RedisClient.create(REDIS_URL);
        try (var connection = redis.connect(); var client = HttpClient.newHttpClient()) {
            http = client;
            try {
                int socket;
                try (var port = new ServerSocket(0); var adapter = new ServerSocket(0)) {
                    url = URI.create("http://127.0.0.1:" + port.getLocalPort());
                    socket = adapter.getLocalPort();
                }
                startServer(socket, "first");
                long originalPid = server.pid();
                var handle = new AtomicReference<WorkerOutcomeReporter>();
                var count = new AtomicInteger();
                var event = WorkerEventDefinition.extension("restart.original", WorkerEventParameterResolvers.jsonMap(),
                        (ignored, reporter) -> { count.incrementAndGet(); handle.set(reporter); return "initial"; });
                var route = WorkerEventDefinition.extension("restart.echo", WorkerEventParameterResolvers.jsonMap(),
                        input -> input.get("nonce").toString());
                try (var worker = JavaWorker.create(url, GROUP, "stable", WorkerTransportType.WEBSOCKET, Map::of,
                        List.of(event, route), WorkerConnectionOptions.of(Duration.ofSeconds(5),
                                TextMessageReconnectPolicy.of(240, Duration.ofMillis(250), Duration.ofMinutes(1))))) {
                    worker.start();
                    until(() -> worker.snapshot().workerId() != null);
                    String id = worker.snapshot().workerId();
                    awaitRoute(id);
                    String task = request("tasks/rpc", Map.of("projectId", "restart-proof", "workerGroupId", GROUP,
                            "refill", List.of())).get("taskId").asText();
                    String item = UUID.randomUUID().toString();
                    var call = request("tasks/" + task + "/items:call", Map.of("items", List.of(Map.of(
                            "messageId", item, "eventCode", EVENT, "payload", Map.of(),
                            "workerSelector", Map.of("executorName", "workerId", "input", id))), "waitTimeoutMillis", 15000));
                    assertThat(call.path(item).path("opaqueResultPayload").asText()).isEqualTo("initial");
                    var original = handle.get();
                    assertThat(original).isNotNull();
                    String before = UUID.randomUUID().toString();
                    long reportedAt = System.currentTimeMillis();
                    assertThat(original.report(9, reportedAt, before)).isTrue();
                    // Wait for a committed Result without consuming it or leaving a pending call.
                    until(() -> before.equals(result(task, item, "load").path("opaqueResultPayload").asText()));
                    stopServer();
                    startServer(socket, "replacement");
                    assertThat(server.pid()).isNotEqualTo(originalPid);
                    var retained = result(task, item, "take");
                    assertThat(retained.path("status").asText()).isEqualTo("succeeded");
                    assertThat(retained.path("opaqueResultPayload").asText()).isEqualTo(before);
                    assertThat(result(task, item, "take").path("status").asText()).isEqualTo("not_observed");

                    awaitRoute(id);
                    String observation = UUID.randomUUID().toString();
                    assertThat(original.report(9, Math.max(reportedAt + 1, System.currentTimeMillis()), observation)).isTrue();
                    until(() -> observation.equals(result(task, item, "load").path("opaqueResultPayload").asText()));
                    assertThat(worker.snapshot().workerId()).isEqualTo(id);
                    assertThat(count.get()).isOne();
                }
            } finally {
                try { stopServer(); } finally { scope.cleanup(connection.sync()); }
            }
        } finally { redis.shutdown(); }
    }

    private JsonNode result(String task, String item, String operation) throws Exception {
        return request("tasks/" + task + "/results:" + operation, List.of(item)).path(item);
    }

    private void awaitRoute(String id) throws Exception {
        String nonce = UUID.randomUUID().toString();
        until(() -> {
            var observed = request("runtime-view/endpoint-managers/" + ADAPTER + "/workers:network-observe", List.of(id));
            if (!"connected".equals(observed.path("statesByWorkerId").path(id).asText())) return false;
            var reply = request("worker-delivery/endpoint-managers/" + ADAPTER + "/direct-calls", Map.of(
                    "workerGroupId", GROUP, "workerPayloads", Map.of(id, Jsons.toJson(Map.of("nonce", nonce))),
                    "messageType", "extension.worker.restart.echo", "waitTimeoutMillis", 1500)).path("results").path(id);
            return "observed".equals(reply.path("status").asText()) && nonce.equals(reply.path("opaqueResultPayload").asText());
        });
    }

    private JsonNode request(String path, Object data) throws Exception {
        var request = HttpRequest.newBuilder(url.resolve(BASE + path)).timeout(Duration.ofSeconds(22))
                .header("Authorization", "Bearer " + TaskCallers.devKey("proof")).header("Content-Type", "application/json");
        var response = http.send(data == null ? request.GET().build() :
                request.POST(HttpRequest.BodyPublishers.ofString(Jsons.toJson(data))).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(path + ": " + response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    private void startServer(int socket, String phase) throws Exception {
        String endpoint = "ws://127.0.0.1:" + socket + "/api/v1/worker-delivery/websocket";
        var p = new Properties();
        p.setProperty("xa.mass.redis.url", REDIS_URL);
        p.setProperty("xa.mass.redis.scope", scope.scope());
        p.setProperty("xa.mass.users.seed", "classpath:users/proof-directory.json");
        p.setProperty("xa.mass.worker-endpoints.defaults.WEBSOCKET", ADAPTER);
        p.setProperty("xa.mass.worker-endpoints.endpoints." + ADAPTER + ".transport-type", "WEBSOCKET");
        p.setProperty("xa.mass.worker-endpoints.endpoints." + ADAPTER + ".public-uri", endpoint);
        p.setProperty("xa.mass.worker-delivery.adapter.remote-base-url", url.toString());
        String prefix = "xa.mass.worker-delivery.adapter.instances." + ADAPTER + ".";
        p.setProperty(prefix + "type", "WEBSOCKET");
        p.setProperty(prefix + "listen-host", "127.0.0.1");
        p.setProperty(prefix + "listen-port", "" + socket);
        Map.ofEntries(Map.entry("command-backoff-min", "20ms"), Map.entry("command-backoff-step", "0ms"),
                Map.entry("command-backoff-max", "20ms"), Map.entry("command-consume-limit", "100"),
                Map.entry("command-retry-capacity", "1000"), Map.entry("report-backoff", "20ms"),
                Map.entry("report-queue-capacity", "1000"), Map.entry("reconnect-verification-retention", "10m"),
                Map.entry("maximum-disconnected-workers", "1000"), Map.entry("maximum-encoded-properties-bytes", "67108864"),
                Map.entry("send-time-limit", "5s"), Map.entry("shutdown-timeout", "5s"))
                .forEach((key, value) -> p.setProperty(prefix + key, value));
        p.setProperty("xa.mass.worker-assembly.group-config-json", Jsons.toJson(Map.of(GROUP,
                Map.of("eventCodes", List.of(EVENT, "extension.worker.restart.echo")))));
        p.setProperty("xa.mass.project-assembly.projects[0].project-id", "restart-proof");
        p.setProperty("xa.mass.project-assembly.projects[0].targeted-bindings[0].worker-group-ids[0]", GROUP);
        p.setProperty("xa.mass.project-assembly.projects[0].targeted-bindings[0].functions[0]", "workerId");
        p.setProperty("server.address", "127.0.0.1");
        p.setProperty("server.port", "" + url.getPort());
        Path config = work.resolve("server.properties");
        try (var out = Files.newOutputStream(config)) { p.store(out, "Reporter boundary"); }
        Path log = work.resolve(phase + ".log");
        server = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx384m", "-XX:ActiveProcessorCount=2", "@" + System.getProperty("xa.test.serverArgs"),
                getClass().getName(), "--spring.profiles.active=test,integration-test",
                "--spring.config.additional-location=" + config.toUri()).directory(work.toFile())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        until(() -> {
            if (!server.isAlive()) throw new AssertionError("Server exited: " + Files.readString(log));
            try { return request("worker-groups", null) != null; }
            catch (java.net.ConnectException starting) { return false; }
        });
    }

    private void stopServer() throws InterruptedException {
        if (server == null) return;
        server.destroy();
        if (!server.waitFor(10, TimeUnit.SECONDS)) {
            server.destroyForcibly();
            assertThat(server.waitFor(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    interface Check { boolean ok() throws Exception; }
    private static void until(Check check) throws Exception {
        long end = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        do { if (check.ok()) return; Thread.sleep(100); } while (System.nanoTime() < end);
        throw new AssertionError("Timed out waiting for Runtime/Worker evidence");
    }
}
