package com.xa.mass.serverboot;

import com.xa.mass.kernel.task.TaskResourceCatalog;
import com.xa.mass.kernel.worker.WorkerResourceCatalog;
import com.xa.mass.server.project.ProjectDirectory;
import com.xa.mass.server.worker.group.WorkerGroupRegistrationService;
import com.xa.mass.transport.client.WorkerTransportType;
import com.xa.mass.worker.javase.JavaWorkerManager;
import com.xa.mass.workerdelivery.json.Jsons;
import com.xa.mass.workersimulator.messaging.MessageScenario;
import com.xa.mass.workersimulator.messaging.MessageSettings;
import com.xa.mass.workersimulator.messaging.MessageContentMode;
import com.xa.mass.workersimulator.messaging.MessageLab;
import io.lettuce.core.*;
import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import static org.assertj.core.api.Assertions.*;

/** Module-only assembly proof, separate from the all-products Preview profile. */
@Tag("scenario-composition")
@SuppressWarnings("unchecked")
class MessagesAssemblyIntegrationTest {
    private static final com.xa.mass.server.task.access.TaskCaller CALLER = com.xa.mass.server.testing.TaskCallers.caller("proof", "admin");
    private static final String EVENT = "extension.worker.message.send";

    @ParameterizedTest @ValueSource(booleans = {false, true}) @Timeout(120)
    void textSendingIsIndependentOfReceiptCapacityAndShortWindowsReleaseWithoutRestart(boolean shortWindow) throws Exception {
        // One tracked receipt must not cap delivery or truncate the export at the 100-row preview.
        int count = shortWindow ? 1 : 101;
        var settings = new MessageSettings(
                shortWindow ? 3000 : 600000, shortWindow ? 1 : count + 1, shortWindow ? 3000 : 600000, 1, 1);
        try (var fixture = new Fixture(); var channel = new MessageScenario(0, settings, Map.of("demo-sim", MessageContentMode.TEXT));
             var lab = new MessageFailureIntegrationTest.LabHttp(channel)) {
            fixture.start(true, Map.of("xa.mass.kernel-pacer.enabled", "true"));
            assertThat(fixture.get("/api/v1/messages/catalog").statusCode()).isEqualTo(200);
            assertThat(fixture.get("/api/v1/sms/catalog").statusCode()).isEqualTo(404);
            assertThat(fixture.get("/api/v1/batch-checks/catalog").statusCode()).isEqualTo(404);
            assertThat(fixture.context.getBean(ProjectDirectory.class).projects()).containsOnlyKeys("messages");
            var manager = new AtomicReference<JavaWorkerManager>();
            var sender = channel.worker().addSender("demo-sim", "one", () -> Map.of("phone", "+861700000000", "country", "CN"),
                    () -> manager.get().snapshot("one").workerId(), () -> "RUNNING");
            try (var worker = JavaWorkerManager.builder(fixture.base, "demo-sim", WorkerTransportType.WEBSOCKET)
                    .replica("one", () -> Map.of("phone", "+861700000000", "country", "CN", "messaging.enabled", "true"),
                            channel.worker().definitions(sender)).build()) {
                manager.set(worker); worker.start();
                String task = createTextTask(fixture, "plain-first", count);
                await(() -> "terminal".equals(((Map<?, ?>) fixture.detail(task).get("task")).get("state")));
                assertThat((Map<String, Object>) fixture.detail(task).get("task"))
                        .containsEntry("sentCount", (long) count).containsEntry("failedCount", 0L).containsEntry("deliveredCount", 0L);
                var detail = fixture.detail(task);
                assertThat(detail).containsEntry("resultsTruncated", count > 100);
                var rows = (List<Map<String, Object>>) detail.get("results");
                assertThat(rows).hasSize(Math.min(count, 100)).allSatisfy(row -> assertThat(row).containsEntry("status", "SENT"));
                String oldMessage = (String) rows.getFirst().get("messageId");
                String workerId = worker.snapshot("one").workerId();
                if (shortWindow) {
                    await(() -> ((Number) channel.metrics().get("dedupEntries")).intValue() == 0
                            && ((Number) channel.metrics().get("reporters")).intValue() == 0);
                    assertThatThrownBy(() -> channel.lab().act(sender.group(), sender.replica(), oldMessage, "read", Map.of())).isInstanceOf(MessageLab.MissingMessage.class);
                } else {
                    assertThat(channel.metrics()).containsEntry("skippedAssociations", (long) count - 1);
                    assertCompleteDelivery(fixture, task, count, workerId);
                    assertThat(channel.metrics()).containsEntry("reporters", 1).containsEntry("recentSentRecords", 1);
                }
                String next = createTextTask(fixture, "plain-next", 1);
                await(() -> "terminal".equals(((Map<?, ?>) fixture.detail(next).get("task")).get("state")));
                assertThat(fixture.hasStatus(next, "SENT", null)).isTrue();
                assertThat(fixture.hasStatus(task, "SENT", null)).isTrue();
                assertThat(worker.snapshot("one").workerId()).isEqualTo(workerId);
                assertThat(channel.metrics()).containsEntry("callbackOffered", 0L).containsEntry("acceptedMessages", (long) count + 1);
            }
        }
    }

    private static String recipient(int index) { return "+86" + (13800000000L + index); }

    private static String createTextTask(Fixture fixture, String name, int count) throws Exception {
        var created = fixture.post("/api/v1/messages/tasks", Map.of("appId", "demo", "requestId", name,
                "name", name, "recipientCountry", "CN", "body", "  文本 {{name}}\n{}  "));
        assertThat(created.statusCode()).isEqualTo(201);
        String task = (String) Jsons.parseObject(created.body()).get("taskId");
        var numbers = java.util.stream.IntStream.range(0, count).mapToObj(MessagesAssemblyIntegrationTest::recipient)
                .collect(java.util.stream.Collectors.joining("\n"));
        assertThat(fixture.upload(task, numbers).statusCode()).isEqualTo(200);
        assertThat(fixture.post("/api/v1/tasks/" + task + "/approve", Map.of("expectedItemCount", count)).statusCode()).isEqualTo(200);
        return task;
    }

    private static void assertCompleteDelivery(Fixture fixture, String task, int count, String workerId) throws Exception {
        var ids = new ArrayList<String>();
        for (int i = 0; i < count; i++) ids.add(MessageImportIntegrationTest.messageId(task, recipient(i)));
        String path = "/api/v1/tasks/" + task;
        for (int start = 0; start < count; start += 100) {
            var batch = ids.subList(start, Math.min(start + 100, count));
            var results = Jsons.parseObject(fixture.post(path + "/results:load", batch).body());
            var states = Jsons.parseObject(fixture.post(path + "/items:states", batch).body());
            assertThat(results.keySet()).containsExactlyInAnyOrderElementsOf(batch);
            assertThat(states.keySet()).containsExactlyInAnyOrderElementsOf(batch);
            for (String id : batch) {
                var result = (Map<String, Object>) results.get(id);
                assertThat(result).containsEntry("status", "succeeded");
                assertThat(Jsons.parseObject((String) result.get("opaqueResultPayload")))
                        .containsEntry("messageId", id).containsEntry("campaignId", task)
                        .containsEntry("workerId", workerId).containsEntry("status", "SENT");
                assertThat((Map<String, Object>) states.get(id)).containsEntry("band", "terminal").containsEntry("tag", 6L);
            }
        }
        var exported = fixture.post(path + "/results:export", Map.of());
        assertThat(exported.statusCode()).isEqualTo(200);
        assertThat(exported.body().lines().map(line -> (String) Jsons.parseObject(line).get("messageId")).toList())
                .containsExactlyInAnyOrderElementsOf(ids);
    }

    @Test @Timeout(90)
    void moduleBindsAPreRegisteredGroupWithoutRpcTasksAndRestartPreservesFiniteTaskAndGroupData() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.start(false, Map.of());
            fixture.context.getBean(WorkerGroupRegistrationService.class).register("demo-sim", Map.of("owner", "external"), List.of(EVENT, "extra"));
            var before = fixture.context.getBean(WorkerResourceCatalog.class).getWorkerGroupDescriptors(List.of("demo-sim")).get("demo-sim");
            fixture.restart(true, Map.of("xa.mass.worker-assembly.group-config-json", "{}"));
            var tasks = fixture.context.getBean(com.xa.mass.server.project.ProjectTaskQueryService.class);
            assertThat(tasks.list(CALLER, "messages", 100, null).tasks()).isEmpty();
            var created = fixture.post("/api/v1/messages/tasks", Map.of("appId", "demo", "requestId", "restart-binding",
                    "name", "retained", "recipientCountry", "CN", "body", "text"));
            assertThat(created.statusCode()).isEqualTo(201);
            String id = (String) Jsons.parseObject(created.body()).get("taskId");
            var descriptor = fixture.context.getBean(TaskResourceCatalog.class).loadTaskAllocationDescriptors(List.of(id)).get(id);
            var order = tasks.get(CALLER, "messages", id);
            assertThat(order).isNotNull();
            fixture.restart(true, Map.of("xa.mass.worker-assembly.group-config-json", "{}"));
            assertThat(fixture.context.getBean(ProjectDirectory.class).require("messages").workerGroupIds()).containsExactly("demo-sim");
            tasks = fixture.context.getBean(com.xa.mass.server.project.ProjectTaskQueryService.class);
            assertThat(fixture.context.getBean(TaskResourceCatalog.class).loadTaskAllocationDescriptors(List.of(id)).get(id)).isEqualTo(descriptor);
            assertThat(tasks.get(CALLER, "messages", id)).isEqualTo(order);
            assertThat(tasks.list(CALLER, "messages", 100, null).tasks()).containsExactly(order);
            assertThat(fixture.context.getBean(WorkerResourceCatalog.class).getWorkerGroupDescriptors(List.of("demo-sim")).get("demo-sim"))
                    .isEqualTo(before);
        }
    }

    // Pool rejection precedes registration. Event rejection leaves the registered Group intact.
    @ParameterizedTest @ValueSource(booleans = {false, true}) @Timeout(60)
    void missingResourcesStopStartupBeforeProjectProvisioning(boolean missingPool) throws Exception {
        try (var fixture = new Fixture()) {
            var overrides = missingPool
                    ? Map.of("xa.mass.worker-matching.groups.demo-sim.pools[0]", "any",
                            "xa.mass.worker-matching.groups.demo-sim.functions[0]", "worker.any")
                    : Map.of("xa.mass.worker-assembly.group-config-json", Fixture.group("other-event"));
            assertThatThrownBy(() -> fixture.start(true, overrides))
                    .hasStackTraceContaining("project=messages group=demo-sim")
                    .hasStackTraceContaining(missingPool ? "messaging" : EVENT);
            assertThatThrownBy(() -> { try (var socket = new Socket()) { socket.connect(new InetSocketAddress("127.0.0.1", fixture.adapter), 500); } })
                    .isInstanceOf(java.io.IOException.class);
            fixture.start(false, Map.of());
            assertThat(fixture.context.getBean(ProjectDirectory.class).projects()).doesNotContainKey("messages");
            assertThat(fixture.context.getBean(com.xa.mass.kernel.score.TaskScoreBandCore.class).previewScoreStates(1)).isEmpty();
            var group = fixture.context.getBean(WorkerResourceCatalog.class).getWorkerGroupDescriptors(List.of("demo-sim")).get("demo-sim");
            if (missingPool) assertThat(group).isNull();
            else assertThat(group).isNotNull(); // Host registration is create-only and not rolled back.
        }
    }

    private static void await(BooleanSupplier check) throws Exception {
        long end = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < end) {
            if (check.getAsBoolean()) return;
            Thread.sleep(25);
        }
        throw new AssertionError("Messages module observation timed out");
    }

    static final class Fixture implements AutoCloseable {
        final String scope = "test_messages_assembly_" + UUID.randomUUID().toString().replace("-", "");
        final String redisUrl = System.getenv().getOrDefault("XA_MASS_REDIS_URL", "redis://127.0.0.1:6379/15");
        final int port = port(), adapter = port();
        final URI base = URI.create("http://127.0.0.1:" + port);
        final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        ConfigurableApplicationContext context;

        Fixture() throws Exception { }
        void start(boolean messages, Map<String, String> overrides) {
            var application = new SpringApplication(ServerBootConfiguration.class);
            application.setRegisterShutdownHook(false);
            var settings = new LinkedHashMap<String, String>();
            settings.put("spring.profiles.active", "default"); settings.put("server.port", Integer.toString(port));
            settings.put("xa.mass.users.seed", "classpath:users/proof-directory.json"); settings.put("xa.mass.redis.url", redisUrl); settings.put("xa.mass.redis.scope", scope);
        settings.put("xa.mass.task-retention.database-path", java.nio.file.Path.of("build", "task-history-fixtures", scope + ".sqlite").toAbsolutePath().toString());
            settings.put("xa.mass.kernel-pacer.enabled", "false"); settings.put("logging.level.root", "ERROR");
            settings.put("xa.mass.scenarios.messages.enabled", Boolean.toString(messages));
            if (messages) {
                settings.put("xa.mass.scenarios.messages.applications[0].id", "demo");
                settings.put("xa.mass.scenarios.messages.applications[0].label", "Demo");
                settings.put("xa.mass.scenarios.messages.applications[0].worker-group-id", "demo-sim");
                settings.put("xa.mass.worker-assembly.group-config-json", group(EVENT));
                settings.put("xa.mass.worker-matching.groups.demo-sim.pools[0]", "messaging");
                settings.put("xa.mass.worker-matching.groups.demo-sim.pools[1]", "any");
                settings.put("xa.mass.worker-matching.groups.demo-sim.functions[0]", "worker.messaging.available");
                settings.put("xa.mass.worker-matching.groups.demo-sim.functions[1]", "worker.any");
                settings.put("xa.mass.worker-delivery.adapter.remote-base-url", base.toString());
                settings.put("xa.mass.worker-delivery.adapter.instances.messages-test.type", "WEBSOCKET");
                settings.put("xa.mass.worker-delivery.adapter.instances.messages-test.listen-host", "127.0.0.1");
                settings.put("xa.mass.worker-delivery.adapter.instances.messages-test.listen-port", Integer.toString(adapter));
                Map.ofEntries(
                        Map.entry("command-backoff-min", "10ms"), Map.entry("command-backoff-step", "10ms"),
                        Map.entry("command-backoff-max", "100ms"), Map.entry("command-consume-limit", "500"),
                        Map.entry("command-retry-capacity", "1000"), Map.entry("report-backoff", "100ms"),
                        Map.entry("report-queue-capacity", "10000"), Map.entry("reconnect-verification-retention", "10m"),
                        Map.entry("maximum-disconnected-workers", "10000"), Map.entry("maximum-encoded-properties-bytes", "67108864"),
                        Map.entry("send-time-limit", "5s"), Map.entry("shutdown-timeout", "5s"))
                        .forEach((key, value) -> settings.put("xa.mass.worker-delivery.adapter.instances.messages-test." + key, value));
                settings.put("xa.mass.worker-endpoints.defaults.WEBSOCKET", "messages-test");
                settings.put("xa.mass.worker-endpoints.endpoints.messages-test.transport-type", "WEBSOCKET");
                settings.put("xa.mass.worker-endpoints.endpoints.messages-test.public-uri", "ws://127.0.0.1:" + adapter + "/api/v1/worker-delivery/websocket");
            }
            settings.putAll(overrides);
            context = application.run(settings.entrySet().stream().map(row -> "--" + row.getKey() + "=" + row.getValue()).toArray(String[]::new));
        }
        void restart(boolean messages, Map<String, String> overrides) { context.close(); context = null; start(messages, overrides); }
        HttpResponse<String> get(String path) {
            try { return http.send(TaskObservations.request(base, path, CALLER).timeout(Duration.ofSeconds(3)).build(), HttpResponse.BodyHandlers.ofString()); }
            catch (Exception failure) { throw new IllegalStateException(failure); }
        }
        HttpResponse<String> post(String path, Object input) throws Exception {
            return http.send(TaskObservations.request(base, path, CALLER).timeout(Duration.ofSeconds(5)).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(Jsons.toJson(input))).build(), HttpResponse.BodyHandlers.ofString());
        }
        HttpResponse<String> upload(String taskId, String text) throws Exception {
            return http.send(TaskObservations.request(base, "/api/v1/messages/tasks/" + taskId + "/recipients:import", CALLER)
                    .timeout(Duration.ofSeconds(180)).header("Content-Type", "text/plain;charset=UTF-8")
                    .POST(HttpRequest.BodyPublishers.ofString(text)).build(), HttpResponse.BodyHandlers.ofString());
        }
        Map<String, Object> detail(String id) { return TaskObservations.detail(http, base, CALLER, "messages", id); }
        boolean hasStatus(String task, String status, String reply) {
            return ((List<Map<String, Object>>) detail(task).get("results")).stream()
                    .anyMatch(row -> status.equals(row.get("status")) && (reply == null || reply.equals(row.get("reply"))));
        }
        static String group(String event) {
            return Jsons.toJson(Map.of("demo-sim", Map.of("attributes", Map.of("owner", "host"), "eventCodes", List.of(event, "extra"))));
        }
        static int port() throws Exception { try (var socket = new ServerSocket(0)) { return socket.getLocalPort(); } }
        @Override public void close() {
            if (context != null) context.close();
            http.close();
            var client = RedisClient.create(redisUrl);
            try (var connection = client.connect()) {
                var redis = connection.sync(); ScanCursor cursor = ScanCursor.INITIAL;
                do {
                    var page = redis.scan(cursor, ScanArgs.Builder.matches("xa_mass:" + scope + ":*").limit(1000));
                    if (!page.getKeys().isEmpty()) redis.unlink(page.getKeys().toArray(String[]::new));
                    cursor = page;
                } while (!cursor.isFinished());
            } finally { client.shutdown(); }
        }
    }
}
