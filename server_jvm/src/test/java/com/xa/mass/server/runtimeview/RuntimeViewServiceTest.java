package com.xa.mass.server.runtimeview;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import com.xa.mass.server.testing.TaskCallers;
import com.xa.mass.server.worker.identity.WorkerIdentityService;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.concurrent.CompletableFuture;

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
    private final WorkerResourceCatalog catalog = mock(WorkerResourceCatalog.class);
    private final WorkerProperties facts = mock(WorkerProperties.class);
    private final WorkerIdentityService identities = mock(WorkerIdentityService.class);
    private final RuntimeViewService service = new RuntimeViewService(catalog, null, null, null, facts, identities);
    private final TaskCaller admin = TaskCallers.caller("1000", "admin");

    private void sample(int count) {
        var entries = new LinkedHashMap<String, WorkerDescriptor>();
        for (int i = 0; i < count; i++) {
            var id = "w" + i;
            entries.put(id, new WorkerDescriptor(id, "g", "socket"));
        }
        when(catalog.getWorkerGroupDescriptors(List.of("g"))).thenReturn(
                Map.of("g", new WorkerGroupDescriptor("g", Map.of(), Set.of("event"))));
        when(catalog.sampleWorkerDescriptors("g", 1000)).thenReturn(entries);
    }

    @Test
    void readsOnlyConfirmedRemoteIdsInBoundedBatchesEvenBeforeFactsArrive() {
        for (var count : List.of(0, 1, 100, 101, 1000)) {
            sample(count);
            org.mockito.Mockito.clearInvocations(identities);
            when(identities.providerOwners(eq("g"), anyList())).thenAnswer(invocation -> {
                List<String> ids = invocation.getArgument(1);
                assertThat(ids).hasSizeBetween(1, 100);
                return CompletableFuture.completedFuture(ids.stream().collect(
                        java.util.stream.Collectors.toMap(id -> id, id -> "alice")));
            });
            var workers = service.previewWorkers(admin, "g", 1000, "req").workers();
            assertThat(workers).hasSize(count).allMatch(worker -> "alice".equals(worker.providerUserId())
                    && "registered".equals(worker.providerOwnerStatus()) && worker.workerProperties().isEmpty());
            verify(identities, times((count + 99) / 100)).providerOwners(eq("g"), anyList());
        }
    }

    @Test
    void distinguishesUnassociatedMalformedAndMissingBatchesAndIgnoresSelfReportedOwners() {
        sample(401);
        when(facts.loadWorkerFacts(eq("g"), anyList())).thenReturn(Map.of("w0",
                new WorkerFacts("w0", "g", Map.of("owner", "bobb", "providerUserId", "bobb", "userId", "bobb"), Map.of())));
        when(identities.providerOwners(eq("g"), anyList())).thenAnswer(invocation -> {
            List<String> ids = invocation.getArgument(1);
            return switch (ids.getFirst()) {
                case "w0" -> CompletableFuture.completedFuture(Map.of("w0", "alice", "w1", "bad ID"));
                case "w100", "w200" -> new CompletableFuture<>();
                case "w300" -> throw new IllegalStateException("unavailable");
                default -> CompletableFuture.completedFuture(Map.of("w400", "bobb"));
            };
        });
        var result = assertTimeout(Duration.ofMillis(950), () -> service.previewWorkers(admin, "g", 1000, "req"));
        assertThat(result.unreadableCount()).isZero();
        var workers = result.workers();
        assertThat(workers.getFirst().providerUserId()).isEqualTo("alice");
        assertThat(workers.get(1).providerOwnerStatus()).isEqualTo("unknown");
        assertThat(workers.get(2).providerOwnerStatus()).isEqualTo("unassociated");
        assertThat(workers.subList(100, 400)).allMatch(w -> w.providerUserId() == null && "unknown".equals(w.providerOwnerStatus()));
        assertThat(workers.getLast().providerUserId()).isEqualTo("bobb");
        verify(identities, times(5)).providerOwners(eq("g"), anyList());
    }

    @Test
    void builtinNeedsNoLookupAndFailureNeverReusesLastIdentity() {
        sample(1);
        when(catalog.sampleWorkerDescriptors("g", 1)).thenReturn(
                Map.of("local", new WorkerDescriptor("local", "g", "system-builtin")));
        var local = service.previewWorkers(admin, "g", 1, "req").workers().getFirst();
        assertThat(local.providerOwnerStatus()).isEqualTo("built-in");
        assertThat(local.providerUserId()).isNull();
        verifyNoInteractions(identities);
        when(identities.providerOwners("g", List.of("w0"))).thenReturn(
                CompletableFuture.completedFuture(Map.of("w0", "alice"))).thenReturn(
                CompletableFuture.failedFuture(new IllegalStateException()));
        var operator = TaskCaller.fromDirectory(new UserDirectory.User("user1", "Operator", "operator", List.of()),
                new UserDirectory.Role("operator", "Ops", List.of("runtime.view", "platform.use"), "own", "assigned", "/runtime/workers"));
        assertThat(service.previewWorkers(operator, "g", 1000, "req").workers().getFirst().providerUserId()).isEqualTo("alice");
        var failed = service.previewWorkers(operator, "g", 1000, "req").workers().getFirst();
        assertThat(failed.providerOwnerStatus()).isEqualTo("unknown");
        assertThat(failed.providerUserId()).isNull();
    }

    @Test
    void platformFleetReadinessKeepsItsFactsButDoesNotReadSuppliersWithoutRuntimeView() {
        var caller = TaskCaller.fromDirectory(new UserDirectory.User("ops1", "Ops", "operator", List.of()),
                new UserDirectory.Role("operator", "Ops", List.of("platform.use"), "own", "assigned", "/"));
        sample(1);
        when(facts.loadWorkerFacts("g", List.of("w0"))).thenReturn(Map.of("w0",
                new WorkerFacts("w0", "g", Map.of("checkProfile", "ordinary"), Map.of("resource", "internal"))));
        var row = service.previewWorkers(caller, "g", 1000, "req").workers().getFirst();
        assertThat(row.workerProperties()).containsEntry("checkProfile", "ordinary");
        assertThat(row.platformProperties()).containsEntry("resource", "internal");
        assertThat(row.providerOwnerStatus()).isNull();
        assertThat(row.providerUserId()).isNull();
        verifyNoInteractions(identities);
    }

    @Test
    void observersReceiveOnlyExplicitlyPublishedStringFactsForTheSelectedGroup() {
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
            assertThat(worker.providerUserId()).isNull();
            assertThat(worker.providerOwnerStatus()).isNull();
            verifyNoInteractions(identities);
            assertThat(service.batchGetWorkerGroups(observer, List.of(group), "req").workerGroups().getFirst().attributes()).isEmpty();
        }
    }
}
