package com.xa.mass.kernel.pacer.result;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.xa.mass.kernel.delivery.ResultContextCodec;
import com.xa.mass.kernel.task.TaskItemResultEvents;
import com.xa.mass.kernel.worker.WorkerExecutionResultEvents;
import com.xa.mass.kernel.worker.WorkerLeaseReference;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol
        .DeliveryEndpoint;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol
        .DeliveryReport;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class TaskResultBatchPolicyTest {

    @Test
    void publishesGroupedNamedEventsInTheFixedOwnerOrder() {
        List<String> calls = new ArrayList<>();
        List<Map<String, WorkerLeaseReference>> workerBatches =
                new ArrayList<>();
        TaskItemResultEvents taskEvents = new TaskItemResultEvents() {
            @Override
            public void onItemOutcomesObserved(String taskId, List<TaskItemOutcomeObservation> observations) {
                throw new AssertionError("Unexpected observation");
            }

            @Override
            public void onItemsSucceeded(
                    String taskId,
                    Map<String, String> payloadsByMessageId,
                    long observedAtMillis
            ) {
                calls.add("items-succeeded:" + taskId + ":"
                        + payloadsByMessageId + ":" + observedAtMillis);
            }
        };
        WorkerExecutionResultEvents workerEvents =
                new WorkerExecutionResultEvents() {
                    @Override
                    public java.util.Set<String> onTaskSucceeded(
                            String workerGroupId,
                            Map<String, WorkerLeaseReference> leases,
                            long observedAtMillis
                    ) {
                        calls.add("workers-succeeded:" + workerGroupId
                                + ":" + observedAtMillis);
                        workerBatches.add(new LinkedHashMap<>(leases));
                        return leases.keySet();
                    }

                    @Override
                    public java.util.Set<String> onTaskFailed(
                            String workerGroupId,
                            Map<String, WorkerLeaseReference> leases,
                            long observedAtMillis
                    ) {
                        calls.add("workers-failed:" + workerGroupId
                                + ":" + observedAtMillis);
                        workerBatches.add(new LinkedHashMap<>(leases));
                        return leases.keySet();
                    }
                };
        AtomicLong clock = new AtomicLong(1_000);
        TaskResultBatchPolicy policy = new TaskResultBatchPolicy(
                taskEvents,
                workerEvents,
                clock::getAndIncrement,
                new ResultContextCodec()
        );

        policy.handleSuccess(List.of(
                report("200", "first", 11),
                report("3303", "last", 12)
        ));
        policy.handleFailure(List.of(
                report("200", "worker-failure", 13),
                report("23002", "adapter-rejection", 14)
        ));

        assertEquals(List.of(
                "items-succeeded:task-1:{message-1=last}:1000",
                "workers-succeeded:group-1:1001",
                "workers-failed:group-1:1002"
        ), calls);
        assertEquals(List.of(
                Map.of(
                        "worker-1",
                        WorkerLeaseReference.fromEncodedScore(12)
                ),
                Map.of(
                        "worker-1",
                        WorkerLeaseReference.fromEncodedScore(14)
                )
        ), workerBatches);
    }

    @Test
    void storedSuccessEmitsOneNoticePerTaskAndAFailingNoticeNeverStopsRelease() {
        var items = org.mockito.Mockito.mock(TaskItemResultEvents.class);
        var workers = org.mockito.Mockito.mock(WorkerExecutionResultEvents.class);
        List<com.xa.mass.kernel.pacer.KernelPacerRuntime.ResultObservation> notices = new ArrayList<>();
        var policy = new TaskResultBatchPolicy(items, workers, () -> 1_000L, new ResultContextCodec(), notice -> {
            notices.add(notice);
            throw new IllegalStateException("notice consumer failed");
        });

        policy.handleSuccess(List.of(report("200", "first", 11)));

        assertEquals(List.of(new com.xa.mass.kernel.pacer.KernelPacerRuntime.ResultObservation(
                "task-1", List.of("message-1"))), notices);
        org.mockito.Mockito.verify(workers).onTaskSucceeded(
                "group-1", Map.of("worker-1", WorkerLeaseReference.fromEncodedScore(11)), 1_000L);
    }

    @Test
    void aFailedResultStoreEmitsNoNotice() {
        var items = org.mockito.Mockito.mock(TaskItemResultEvents.class);
        org.mockito.Mockito.doThrow(new IllegalStateException("store unavailable")).when(items)
                .onItemsSucceeded(org.mockito.ArgumentMatchers.eq("task-1"), org.mockito.ArgumentMatchers.anyMap(),
                        org.mockito.ArgumentMatchers.anyLong());
        List<com.xa.mass.kernel.pacer.KernelPacerRuntime.ResultObservation> notices = new ArrayList<>();
        var policy = new TaskResultBatchPolicy(items, org.mockito.Mockito.mock(WorkerExecutionResultEvents.class),
                () -> 1_000L, new ResultContextCodec(), notices::add);

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> policy.handleSuccess(List.of(report("200", "first", 11))));

        assertEquals(List.of(), notices);
    }

    @Test
    void dropsMalformedContextAndWrongDestinationWithoutEvents() {
        List<String> calls = new ArrayList<>();
        TaskResultBatchPolicy policy = new TaskResultBatchPolicy(
                recordingTaskEvents(calls),
                recordingWorkerEvents(calls)
        );
        List<DeliveryReport> invalid = List.of(
                DeliveryReport.create(
                        DeliveryEndpoint.WORKER,
                        "worker-1",
                        DeliveryEndpoint.SYSTEM,
                        "extension.worker.test",
                        "",
                        "payload",
                        context(1)
                ),
                DeliveryReport.create(
                        DeliveryEndpoint.WORKER,
                        "worker-1",
                        DeliveryEndpoint.TASK,
                        "platform.worker.command.succeeded",
                        "",
                        "payload",
                        "not-json"
                )
        );

        policy.handleSuccess(invalid);
        policy.handleFailure(invalid);

        assertEquals(List.of(), calls);
    }

    @Test
    void observationsUseOnlyItemEventsAndCheckProducerAndCorrelation() {
        var items = org.mockito.Mockito.mock(TaskItemResultEvents.class);
        var workers = org.mockito.Mockito.mock(WorkerExecutionResultEvents.class);
        var policy = new TaskResultBatchPolicy(items, workers);
        String payload = "{\"tag\":9,\"observedAtMillis\":1001,\"opaqueResultPayload\":\"reply\"}";
        String event = "platform.worker.task-outcome.observed";
        var accepted = DeliveryReport.create(DeliveryEndpoint.WORKER, "worker-1", DeliveryEndpoint.TASK,
                event, "3303", payload, context(1));
        policy.handleObservations(List.of(accepted,
                DeliveryReport.create(DeliveryEndpoint.WORKER, "other-worker", DeliveryEndpoint.TASK,
                        event, "", payload, context(1)),
                DeliveryReport.create(DeliveryEndpoint.ADAPTER, "worker-1", DeliveryEndpoint.TASK,
                        event, "", payload, context(1)),
                DeliveryReport.create(DeliveryEndpoint.WORKER, "worker-1", DeliveryEndpoint.SERVER,
                        event, "", payload, context(1)),
                DeliveryReport.create(DeliveryEndpoint.WORKER, "worker-1", DeliveryEndpoint.TASK,
                        event, "", payload, "corrupt"),
                DeliveryReport.create(DeliveryEndpoint.WORKER, "worker-1", DeliveryEndpoint.TASK,
                        "platform.worker.command.succeeded", "", payload, context(1))));
        org.mockito.Mockito.verify(items).onItemOutcomesObserved("task-1", List.of(
                new TaskItemResultEvents.TaskItemOutcomeObservation("message-1", 9, 1001, "reply")));
        org.mockito.Mockito.verifyNoMoreInteractions(items);
        org.mockito.Mockito.verifyNoInteractions(workers);
    }

    private static TaskItemResultEvents recordingTaskEvents(
            List<String> calls
    ) {
        return new TaskItemResultEvents() {
            @Override
            public void onItemOutcomesObserved(String taskId, List<TaskItemOutcomeObservation> observations) {
                throw new AssertionError("Unexpected observation");
            }

            @Override
            public void onItemsSucceeded(
                    String taskId,
                    Map<String, String> payloadsByMessageId,
                    long observedAtMillis
            ) {
                calls.add("unexpected");
            }
        };
    }

    private static WorkerExecutionResultEvents recordingWorkerEvents(
            List<String> calls
    ) {
        return new WorkerExecutionResultEvents() {
            @Override
            public java.util.Set<String> onTaskSucceeded(
                    String workerGroupId,
                    Map<String, WorkerLeaseReference> leasesByWorkerId,
                    long observedAtMillis
            ) {
                calls.add("unexpected");
                return java.util.Set.of();
            }

            @Override
            public java.util.Set<String> onTaskFailed(
                    String workerGroupId,
                    Map<String, WorkerLeaseReference> leasesByWorkerId,
                    long observedAtMillis
            ) {
                calls.add("unexpected");
                return java.util.Set.of();
            }
        };
    }

    private static DeliveryReport report(
            String diagnosticCode,
            String payload,
            long score
    ) {
        return DeliveryReport.create(
                DeliveryEndpoint.WORKER,
                "worker-1",
                DeliveryEndpoint.TASK,
                "extension.worker.test",
                diagnosticCode,
                payload,
                context(score)
        );
    }

    private static String context(long score) {
        return """
                {"taskId":"task-1","messageId":"message-1",
                 "workerId":"worker-1","workerGroupId":"group-1",
                 "workerLeaseScore":%d}
                """.formatted(score);
    }
}
