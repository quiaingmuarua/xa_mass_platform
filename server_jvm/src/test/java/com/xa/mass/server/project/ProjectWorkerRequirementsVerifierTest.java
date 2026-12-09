package com.xa.mass.server.project;

import com.xa.mass.kernel.worker.WorkerResourceCatalog;
import com.xa.mass.kernel.worker.WorkerResourceCatalog.WorkerGroupDescriptor;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.workermatching.WorkerMatchingCatalog;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ProjectWorkerRequirementsVerifierTest {
    private final WorkerResourceCatalog workers = mock(WorkerResourceCatalog.class);

    @Test void acceptsRegisteredGroupsWithEnabledPoolsFunctionsAndDeclaredEvents() {
        var matching = mock(WorkerMatchingCatalog.class);
        when(matching.capabilities("app-a-sim")).thenReturn(new WorkerMatchingCatalog.Capabilities(
                Set.of("any", "batch-check-target"), List.of(new WorkerMatchingCatalog.FunctionCapability("worker.batch-check.target", "batch-check-target"))));
        when(workers.getWorkerGroupDescriptors(List.of("app-a-sim"))).thenReturn(Map.of(
                "app-a-sim", new WorkerGroupDescriptor("app-a-sim", Map.of(),
                        Set.of("extension.worker.app.registration.check", "extra"))));

        var verifier = new ProjectWorkerRequirementsVerifier(workers, matching);
        verifier.verify(new ProjectWorkerRequirements("batch-checks", Map.of(
                "app-a-sim", new ProjectWorkerRequirements.Resources(
                        Set.of("extension.worker.app.registration.check"),
                        Set.of("batch-check-target"),
                        Set.of("worker.batch-check.target")))));
        verify(workers).getWorkerGroupDescriptors(List.of("app-a-sim"));
    }

    @Test void rejectsMissingPoolOrFunctionBeforeReadingRedis() {
        var matching = simpleCatalog();
        var verifier = new ProjectWorkerRequirementsVerifier(workers, matching);

        assertThatThrownBy(() -> verifier.verify(new ProjectWorkerRequirements("batch-checks", Map.of(
                "app-a-sim", new ProjectWorkerRequirements.Resources(
                        Set.of("ev"), Set.of("missing-pool"), Set.of("worker.any"))))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Pools")
                .hasMessageContaining("missing-pool");

        assertThatThrownBy(() -> verifier.verify(new ProjectWorkerRequirements("batch-checks", Map.of(
                "app-a-sim", new ProjectWorkerRequirements.Resources(
                        Set.of("ev"), Set.of("any"), Set.of("worker.missing"))))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("functions")
                .hasMessageContaining("worker.missing");

        verifyNoInteractions(workers);
    }

    @Test void theSameScenarioCanActivateAfterAPoolIsRegisteredOnline() {
        var catalog = mock(WorkerMatchingCatalog.class);
        var empty = new WorkerMatchingCatalog.Capabilities(Set.of(), List.of());
        var registered = new WorkerMatchingCatalog.Capabilities(Set.of("provider-checks"),
                List.of(new WorkerMatchingCatalog.FunctionCapability("provider.take", "provider-checks")));
        when(catalog.capabilities("providers")).thenReturn(empty, registered);
        when(workers.getWorkerGroupDescriptors(List.of("providers"))).thenReturn(Map.of(
                "providers", new WorkerGroupDescriptor("providers", Map.of(), Set.of("check"))));
        var verifier = new ProjectWorkerRequirementsVerifier(workers, catalog);
        var demand = new ProjectWorkerRequirements("batch-checks", Map.of("providers",
                new ProjectWorkerRequirements.Resources(Set.of("check"), Set.of("provider-checks"), Set.of("provider.take"))));
        assertThatThrownBy(() -> verifier.verify(demand)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("provider-checks");
        verifyNoInteractions(workers);
        verifier.verify(demand);
        verify(workers).getWorkerGroupDescriptors(List.of("providers"));
    }

    @Test void rejectsUnregisteredGroupOrUndeclaredEventAndWrapsCatalogFailureAsUnavailable() {
        var matching = simpleCatalog();
        var verifier = new ProjectWorkerRequirementsVerifier(workers, matching);
        var req = new ProjectWorkerRequirements("batch-checks", Map.of(
                "app-a-sim", new ProjectWorkerRequirements.Resources(
                        Set.of("extension.worker.app.registration.check"),
                        Set.of("any"),
                        Set.of("worker.any"))));

        when(workers.getWorkerGroupDescriptors(anyList())).thenReturn(Map.of());
        assertThatThrownBy(() -> verifier.verify(req))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("未注册")
                .hasMessageContaining("app-a-sim");

        when(workers.getWorkerGroupDescriptors(anyList())).thenReturn(Map.of(
                "app-a-sim", new WorkerGroupDescriptor("app-a-sim", Map.of(), Set.of("other.event"))));
        assertThatThrownBy(() -> verifier.verify(req))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("events")
                .hasMessageContaining("extension.worker.app.registration.check");

        when(workers.getWorkerGroupDescriptors(anyList())).thenThrow(new RuntimeException("redis down"));
        assertThatThrownBy(() -> verifier.verify(req))
                .isInstanceOfSatisfying(ServerException.class,
                        ex -> org.assertj.core.api.Assertions.assertThat(ex.errorCode())
                                .isEqualTo(ServerErrorCode.TASK_DATA_UNAVAILABLE));
    }

    private static WorkerMatchingCatalog simpleCatalog() {
        var matching = mock(WorkerMatchingCatalog.class);
        when(matching.capabilities("app-a-sim")).thenReturn(new WorkerMatchingCatalog.Capabilities(
                Set.of("any"), List.of(new WorkerMatchingCatalog.FunctionCapability("worker.any", "any"))));
        return matching;
    }
}
