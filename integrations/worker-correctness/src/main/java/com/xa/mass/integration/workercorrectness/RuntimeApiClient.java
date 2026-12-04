package com.xa.mass.integration.workercorrectness;

import com.xa.mass.client.Rpc;
import com.xa.mass.client.RuntimeClient;
import java.net.URI;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class RuntimeApiClient implements AutoCloseable {
    private static final Duration DIRECT_CALL_WAIT = Duration.ofSeconds(10);
    private final RuntimeClient runtime;
    private final Duration requestTimeout;
    private final Map<String, String> rpcTaskIds = new LinkedHashMap<>();

    RuntimeApiClient(URI baseUrl, Duration requestTimeout) {
        this.runtime = openFixtureClient(baseUrl, requestTimeout);
        this.requestTimeout = requestTimeout;
    }

    static RuntimeClient openFixtureClient(URI baseUrl, Duration requestTimeout) {
        return new RuntimeClient(baseUrl, "xak_dev_1000", requestTimeout);
    }

    @Override public void close() {
        runtime.close();
    }

    Map<String, String> previewWorkerIdentities(String workerGroupId) {
        Map<String, Object> response = runtime.operations().runtimeWorkerPreview(workerGroupId, 100);
        Object unreadable = response.get("unreadableCount");
        if (!(unreadable instanceof Number)
                || ((Number) unreadable).intValue() != 0) {
            throw new IllegalStateException(
                    "Worker Runtime preview contains unreadable descriptors"
            );
        }
        Object rawWorkers = response.get("workers");
        if (!(rawWorkers instanceof List<?> workers)) {
            throw new IllegalStateException(
                    "Worker Runtime preview workers must be an array"
            );
        }
        Map<String, String> identities = new LinkedHashMap<>();
        for (Object rawWorker : workers) {
            Map<String, Object> worker = objectMap(
                    rawWorker,
                    "Worker Runtime preview worker"
            );
            if (!workerGroupId.equals(worker.get("workerGroupId"))
                    || !(worker.get("workerId") instanceof String workerId)
                    || workerId.isBlank()) {
                throw new IllegalStateException(
                        "Worker Runtime preview identity is invalid"
                );
            }
            Map<String, Object> properties = objectMap(
                    worker.get("workerProperties"),
                    "Worker Runtime preview properties"
            );
            if (properties.isEmpty()) {
                // Identity can precede the first observation; inventory awaits its Lab coordinate.
                continue;
            }
            Object rawInventoryKey = properties.get("labInventoryKey");
            Object rawInventoryLine = properties.get("labInventoryLine");
            if (!(rawInventoryKey instanceof String inventoryKey)
                    || inventoryKey.isBlank()
                    || !(rawInventoryLine instanceof String line)
                    || !line.matches("[1-9][0-9]?|100")) {
                throw new IllegalStateException(
                        "Worker Runtime preview has no Lab inventory coordinate"
                );
            }
            String labWorkerKey = inventoryKey + ":" + line;
            if (identities.putIfAbsent(labWorkerKey, workerId) != null) {
                throw new IllegalStateException(
                        "Worker Runtime preview has duplicate labWorkerKey"
                );
            }
        }
        return Collections.unmodifiableMap(identities);
    }

    Map<String, String> observeNetwork(
            String endpointManagerId,
            List<String> workerIds
    ) {
        Map<String, Object> response = runtime.operations().observeNetwork(endpointManagerId, workerIds, requestTimeout);
        Map<String, Object> rawStates = objectMap(
                response.get("statesByWorkerId"),
                "statesByWorkerId"
        );
        Map<String, String> states = new LinkedHashMap<>();
        rawStates.forEach((workerId, value) -> {
            if (!(value instanceof String state)) {
                throw new IllegalStateException(
                        "Network state must be a string"
                );
            }
            states.put(workerId, state);
        });
        return Collections.unmodifiableMap(states);
    }

    DirectCallOutcome callWorkers(
            String endpointManagerId,
            String workerGroupId,
            List<String> workerIds,
            String messageType
    ) {
        Map<String, String> workerPayloads = new LinkedHashMap<>();
        workerIds.forEach(workerId -> workerPayloads.put(workerId, "null"));
        return decodeDirectCall(runtime.operations().callWorkers(endpointManagerId, workerGroupId,
                workerPayloads, messageType, DIRECT_CALL_WAIT));
    }

    TargetOutcome callAdapter(
            String endpointManagerId,
            String messageType,
            String opaquePayload
    ) {
        DirectCallOutcome call = decodeDirectCall(runtime.operations().callAdapter(endpointManagerId,
                messageType, opaquePayload, DIRECT_CALL_WAIT, requestTimeout));
        TargetOutcome target = call.results().get(endpointManagerId);
        if (target == null || call.results().size() != 1) {
            throw new IllegalStateException(
                    "Adapter Direct Call result identities do not match"
            );
        }
        return target;
    }

    Map<String, Rpc.Result> callItems(String workerGroupId, List<Rpc.Item> items, long waitTimeoutMillis) {
        return runtime.rpc().call(rpcTaskId(workerGroupId), items, Duration.ofMillis(waitTimeoutMillis), requestTimeout);
    }

    void prepareRpcTask(String group) {
        rpcTaskIds.put(group, runtime.rpc().prepare("scenario-workers", group, null, null));
    }

    private String rpcTaskId(String group) {
        String id = rpcTaskIds.get(group);
        if (id == null) {
            throw new IllegalStateException("RPC Task has not been prepared for group: " + group);
        }
        return id;
    }

    private DirectCallOutcome decodeDirectCall(Map<String, Object> response) {
        Object rawStatus = response.get("status");
        if (!(rawStatus instanceof String status)) {
            throw new IllegalStateException(
                    "Direct Call response requires status"
            );
        }
        Map<String, Object> rawResults = objectMap(
                response.get("results"),
                "Direct Call results"
        );
        Map<String, TargetOutcome> results = new LinkedHashMap<>();
        rawResults.forEach((targetId, rawTarget) -> {
            Map<String, Object> target = objectMap(
                    rawTarget,
                    "Direct Call target"
            );
            results.put(targetId, new TargetOutcome(
                    optionalString(target.get("status")),
                    optionalString(target.get("messageType")),
                    optionalString(target.get("diagnosticCode")),
                    optionalString(target.get("opaqueResultPayload"))
            ));
        });
        return new DirectCallOutcome(
                status,
                Collections.unmodifiableMap(results)
        );
    }

    static Map<String, Object> objectMap(Object value, String name) {
        if (!(value instanceof Map<?, ?> raw)) {
            throw new IllegalStateException(name + " must be an object");
        }
        Map<String, Object> copied = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            if (!(entry.getKey() instanceof String key)) {
                throw new IllegalStateException(
                        name + " keys must be strings"
                );
            }
            copied.put(key, entry.getValue());
        }
        return copied;
    }

    private static String optionalString(Object value) {
        return value instanceof String text ? text : null;
    }

    record DirectCallOutcome(
            String status,
            Map<String, TargetOutcome> results
    ) {
    }

    record TargetOutcome(
            String status,
            String messageType,
            String diagnosticCode,
            String opaqueResultPayload
    ) {

        boolean successful() {
            return "observed".equals(status)
                    && ("platform.worker.command.succeeded".equals(messageType)
                    || "platform.adapter.command.succeeded".equals(messageType))
                    && opaqueResultPayload != null;
        }
    }
}
