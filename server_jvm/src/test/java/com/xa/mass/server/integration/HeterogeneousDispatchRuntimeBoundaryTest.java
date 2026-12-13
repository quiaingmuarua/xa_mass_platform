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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Production Pacer, ordinary unary Workers, one lazy service channel and two exact targets. */
@ActiveProfiles({"test", "integration-test"})
@SpringBootTest(classes = {ServerTestConfiguration.class, HeterogeneousDispatchRuntimeBoundaryTest.Resources.class},
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@Tag("runtime-boundary")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HeterogeneousDispatchRuntimeBoundaryTest {
    private static final int PORT = freePort();
    private static final int ADAPTER_PORT = freePort();
    private static final String ADAPTER = "idle-dispatch";
    private static final String GROUP = "idle-workers";
    private static final String EVENT = "extension.worker.idle-test";
    private static final String OWNER = "idle-dispatch";
    private static final String POOL = "capabilities";
    private static final String FUNCTION = "worker.capability";
    private static final ProjectDefinition PROJECT = ProjectDefinition.pooled(OWNER,
            List.of(ProjectDefinition.PoolBinding.forGroups(POOL, List.of(GROUP))), OWNER);
    private static final TaskCaller SERVICE = TaskCaller.forProjectService(PROJECT);
    private static final URI BASE = URI.create("http://127.0.0.1:" + PORT);
    private static final RedisTestScope SCOPE = RedisTestScope.create("idle_dispatch");
    private final HttpClient http = HttpClient.newHttpClient();
    private final Map<String, Integer> calls = new ConcurrentHashMap<>();

    @Autowired WorkerScoreCore scores;
    @Autowired WorkerProperties properties;
    @Autowired KernelPacerAssembly pacer;
    @Autowired ServerConfiguredRuntimeLifecycleHost adapters;
    @Autowired TaskRpcResultProbe resultProbe;
    @Autowired TaskRpcPreparationService preparation;
    @Autowired TaskCallSubmissionService submissions;
    @Autowired TaskDataService results;

    @TestConfiguration(proxyBeanMethods=false)
    static class Resources {
        @Bean ProjectDefinition idleProject() { return PROJECT; }
        @Bean TargetPoolDefinition capabilities() {
            return new TargetPoolDefinition(POOL, FUNCTION, List.of(new TupleBuckets.Dimension(
                    "capability", TupleBuckets.Source.WORKER, "capability", true)), null, null);
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("server.port", () -> PORT);
        registry.add("xa.mass.worker-matching.groups["+GROUP+"].pools[0]", () -> POOL);
        registry.add("xa.mass.worker-matching.groups["+GROUP+"].functions[0]", () -> FUNCTION);
        registry.add("xa.mass.worker-assembly.group-config-json", () -> Jsons.toJson(Map.of(GROUP, Map.of("eventCodes", List.of(EVENT)))));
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

    private JavaWorker start(String key, String capability) {
        var ref = new AtomicReference<JavaWorker>();
        var handler = WorkerEventDefinition.extension("idle-test", WorkerEventParameterResolvers.jsonMap(), input -> {
            String id = (String) input.get("id");
            calls.merge(id, 1, Integer::sum);
            return id + "/" + ref.get().snapshot().workerId();
        });
        var worker = JavaWorker.create(BASE, GROUP, key, WorkerTransportType.WEBSOCKET,
                () -> Map.of("capability", capability), List.of(handler));
        ref.set(worker);
        worker.start();
        return worker;
    }

    private static RefillTarget target(String capability, int count) {
        return new RefillTarget(POOL, new EligibilityQuery(Map.of("capability", List.of(capability))), count);
    }

    @Test
    void bothCapabilitiesProgressAfterIdle() throws Exception {
        post("/api/v1/worker-groups/" + GROUP + ":register", Map.of("eventCodes", List.of(EVENT)));
        try (var a1 = start("a1", "A"); var a2 = start("a2", "A"); var b = start("b", "B")) {
            var workers = List.of(a1, a2, b);
            await("prepared", () -> workers.stream().allMatch(w -> w.snapshot().workerId() != null));
            var ids = workers.stream().map(w -> w.snapshot().workerId()).toList();
            assertThat(ids).doesNotHaveDuplicates();
            var expected = Map.of(ids.get(0), "A", ids.get(1), "A", ids.get(2), "B");
            await("verified routes and capabilities", () -> {
                var facts = properties.loadWorkerFacts(GROUP, ids);
                var states = scores.observeSchedulingStates(GROUP, ids).statesByWorkerId();
                for (String id : ids) {
                    if (facts.get(id) == null || !expected.get(id).equals(facts.get(id).workerProperties().get("capability"))
                            || states.get(id) != WorkerScoreCore.SchedulingState.HOT_SCORE_OVERDUE
                            || !"connected".equals(connectionState(id))) return false;
                }
                return true;
            });
            Thread.sleep(65_000);
            String task = preparation.prepareServiceChannel(SERVICE, OWNER, "project-rpc-idle",
                    new TaskRpcPrepareRequest(OWNER, GROUP, null, Map.of(), List.of(target("A", 2), target("B", 1)))).taskId();
            // Keep the same three connections and channel through a second idle period.
            runSequence(task, expected, "B", "A", "B", "A");
            Thread.sleep(65_000);
            runSequence(task, expected, "A", "B", "A", "B");
            assertThat(workers.stream().map(w -> w.snapshot().workerId()).toList()).isEqualTo(ids);
            for (String id : ids) assertThat(connectionState(id)).isEqualTo("connected");
            assertThat(calls).hasSize(8).allSatisfy((id, count) -> assertThat(count).isEqualTo(1));
        }
    }

    private void runSequence(String task, Map<String, String> expected, String... order) throws Exception {
        for (String capability : order) execute(task, capability, expected);
    }

    private void execute(String task, String capability, Map<String, String> expected) throws Exception {
        String id = UUID.randomUUID().toString();
        var item = new TaskItemRequest(id, EVENT, Map.of("id", id), null, 5_000L,
                new WorkerQuery(FUNCTION, Map.of("capability", List.of(capability))));
        long before = System.nanoTime();
        submissions.submit(SERVICE, OWNER, task, List.of(item));
        await("result for " + capability, () -> {
            var result = results.takeTaskItemResults(SERVICE, OWNER, task, List.of(id)).get(id);
            if (result.status() == TaskItemResultStatus.NOT_OBSERVED) return false;
            System.out.printf("target=%s status=%s calls=%d elapsedMs=%d%n", capability, result.status(),
                    calls.getOrDefault(id, 0), (System.nanoTime() - before) / 1_000_000);
            assertThat(result.status()).as("capability=%s calls=%s", capability, calls.getOrDefault(id, 0))
                    .isEqualTo(TaskItemResultStatus.SUCCEEDED);
            assertThat(result.opaqueResultPayload()).startsWith(id + "/");
            assertThat(expected.get(result.opaqueResultPayload().substring(id.length() + 1))).isEqualTo(capability);
            assertThat(calls.get(id)).isEqualTo(1);
            return true;
        });
    }

    private String connectionState(String workerId) throws Exception {
        Map<?, ?> states = (Map<?, ?>) post("/api/v1/runtime-view/endpoint-managers/" + ADAPTER
                + "/workers:network-observe", List.of(workerId)).get("statesByWorkerId");
        return (String) states.get(workerId);
    }

    private Map<String, Object> post(String path, Object body) throws Exception {
        var builder = HttpRequest.newBuilder(BASE.resolve(path)).timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json").POST(body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(Jsons.toJson(body)));
        builder.header("Authorization", "Bearer " + com.xa.mass.server.testing.TaskCallers.devKey("proof"));
        var request = builder.build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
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
