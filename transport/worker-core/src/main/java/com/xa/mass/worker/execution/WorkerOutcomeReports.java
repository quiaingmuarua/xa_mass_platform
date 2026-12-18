package com.xa.mass.worker.execution;

import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.TASK;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.WORKER;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.WORKER_TASK_OUTCOME_OBSERVED;

import com.xa.mass.workerdelivery.protocol.WorkerDeliveryCodec;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryReport;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.TaskOutcomeObservation;
import java.nio.charset.StandardCharsets;

/** Later TASK observations. Retained reporters need only the original forward and Worker send path. */
public final class WorkerOutcomeReports {
    private static final WorkerDeliveryCodec CODEC = new WorkerDeliveryCodec();
    private static final int MAX_REPORT_BYTES = 1_000_000;

    private WorkerOutcomeReports() {}

    /** Returns null if the complete encoded report exceeds the wire limit. */
    public static String encoded(String workerId, String forward, int tag, long time, String payload) {
        return checkedEncoding(report(workerId, forward, tag, time, payload));
    }

    /** Check the same wire limit for an in-process handoff without decoding the frame again. */
    public static DeliveryReport local(String workerId, String forward, int tag, long time, String payload) {
        DeliveryReport report = report(workerId, forward, tag, time, payload);
        return checkedEncoding(report) == null ? null : report;
    }

    private static DeliveryReport report(String workerId, String forward, int tag, long time, String payload) {
        TaskOutcomeObservation observation = new TaskOutcomeObservation(tag, time, payload);
        return DeliveryReport.create(WORKER, workerId, TASK, WORKER_TASK_OUTCOME_OBSERVED, "",
                CODEC.encodeTaskOutcomeObservation(observation), forward);
    }

    private static String checkedEncoding(DeliveryReport report) {
        String encoded = CODEC.encodeDeliveryReport(report);
        return encoded.getBytes(StandardCharsets.UTF_8).length <= MAX_REPORT_BYTES ? encoded : null;
    }
}
