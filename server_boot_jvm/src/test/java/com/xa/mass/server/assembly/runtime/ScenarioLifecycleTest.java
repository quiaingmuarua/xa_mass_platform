package com.xa.mass.server.assembly.runtime;

import com.xa.mass.server.delivery.adapter.WorkerRouteVerificationBatcher;
import com.xa.mass.server.task.TaskCreationService;
import com.xa.mass.server.task.TaskDataService;
import com.xa.mass.server.task.TaskLifecycleService;
import com.xa.mass.server.task.call.TaskCallSubmissionService;
import com.xa.mass.server.project.ProjectDirectory;
import com.xa.mass.scenario.messages.MessageTaskService;
import com.xa.mass.scenario.batchchecks.BatchCheckTaskService;
import com.xa.mass.workerdelivery.adapter.application.WorkerDeliveryAdapterManager;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ScenarioLifecycleTest {
    private static final com.xa.mass.server.task.access.TaskCaller CALLER = com.xa.mass.server.testing.TaskCallers.caller("proof", "admin");
    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 1, 2, 3, 4})
    void allScenariosStopBeforePlatformIncludingPartialStartupFailure(int failedRegistration) throws Exception {
        var registrations = mock(ProjectDirectory.class);
        var submissions = mock(TaskCallSubmissionService.class);
        var results = mock(TaskDataService.class);
        var creation = mock(TaskCreationService.class);
        var lifecycle = mock(TaskLifecycleService.class);
        var adapters = mock(WorkerDeliveryAdapterManager.class);
        var verifier = mock(WorkerRouteVerificationBatcher.class);
        var initializer = mock(ServerWorkerGroupInitializer.class);
        var requirements = mock(ProjectWorkerRequirementsValidator.class);
        var platform = new ServerConfiguredRuntimeLifecycleHost(initializer, requirements, adapters, verifier);
        if (failedRegistration == -1)
            doThrow(new IllegalStateException("dependency unavailable")).when(requirements).validate();
        var registrationCount = new AtomicInteger();
        List<String> events = new CopyOnWriteArrayList<>();
        List<SmartLifecycle> scenarios = new CopyOnWriteArrayList<>();
        var fixture = com.xa.mass.serverboot.BatchCheckConfigurationFixture.properties(10);
        var seed = java.nio.file.Path.of(java.net.URI.create((String)fixture.get("xa.test.batch")));
        try (var db = com.xa.mass.server.assembly.controlplane.PgFixture.open(seed);
             var context = new AnnotationConfigApplicationContext()) {
            var document = java.nio.file.Files.readString(seed);
            db.inTransaction(connection -> {
                com.xa.mass.scenario.batchchecks.BatchCheckScenarioConfiguration.initialize(connection, document);
                return null;
            });
            context.registerBean(com.xa.mass.server.assembly.controlplane.RuntimeDatabase.class, () -> db);
            context.getEnvironment().setActiveProfiles("preview");
            context.getEnvironment().getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource(
                    "window-fixture", java.util.Map.of(
                    "xa.mass.scenarios.messages.enabled", "true",
                    "xa.mass.scenarios.messages.applications[0].id", "demo",
                    "xa.mass.scenarios.messages.applications[0].label", "Demo",
                    "xa.mass.scenarios.messages.applications[0].worker-group-id", "demo-sim")));
            context.getEnvironment().getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource(
                    "batch-checks-storage",fixture));
            context.getBeanFactory().addBeanPostProcessor(new BeanPostProcessor() {
                @Override public Object postProcessAfterInitialization(Object bean, String name) {
                    if (bean instanceof MessageTaskService || bean instanceof BatchCheckTaskService)
                        scenarios.add((SmartLifecycle) bean);
                    return bean;
                }
            });
            context.registerBean(ProjectDirectory.class, () -> registrations);
            context.registerBean(com.xa.mass.server.project.ProjectTaskQueryService.class,
                    () -> mock(com.xa.mass.server.project.ProjectTaskQueryService.class));
            context.registerBean(TaskCallSubmissionService.class, () -> submissions);
            context.registerBean(TaskDataService.class, () -> results);
            context.registerBean(com.xa.mass.server.task.call.TaskRpcCallService.class,
                    () -> mock(com.xa.mass.server.task.call.TaskRpcCallService.class));
            context.registerBean(TaskCreationService.class, () -> creation);
            context.registerBean(TaskLifecycleService.class, () -> lifecycle);
            context.registerBean(com.xa.mass.server.task.credit.TaskCreditStartStore.class,
                    () -> mock(com.xa.mass.server.task.credit.TaskCreditStartStore.class));
            context.registerBean(com.xa.mass.server.user.UserDirectory.class, () -> mock(com.xa.mass.server.user.UserDirectory.class));
            context.registerBean(com.xa.mass.server.credits.PlatformWallet.class,
                    () -> mock(com.xa.mass.server.credits.PlatformWallet.class));
            context.registerBean(com.xa.mass.server.operation.OperationGuard.class);
            context.registerBean(com.xa.mass.server.task.result.TaskResultsExportService.class,
                    () -> mock(com.xa.mass.server.task.result.TaskResultsExportService.class));
            context.registerBean(com.xa.mass.server.task.history.TaskHistoryService.class,
                    () -> mock(com.xa.mass.server.task.history.TaskHistoryService.class));
            context.registerBean(ServerConfiguredRuntimeLifecycleHost.class, () -> platform,
                    definition -> definition.setDestroyMethodName("stop"));
            context.getEnvironment().getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource(
                    "batch-checks-enabled", java.util.Map.of("xa.mass.scenarios.batch-checks.enabled", true)));
            context.register(com.xa.mass.serverboot.BatchChecksConfiguration.class,
                    com.xa.mass.serverboot.MessagesConfiguration.class);
            doAnswer(call -> { events.add("platform-start"); return null; }).when(adapters).start();
            when(results.loadTaskItemResults(org.mockito.ArgumentMatchers.eq(CALLER), anyString(), anyList())).thenReturn(java.util.Map.of());
            java.util.function.BiConsumer<String, String> observe = (project, id) -> {
                assertThat(platform.isRunning()).isTrue();
                events.add("register");
                if (registrationCount.incrementAndGet() == failedRegistration)
                    throw new IllegalStateException("registration unavailable");
                if (project.equals("batch-checks")) assertThat(id).isIn("app-a-sim", "app-b-sim", "demo-sim");
                else assertThat(id).isEqualTo("demo-sim");
            };
            doAnswer(call -> { observe.accept(call.getArgument(0), call.getArgument(1)); return null; })
                    .when(registrations).requireWorkerGroup(anyString(), anyString());
            doAnswer(call -> {
                assertThat(scenarios).hasSize(2).allSatisfy(scenario -> assertThat(scenario.isRunning()).isFalse());
                events.add("platform-close");
                return null;
            }).when(adapters).close();
            if (failedRegistration == -1) {
                assertThatThrownBy(context::refresh).hasRootCauseMessage("dependency unavailable");
                assertThat(scenarios).hasSize(2).allSatisfy(scenario -> assertThat(scenario.isRunning()).isFalse());
            } else if (failedRegistration != 0) {
                assertThatThrownBy(context::refresh).hasRootCauseMessage("registration unavailable");
            } else {
                context.refresh();
                assertThat(scenarios).hasSize(2).allSatisfy(scenario -> {
                    assertThat(scenario.isRunning()).isTrue();
                    assertThat(scenario.getPhase()).isGreaterThan(platform.getPhase());
                });
                context.close();
                assertThat(scenarios).allSatisfy(scenario -> assertThat(scenario.isRunning()).isFalse());
            }
        }
        if (failedRegistration == -1) {
            assertThat(events).isEmpty();
            assertThat(registrationCount).hasValue(0);
            verify(adapters, never()).start();
            return;
        }
        assertThat(events.getFirst()).isEqualTo("platform-start");
        assertThat(events.getLast()).isEqualTo("platform-close");
        assertThat(registrationCount).hasValue(failedRegistration == 0 ? 4 : failedRegistration);
        verify(adapters).close();
        verify(verifier).close();
    }
}
