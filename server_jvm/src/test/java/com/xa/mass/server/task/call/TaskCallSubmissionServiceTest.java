package com.xa.mass.server.task.call;

import com.xa.mass.kernel.assignment.EligibilityQuery;
import com.xa.mass.kernel.assignment.RefillTarget;
import com.xa.mass.kernel.assignment.WorkerQuery;

import com.xa.mass.kernel.task.TaskCallItemSubmission;
import com.xa.mass.kernel.task.TaskResourceCatalog;
import com.xa.mass.kernel.task.TaskRuntime;
import com.xa.mass.kernel.score.TaskItemScoreBandCore;
import com.xa.mass.server.api.v1.contract.task.TaskItemRequest;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.project.ProjectAssemblyProperties;
import com.xa.mass.server.project.ProjectDefinition;
import com.xa.mass.server.project.ProjectDirectory;
import com.xa.mass.server.task.TaskDataService;
import com.xa.mass.server.task.TaskItemMapper;
import com.xa.mass.server.task.TaskItemOutcomeProperties;
import com.xa.mass.server.task.directory.TaskAttribution;
import com.xa.mass.workermatching.WorkerMatchingCatalog;
import com.xa.mass.workermatching.buckets.TupleBuckets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class TaskCallSubmissionServiceTest {
    private static final com.xa.mass.server.task.access.TaskCaller CALLER = com.xa.mass.server.testing.TaskCallers.caller("proof", "admin");

    @Test void enforcesSinglePoolHomogeneityAndRestrictedTargetPoolCoverage() {
        var submission = mock(TaskCallItemSubmission.class);
        var catalog = mock(TaskResourceCatalog.class);
        var matching = mock(WorkerMatchingCatalog.class);
        var capabilities = new WorkerMatchingCatalog.Capabilities(
                Set.of("any", "staging-batch-target"),
                List.of(
                        new WorkerMatchingCatalog.FunctionCapability("workerId", null),
                        new WorkerMatchingCatalog.FunctionCapability("worker.any", "any"),
                        new WorkerMatchingCatalog.FunctionCapability("worker.staging.batch-target", "staging-batch-target")));
        var targetMeta = new WorkerMatchingCatalog.TargetPoolMeta(
                List.of(
                        new TupleBuckets.Dimension("country", TupleBuckets.Source.WORKER, "country", true),
                        new TupleBuckets.Dimension("networkType", TupleBuckets.Source.WORKER, "networkType", true)),
                "batchCheckCooldownUntil");
        when(matching.capabilities("group")).thenReturn(capabilities);
        when(matching.targetPoolMeta("staging-batch-target")).thenReturn(targetMeta);
        when(matching.targetPoolMeta("any")).thenReturn(null);
        when(matching.normalizeQuery(eq("group"), any())).thenAnswer(call -> call.getArgument(1));
        when(submission.submit(anyString(), anyList())).thenAnswer(call -> {
            List<TaskRuntime.TaskItem> items = call.getArgument(1);
            var results = new HashMap<String, TaskRuntime.TaskItemAppendResult>();
            items.forEach(item -> results.put(item.messageId(),
                    new TaskRuntime.TaskItemAppendResult(TaskRuntime.TaskItemAppendStatus.APPENDED)));
            return new TaskCallItemSubmission.TaskCallSubmissionResult(
                    TaskCallItemSubmission.TaskCallSubmissionStatus.SUBMITTED, results, null);
        });

        var meta = new TaskAttribution("p", 1_000L, "proof").stamp(Map.of("server.inputOwner", "raw"));
        var poolOnlyMeta = new TaskAttribution("pool-only", 1_000L, "proof").stamp(Map.of("server.inputOwner", "raw"));
        var targetDescriptor = new TaskRuntime.TaskDescriptor("target-rpc", "group",
                TaskRuntime.TaskIdleDisposition.PARK_WHEN_IDLE, Map.of("priority", "0", "maxRetryTimes", "3"),
                List.of(
                        RefillTarget.of("staging-batch-target", new EligibilityQuery(Map.of("country", List.of("CN"), "networkType", List.of("wifi"))), 20),
                        RefillTarget.of("staging-batch-target", new EligibilityQuery(Map.of("country", List.of("US"), "networkType", List.of("5g"))), 20)),
                null, meta);
        var anyDescriptor = new TaskRuntime.TaskDescriptor("any-rpc", "group",
                TaskRuntime.TaskIdleDisposition.PARK_WHEN_IDLE, Map.of("priority", "0", "maxRetryTimes", "3"),
                List.of(RefillTarget.of("any", new EligibilityQuery(Map.of()), 100)),
                null, meta);
        var anyPoolOnlyDescriptor = new TaskRuntime.TaskDescriptor("any-pool-only-rpc", "group",
                TaskRuntime.TaskIdleDisposition.PARK_WHEN_IDLE, Map.of("priority", "0", "maxRetryTimes", "3"),
                List.of(RefillTarget.of("any", new EligibilityQuery(Map.of()), 100)),
                null, poolOnlyMeta);
        var directDescriptor = new TaskRuntime.TaskDescriptor("direct-rpc", "group",
                TaskRuntime.TaskIdleDisposition.PARK_WHEN_IDLE, Map.of("priority", "0", "maxRetryTimes", "3"),
                List.of(), null, meta);
        var wildcardTargetDescriptor = new TaskRuntime.TaskDescriptor("wild-target-rpc", "group",
                TaskRuntime.TaskIdleDisposition.PARK_WHEN_IDLE, Map.of("priority", "0", "maxRetryTimes", "3"),
                List.of(RefillTarget.of("staging-batch-target", new EligibilityQuery(Map.of()), 20)),
                null, meta);

        when(catalog.loadTaskAllocationDescriptors(List.of("target-rpc"))).thenReturn(Map.of("target-rpc", targetDescriptor));
        when(catalog.loadTaskAllocationDescriptors(List.of("any-rpc"))).thenReturn(Map.of("any-rpc", anyDescriptor));
        when(catalog.loadTaskAllocationDescriptors(List.of("any-pool-only-rpc"))).thenReturn(Map.of("any-pool-only-rpc", anyPoolOnlyDescriptor));
        when(catalog.loadTaskAllocationDescriptors(List.of("direct-rpc"))).thenReturn(Map.of("direct-rpc", directDescriptor));
        when(catalog.loadTaskAllocationDescriptors(List.of("wild-target-rpc"))).thenReturn(Map.of("wild-target-rpc", wildcardTargetDescriptor));

        var projects = new ProjectDirectory(new ProjectAssemblyProperties(List.of(
                new ProjectDefinition(
                        "p",
                        List.of(
                                ProjectDefinition.PoolBinding.forGroups("any", List.of("group")),
                                ProjectDefinition.PoolBinding.forGroups("staging-batch-target", List.of("group"))),
                        List.of(ProjectDefinition.TargetedBinding.of(List.of("group"), List.of("workerId"))),
                        null),
                ProjectDefinition.pooled(
                        "pool-only",
                        List.of(ProjectDefinition.PoolBinding.forGroups("any", List.of("group"))),
                        null))), List.of());

        var service = new TaskCallSubmissionService(submission, catalog, new TaskItemMapper(), matching, mock(TaskRuntime.class), projects);

        // 1. Restricted TargetPool channel accepts covered cohorts (CN/wifi, US/5g)
        var cnWifi = new WorkerQuery("worker.staging.batch-target", Map.of("country", List.of("CN"), "networkType", List.of("wifi")));
        var us5g = new WorkerQuery("worker.staging.batch-target", Map.of("country", List.of("US"), "networkType", List.of("5g")));
        assertThat(service.submit(CALLER, "raw", "target-rpc", List.of(
                new TaskItemRequest("m1", "ev", Map.of(), 5, 1000L, cnWifi),
                new TaskItemRequest("m2", "ev", Map.of(), 5, 1000L, us5g)))).containsExactly("m1", "m2");

        // A ranking within the allowed cohort changes neither hard conditions nor refill coverage.
        var order = Map.of("preferred", Map.of("country", "CN"));
        var ranked = new WorkerQuery("worker.staging.batch-target", Map.of("country", List.of("CN"),
                "networkType", List.of("wifi"), "$order", order));
        assertThat(service.submit(CALLER, "raw", "target-rpc", List.of(
                new TaskItemRequest("ranked", "ev", Map.of(), 5, 1000L, ranked)))).containsExactly("ranked");

        // Rejects uncovered cohort (GB/wifi, CN/5g, wildcard {})
        for (WorkerQuery uncovered : List.of(
                new WorkerQuery("worker.staging.batch-target", Map.of("networkType", List.of("wifi"), "$order", order)),
                new WorkerQuery("worker.staging.batch-target", Map.of("$order", Map.of("random", true))),
                new WorkerQuery("worker.staging.batch-target", Map.of("country", List.of("CN", "GB"),
                        "networkType", List.of("wifi"), "$order", order)),
                new WorkerQuery("worker.staging.batch-target", Map.of("country", List.of("GB"), "networkType", List.of("wifi"))),
                new WorkerQuery("worker.staging.batch-target", Map.of("country", List.of("CN"), "networkType", List.of("5g"))),
                new WorkerQuery("worker.staging.batch-target", Map.of()))) {
            assertThatThrownBy(() -> service.submit(CALLER, "raw", "target-rpc",
                    List.of(new TaskItemRequest("bad", "ev", Map.of(), 5, 1000L, uncovered))))
                    .isInstanceOfSatisfying(ServerException.class,
                            ex -> assertThat(ex.errorCode()).isEqualTo(ServerErrorCode.INVALID_TASK_DATA_REQUEST));
        }

        // Rejects cross-pool query (worker.any) and direct workerId bypass on restricted TargetPool
        for (WorkerQuery forbidden : List.of(
                new WorkerQuery("worker.any", Map.of()),
                new WorkerQuery("workerId", "worker-1"))) {
            assertThatThrownBy(() -> service.submit(CALLER, "raw", "target-rpc",
                    List.of(new TaskItemRequest("bad", "ev", Map.of(), 5, 1000L, forbidden))))
                    .isInstanceOfSatisfying(ServerException.class,
                            ex -> assertThat(ex.errorCode()).isEqualTo(ServerErrorCode.INVALID_TASK_DATA_REQUEST));
        }

        // Wildcard TargetPool refill {} allows any valid TargetPool query
        assertThat(service.submit(CALLER, "raw", "wild-target-rpc", List.of(
                new TaskItemRequest("w1", "ev", Map.of(), 5, 1000L,
                        new WorkerQuery("worker.staging.batch-target", Map.of("country", List.of("GB")))))))
                .containsExactly("w1");

        // 2. Plain any channel allows worker.any and workerId ONLY when Project also authorizes targeted workerId
        assertThat(service.submit(CALLER, "raw", "any-rpc", List.of(
                new TaskItemRequest("a1", "ev", Map.of(), 5, 1000L, new WorkerQuery("worker.any", Map.of())),
                new TaskItemRequest("a2", "ev", Map.of(), 5, 1000L, new WorkerQuery("workerId", "worker-1")))))
                .containsExactly("a1", "a2");
        assertThatThrownBy(() -> service.submit(CALLER, "raw", "any-rpc",
                List.of(new TaskItemRequest("a3", "ev", Map.of(), 5, 1000L, cnWifi))))
                .isInstanceOfSatisfying(ServerException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(ServerErrorCode.INVALID_TASK_DATA_REQUEST));

        // Project with only poolBindings("any") and no targetedBindings CANNOT submit workerId even on an "any" channel
        assertThat(service.submit(CALLER, "raw", "any-pool-only-rpc", List.of(
                new TaskItemRequest("po1", "ev", Map.of(), 5, 1000L, new WorkerQuery("worker.any", Map.of())))))
                .containsExactly("po1");
        assertThatThrownBy(() -> service.submit(CALLER, "raw", "any-pool-only-rpc",
                List.of(new TaskItemRequest("po2", "ev", Map.of(), 5, 1000L, new WorkerQuery("workerId", "worker-1")))))
                .isInstanceOfSatisfying(ServerException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(ServerErrorCode.INVALID_TASK_DATA_REQUEST));

        // 3. Empty-refill direct channel accepts workerId and rejects pooled worker.any
        assertThat(service.submit(CALLER, "raw", "direct-rpc", List.of(
                new TaskItemRequest("d1", "ev", Map.of(), 5, 1000L, new WorkerQuery("workerId", "worker-1")))))
                .containsExactly("d1");
        assertThatThrownBy(() -> service.submit(CALLER, "raw", "direct-rpc",
                List.of(new TaskItemRequest("d2", "ev", Map.of(), 5, 1000L, new WorkerQuery("worker.any", Map.of())))))
                .isInstanceOfSatisfying(ServerException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(ServerErrorCode.INVALID_TASK_DATA_REQUEST));
    }

    @Test void immutableDescriptorsAreReadOnceAndMissingTasksAreNotCached() {
        var submission = mock(TaskCallItemSubmission.class);
        var catalog = mock(TaskResourceCatalog.class);
        var matching = mock(com.xa.mass.workermatching.WorkerMatchingCatalog.class);
        var descriptor = new TaskRuntime.TaskDescriptor("task", "group", TaskRuntime.TaskIdleDisposition.PARK_WHEN_IDLE, Map.of("priority", "0", "maxRetryTimes", "3"), List.of(), null, java.util.Map.of("server.inputOwner", "raw"));
        when(catalog.loadTaskAllocationDescriptors(List.of("task"))).thenReturn(Map.of("task", descriptor));
        when(catalog.loadTaskAllocationDescriptors(List.of("missing"))).thenReturn(Collections.singletonMap("missing", null));
        var query = new WorkerQuery("worker.any", Map.of());
        when(matching.normalizeQuery("group", query)).thenReturn(query);
        when(submission.submit(eq("task"), anyList())).thenAnswer(call -> new TaskCallItemSubmission.TaskCallSubmissionResult(
                TaskCallItemSubmission.TaskCallSubmissionStatus.SUBMITTED,
                Map.of(((List<TaskRuntime.TaskItem>) call.getArgument(1)).getFirst().messageId(),
                        new TaskRuntime.TaskItemAppendResult(TaskRuntime.TaskItemAppendStatus.APPENDED)), null));
        var service = new TaskCallSubmissionService(submission, catalog, new TaskItemMapper(), matching, mock(TaskRuntime.class), mock(ProjectDirectory.class));

        service.submit(CALLER, "raw", "task", List.of(new TaskItemRequest("one", "event", Map.of(), 5, 1000L, query)));
        service.submit(CALLER, "raw", "task", List.of(new TaskItemRequest("two", "event", Map.of(), 5, 1000L, query)));
        for (int attempt = 0; attempt < 2; attempt++) {
            assertThatThrownBy(() -> service.submit(CALLER, "raw", "missing", List.of(new TaskItemRequest("x", "event", Map.of(), 5, 1000L, query))))
                    .isInstanceOf(ServerException.class);
        }

        verify(catalog, times(1)).loadTaskAllocationDescriptors(List.of("task"));
        verify(catalog, times(2)).loadTaskAllocationDescriptors(List.of("missing"));
        verify(submission, times(2)).submit(eq("task"), anyList());
    }

    @Test void matchingFailureRejectsCallWithoutSubmission() {
        var submission = mock(TaskCallItemSubmission.class);
        var catalog = mock(TaskResourceCatalog.class);
        var matching = mock(com.xa.mass.workermatching.WorkerMatchingCatalog.class);
        when(catalog.loadTaskAllocationDescriptors(List.of("task"))).thenReturn(Map.of(
                "task", new TaskRuntime.TaskDescriptor("task", "group", TaskRuntime.TaskIdleDisposition.PARK_WHEN_IDLE, Map.of("priority", "0", "maxRetryTimes", "3"), java.util.List.of(new com.xa.mass.kernel.assignment.RefillTarget("any", new com.xa.mass.kernel.assignment.EligibilityQuery(java.util.Map.of()), 100)), null, java.util.Map.of("server.inputOwner", "raw"))));

        when(matching.normalizeQuery(anyString(),any())).thenThrow(new IllegalStateException("unavailable"));
        var service = new TaskCallSubmissionService(submission, catalog, new TaskItemMapper(), matching, mock(TaskRuntime.class), mock(ProjectDirectory.class));
        var item = new TaskItemRequest("id", "event", Map.of(), 5, 1000L, new WorkerQuery("worker.any", Map.of()));
        var beforeSubmission = mock(Runnable.class);
        assertThatThrownBy(() -> service.submitAfterAdmission(CALLER, "raw", "task", List.of(item),
                beforeSubmission)).isInstanceOf(ServerException.class);
        verifyNoInteractions(submission, beforeSubmission);
        verify(matching).normalizeQuery("group", item.workerSelector());
        verifyNoMoreInteractions(matching);
    }

    @Test void matchingAdmissionValidatesOverwrittenInputsAndPersistsTheSelectorWithoutSelection() {
        var submission = mock(TaskCallItemSubmission.class);
        var catalog = mock(TaskResourceCatalog.class);
        var matching = mock(com.xa.mass.workermatching.WorkerMatchingCatalog.class);
        when(matching.normalizeQuery(eq("group"),any())).thenAnswer(call -> call.getArgument(1));

        var descriptor = new TaskRuntime.TaskDescriptor("task", "group", TaskRuntime.TaskIdleDisposition.PARK_WHEN_IDLE, Map.of("priority", "0", "maxRetryTimes", "3"), java.util.List.of(new com.xa.mass.kernel.assignment.RefillTarget("any", new com.xa.mass.kernel.assignment.EligibilityQuery(java.util.Map.of()), 100)), null, java.util.Map.of("server.inputOwner", "raw"));
        when(catalog.loadTaskAllocationDescriptors(List.of("task"))).thenReturn(Map.of("task", descriptor));
        var service = new TaskCallSubmissionService(submission, catalog, new TaskItemMapper(), matching, mock(TaskRuntime.class), mock(ProjectDirectory.class));
        var cn = new WorkerQuery("worker.country", List.of("CN"));
        var malformed = new WorkerQuery("worker.country", List.of("cn"));
        doThrow(new IllegalArgumentException("invalid country")).when(matching).normalizeQuery("group",malformed);
        var bad = new TaskItemRequest("id", "event", Map.of(), 5, 1000L, new WorkerQuery("worker.country", List.of("cn")));
        var good = new TaskItemRequest("id", "event", Map.of(), 5, 1000L, new WorkerQuery("worker.country", List.of("CN")));
        assertThatThrownBy(() -> service.submit(CALLER, "raw", "task", List.of(bad, good))).isInstanceOf(ServerException.class);
        verifyNoInteractions(submission);
        doThrow(new IllegalArgumentException("index disabled")).when(matching).normalizeQuery("group",cn);
        assertThatThrownBy(() -> service.submit(CALLER, "raw", "task", List.of(good))).isInstanceOf(ServerException.class);
        verifyNoInteractions(submission);
        doReturn(cn).when(matching).normalizeQuery("group",cn);
        when(submission.submit(eq("task"), anyList())).thenReturn(new TaskCallItemSubmission.TaskCallSubmissionResult(
                TaskCallItemSubmission.TaskCallSubmissionStatus.SUBMITTED,
                Map.of("id", new TaskRuntime.TaskItemAppendResult(TaskRuntime.TaskItemAppendStatus.APPENDED)), null));
        org.assertj.core.api.Assertions.assertThat(service.submit(CALLER, "raw", "task", List.of(good))).containsExactly("id");
        verify(submission).submit(eq("task"), argThat(items -> items.size() == 1
                && cn.equals(items.getFirst().workerSelector())));
        verify(matching,never()).take(anyString(),anyMap());

    }
    @Test
    void invalidJavaInputsIncludingOverwrittenDuplicatesNeverReachAnOwner() {
        var submission = mock(TaskCallItemSubmission.class);
        var catalog = mock(TaskResourceCatalog.class);
        var service = new TaskCallSubmissionService(submission, catalog, new TaskItemMapper(), org.mockito.Mockito.mock(com.xa.mass.workermatching.WorkerMatchingCatalog.class), mock(TaskRuntime.class), mock(ProjectDirectory.class));
        var valid = new TaskItemRequest("id", "event", Map.of(), 5, 1000L, new WorkerQuery("worker.any", Map.of()));
        var invalid = List.of(
                new TaskItemRequest(" ", "event", Map.of(), 5, 1000L, new WorkerQuery("worker.any", Map.of())),
                new TaskItemRequest("id", " ", Map.of(), 5, 1000L, new WorkerQuery("worker.any", Map.of())),
                new TaskItemRequest("id", "event", null, 5, 1000L, new WorkerQuery("worker.any", Map.of())),
                new TaskItemRequest("id", "event", Map.of(), 11, 1000L, new WorkerQuery("worker.any", Map.of())),
                new TaskItemRequest("id", "event", Map.of(), 5, 0L, new WorkerQuery("worker.any", Map.of())),
                new TaskItemRequest("id", "event", Map.of(), 5, 1000L, null));
        assertThatThrownBy(() -> new WorkerQuery("worker.any", new Object()))
                .isInstanceOf(IllegalArgumentException.class);
        for (var item : invalid) {
            assertThatThrownBy(() -> service.submit(CALLER, "raw", "task", List.of(item, valid)))
                    .isInstanceOf(ServerException.class);
        }
        assertThatThrownBy(() -> service.submit(CALLER, "raw", "task", null)).isInstanceOf(ServerException.class);
        assertThatThrownBy(() -> service.submit(CALLER, "raw", "task", List.of())).isInstanceOf(ServerException.class);
        assertThatThrownBy(() -> service.submit(CALLER, "raw", "task", Collections.nCopies(101, valid)))
                .isInstanceOf(ServerException.class);
        assertThatThrownBy(() -> service.submit(CALLER, "raw", " ", List.of(valid))).isInstanceOf(ServerException.class);
        verifyNoInteractions(submission, catalog);
    }

    @Test
    void unsupportedRuleParametersAreRejectedByMatchingEvenWhenOverwritten() {
        var submission = mock(TaskCallItemSubmission.class);
        var catalog = mock(TaskResourceCatalog.class);
        var matching = mock(com.xa.mass.workermatching.WorkerMatchingCatalog.class);
        when(matching.normalizeQuery(eq("group"),any())).thenAnswer(call -> call.getArgument(1));

        var descriptor = new TaskRuntime.TaskDescriptor("task", "group", TaskRuntime.TaskIdleDisposition.PARK_WHEN_IDLE, Map.of("priority", "0", "maxRetryTimes", "3"), java.util.List.of(new com.xa.mass.kernel.assignment.RefillTarget("any", new com.xa.mass.kernel.assignment.EligibilityQuery(java.util.Map.of()), 100)), null, java.util.Map.of("server.inputOwner", "raw"));
        when(catalog.loadTaskAllocationDescriptors(List.of("task"))).thenReturn(Map.of("task", descriptor));
        var service = new TaskCallSubmissionService(submission, catalog, new TaskItemMapper(), matching, mock(TaskRuntime.class), mock(ProjectDirectory.class));
        var any = new TaskItemRequest("id", "event", Map.of(), 5, 1000L, new WorkerQuery("worker.any", Map.of()));
        for (Map<String, ?> expression : List.of(
                Map.of("worker.test.region", List.of("east", "west")),
                Map.of("country", List.of("CN", "US")))) {
            var selector = new WorkerQuery("worker.any", expression);
            doThrow(new IllegalArgumentException("unsupported")).when(matching).normalizeQuery("group",selector);
            var rejected = new TaskItemRequest("id", "event", Map.of(), 5, 1000L, new WorkerQuery("worker.any", new HashMap<>(expression)));
            assertThatThrownBy(() -> service.submit(CALLER, "raw", "task", List.of(rejected, any))).isInstanceOf(ServerException.class);
            verify(matching).normalizeQuery("group",selector);
        }
        verifyNoInteractions(submission);
        verify(matching,never()).take(anyString(),anyMap());

    }

    @Test
    void invalidJavaResultQueriesNeverReachAnOwner() {
        var runtime = mock(TaskRuntime.class);
        var catalog = mock(TaskResourceCatalog.class);
        var service = new TaskDataService(runtime, catalog, new TaskItemMapper(),
                mock(TaskItemScoreBandCore.class), new TaskItemOutcomeProperties(Map.of()), mock(com.xa.mass.workermatching.WorkerMatchingCatalog.class), mock(com.xa.mass.kernel.score.TaskScoreBandCore.class), new com.xa.mass.server.operation.OperationGuard(), com.xa.mass.server.testsupport.TaskRetentionFixtures.results(runtime, catalog, mock(com.xa.mass.kernel.score.TaskScoreBandCore.class), new com.xa.mass.server.operation.OperationGuard()),
                mock(ProjectDirectory.class));
        var cases = new ArrayList<List<String>>();
        cases.add(null);
        cases.add(List.of());
        cases.add(Collections.singletonList(null));
        cases.add(List.of(" "));
        cases.add(Collections.nCopies(1001, "id"));
        for (var ids : cases) {
            assertThatThrownBy(() -> service.loadTaskItemResults(CALLER, "task", ids)).isInstanceOf(ServerException.class);
        }
        assertThatThrownBy(() -> service.loadTaskItemResults(CALLER, null, List.of("id")))
                .isInstanceOf(ServerException.class);
        verifyNoInteractions(runtime, catalog);
    }
}
