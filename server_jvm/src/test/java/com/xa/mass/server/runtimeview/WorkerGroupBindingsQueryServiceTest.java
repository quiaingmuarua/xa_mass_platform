package com.xa.mass.server.runtimeview;

import com.xa.mass.kernel.worker.WorkerResourceCatalog;
import com.xa.mass.server.assembly.runtime.FixedWindowBindingsProperties;
import com.xa.mass.server.assembly.runtime.FixedWindowBindingsProperties.*;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.worker.observation.WorkerGroupBindings;
import com.xa.mass.server.project.*;
import com.xa.mass.workermatching.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class WorkerGroupBindingsQueryServiceTest {
    private final WorkerResourceCatalog workers = mock(WorkerResourceCatalog.class);
    private final WorkerMatchingCatalog matching = mock(WorkerMatchingCatalog.class);
    private final WorkerGroupBindings bindings = new WorkerGroupBindings(Map.of("c", new MatchingGroup(Set.of("any"), Set.of("worker.any"))),
            new FixedWindowBindingsProperties(Map.of("window", new Pool("window.take", "at", "count", 100, 2, new Feedback(List.of("check")))),
                    Map.of("a", new Group(Map.of("window", new Limits(null, null))))), List.of());
    private final ProjectDirectory projects = new ProjectDirectory(new ProjectAssemblyProperties(List.of(
            ProjectDefinition.targeted("p", List.of("a", "b"), null))),
            List.of(ProjectDefinition.pooled("module", List.of(ProjectDefinition.PoolBinding.forGroups("window", List.of("a"))), "scenario")));
    private final WorkerGroupBindingsQueryService service = new WorkerGroupBindingsQueryService(workers, matching, bindings, projects);

    @Test void directoryExposesSortedUnionProjectSourcesAndMatchingCatalogWithoutOwnerReads() {
        when(matching.capabilities("a")).thenReturn(new WorkerMatchingCatalog.Capabilities(Set.of("window"),
                List.of(new WorkerMatchingCatalog.FunctionCapability("workerId", null),
                        new WorkerMatchingCatalog.FunctionCapability("window.take", "window"))));
        when(matching.capabilities("b")).thenReturn(new WorkerMatchingCatalog.Capabilities(Set.of(),
                List.of(new WorkerMatchingCatalog.FunctionCapability("workerId", null))));
        when(matching.capabilities("c")).thenReturn(new WorkerMatchingCatalog.Capabilities(Set.of("any"),
                List.of(new WorkerMatchingCatalog.FunctionCapability("workerId", null),
                        new WorkerMatchingCatalog.FunctionCapability("worker.phone", null),
                        new WorkerMatchingCatalog.FunctionCapability("worker.any", "any"))));
        var directory = service.directory();
        assertThat(directory.workerGroupIds()).containsExactly("a", "b", "c");
        assertThat(directory.projectDirectoryWritable()).isFalse();
        assertThat(directory.projects()).extracting(p -> p.projectId(), p -> p.source(), p -> p.editable())
                .containsExactly(
                        tuple("module", "module", false),
                        tuple("p", "config", false));
        assertThat(directory.availablePools()).extracting(p -> p.poolName(), p -> p.workerGroupIds())
                .containsExactly(
                        tuple("any", List.of("c")),
                        tuple("window", List.of("a")));
        assertThat(directory.groupTargetedCapabilities()).extracting(g -> g.workerGroupId(), g -> g.functions())
                .containsExactly(
                        tuple("a", List.of("workerId")),
                        tuple("b", List.of("workerId")),
                        tuple("c", List.of("worker.phone", "workerId")));
        assertThat(directory.readAt()).isNotNull();
        verifyNoInteractions(workers);
    }

    @Test void pointReadSeparatesProjectScopeFromEnabledResources() {
        when(workers.getWorkerGroupDescriptors(List.of("a"))).thenReturn(Map.of("a",
                new WorkerResourceCatalog.WorkerGroupDescriptor("a", Map.of(), Set.of("check", "extra"))));
        when(matching.capabilities("a")).thenReturn(new WorkerMatchingCatalog.Capabilities(Set.of("window"),
                List.of(new WorkerMatchingCatalog.FunctionCapability("window.take", "window"))));
        var view = service.load(true, "a", "read");
        assertThat(view.workerGroup().eventCodes()).containsExactly("check", "extra");
        assertThat(view.fixedWindowPools().getFirst().windowMillis()).isEqualTo(100);
        assertThat(view.fixedWindowPools().getFirst().feedback().messageEvents()).containsExactly("check");
        assertThat(view.projects()).extracting(p -> p.projectId()).containsExactly("module", "p");
        verify(workers).getWorkerGroupDescriptors(List.of("a")); verify(matching).capabilities("a");
        verifyNoMoreInteractions(workers, matching);
    }

    @Test void missingDescriptorKeepsDeclaredScopeAndFailureIsNotEmptySuccess() {
        when(workers.getWorkerGroupDescriptors(List.of("b"))).thenReturn(Map.of());
        when(matching.capabilities("b")).thenReturn(new WorkerMatchingCatalog.Capabilities(Set.of(), List.of()));
        var missing = service.load(true, "b", "missing");
        assertThat(missing.workerGroup()).isNull(); assertThat(missing.fixedWindowPools()).isEmpty();
        assertThat(missing.projects()).extracting(p -> p.projectId()).containsExactly("p");
        var failure = new IllegalStateException("Owner unavailable");
        when(workers.getWorkerGroupDescriptors(List.of("b"))).thenThrow(failure);
        assertThatThrownBy(() -> service.load(true, "b", "failed")).isInstanceOf(ServerException.class).hasCause(failure);
        assertThatThrownBy(() -> service.load(true, " ", "invalid")).isInstanceOf(ServerException.class);
    }

    @Test void aKnownRuntimeRegisteredGroupOutsideTheStartupDirectoryCanBeRead() {
        when(workers.getWorkerGroupDescriptors(List.of("external"))).thenReturn(Map.of("external",
                new WorkerResourceCatalog.WorkerGroupDescriptor("external", Map.of(), Set.of("event"))));
        when(matching.capabilities("external")).thenReturn(new WorkerMatchingCatalog.Capabilities(Set.of(), List.of()));
        var view = service.load(true, "external", "known");
        assertThat(view.workerGroup()).isNotNull(); assertThat(view.fixedWindowPools()).isEmpty();
        assertThat(view.projects()).isEmpty();
        assertThat(service.directory().workerGroupIds()).doesNotContain("external");
    }
}
