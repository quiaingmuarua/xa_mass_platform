package com.xa.mass.server.task.call;

import com.xa.mass.kernel.assignment.RefillTarget;
import com.xa.mass.kernel.assignment.WorkerQuery;

import com.xa.mass.server.task.call.TaskCallSubmissionService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.xa.mass.kernel.task.TaskCallItemSubmission;
import com.xa.mass.kernel.task.TaskCallItemSubmission.TaskCallSubmissionResult;
import com.xa.mass.kernel.task.TaskCallItemSubmission.TaskCallSubmissionStatus;
import com.xa.mass.kernel.task.TaskResourceCatalog;
import com.xa.mass.kernel.task.TaskRuntime;
import com.xa.mass.kernel.task.TaskRuntime.TaskDescriptor;
import com.xa.mass.kernel.task.TaskRuntime.TaskIdleDisposition;
import com.xa.mass.kernel.task.TaskRuntime.TaskItem;
import com.xa.mass.kernel.task.TaskRuntime.TaskItemAppendResult;
import com.xa.mass.kernel.task.TaskRuntime.TaskItemAppendStatus;
import com.xa.mass.kernel.task.TaskRuntime.TaskItemResult;
import com.xa.mass.server.api.v1.contract.task.TaskItemRequest;
import com.xa.mass.server.api.v1.contract.task.TaskRpcCallRequest;
import com.xa.mass.server.api.v1.contract.task.TaskItemResultResponse;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.task.TaskItemMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.web.context.request.async.DeferredResult;

class TaskRpcCallServiceTest {
    private static final com.xa.mass.server.task.access.TaskCaller CALLER = com.xa.mass.server.testing.TaskCallers.caller("proof", "admin");

    @Test
    void batchReturnsSucceededFailedAndNotObservedWithoutReadingItemState() {
        TaskCallItemSubmission submission = mock(TaskCallItemSubmission.class);
        TaskRuntime taskRuntime = mock(TaskRuntime.class);
        TaskRpcProperties properties = properties(10);
        TaskRpcWaitRegistry registry = new TaskRpcWaitRegistry(properties);
        when(submission.submit(eq("task-1"), anyList()))
                .thenReturn(submitted(
                        "message-1",
                        "message-2",
                        "message-3"
                ));
        var loaded = new LinkedHashMap<String, TaskItemResult>();
        loaded.put(
                "message-1",
                TaskItemResult.succeeded("{\"valid\":true}")
        );
        loaded.put("message-2", TaskItemResult.failed());
        loaded.put("message-3", null);
        when(taskRuntime.takeTaskItemResults(
                "task-1",
                List.of("message-1", "message-2", "message-3")
        )).thenReturn(loaded);

        DeferredResult<Map<String, TaskItemResultResponse>> deferred =
                service(submission, taskRuntime, registry, properties).call(CALLER, "raw",
                        "task-1",
                        new TaskRpcCallRequest(
                                List.of(
                                        item("message-1", Map.of("n", 1)),
                                        item("message-2", Map.of("n", 2)),
                                        item("message-3", Map.of("n", 3))
                                ),
                                1_000L
                        )
                );
        registry.shutdown();

        Map<String, TaskItemResultResponse> response = result(deferred);
        assertThat(response.get("message-1").status()
                .wireValue()).isEqualTo("succeeded");
        assertThat(response.get("message-2").status()
                .wireValue()).isEqualTo("failed");
        assertThat(response.get("message-3").status()
                .wireValue()).isEqualTo("not_observed");
        verify(taskRuntime, never()).loadTaskItems(anyString(), anyList());
    }

    @Test
    void allObservedBatchReturnsOkAndUsesOneServerTimestamp() {
        TaskCallItemSubmission submission = mock(TaskCallItemSubmission.class);
        TaskRuntime taskRuntime = mock(TaskRuntime.class);
        TaskRpcProperties properties = properties(10);
        TaskRpcWaitRegistry registry = new TaskRpcWaitRegistry(properties);
        when(submission.submit(eq("task-1"), anyList()))
                .thenReturn(submitted("message-1", "message-2"));
        when(taskRuntime.takeTaskItemResults(
                "task-1",
                List.of("message-1", "message-2")
        )).thenReturn(Map.of(
                "message-1", TaskItemResult.succeeded("one"),
                "message-2", TaskItemResult.succeeded("two")
        ));

        DeferredResult<Map<String, TaskItemResultResponse>> deferred =
                service(submission, taskRuntime, registry, properties).call(CALLER, "raw",
                        "task-1",
                        new TaskRpcCallRequest(
                                List.of(
                                        item("message-1", Map.of("n", 1)),
                                        item("message-2", Map.of("n", 2))
                                ),
                                1_000L
                        )
                );

        assertThat(result(deferred)).hasSize(2);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<TaskItem>> items = ArgumentCaptor.forClass(
                List.class
        );
        verify(submission).submit(eq("task-1"), items.capture());
        assertThat(items.getValue())
                .extracting(TaskItem::createdAtMillis)
                .containsOnly(1_000L);
        assertThat(items.getValue())
                .extracting(TaskItem::expireAtMillis)
                .containsOnly(2_000L);
        registry.shutdown();
    }

    @Test
    void duplicateMessageIdKeepsTheLatestItem() {
        TaskCallItemSubmission submission = mock(TaskCallItemSubmission.class);
        TaskRuntime taskRuntime = mock(TaskRuntime.class);
        TaskRpcProperties properties = properties(10);
        TaskRpcWaitRegistry registry = new TaskRpcWaitRegistry(properties);
        when(submission.submit(eq("task-1"), anyList()))
                .thenReturn(submitted("message-1"));
        when(taskRuntime.takeTaskItemResults(
                "task-1",
                List.of("message-1")
        )).thenReturn(Map.of(
                "message-1",
                TaskItemResult.succeeded("done")
        ));

        service(submission, taskRuntime, registry, properties).call(CALLER, "raw",
                "task-1",
                new TaskRpcCallRequest(
                        List.of(
                                item("message-1", Map.of("value", "old")),
                                item("message-1", Map.of("value", "new"))
                        ),
                        1_000L
                )
        );

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<TaskItem>> items = ArgumentCaptor.forClass(
                List.class
        );
        verify(submission).submit(eq("task-1"), items.capture());
        assertThat(items.getValue()).singleElement().satisfies(item ->
                assertThat(item.payload()).containsEntry("value", "new")
        );
        registry.shutdown();
    }

    @Test
    void waiterCapacityReturnsAcceptedAfterSubmission() {
        TaskCallItemSubmission submission = mock(TaskCallItemSubmission.class);
        TaskRuntime taskRuntime = mock(TaskRuntime.class);
        TaskRpcProperties properties = properties(1);
        TaskRpcWaitRegistry registry = new TaskRpcWaitRegistry(properties);
        when(submission.submit(anyString(), anyList()))
                .thenAnswer(invocation -> {
                    List<TaskItem> items = invocation.getArgument(1);
                    return submitted(items.get(0).messageId());
                });
        when(taskRuntime.takeTaskItemResults(
                anyString(),
                anyList()
        )).thenReturn(Map.of());
        TaskRpcCallService service = service(
                submission,
                taskRuntime,
                registry,
                properties
        );

        DeferredResult<Map<String, TaskItemResultResponse>> first =
                service.call(CALLER, "raw",
                        "task-1",
                        new TaskRpcCallRequest(
                                List.of(item("message-1", Map.of())),
                                1_000L
                        )
                );
        DeferredResult<Map<String, TaskItemResultResponse>> second =
                service.call(CALLER, "raw",
                        "task-2",
                        new TaskRpcCallRequest(
                                List.of(item("message-2", Map.of())),
                                1_000L
                        )
                );

        assertThat(first.hasResult()).isFalse();
        assertThat(result(second).get("message-2").status()
                .wireValue()).isEqualTo("not_observed");
        assertThat(registry.waiterCount()).isOne();
        assertThat(registry.pendingObservationCount()).isOne();
        verify(submission).submit(eq("task-2"), anyList());
        registry.shutdown();
    }

    @Test
    void pendingObservationCapacityPreservesImmediateSuccesses() {
        TaskCallItemSubmission submission = mock(TaskCallItemSubmission.class);
        TaskRuntime taskRuntime = mock(TaskRuntime.class);
        TaskRpcProperties properties = properties(10, 1);
        TaskRpcWaitRegistry registry = new TaskRpcWaitRegistry(properties);
        assertThat(registry.tryRegister(
                "capacity-task",
                List.of("capacity-message"),
                Map.of(),
                new DeferredResult<>(1_000L)
        )).isTrue();
        when(submission.submit(eq("task-1"), anyList()))
                .thenReturn(submitted("message-1", "message-2"));
        var loaded = new LinkedHashMap<String, TaskItemResult>();
        loaded.put("message-1", TaskItemResult.succeeded("observed"));
        loaded.put("message-2", null);
        when(taskRuntime.takeTaskItemResults(
                "task-1",
                List.of("message-1", "message-2")
        )).thenReturn(loaded);

        DeferredResult<Map<String, TaskItemResultResponse>> deferred =
                service(submission, taskRuntime, registry, properties).call(CALLER, "raw",
                        "task-1",
                        new TaskRpcCallRequest(
                                List.of(
                                        item("message-1", Map.of()),
                                        item("message-2", Map.of())
                                ),
                                1_000L
                        )
                );

        Map<String, TaskItemResultResponse> response = result(deferred);
        assertThat(response.get("message-1").status()
                .wireValue()).isEqualTo("succeeded");
        assertThat(response.get("message-2").status()
                .wireValue()).isEqualTo("not_observed");
        assertThat(registry.waiterCount()).isOne();
        assertThat(registry.pendingObservationCount()).isOne();
        registry.shutdown();
    }

    @Test
    void stoppingRegistryReturnsAcceptedAfterSubmission() {
        TaskCallItemSubmission submission = mock(TaskCallItemSubmission.class);
        TaskRuntime taskRuntime = mock(TaskRuntime.class);
        TaskRpcProperties properties = properties(10);
        TaskRpcWaitRegistry registry = new TaskRpcWaitRegistry(properties);
        registry.shutdown();
        when(submission.submit(eq("task-1"), anyList()))
                .thenReturn(submitted("message-1"));
        when(taskRuntime.takeTaskItemResults(
                "task-1",
                List.of("message-1")
        )).thenReturn(Map.of());

        DeferredResult<Map<String, TaskItemResultResponse>> deferred =
                service(submission, taskRuntime, registry, properties).call(CALLER, "raw",
                        "task-1",
                        new TaskRpcCallRequest(
                                List.of(item("message-1", Map.of())),
                                1_000L
                        )
                );

        assertThat(result(deferred).get("message-1").status()
                .wireValue()).isEqualTo("not_observed");
        verify(submission).submit(eq("task-1"), anyList());
    }

    @Test
    void immediateResultsReturnOkEvenWhenRegistryIsFull() {
        TaskCallItemSubmission submission = mock(TaskCallItemSubmission.class);
        TaskRuntime taskRuntime = mock(TaskRuntime.class);
        TaskRpcProperties properties = properties(1);
        TaskRpcWaitRegistry registry = new TaskRpcWaitRegistry(properties);
        assertThat(registry.tryRegister(
                "capacity-task",
                List.of("capacity-message"),
                Map.of(),
                new DeferredResult<>(1_000L)
        )).isTrue();
        when(submission.submit(eq("task-1"), anyList()))
                .thenReturn(submitted("message-1"));
        when(taskRuntime.takeTaskItemResults(
                "task-1",
                List.of("message-1")
        )).thenReturn(Map.of(
                "message-1",
                TaskItemResult.succeeded("observed")
        ));

        DeferredResult<Map<String, TaskItemResultResponse>> deferred =
                service(submission, taskRuntime, registry, properties).call(CALLER, "raw",
                        "task-1",
                        new TaskRpcCallRequest(
                                List.of(item("message-1", Map.of())),
                                1_000L
                        )
                );

        assertThat(result(deferred).get("message-1").status()
                .wireValue()).isEqualTo("succeeded");
        assertThat(registry.waiterCount()).isOne();
        assertThat(registry.pendingObservationCount()).isOne();
        registry.shutdown();
    }

    @Test
    void submissionFailuresMapToExistingServerErrors() {
        Map<TaskCallSubmissionStatus, ServerErrorCode> expected = Map.of(
                TaskCallSubmissionStatus.NOT_FOUND,
                ServerErrorCode.TASK_NOT_FOUND,
                TaskCallSubmissionStatus.CLOSED,
                ServerErrorCode.TASK_STATE_CONFLICT,
                TaskCallSubmissionStatus.STALE,
                ServerErrorCode.TASK_STATE_CONFLICT,
                TaskCallSubmissionStatus.INVALID,
                ServerErrorCode.INVALID_TASK_DATA_REQUEST,
                TaskCallSubmissionStatus.RETRYABLE,
                ServerErrorCode.TASK_DATA_UNAVAILABLE
        );

        for (var entry : expected.entrySet()) {
            TaskCallItemSubmission submission =
                    mock(TaskCallItemSubmission.class);
            TaskRuntime taskRuntime = mock(TaskRuntime.class);
            TaskRpcProperties properties = properties(10);
            TaskRpcWaitRegistry registry = new TaskRpcWaitRegistry(properties);
            when(submission.submit(eq("task-1"), anyList()))
                    .thenReturn(new TaskCallSubmissionResult(
                            entry.getKey(),
                            Map.of(),
                            "rejected"
                    ));
            TaskRpcCallService service = service(
                    submission,
                    taskRuntime,
                    registry,
                    properties
            );

            assertThatThrownBy(() -> service.call(CALLER, "raw",
                    "task-1",
                    new TaskRpcCallRequest(
                            List.of(item("message-1", Map.of())),
                            1_000L
                    )
            )).isInstanceOfSatisfying(ServerException.class, error ->
                    assertThat(error.errorCode()).isEqualTo(entry.getValue())
            );
            verify(taskRuntime, never()).takeTaskItemResults(
                    anyString(),
                    anyList()
            );
            registry.shutdown();
        }
    }

    @Test
    void explicitWorkerSelectorIsPersistedWithTheSubmittedItem() {
        TaskCallItemSubmission submission = mock(TaskCallItemSubmission.class);
        TaskRuntime taskRuntime = mock(TaskRuntime.class);
        TaskRpcProperties properties = properties(10);
        TaskRpcWaitRegistry registry = new TaskRpcWaitRegistry(properties);
        when(submission.submit(eq("task-1"), anyList()))
                .thenReturn(submitted("message-1"));
        when(taskRuntime.takeTaskItemResults(
                "task-1",
                List.of("message-1")
        )).thenReturn(Map.of(
                "message-1",
                TaskItemResult.succeeded("opaque")
        ));

        service(
                submission,
                taskRuntime,
                registry,
                properties
        ).call(CALLER, "raw",
                "task-1",
                new TaskRpcCallRequest(
                        List.of(new TaskItemRequest(
                                "message-1",
                                "event",
                                Map.of(),
                                5,
                                1_000L,
                                new WorkerQuery("worker.any", Map.of(
                                        "workerId",
                                        List.of("worker-b", "worker-a")
                                ))
                        )),
                        1_000L
                )
        );

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<TaskItem>> items = ArgumentCaptor.forClass(
                List.class
        );
        verify(submission).submit(eq("task-1"), items.capture());
        assertThat(items.getValue()).singleElement().satisfies(item ->
                assertThat(item.workerSelector().input()).isEqualTo(Map.of("workerId",List.of("worker-b","worker-a")))
        );
        registry.shutdown();
    }

    @Test
    void malformedWorkerSelectorIsRejectedBeforeTaskItemSubmission() {
        TaskCallItemSubmission submission = mock(TaskCallItemSubmission.class);
        TaskRuntime taskRuntime = mock(TaskRuntime.class);
        TaskRpcProperties properties = properties(10);
        TaskRpcWaitRegistry registry = new TaskRpcWaitRegistry(properties);

        assertThatThrownBy(() -> service(
                submission,
                taskRuntime,
                registry,
                properties
        ).call(CALLER, "raw",
                "task-1",
                new TaskRpcCallRequest(
                        List.of(new TaskItemRequest(
                                "message-1",
                                "event",
                                Map.of(),
                                5,
                                1_000L,
                                WorkerQuery.parse(Map.of("workerId", "worker"))
                        )),
                        1_000L
                )
        )).isInstanceOf(IllegalArgumentException.class);
        verify(submission, never()).submit(anyString(), anyList());
        registry.shutdown();
    }

    @Test
    void observesOnlyAuthorizedAndConfirmedSubmissions() throws Exception {
        var submission = mock(TaskCallItemSubmission.class);
        var runtime = mock(TaskRuntime.class);
        var properties = properties(1);
        var registry = new TaskRpcWaitRegistry(properties);
        var calls = service(submission, runtime, registry, properties);
        var admitted = new java.util.ArrayList<TaskRpcCallService.Observation>();
        var observed = new java.util.ArrayList<TaskItemResultResponse>();
        assertThatThrownBy(() -> calls.submitObservedItem(CALLER, "other", "task-1",
                item("forbidden", Map.of()), admitted::add, observed::add))
                .isInstanceOf(ServerException.class);
        assertThat(admitted).isEmpty();
        verify(submission, never()).submit(anyString(), anyList());
        when(submission.submit(eq("task-1"), anyList()))
                .thenThrow(new IllegalStateException("unknown outcome"))
                .thenReturn(submitted("cancelled"), submitted("early"));
        assertThatThrownBy(() -> calls.submitObservedItem(CALLER, "raw", "task-1",
                item("unknown", Map.of()), admitted::add, observed::add))
                .isInstanceOf(ServerException.class);
        assertThat(admitted).hasSize(1);
        calls.submitObservedItem(CALLER, "raw", "task-1", item("cancelled", Map.of()),
                TaskRpcCallService.Observation::close, observed::add);
        calls.submitObservedItem(CALLER, "raw", "task-1", item("early", Map.of()),
                admitted::add, observed::add);
        verify(runtime, never()).takeTaskItemResults(anyString(), anyList());
        when(runtime.takeTaskItemResults("task-1", List.of("early")))
                .thenReturn(Map.of("early", TaskItemResult.succeeded("stored")));
        var batch = registry.takeDueBatch(256);
        assertThat(batch).containsExactly(new TaskRpcWaitRegistry.ProbeRequest("task-1", "early"));
        new TaskRpcResultProbe(runtime, registry, properties).probe(batch);
        assertThat(observed).containsExactly(TaskItemResultResponse.succeeded("stored"));
        admitted.forEach(TaskRpcCallService.Observation::close);
        registry.shutdown();
    }

    private static TaskRpcCallService service(
            TaskCallItemSubmission submission,
            TaskRuntime taskRuntime,
            TaskRpcWaitRegistry registry,
            TaskRpcProperties properties
    ) {
        TaskResourceCatalog taskCatalog = mock(TaskResourceCatalog.class);
        when(taskCatalog.loadTaskAllocationDescriptors(anyList()))
                .thenAnswer(invocation -> {
                    List<String> taskIds = invocation.getArgument(0);
                    var descriptors = new LinkedHashMap<
                            String,
                            TaskDescriptor
                            >();
                    taskIds.forEach(taskId -> descriptors.put(
                            taskId,
                            callableDescriptor(taskId)
                    ));
                    return descriptors;
                });
        TaskItemMapper taskItems = mock(TaskItemMapper.class);
        when(taskItems.nowMillis()).thenReturn(1_000L);
        when(taskItems.callItem(
                any(TaskItemRequest.class), eq(1_000L), any(WorkerQuery.class))).thenAnswer(invocation -> new TaskItemMapper().callItem(
                invocation.getArgument(0),
                invocation.getArgument(1), invocation.getArgument(2)));
        var matching=mock(com.xa.mass.workermatching.WorkerMatchingCatalog.class);
        when(matching.normalizeQuery(anyString(),any())).thenAnswer(call -> call.getArgument(1));

        var projects = new com.xa.mass.server.project.ProjectDirectory(
                new com.xa.mass.server.project.ProjectAssemblyProperties(List.of(
                        new com.xa.mass.server.project.ProjectDefinition(
                                "p",
                                List.of(com.xa.mass.server.project.ProjectDefinition.PoolBinding.forGroups("any", List.of("group-1"))),
                                List.of(com.xa.mass.server.project.ProjectDefinition.TargetedBinding.allFunctions(List.of("group-1"))),
                                null))), List.of());
        return new TaskRpcCallService(
                new TaskCallSubmissionService(submission, taskCatalog, taskItems, matching, taskRuntime, projects),
                registry, properties
        );
    }

    private static TaskDescriptor callableDescriptor(String taskId) {
        return new TaskDescriptor(taskId, "group-1", TaskIdleDisposition.PARK_WHEN_IDLE, Map.of(
                        "priority", "0",
                        "maxRetryTimes", "3"
                ), java.util.List.of(new com.xa.mass.kernel.assignment.RefillTarget("any", new com.xa.mass.kernel.assignment.EligibilityQuery(java.util.Map.of()), 100)), null, java.util.Map.of("server.inputOwner", "raw"));
    }

    private static TaskItemRequest item(
            String messageId,
            Map<String, Object> payload
    ) {
        return new TaskItemRequest(
                messageId,
                "event",
                payload,
                5,
                1_000L,
                new WorkerQuery("worker.any", Map.of())
        );
    }

    private static TaskCallSubmissionResult submitted(String... messageIds) {
        var results = new LinkedHashMap<String, TaskItemAppendResult>();
        for (String messageId : messageIds) {
            results.put(
                    messageId,
                    new TaskItemAppendResult(TaskItemAppendStatus.APPENDED)
            );
        }
        return new TaskCallSubmissionResult(
                TaskCallSubmissionStatus.SUBMITTED,
                results,
                null
        );
    }

    @SuppressWarnings("unchecked")
    private static Map<String, TaskItemResultResponse> result(
            DeferredResult<Map<String, TaskItemResultResponse>> deferred
    ) {
        return (Map<String, TaskItemResultResponse>) deferred.getResult();
    }

    private static TaskRpcProperties properties(int maxWaiters) {
        return properties(maxWaiters, 100_000);
    }

    private static TaskRpcProperties properties(
            int maxWaiters,
            int maxPendingObservations
    ) {
        return new TaskRpcProperties(java.time.Duration.ofDays(7), 30_000, 60_000, maxWaiters, maxPendingObservations, 256, 50, 100, 250, java.util.Map.of());
    }
}
