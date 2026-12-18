package com.xa.mass.server.integration;

import static com.xa.mass.kernel.score.WorkerScoreCore.SchedulingState.*;
import static com.xa.mass.server.testsupport.ServerIntegrationProfile.REDIS_URL;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.ADAPTER_WORKER_CONNECTION_CHANGED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.xa.mass.kernel.assignment.EligibilityQuery;
import com.xa.mass.kernel.assignment.RefillTarget;
import com.xa.mass.kernel.assignment.WorkerQuery;
import com.xa.mass.kernel.score.WorkerScoreCore;
import com.xa.mass.kernel.serviceability.WorkerServiceabilityRuntime;
import com.xa.mass.kernel.worker.WorkerResourceCatalog;
import com.xa.mass.server.api.v1.contract.task.TaskItemRequest;
import com.xa.mass.server.api.v1.contract.task.TaskItemResultResponse;
import com.xa.mass.server.api.v1.contract.task.TaskRpcCallRequest;
import com.xa.mass.server.api.v1.contract.task.TaskRpcPrepareRequest;
import com.xa.mass.server.assembly.pacer.KernelPacerAssembly;
import com.xa.mass.server.assembly.runtime.ServerConfiguredRuntimeLifecycleHost;
import com.xa.mass.server.delivery.adapter.builtin.BuiltInWorkers;
import com.xa.mass.server.project.ProjectDefinition;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.task.call.TaskRpcCallService;
import com.xa.mass.server.task.call.TaskRpcPreparationService;
import com.xa.mass.server.testsupport.RedisTestScope;
import com.xa.mass.server.testsupport.ServerTestConfiguration;
import com.xa.mass.worker.execution.WorkerEventDefinition;
import com.xa.mass.worker.execution.WorkerEventParameterResolvers;
import com.xa.mass.workerdelivery.json.Jsons;
import com.xa.mass.workermatching.TargetPoolDefinition;
import com.xa.mass.workermatching.WorkerProperties;
import com.xa.mass.workermatching.buckets.TupleBuckets;
import io.lettuce.core.RedisClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;

@Tag("runtime-boundary")
class BuiltInOfflineDeliveryRuntimeBoundaryTest {
    private static final String GROUP = "local-workers";
    private static final String EVENT = "extension.worker.local";
    private static final String POOL = "local-slot";
    private static final String FUNCTION = "worker.local.slot";
    private static final ProjectDefinition PROJECT = ProjectDefinition.pooled("local",
            List.of(ProjectDefinition.PoolBinding.forGroups(POOL, List.of(GROUP))), "local");

    @TestConfiguration(proxyBeanMethods = false)
    static class Supply {
        @Bean ProjectDefinition project() { return PROJECT; }
        @Bean TargetPoolDefinition pool() {
            return new TargetPoolDefinition(POOL, FUNCTION, List.of(new TupleBuckets.Dimension(
                    "slot", TupleBuckets.Source.WORKER, "slot", true, false)), null, null);
        }
        @Bean AtomicInteger calls() { return new AtomicInteger(); }
        @Bean BuiltInWorkers workers(@Value("${slots}") int count, AtomicInteger calls) {
            return BuiltInWorkers.of("echo", GROUP, count, i -> Map.of("slot", Integer.toString(i)),
                    WorkerEventDefinition.extension("local", WorkerEventParameterResolvers.jsonMap(), input -> {
                        calls.incrementAndGet();
                        return "handled";
                    }));
        }
    }

    private ConfigurableApplicationContext start(RedisTestScope scope, int slots) {
        return new SpringApplicationBuilder(ServerTestConfiguration.class, Supply.class).profiles("test").run(
                "--server.port=0", "--slots=" + slots, "--xa.mass.redis.url=" + REDIS_URL,
                "--xa.mass.redis.scope=" + scope.scope(), "--xa.mass.kernel-pacer.enabled=true",
                "--xa.mass.kernel-pacer.preset=DEFAULT", "--xa.mass.worker-matching.groups[" + GROUP + "].pools[0]=" + POOL,
                "--xa.mass.worker-matching.groups[" + GROUP + "].functions[0]=" + FUNCTION,
                "--xa.mass.worker-assembly.group-config-json=" + Jsons.toJson(Map.of(GROUP, Map.of("eventCodes", List.of(EVENT)))));
    }

    private static TaskItemRequest item(String messageId, String slot) {
        return new TaskItemRequest(messageId, EVENT, Map.of(), null, 3000L,
                new WorkerQuery(FUNCTION, Map.of("slot", List.of(slot))));
    }

    private static String prepare(ConfigurableApplicationContext runtime, TaskCaller service) {
        return runtime.getBean(TaskRpcPreparationService.class).prepareServiceChannel(service, "local",
                "project-rpc-local", new TaskRpcPrepareRequest("local", GROUP, null, Map.of(),
                        List.of(new RefillTarget(POOL, new EligibilityQuery(Map.of()), 4)))).taskId();
    }

    @Test void lostDisconnectAfterShrinkCannotKeepClaimingMissingSlot() throws Exception {
        var scope = RedisTestScope.create("builtin_offline");
        try {
            String old;
            try (var first = start(scope, 2)) {
                var ids = List.copyOf(first.getBean(WorkerResourceCatalog.class).sampleWorkerDescriptors(GROUP, 2).keySet());
                assertThat(ids).hasSize(2);
                var scores = first.getBean(WorkerScoreCore.class);
                await().until(() -> scores.observeSchedulingStates(GROUP, ids).statesByWorkerId().values()
                        .stream().allMatch(state -> state == HOT_SCORE_OVERDUE));
                old = first.getBean(WorkerProperties.class).loadWorkerFacts(GROUP, ids).entrySet().stream()
                        .filter(e -> "2".equals(e.getValue().workerProperties().get("slot"))).findFirst().orElseThrow().getKey();
                // Lose actual shutdown evidence after Redis admission, before the policy can consume it.
                first.getBean(KernelPacerAssembly.class).stop();
                first.getBean(ServerConfiguredRuntimeLifecycleHost.class).stop();
                var lost = first.getBean(WorkerServiceabilityRuntime.class).consumeNetworkEvidenceResults(100);
                assertThat(lost).anyMatch(r -> r.messageType().equals(ADAPTER_WORKER_CONNECTION_CHANGED)
                        && old.equals(Jsons.parseObject(r.payload()).get("workerId"))
                        && "DISCONNECTED".equals(Jsons.parseObject(r.payload()).get("state")));
            }
            var service = TaskCaller.forProjectService(PROJECT);
            var ids = List.of(old);
            try (var next = start(scope, 1)) {
                var scores = next.getBean(WorkerScoreCore.class);
                var task = prepare(next, service);
                var rpc = next.getBean(TaskRpcCallService.class);
                var calls = next.getBean(AtomicInteger.class);
                assertThat(scores.observeSchedulingStates(GROUP, ids).statesByWorkerId().get(old)).isEqualTo(HOT_SCORE_OVERDUE);
                var first = rpc.call(service, "local", task,
                        new TaskRpcCallRequest(List.of(item("missing", "2")), 9000L));
                await().until(() -> scores.observeSchedulingStates(GROUP, ids).statesByWorkerId().get(old) == HELD_HOT);
                await().atMost(Duration.ofSeconds(15)).until(() ->
                        scores.observeSchedulingStates(GROUP, ids).statesByWorkerId().get(old) == RECOVERY);
                await().until(first::hasResult);
                assertThat(first.getResult()).isEqualTo(Map.of("missing", TaskItemResultResponse.failed()));
                assertThat(calls).hasValue(0);

                var retry = rpc.call(service, "local", task, new TaskRpcCallRequest(
                        List.of(item("still-missing", "2"), item("available", "1")), 9000L));
                await().until(() -> {
                    assertThat(scores.observeSchedulingStates(GROUP, ids).statesByWorkerId().get(old)).isEqualTo(RECOVERY);
                    return retry.hasResult();
                });
                assertThat(retry.getResult()).isEqualTo(Map.of("still-missing", TaskItemResultResponse.failed(),
                        "available", TaskItemResultResponse.succeeded("handled")));
                assertThat(calls).hasValue(1);
            }
            try (var restored = start(scope, 2)) {
                var scores = restored.getBean(WorkerScoreCore.class);
                await().atMost(Duration.ofSeconds(25)).until(() ->
                        scores.observeSchedulingStates(GROUP, ids).statesByWorkerId().get(old) == HOT_SCORE_OVERDUE);
                var call = restored.getBean(TaskRpcCallService.class).call(service, "local", prepare(restored, service),
                        new TaskRpcCallRequest(List.of(item("restored", "2")), 9000L));
                await().until(call::hasResult);
                assertThat(call.getResult()).isEqualTo(Map.of("restored", TaskItemResultResponse.succeeded("handled")));
                assertThat(restored.getBean(AtomicInteger.class)).hasValue(1);
            }
        } finally {
            var client = RedisClient.create(REDIS_URL);
            try (var connection = client.connect()) {
                scope.cleanup(connection.sync());
            } finally {
                client.shutdown();
            }
        }
    }
}
