package com.xa.mass.workerdelivery.adapter.application;

import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.ADAPTER_COMMAND_DELIVERY_FAILED;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.ADAPTER_WORKER_DELIVERY_EXPIRED;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.ADAPTER;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.KERNEL;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.TASK;

import com.xa.mass.workerdelivery.json.Jsons;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryCommand;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryReport;
import java.util.Map;

/** Correlation only. Never retain the Command payload or report an uncertain send as an expiry. */
public final class UndeliveredTask {
    private final String workerId;
    private final String forward;
    private final long deadline;

    public UndeliveredTask(String workerId, DeliveryCommand command) {
        this.workerId = workerId;
        this.forward = command.forward();
        this.deadline = command.executeBeforeMillis();
    }

    public long deadline() {
        return deadline;
    }

    public DeliveryReport failure(String adapterId) {
        return DeliveryReport.create(ADAPTER, adapterId, TASK, ADAPTER_COMMAND_DELIVERY_FAILED,
                Integer.toString(WorkerDeliveryAdapterErrorCode.COMMAND_EXPIRED.code()),
                Jsons.toJson(Map.of("workerId", workerId, "reason", "DEADLINE_EXCEEDED")), forward);
    }

    public DeliveryReport evidence(String adapterId, long observedAtMillis) {
        return DeliveryReport.create(ADAPTER, adapterId, KERNEL, ADAPTER_WORKER_DELIVERY_EXPIRED, "",
                Jsons.toJson(Map.of("workerId", workerId, "observedAtMillis", observedAtMillis)),
                "worker-serviceability-evidence:v1");
    }
}
