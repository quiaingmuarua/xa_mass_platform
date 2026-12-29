package com.xa.mass.server.project;

import com.xa.mass.kernel.worker.WorkerResourceCatalog;
import com.xa.mass.kernel.worker.WorkerResourceCatalog.WorkerGroupDescriptor;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.project.ProjectDefinition.PoolBinding;
import com.xa.mass.server.project.ProjectDefinition.TargetedBinding;
import com.xa.mass.server.testing.TaskCallers;
import com.xa.mass.workermatching.WorkerMatchingCatalog;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ProjectWorkerGroupQueryServiceTest {
    @Test void knownBindingsAreBatchedAndCapabilitiesAreFilteredByProjectAuthorizations() {
        var ids = IntStream.range(0, 201).mapToObj(i -> "g" + i).toList();
        var projects = new ProjectDirectory(new ProjectAssemblyProperties(List.of(
                new ProjectDefinition(
                        "p",
                        List.of(PoolBinding.forGroups("any", ids)),
                        List.of(TargetedBinding.of(ids, List.of("workerId"))),
                        null),
                ProjectDefinition.pooled(
                        "pool-only",
                        List.of(PoolBinding.forGroups("staging-batch-target", List.of("g0"))),
                        null))), List.of());
        var workers = mock(WorkerResourceCatalog.class);
        var matching = mock(WorkerMatchingCatalog.class);
        when(workers.getWorkerGroupDescriptors(anyList())).thenReturn(Map.of("g0",
                new WorkerGroupDescriptor("g0", Map.of(), Set.of("event"))));
        when(matching.capabilities(anyString())).thenReturn(new WorkerMatchingCatalog.Capabilities(
                Set.of("any", "staging-batch-target"),
                List.of(
                        new WorkerMatchingCatalog.FunctionCapability("workerId", null),
                        new WorkerMatchingCatalog.FunctionCapability("worker.phone", null),
                        new WorkerMatchingCatalog.FunctionCapability("worker.any", "any"),
                        new WorkerMatchingCatalog.FunctionCapability("worker.staging.batch-target", "staging-batch-target"))));
        var service = new ProjectWorkerGroupQueryService(projects, workers, matching);
        var caller = TaskCallers.caller("1000", "admin");
        var rows = service.list(caller, "p");
        assertThat(rows).hasSize(201);
        assertThat(rows.getFirst().workerGroup().eventCodes()).containsExactly("event");
        assertThat(rows.get(1).workerGroup()).isNull();
        // Project "p" only sees authorized Pool "any" and authorized Targeted function "workerId"
        assertThat(rows.get(1).matching().pools()).containsExactly("any");
        assertThat(rows.get(1).matching().functions())
                .extracting(WorkerMatchingCatalog.FunctionCapability::name)
                .containsExactlyInAnyOrder("worker.any", "workerId");
        verify(workers).getWorkerGroupDescriptors(ids.subList(0, 100));
        verify(workers).getWorkerGroupDescriptors(ids.subList(100, 200));
        verify(workers).getWorkerGroupDescriptors(ids.subList(200, 201));
        verify(workers, never()).scanWorkerGroupDescriptors(anyString(), anyInt());
        verify(workers, never()).sampleWorkerGroupDescriptors(anyInt());

        // Project "pool-only" sees ONLY its bound TargetPool and NO workerId or unrelated Pools
        var poolOnly = service.list(caller, "pool-only");
        assertThat(poolOnly).singleElement().satisfies(row -> {
            assertThat(row.matching().pools()).containsExactly("staging-batch-target");
            assertThat(row.matching().functions())
                    .extracting(WorkerMatchingCatalog.FunctionCapability::name)
                    .containsExactly("worker.staging.batch-target");
        });

        assertThatThrownBy(() -> service.list(caller, "unknown")).isInstanceOf(ServerException.class);
        when(workers.getWorkerGroupDescriptors(anyList())).thenThrow(new IllegalStateException("unavailable"));
        assertThatThrownBy(() -> service.list(caller, "p")).isInstanceOf(ServerException.class).hasCauseInstanceOf(IllegalStateException.class);
    }
}
