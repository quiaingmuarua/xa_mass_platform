package com.xa.mass.server.runtimeview;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.xa.mass.kernel.worker.WorkerResourceCatalog;
import com.xa.mass.kernel.worker.WorkerResourceCatalog.WorkerDescriptor;
import com.xa.mass.kernel.worker.WorkerResourceCatalog.WorkerGroupDescriptor;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.workermatching.WorkerProperties;
import com.xa.mass.workermatching.WorkerProperties.WorkerFacts;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class RuntimeViewServiceTest {
    @Test
    void observersReceiveOnlyExplicitlyPublishedStringFactsForTheSelectedGroup() {
        var catalog = mock(WorkerResourceCatalog.class);
        var facts = mock(WorkerProperties.class);
        var service = new RuntimeViewService(catalog, null, null, null, facts);
        var observer = TaskCaller.fromDirectory(new UserDirectory.User("view1", "Viewer", "viewer", List.of()),
                new UserDirectory.Role("viewer", "Viewer", List.of("runtime.view", "console.view"),
                        "own", "assigned", "/runtime/workers"));
        service.observableProperties(Map.of("published", Set.of("resource", "nested")));
        for (String group : List.of("published", "other")) {
            var descriptor = new WorkerGroupDescriptor(group, Map.of("internal", "private"), Set.of("event"));
            when(catalog.getWorkerGroupDescriptors(List.of(group))).thenReturn(Map.of(group, descriptor));
            when(catalog.sampleWorkerDescriptors(group, 1)).thenReturn(Map.of("w", new WorkerDescriptor("w", group, "e")));
            when(facts.loadWorkerFacts(group, List.of("w"))).thenReturn(Map.of("w", new WorkerFacts("w", group,
                    Map.of("resource", "model", "nested", Map.of("data", "private"), "other", "private"),
                    Map.of("resource", "internal"))));
            var worker = service.previewWorkers(observer, group, 1, "req").workers().getFirst();
            assertThat(worker.workerProperties()).isEqualTo(group.equals("published") ? Map.of("resource", "model") : Map.of());
            assertThat(worker.platformProperties()).isEmpty();
            assertThat(service.batchGetWorkerGroups(observer, List.of(group), "req").workerGroups().getFirst().attributes()).isEmpty();
        }
    }
}
