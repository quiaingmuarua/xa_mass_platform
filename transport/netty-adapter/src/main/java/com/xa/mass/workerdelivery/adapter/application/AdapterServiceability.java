package com.xa.mass.workerdelivery.adapter.application;

import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.ADAPTER_WORKER_CONNECTION_CHANGED;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.ADAPTER_WORKER_DELIVERY_EXPIRED;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.ADAPTER;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.KERNEL;

import com.xa.mass.workerdelivery.json.Jsons;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryReport;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/** Shared encoding and input checks. Only the owning Adapter can observe a route transition. */
public final class AdapterServiceability {
    public static final String PROPERTIES_QUERY_EVENT = "platform.adapter.worker-properties.query";
    public static final String CONNECTION_SNAPSHOT_EVENT = "platform.adapter.worker-connections.snapshot";
    public static final int MAX_WORKER_IDS = 100;
    private static final String EVIDENCE_FORWARD = "worker-serviceability-evidence:v1";

    private AdapterServiceability() {}

    public static DeliveryReport connectionChanged(String adapterId, String workerId,
                                                   WorkerConnectionState state, long observedAtMillis) {
        if (state != WorkerConnectionState.CONNECTED && state != WorkerConnectionState.DISCONNECTED) {
            throw new IllegalArgumentException("A route transition requires a known state");
        }
        return DeliveryReport.create(ADAPTER, adapterId, KERNEL, ADAPTER_WORKER_CONNECTION_CHANGED, "",
                Jsons.toJson(Map.of("workerId", workerId, "state", state.name(), "observedAtMillis", observedAtMillis)),
                EVIDENCE_FORWARD);
    }

    static DeliveryReport deliveryExpired(String adapterId, String workerId, long observedAtMillis) {
        return DeliveryReport.create(ADAPTER, adapterId, KERNEL, ADAPTER_WORKER_DELIVERY_EXPIRED, "",
                Jsons.toJson(Map.of("workerId", workerId, "observedAtMillis", observedAtMillis)), EVIDENCE_FORWARD);
    }

    public static List<String> parseWorkerIds(String payload) {
        Map<String, Object> parsed;
        try {
            parsed = Jsons.parseObject(payload);
        } catch (RuntimeException malformed) {
            throw new InvalidPayload("Adapter event requires a JSON object");
        }
        if (parsed.size() != 1 || !(parsed.get("workerIds") instanceof List<?> ids)) {
            throw new InvalidPayload("Expected only a workerIds array");
        }
        return requireWorkerIds(ids);
    }

    public static List<String> requireWorkerIds(List<?> ids) {
        if (ids == null || ids.isEmpty() || ids.size() > MAX_WORKER_IDS) {
            throw new InvalidPayload("workerIds must contain between 1 and 100 entries");
        }
        var unique = new LinkedHashSet<String>();
        for (Object value : ids) {
            if (!(value instanceof String id) || id.isBlank()) {
                throw new InvalidPayload("workerIds must contain non-blank strings");
            }
            if (!unique.add(id)) throw new InvalidPayload("workerIds must be unique");
        }
        return List.copyOf(unique);
    }

    public static String snapshotPayload(Map<String, WorkerConnectionState> states) {
        var encoded = new LinkedHashMap<String, String>();
        states.forEach((id, state) -> encoded.put(id, state.name()));
        return Jsons.toJson(Map.of("stateByWorkerId", encoded));
    }

    /** Keep malformed input distinct from failures inside an Adapter handler. */
    public static final class InvalidPayload extends IllegalArgumentException {
        public InvalidPayload(String message) {
            super(message);
        }
    }
}
