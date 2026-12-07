package com.xa.mass.server.project;

import com.xa.mass.kernel.worker.WorkerResourceCatalog;
import com.xa.mass.kernel.worker.WorkerResourceCatalog.WorkerGroupDescriptor;
import com.xa.mass.server.assembly.runtime.FixedWindowBindingsProperties;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.worker.observation.WorkerGroupBindings;
import com.xa.mass.workermatching.MatchingGroup;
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
        var matching = new WorkerGroupBindings(
                Map.of("app-a-sim", new MatchingGroup(Set.of("any", "batch-check-target"),
                        Set.of("worker.any", "worker.batch-check.target"))),
                new FixedWindowBindingsProperties(null, null),
                List.of());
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
        var matching = new WorkerGroupBindings(
                Map.of("app-a-sim", new MatchingGroup(Set.of("any"), Set.of("worker.any"))),
                new FixedWindowBindingsProperties(null, null),
                List.of());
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

    @Test void rejectsUnregisteredGroupOrUndeclaredEventAndWrapsCatalogFailureAsUnavailable() {
        var matching = new WorkerGroupBindings(
                Map.of("app-a-sim", new MatchingGroup(Set.of("any"), Set.of("worker.any"))),
                new FixedWindowBindingsProperties(null, null),
                List.of());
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
}
