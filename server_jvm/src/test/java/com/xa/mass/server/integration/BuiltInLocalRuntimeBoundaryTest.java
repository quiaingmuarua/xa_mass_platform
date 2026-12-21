package com.xa.mass.server.integration;

import static com.xa.mass.server.testsupport.ServerIntegrationProfile.REDIS_URL;
import static com.xa.mass.server.worker.endpoint.WorkerEndpointDirectory.BUILT_IN;
import static org.assertj.core.api.Assertions.assertThat;

import com.xa.mass.kernel.assignment.EligibilityQuery;
import com.xa.mass.kernel.assignment.RefillTarget;
import com.xa.mass.kernel.assignment.WorkerQuery;
import com.xa.mass.kernel.score.WorkerScoreCore;
import com.xa.mass.kernel.worker.WorkerResourceCatalog;
import com.xa.mass.server.api.v1.contract.task.TaskItemRequest;
import com.xa.mass.server.api.v1.contract.task.TaskRpcPrepareRequest;
import com.xa.mass.server.delivery.adapter.builtin.BuiltInWorkers;
import com.xa.mass.server.delivery.adapter.builtin.BuiltInWorkerHost;
import com.xa.mass.server.project.ProjectDefinition;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.task.call.TaskRpcPreparationService;
import com.xa.mass.server.task.call.TaskRpcStreamConfiguration;
import com.xa.mass.server.task.call.TaskRpcStreamService;
import com.xa.mass.server.testing.TaskCallers;
import com.xa.mass.server.testsupport.RedisTestScope;
import com.xa.mass.server.testsupport.ServerTestConfiguration;
import com.xa.mass.server.worker.scheduling.WorkerSchedulingService;
import com.xa.mass.worker.execution.WorkerEventParameterResolvers;
import com.xa.mass.worker.execution.WorkerStreamDefinition;
import com.xa.mass.workerdelivery.json.Jsons;
import com.xa.mass.workermatching.WorkerProperties;
import io.lettuce.core.RedisClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

@Tag("runtime-boundary")
class BuiltInLocalRuntimeBoundaryTest {
    private static final String GROUP = "local-workers";
    private static final String EVENT = "extension.worker.chunks";
    private static final String OWNER = "local";
    private static final ProjectDefinition PROJECT = ProjectDefinition.pooled(OWNER,
            List.of(ProjectDefinition.PoolBinding.forGroups("any", List.of(GROUP))), OWNER);

    @TestConfiguration(proxyBeanMethods = false)
    @Import(TaskRpcStreamConfiguration.class)
    static class Application {
        @Bean ProjectDefinition project() { return PROJECT; }

        @Bean TaskRpcStreamService.Definition stream() {
            return new TaskRpcStreamService.Definition(EVENT, GROUP, false, 8, Duration.ofSeconds(8), null);
        }

        @Bean @org.springframework.context.annotation.Profile("!managed") BuiltInWorkers localWorkers() {
            return BuiltInWorkers.streaming("text", GROUP, 200, n -> Map.of("ordinal", Integer.toString(n)),
                    WorkerStreamDefinition.extension("chunks", WorkerEventParameterResolvers.jsonMap(),
                            (input, execution) -> execution.emit((String) input.get("text"))));
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Managed implements BuiltInWorkerHost {
        private Routes routes;
        @Override public void started(Routes adapter) { routes = adapter; }
        @Override public boolean supports(String group, String event) { return GROUP.equals(group) && EVENT.equals(event); }
    }

    @Test void zeroCapacityCanInstallWithdrawAndReinstallPausedIdentitiesWithoutNetwork() throws Exception {
        var scope = RedisTestScope.create("local_managed");
        try {
            var first = run(scope, null, true);
            assertThat(run(scope, first.get("1"), true)).isEqualTo(first);
        } finally {
            var client = RedisClient.create(REDIS_URL);
            try (var connection = client.connect()) { scope.cleanup(connection.sync()); }
            finally { client.shutdown(); }
        }
    }

    @Test void localStreamingRestoresAllOrdinalsAndKeepsPausedWorkersPaused() throws Exception {
        var scope = RedisTestScope.create("local_stream");
        try {
            var first = run(scope, null, false);
            assertThat(run(scope, first.get("1"), false)).isEqualTo(first);
        } finally {
            var client = RedisClient.create(REDIS_URL);
            try (var connection = client.connect()) {
                scope.cleanup(connection.sync());
            } finally {
                client.shutdown();
            }
        }
    }

    private Map<String,String> run(RedisTestScope scope, String paused, boolean managed) throws Exception {
        var app = new SpringApplicationBuilder(ServerTestConfiguration.class, Application.class).profiles("test");
        if (managed) app.sources(Managed.class).profiles("managed");
        try (var ctx = app.run(
                "--server.port=0", "--xa.mass.redis.url=" + REDIS_URL, "--xa.mass.redis.scope=" + scope.scope(),
                "--xa.mass.kernel-pacer.enabled=true", "--xa.mass.worker-matching.groups[" + GROUP + "].pools[0]=any",
                "--xa.mass.worker-matching.groups[" + GROUP + "].functions[0]=worker.any",
                "--xa.mass.worker-assembly.group-config-json=" + Jsons.toJson(Map.of(GROUP, Map.of("eventCodes", List.of(EVENT)))))) {
            if (managed) {
                var routes = ctx.getBean(Managed.class).routes;
                assertThat(routes.observe("text")).isEqualTo(BuiltInWorkerHost.Observation.ABSENT);
                if (paused == null) assertThat(ctx.getBean(WorkerResourceCatalog.class)
                        .sampleWorkerDescriptors(GROUP, 201)).isEmpty();
                var declaration = new Application().localWorkers();
                routes.install(declaration, () -> {});
                assertThat(routes.observe("text").accepting()).isEqualTo(200);
                assertThat(routes.withdraw("text", true)).isTrue();
                routes.install(declaration, () -> {});
            }
            var workers = ctx.getBean(WorkerResourceCatalog.class).sampleWorkerDescriptors(GROUP, 201);
            assertThat(workers).hasSize(200);
            assertThat(workers.values()).allSatisfy(w -> assertThat(w.endpointManagerId()).isEqualTo(BUILT_IN));
            var properties = ctx.getBean(WorkerProperties.class);
            var ids = new ArrayList<>(workers.keySet());
            var ordinals = new HashMap<String,String>();
            for (int offset = 0; offset < ids.size(); offset += 100) {
                properties.loadWorkerFacts(GROUP, ids.subList(offset, offset + 100)).forEach((id, facts) ->
                        ordinals.put((String) facts.workerProperties().get("ordinal"), id));
            }
            assertThat(ordinals).hasSize(200).containsKeys("1", "200");
            // The installation is authoritative even when the UI samples only 100 Workers.
            var query = ctx.getBean(com.xa.mass.server.worker.resource.WorkerPropertyQuery.class);
            var commands = ctx.getBean(com.xa.mass.server.worker.resource.WorkerResourceCommandService.class);
            var selection = query.observe(GROUP, "text", Map.of(), "ordinal", "test.until");
            assertThat(selection.complete()).isTrue();
            assertThat(selection.deadlines()).hasSize(200);
            assertThat(selection.deadlines().values()).allMatch(t -> paused == null ? t == 0 : t > 0);
            Long until = paused == null ? System.currentTimeMillis() + 600_000L : null;
            for (int offset = 0; offset < ids.size(); offset += 100) {
                var report = commands.patchSelection(GROUP, ids.subList(offset, offset + 100), "test.until", until);
                assertThat(report.applied()).isEqualTo(100);
                assertThat(report.unconfirmed()).isZero();
            }
            var updated = query.observe(GROUP, "text", Map.of(), "ordinal", "test.until");
            assertThat(updated.deadlines().values()).containsOnly(until == null ? 0L : until);
            var service = TaskCaller.forProjectService(PROJECT);
            var task = ctx.getBean(TaskRpcPreparationService.class).prepareServiceChannel(service, OWNER, "project-rpc-local",
                    new TaskRpcPrepareRequest(OWNER, GROUP, null, Map.of(),
                            List.of(new RefillTarget("any", new EligibilityQuery(Map.of()), 8)))).taskId();
            var streams = ctx.getBean(TaskRpcStreamService.class);
            var item = new TaskItemRequest(UUID.randomUUID().toString(), EVENT, Map.of("text","一段"), null,
                    10000L, new WorkerQuery("worker.any", Map.of()));
            try (var execution = streams.submit(service, OWNER, TaskCallers.caller("proof","admin"), UUID.randomUUID(),
                    task, item, null, id -> {})) {
                var text = new StringBuilder();
                var result = execution.consume((n,value) -> text.append(value));
                assertThat(text.toString()).isEqualTo("一段");
                assertThat(result.bytes()).isEqualTo(6);
                assertThat(result.workerId()).isIn(ids);
                if (paused != null) assertThat(result.workerId()).isNotEqualTo(paused);
            }
            if (paused == null) ctx.getBean(WorkerSchedulingService.class).pause(GROUP, ordinals.get("1"));
            else assertThat(ctx.getBean(WorkerScoreCore.class).observeSchedulingStates(GROUP, List.of(paused))
                    .statesByWorkerId().get(paused)).isEqualTo(WorkerScoreCore.SchedulingState.PAUSED);
            return ordinals;
        }
    }
}
