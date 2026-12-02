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
import org.junit.jupiter.api.Test;

class TaskResultExecutionObservationTest {

    @Test
    void emitsExecutionSucceededAndFailedTracepointsWithMessageEventNameAndBackwardCompatFallback() {
        var taskEvents = mock(TaskItemResultEvents.class);
        var workerEvents = mock(WorkerExecutionResultEvents.class);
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
        policy.handleSuccess(List.of(okReport));

        var failReportWithEvent = DeliveryReport.create(
                DeliveryEndpoint.WORKER,
                "w-2",
                DeliveryEndpoint.TASK,
                "task.failure",
                "500",
                "{}",
                codec.encode(new ResultContext("t-1", "m-2", "w-2", "g-1", 1002L, "app.check"))
        );
        var failReportLegacy = DeliveryReport.create(
                DeliveryEndpoint.WORKER,
                "w-3",
                DeliveryEndpoint.TASK,
                "task.failure",
                "500",
                "{}",
                codec.encode(new ResultContext("t-1", "m-3", "w-3", "g-1", 1003L))
        );
        policy.handleFailure(List.of(failReportWithEvent, failReportLegacy));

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
