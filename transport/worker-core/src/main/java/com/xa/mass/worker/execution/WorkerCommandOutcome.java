package com.xa.mass.worker.execution;

import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.WORKER;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.WORKER_COMMAND_FAILED;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.WORKER_COMMAND_SUCCEEDED;

import com.xa.mass.worker.error.WorkerErrorCode;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryCommand;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryReport;
import java.util.Objects;

public final class WorkerCommandOutcome {

    private final WorkerErrorCode errorCode;
    private final String payload;

    private WorkerCommandOutcome(WorkerErrorCode errorCode, String payload) {
        this.errorCode = errorCode;
        this.payload = Objects.requireNonNull(payload, "payload");
    }

    public static WorkerCommandOutcome succeeded(String payload) {
        return new WorkerCommandOutcome(null, payload);
    }

    public static WorkerCommandOutcome failed(
            WorkerErrorCode errorCode,
            String payload
    ) {
        return new WorkerCommandOutcome(Objects.requireNonNull(errorCode, "errorCode"), payload);
    }

    public boolean isSuccess() {
        return errorCode == null;
    }

    /** The local typed failure, or null for success; not a wire discriminator. */
    public WorkerErrorCode errorCode() {
        return errorCode;
    }

    public String diagnosticCode() {
        return errorCode == null ? "" : Integer.toString(errorCode.code());
    }

    /** Return to the original sender with the Command's opaque correlation intact. */
    public DeliveryReport toReport(String workerId, DeliveryCommand command) {
        return DeliveryReport.fromCommand(command, WORKER, workerId,
                isSuccess() ? WORKER_COMMAND_SUCCEEDED : WORKER_COMMAND_FAILED, diagnosticCode(), payload);
    }

    public String payload() {
        return payload;
    }
}
