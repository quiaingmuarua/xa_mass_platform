package com.xa.mass.kernel.pacer.result;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.xa.mass.kernel.delivery.ResultContextCodec;
import com.xa.mass.kernel.delivery.ResultContextCodec.ResultContext;
import com.xa.mass.kernel.pacer.KernelPacerRuntime.WorkerObservation;
import com.xa.mass.kernel.task.TaskItemResultEvents;
import com.xa.mass.kernel.worker.WorkerExecutionResultEvents;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryReport;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class TaskResultExecutionObservationTest {

    @Test
    void emitsExecutionSucceededAndFailedTracepointsOnlyForTransitionedWorkersWithBackwardCompatFallback() {
        var taskEvents = mock(TaskItemResultEvents.class);
        var workerEvents = mock(WorkerExecutionResultEvents.class);
        when(workerEvents.onTaskSucceeded(eq("g-1"), anyMap(), eq(500_000L)))
                .thenReturn(Set.of("w-1"));
        when(workerEvents.onTaskFailed(eq("g-1"), anyMap(), eq(500_000L)))
                .thenReturn(Set.of("w-2", "w-3"));
        var codec = new ResultContextCodec();
        var observed = new ArrayList<WorkerObservation>();

        var policy = new TaskResultBatchPolicy(
                taskEvents,
                workerEvents,
                () -> 500_000L,
                codec,
                ignored -> {},
                observed::add
        );

        var okReport = DeliveryReport.create(
                DeliveryEndpoint.WORKER,
                "w-1",
                DeliveryEndpoint.TASK,
                "task.result",
                "200",
                "{}",
                codec.encode(new ResultContext("t-1", "m-1", "w-1", "g-1", 1001L, "app.check"))
        );
        var staleDuplicateOk = DeliveryReport.create(
                DeliveryEndpoint.WORKER,
                "w-stale",
                DeliveryEndpoint.TASK,
                "task.result",
                "200",
                "{}",
                codec.encode(new ResultContext("t-1", "m-stale", "w-stale", "g-1", 1099L, "app.check"))
        );
        var spoofedWorkerReport = DeliveryReport.create(
                DeliveryEndpoint.WORKER,
                "other-worker",
                DeliveryEndpoint.TASK,
                "task.result",
                "200",
                "{}",
                codec.encode(new ResultContext("t-1", "m-spoof", "w-spoof", "g-1", 1098L, "app.check"))
        );
        policy.handleSuccess(List.of(okReport, staleDuplicateOk, spoofedWorkerReport));

        var failReportWithEvent = DeliveryReport.create(
                DeliveryEndpoint.WORKER,
                "w-2",
                DeliveryEndpoint.TASK,
                "task.failure",
                "500",
                "{}",
                codec.encode(new ResultContext("t-1", "m-2", "w-2", "g-1", 1002L, "app.check"))
        );
        var failReportLegacyAdapterRejection = DeliveryReport.create(
                DeliveryEndpoint.ADAPTER,
                "adapter-1",
                DeliveryEndpoint.TASK,
                "adapter.command.failed",
                "23002",
                "{}",
                codec.encode(new ResultContext("t-1", "m-3", "w-3", "g-1", 1003L))
        );
        var staleFailDuplicate = DeliveryReport.create(
                DeliveryEndpoint.WORKER,
                "w-4",
                DeliveryEndpoint.TASK,
                "task.failure",
                "500",
                "{}",
                codec.encode(new ResultContext("t-1", "m-4", "w-4", "g-1", 1004L, "app.check"))
        );
        policy.handleFailure(List.of(failReportWithEvent, failReportLegacyAdapterRejection, staleFailDuplicate));

        assertEquals(3, observed.size());
        assertEquals(
                new WorkerObservation("g-1", List.of("w-1"), 500_000L, "app.check", "worker.execution.succeeded"),
                observed.get(0)
        );
        assertEquals(
                new WorkerObservation("g-1", List.of("w-2"), 500_000L, "app.check", "worker.execution.failed"),
                observed.get(1)
        );
        assertEquals(
                new WorkerObservation("g-1", List.of("w-3"), 500_000L, "", "worker.execution.failed"),
                observed.get(2)
        );
    }

    @Test
    void observationSinkExceptionNeverFailsResultConvergence() {
        var taskEvents = mock(TaskItemResultEvents.class);
        var workerEvents = mock(WorkerExecutionResultEvents.class);
        when(workerEvents.onTaskFailed(eq("g-1"), anyMap(), eq(500_000L)))
                .thenReturn(Set.of("w-1"));
        var codec = new ResultContextCodec();
        var policy = new TaskResultBatchPolicy(
                taskEvents,
                workerEvents,
                () -> 500_000L,
                codec,
                ignored -> {},
                obs -> { throw new RuntimeException("sink boom"); }
        );
        var report = DeliveryReport.create(
                DeliveryEndpoint.WORKER,
                "w-1",
                DeliveryEndpoint.TASK,
                "task.failure",
                "500",
                "{}",
                codec.encode(new ResultContext("t-1", "m-1", "w-1", "g-1", 1001L, "app.check"))
        );
        assertDoesNotThrow(() -> policy.handleFailure(List.of(report)));
        verify(workerEvents).onTaskFailed(eq("g-1"), anyMap(), eq(500_000L));
    }
}
