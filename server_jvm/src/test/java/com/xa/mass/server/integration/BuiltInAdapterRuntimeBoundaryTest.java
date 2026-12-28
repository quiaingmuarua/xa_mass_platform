package com.xa.mass.server.integration;

import static com.xa.mass.server.testsupport.ServerIntegrationProfile.REDIS_URL;
import static org.assertj.core.api.Assertions.assertThat;

import com.xa.mass.kernel.assignment.*;
import com.xa.mass.kernel.score.WorkerScoreCore;
import com.xa.mass.server.api.v1.contract.task.*;
import com.xa.mass.server.assembly.pacer.KernelPacerAssembly;
import com.xa.mass.server.assembly.runtime.ServerConfiguredRuntimeLifecycleHost;
import com.xa.mass.server.project.ProjectDefinition;
import com.xa.mass.server.task.TaskDataService;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.task.call.*;
import com.xa.mass.server.testsupport.RedisTestScope;
import com.xa.mass.server.testsupport.ServerTestConfiguration;
import com.xa.mass.server.delivery.adapter.builtin.BuiltInWorkers;
import com.xa.mass.server.task.TaskCreationService;
import com.xa.mass.server.task.TaskLifecycleService;
import com.xa.mass.server.testing.TaskCallers;
import com.xa.mass.worker.execution.WorkerStreamDefinition;
import com.xa.mass.worker.runtime.WorkerConnectionOptions;
import com.xa.mass.transport.client.WorkerTransportType;
import com.xa.mass.worker.execution.WorkerEventDefinition;
import com.xa.mass.worker.execution.WorkerEventParameterResolvers;
import com.xa.mass.worker.javase.JavaWorker;
import com.xa.mass.workerdelivery.json.Jsons;
import com.xa.mass.workermatching.TargetPoolDefinition;
import com.xa.mass.workermatching.WorkerProperties;
import com.xa.mass.workermatching.buckets.TupleBuckets;
import io.lettuce.core.RedisClient;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Same TARGET query, same Task, independent local and WebSocket delivery. */
@ActiveProfiles({"test", "integration-test"})
@SpringBootTest(classes = {ServerTestConfiguration.class, BuiltInAdapterRuntimeBoundaryTest.Resources.class},
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@Tag("runtime-boundary")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BuiltInAdapterRuntimeBoundaryTest {
    private static final int PORT = freePort();
    private static final int ADAPTER_PORT = freePort();
    private static final String ADAPTER = "remote-test";
    private static final String GROUP = "mixed-workers";
    private static final String STREAM_GROUP = "mixed-streams";
    private static final String EVENT = "extension.worker.echo";
    private static final String STREAM = "extension.worker.fragments";
    private static final String OWNER = "mixed";
    private static final String POOL = "capabilities";
    private static final String FUNCTION = "worker.capability";
    private static final ProjectDefinition PROJECT = ProjectDefinition.pooled(OWNER,
            List.of(ProjectDefinition.PoolBinding.forGroups(POOL, List.of(GROUP, STREAM_GROUP))), OWNER);
    private static final TaskCaller SERVICE = TaskCaller.forProjectService(PROJECT);
    private static final TaskCaller ADMIN = TaskCallers.caller("proof","admin");
    private static final URI BASE = URI.create("http://127.0.0.1:" + PORT);
    private static final RedisTestScope SCOPE = RedisTestScope.create("built_in");
    private final HttpClient http = HttpClient.newHttpClient();
    private static final CountDownLatch rpcStarted = new CountDownLatch(4);
    private static final CountDownLatch finiteStarted = new CountDownLatch(3);
    private static final CountDownLatch cancelReady = new CountDownLatch(1);
    private static final CountDownLatch cancelled = new CountDownLatch(1);
    private static final CountDownLatch allowExit = new CountDownLatch(1);
    private static final CountDownLatch streamsStarted = new CountDownLatch(2);
    private static final CountDownLatch finishStreams = new CountDownLatch(1);

    @Autowired com.xa.mass.server.worker.resource.WorkerPropertyQuery query;
    @Autowired com.xa.mass.server.worker.resource.WorkerResourceCommandService commands;
    @Autowired com.xa.mass.workermatching.WorkerMatchingCatalog matching;
    @Autowired WorkerScoreCore scores;
    @Autowired WorkerProperties properties;
    @Autowired KernelPacerAssembly pacer;
    @Autowired ServerConfiguredRuntimeLifecycleHost adapters;
    @Autowired TaskRpcResultProbe resultProbe;
    @Autowired TaskRpcPreparationService preparation;
    @Autowired TaskRpcCallService calls;
    @Autowired TaskRpcStreamService streams;
    @Autowired TaskDataService results;
    @Autowired TaskCreationService creation;
    @Autowired TaskLifecycleService lifecycle;

    @TestConfiguration(proxyBeanMethods = false)
    @org.springframework.context.annotation.Import(TaskRpcStreamConfiguration.class)
    static class Resources {
        @Bean ProjectDefinition mixed() { return PROJECT; }
        @Bean ProjectDefinition raw() {
            return ProjectDefinition.pooled("finite", List.of(ProjectDefinition.PoolBinding.forGroups(POOL, List.of(GROUP))), null);
        }
        @Bean TargetPoolDefinition capabilities() {
            return new TargetPoolDefinition(POOL, FUNCTION, List.of(new TupleBuckets.Dimension(
                    "capability", TupleBuckets.Source.WORKER, "capability", true, true)), null, "test.until");
        }
        @Bean TaskRpcStreamService.Definition definition() {
            return new TaskRpcStreamService.Definition(STREAM, STREAM_GROUP, true, 8, Duration.ofSeconds(8), null);
        }
        @Bean BuiltInWorkers echoWorkers() {
            return BuiltInWorkers.of("echo", GROUP, 3, i -> switch (i) {
                case 1 -> capabilitiesOf("A");
                case 2 -> capabilitiesOf("A", "B");
                default -> capabilitiesOf("B");
            }, echo("local"));
        }
        @Bean BuiltInWorkers streamWorkers() {
            return BuiltInWorkers.streaming("fragments", STREAM_GROUP, 1, i -> capabilitiesOf("A", "B"), fragments("local"));
        }
    }

    private static Map<String, String> capabilitiesOf(String... values) {
        return Map.of("capability", Jsons.toJson(List.of(values)));
    }

    private static WorkerEventDefinition<?> echo(String side) {
        return WorkerEventDefinition.extension("echo", WorkerEventParameterResolvers.jsonMap(), input -> {
            if (input.containsKey("hold")) {
                var started = "A".equals(input.get("hold")) ? rpcStarted : finiteStarted;
                started.countDown();
                if (!started.await(7, TimeUnit.SECONDS)) throw new IllegalStateException("No overlap");
            }
            return side;
        });
    }

    private static WorkerStreamDefinition<?> fragments(String side) {
        return WorkerStreamDefinition.extension("fragments", WorkerEventParameterResolvers.jsonMap(), (input, output) -> {
            String text = (String) input.get("privateText");
            if (text.equals("empty")) return;
            output.emit(side);
            if (text.equals("cancel")) {
                output.onCancel(cancelled::countDown);
                cancelReady.countDown();
                if (!allowExit.await(8, TimeUnit.SECONDS)) throw new IllegalStateException("Cancel not received");
            } else {
                streamsStarted.countDown();
                if (!finishStreams.await(8, TimeUnit.SECONDS)) throw new IllegalStateException("Consumer blocked");
            }
            output.emit(text);
        });
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("server.port", () -> PORT);
        for (String group : List.of(GROUP, STREAM_GROUP)) {
            registry.add("xa.mass.worker-matching.groups[" + group + "].pools[0]", () -> POOL);
            registry.add("xa.mass.worker-matching.groups[" + group + "].functions[0]", () -> FUNCTION);
        }
        registry.add("xa.mass.worker-assembly.group-config-json", () -> Jsons.toJson(Map.of(
                GROUP, Map.of("eventCodes", List.of(EVENT)), STREAM_GROUP, Map.of("eventCodes", List.of(STREAM)))));
        registry.add("xa.mass.redis.url", () -> REDIS_URL);
        registry.add("xa.mass.redis.scope", SCOPE::scope);
        // DEFAULT consumes network evidence and rechecks only RECOVERY; no HOT probe can mask this path.
        registry.add("xa.mass.kernel-pacer.preset", () -> "DEFAULT");
        registry.add("xa.mass.worker-delivery.adapter.remote-base-url", BASE::toString);
        registry.add("xa.mass.worker-endpoints.defaults.WEBSOCKET", () -> ADAPTER);
        String endpoint = "xa.mass.worker-endpoints.endpoints." + ADAPTER;
        registry.add(endpoint + ".transport-type", () -> "WEBSOCKET");
        registry.add(endpoint + ".public-uri", () -> "ws://127.0.0.1:" + ADAPTER_PORT
                + "/api/v1/worker-delivery/websocket");
        String prefix = "xa.mass.worker-delivery.adapter.instances." + ADAPTER;
        Map.ofEntries(Map.entry("type", "WEBSOCKET"), Map.entry("listen-host", "127.0.0.1"),
                Map.entry("listen-port", Integer.toString(ADAPTER_PORT)),
                Map.entry("command-backoff-min", "20ms"), Map.entry("command-backoff-step", "0ms"),
                Map.entry("command-backoff-max", "20ms"), Map.entry("command-consume-limit", "100"),
                Map.entry("command-retry-capacity", "1000"), Map.entry("report-backoff", "20ms"),
                Map.entry("report-queue-capacity", "1000"), Map.entry("send-time-limit", "5s"),
                Map.entry("reconnect-verification-retention", "10m"),
                Map.entry("maximum-disconnected-workers", "100000"),
                Map.entry("maximum-encoded-properties-bytes", "67108864"),
                Map.entry("shutdown-timeout", "5s"))
                .forEach((name, value) -> registry.add(prefix + "." + name, () -> value));
    }

    private String prepare(String group) {
        return preparation.prepareServiceChannel(SERVICE, OWNER, "project-rpc-" + group,
                new TaskRpcPrepareRequest(OWNER, group, null, Map.of(),
                        List.of(new RefillTarget(POOL, new EligibilityQuery(Map.of()), 8)))).taskId();
    }

    private static TaskItemRequest item(String event, String capability, Map<String, Object> input) {
        return new TaskItemRequest(UUID.randomUUID().toString(), event, input, null, 10_000L,
                new WorkerQuery(FUNCTION, Map.of("capability", List.of(capability))));
    }

    private void ready(String group, int count) throws Exception {
        await("all routes ready", () -> {
            var snapshot = post("/api/v1/runtime-view/worker-groups/" + group + "/workers:preview", 100);
            var rows = (List<?>) snapshot.get("workers");
            if (rows.size() != count) return false;
            var ids = rows.stream().map(r -> (String) ((Map<?, ?>)r).get("workerId")).toList();
            var facts = properties.loadWorkerFacts(group, ids);
            var states = scores.observeSchedulingStates(group, ids).statesByWorkerId();
            return ids.stream().allMatch(id -> facts.get(id) != null &&
                    states.get(id) == WorkerScoreCore.SchedulingState.HOT_SCORE_OVERDUE);
        });
    }

    @Test void oneRpcChannelUsesAllFourEligibleLocalAndRemoteSlotsAndFiniteTasksComplete() throws Exception {
        try (var one = JavaWorker.create(BASE, GROUP, "remote-a", WorkerTransportType.WEBSOCKET,
                     () -> capabilitiesOf("A"), List.of(echo("remote")));
             var both = JavaWorker.create(BASE, GROUP, "remote-ab", WorkerTransportType.WEBSOCKET,
                     () -> capabilitiesOf("A", "B"), List.of(echo("remote")))) {
            one.start();
            both.start();
            ready(GROUP, 5);
            String task = prepare(GROUP);
            var items = java.util.stream.IntStream.range(0, 4)
                    .mapToObj(i -> item(EVENT, "A", Map.of("hold", "A"))).toList();
            var call = calls.call(SERVICE, OWNER, task, new TaskRpcCallRequest(items, 12_000L));
            await("shared RPC", call::hasResult);
            assertThat(call.getResult()).isInstanceOf(Map.class);
            var values = ((Map<?, ?>)call.getResult()).values().stream().map(TaskItemResultResponse.class::cast).toList();
            assertThat(values).extracting(TaskItemResultResponse::opaqueResultPayload)
                    .containsExactlyInAnyOrder("local", "local", "remote", "remote");
            assertThat(rpcStarted.getCount()).isZero();

            String finite = creation.create(ADMIN, new TaskCreateRequest(UUID.randomUUID().toString(), "finite",
                    GROUP, null, 0, List.of(new RefillTarget(POOL, new EligibilityQuery(Map.of()), 5)), null, Map.of())).taskId();
            var entries = java.util.stream.IntStream.range(0, 3)
                    .mapToObj(i -> item(EVENT, "B", Map.of("hold", "B"))).toList();
            var ids = entries.stream().map(TaskItemRequest::messageId).toList();
            results.appendFiniteTaskItems(ADMIN, finite, entries);
            lifecycle.approve(ADMIN, finite, entries.size(), null);
            await("finite Results", () -> {
                var rows = results.loadTaskItemResults(ADMIN, finite, ids);
                if (rows.values().stream().anyMatch(row -> row.status() == TaskItemResultStatus.NOT_OBSERVED)) return false;
                assertThat(rows.values()).extracting(TaskItemResultResponse::opaqueResultPayload)
                        .containsExactlyInAnyOrder("local", "local", "remote");
                return true;
            });
        }
    }

    private TaskRpcStreamService.Execution submit(String task, String capability, String text, AtomicInteger releases) {
        return streams.submit(SERVICE, OWNER, ADMIN, UUID.randomUUID(), task, item(STREAM, capability, Map.of()),
                () -> new TaskRpcStreamService.PrivateInput(Map.of("privateText", text), releases::incrementAndGet), id -> {});
    }

    @Test void privateStreamingOverBothAdaptersAndCancellationKeepsTheHandlerExclusive() throws Exception {
        String task = prepare(STREAM_GROUP);
        var releases = new AtomicInteger();
        try (var remote = JavaWorker.createStreaming(BASE, STREAM_GROUP, "stream-remote", () ->
                Map.of("capability", "[\"A\",\"C\"]", "host", "east", "instance", "first", "replica", "1"),
                fragments("remote"), WorkerConnectionOptions.defaults())) {
            remote.start();
            ready(STREAM_GROUP, 2);
            try (var pair = Executors.newVirtualThreadPerTaskExecutor()) {
                var first = new CountDownLatch(2);
                var responses = new ArrayList<Future<String>>();
                for (int i = 0; i < 2; i++) {
                    String text = "私有\n" + UUID.randomUUID();
                    responses.add(pair.submit(() -> {
                        try (var execution = submit(task, "A", text, releases)) {
                            var frames = new ArrayList<String>();
                            var receipt = execution.consume((seq, data) -> {
                                assertThat(seq).isEqualTo(frames.size() + 1);
                                frames.add(data);
                                if (seq == 1) {
                                    var stored = results.loadTaskItems(SERVICE, task, List.of(execution.messageId()));
                                    assertThat(stored.get(execution.messageId()).payload()).containsOnlyKeys("streamId");
                                    first.countDown();
                                }
                            });
                            String side = receipt.workerId().equals(remote.snapshot().workerId()) ? "remote" : "local";
                            assertThat(frames).containsExactly(side, text);
                            assertThat(receipt.lastSeq()).isEqualTo(2);
                            return side;
                        }
                    }));
                }
                try {
                    assertThat(streamsStarted.await(8, TimeUnit.SECONDS)).isTrue();
                    var current = query.observe(STREAM_GROUP, null, Map.of("host", "east", "instance", "first"),
                            "replica", "test.until");
                    assertThat(current.complete()).isTrue();
                    assertThat(current.deadlines()).containsOnlyKeys(remote.snapshot().workerId());
                    var blocked = commands.patchSelection(STREAM_GROUP, List.copyOf(current.deadlines().keySet()),
                            "test.until", System.currentTimeMillis() + 600_000L);
                    assertThat(blocked.applied()).isOne();
                    assertThat(blocked.unconfirmed()).isZero();
                    assertThat(first.await(5, TimeUnit.SECONDS)).isTrue();
                } finally { finishStreams.countDown(); }
                assertThat(List.of(responses.get(0).get(), responses.get(1).get())).containsExactlyInAnyOrder("local", "remote");
            }
            // Still connected and still advertising A. Fresh A work must land on the local peer.
            String remoteId = remote.snapshot().workerId();
            try (var local = submit(task, "A", "empty", releases)) {
                assertThat(local.consume((seq, data) -> {}).workerId()).isNotEqualTo(remoteId);
            }
            var held = query.observe(STREAM_GROUP, null, Map.of("host", "east", "instance", "first"),
                    "replica", "test.until");
            assertThat(held.deadlines().get(remoteId)).isGreaterThan(System.currentTimeMillis());
            // C has only the remote supplier. Pending demand must see a nonempty long cooldown
            // rejection, then a deferred offer. Neither phase disconnects or re-registers the Worker.
            try (var waiting = submit(task, "C", "empty", releases)) {
                await("long cooldown skipped", () -> matching.observePool(STREAM_GROUP, POOL, null, 8, 8)
                        .qualification().skippedLongCooldown() > 0);
                assertThat(waiting.boundWorker()).isNull();
                long deadline = System.currentTimeMillis() + 1200;
                assertThat(commands.patchSelection(STREAM_GROUP, List.of(remoteId), "test.until", deadline)
                        .unconfirmed()).isZero();
                await("short cooldown deferred", () -> matching.observePool(STREAM_GROUP, POOL, null, 8, 8)
                        .qualification().admittedDeferred() > 0);
                assertThat(waiting.boundWorker()).isNull();
                assertThat(waiting.consume((seq, data) -> {}).workerId()).isEqualTo(remoteId);
                assertThat(System.currentTimeMillis()).isGreaterThanOrEqualTo(deadline);
            }
            assertThat(commands.patchSelection(STREAM_GROUP, List.of(remoteId), "test.until", null).applied()).isOne();
            try (var running = submit(task, "B", "cancel", releases)) {
                try {
                    assertThat(cancelReady.await(8, TimeUnit.SECONDS)).isTrue();
                    running.cancel();
                    assertThat(cancelled.await(3, TimeUnit.SECONDS)).isTrue();
                    assertThat(scores.observeSchedulingStates(STREAM_GROUP, List.of(running.boundWorker())).statesByWorkerId()
                            .get(running.boundWorker())).isEqualTo(WorkerScoreCore.SchedulingState.HELD_HOT);
                } finally { allowExit.countDown(); }
            }
            try (var next = submit(task, "B", "empty", releases)) {
                var receipt = next.consume((seq, data) -> { throw new AssertionError("unexpected data"); });
                assertThat(receipt.lastSeq()).isZero();
                assertThat(receipt.bytes()).isZero();
            }
            assertThat(releases.get()).isEqualTo(6);
            System.out.println("mixed private streams=2 partial delivery, cancellation, zero fragments and reuse verified");
            assertThat(streams.snapshot()).containsEntry("queuedBytes", 0L).containsEntry("reservedSlots", 0L);
        }
    }

    @Test void internalAddressRejectsMachineAccessAndDirectCallsAndDoesNotPretendToBeOnline() throws Exception {
        String address = "/api/v1/worker-delivery/endpoint-managers/system-builtin/";
        var row = ((List<?>) post("/api/v1/runtime-view/worker-groups/" + GROUP + "/workers:preview", 100).get("workers"))
                .stream().map(Map.class::cast).filter(r -> "system-builtin".equals(r.get("endpointManagerId")))
                .findFirst().orElseThrow();
        String worker = (String) row.get("workerId");
        rejected(address + "commands:consume", 1, 13001);
        rejected(address + "results:append", List.of(Map.of(
                "src", "WORKER", "sourceId", worker, "dst", "TASK", "forward", "ctx",
                "messageType", "platform.worker.command.succeeded", "payload", "{}", "diagnosticCode", "")), 13001);
        rejected(address + "direct-calls", Map.of("workerGroupId", GROUP, "workerPayloads", Map.of(worker, "{}"),
                "messageType", EVENT, "waitTimeoutMillis", 500), 17002);
        assertThat(post("/api/v1/runtime-view/endpoint-managers/system-builtin/workers:network-observe", List.of(worker)))
                .containsEntry("statesByWorkerId", Map.of(worker, "unknown"));
        String prepare = "/api/v1/worker-groups/" + GROUP + "/workers:prepare";
        var forged = Map.of("transportType", "BUILT_IN", "workerProperties", Map.of("clientWorkerKey", worker));
        assertThat(request(prepare, forged).statusCode()).isEqualTo(403); // Admin cannot provide a Worker.
        assertThat(request(prepare, forged, false).statusCode()).isEqualTo(400); // Trusted machine route.
    }

    private void rejected(String path, Object body, int code) throws Exception {
        var response = request(path, body);
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(Jsons.parseObject(response.body())).containsEntry("code", (long) code);
    }

    private HttpResponse<String> request(String path, Object body) throws Exception {
        return request(path, body, true);
    }

    private HttpResponse<String> request(String path, Object body, boolean authenticated) throws Exception {
        var builder = HttpRequest.newBuilder(BASE.resolve(path)).timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json").POST(body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(Jsons.toJson(body)));
        if (authenticated) builder.header("Authorization", "Bearer " + com.xa.mass.server.testing.TaskCallers.devKey("proof"));
        var request = builder.build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private Map<String, Object> post(String path, Object body) throws Exception {
        var response = request(path, body);
        assertThat(response.statusCode()).as("POST %s", path).isEqualTo(200);
        return response.body().isBlank() ? Map.of() : Jsons.parseObject(response.body());
    }

    private void await(String stage, Check check) throws Exception {
        await(stage, Duration.ofSeconds(15), check);
    }

    private void await(String stage, Duration timeout, Check check) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (check.done()) return;
            Thread.sleep(20);
        }
        throw new AssertionError(stage);
    }

    @FunctionalInterface private interface Check { boolean done() throws Exception; }

    @AfterAll
    void cleanup() {
        try {
            adapters.stop();
        } finally {
            try {
                resultProbe.stop();
                pacer.stop();
            } finally {
                http.close();
                RedisClient client = RedisClient.create(REDIS_URL);
                try (var connection = client.connect()) {
                    SCOPE.cleanup(connection.sync());
                } finally {
                    client.shutdown();
                }
            }
        }
    }

    private static int freePort() {
        try (var socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (java.io.IOException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
