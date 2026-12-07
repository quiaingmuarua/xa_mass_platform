package com.xa.mass.integration.androidworkerproof;

import com.xa.mass.workerdelivery.json.Jsons;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

final class AndroidRuntimeApiClient {

    private static final long DIRECT_CALL_WAIT_MILLIS = 10_000L;

    private final JsonHttpClient http;
    private final Map<String, CallStatus> received = new LinkedHashMap<>();
    private final Map<String, String> receivedPayloads = new LinkedHashMap<>();

    AndroidRuntimeApiClient(JsonHttpClient http) {
        this.http = java.util.Objects.requireNonNull(http, "http");
    }

    String networkState(String endpointManagerId, String workerId) {
        return observedState(
                "/api/v1/runtime-view/endpoint-managers/"
                        + segment(endpointManagerId)
                        + "/workers:network-observe",
                workerId,
                "workerNetwork.observe"
        );
    }

    String schedulingState(String workerGroupId, String workerId) {
        return observedState(
                "/api/v1/runtime-view/worker-groups/"
                        + segment(workerGroupId)
                        + "/workers:scheduling-observe",
                workerId,
                "workerScheduling.observe"
        );
    }

    DirectTarget callWorker(
            String endpointManagerId,
            String workerId,
            String messageType,
            String opaquePayload
    ) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("workerGroupId", AndroidWorkerProofConstants.WORKER_GROUP_ID);
        body.put("workerPayloads", Map.of(workerId, opaquePayload));
        body.put("messageType", messageType);
        body.put("waitTimeoutMillis", DIRECT_CALL_WAIT_MILLIS);
        DirectCall call = directCall(endpointManagerId, body);
        if (!call.targets().keySet().equals(Set.of(workerId))) {
            throw identityFailure(
                    "direct-call.worker-identities",
                    "Worker Direct Call result identities do not match",
                    workerId,
                    call.targets().keySet()
            );
        }
        return call.targets().get(workerId);
    }

    DirectTarget callAdapter(
            String endpointManagerId,
            String messageType,
            String opaquePayload
    ) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("messageType", messageType);
        body.put("opaquePayload", opaquePayload);
        body.put("waitTimeoutMillis", DIRECT_CALL_WAIT_MILLIS);
        DirectCall call = directCall(endpointManagerId, body);
        if (!call.targets().keySet().equals(Set.of(endpointManagerId))) {
            throw new ProofFailure(
                    "direct-call.adapter-identities",
                    "Adapter Direct Call result identities do not match"
            );
        }
        return call.targets().get(endpointManagerId);
    }

    String closeCurrentConnection(String endpointManagerId, String workerId) {
        DirectTarget target = callAdapter(
                endpointManagerId,
                AndroidWorkerProofConstants.ADAPTER_CLOSE_CURRENT_EVENT,
                Jsons.toJson(Map.of("workerIds", List.of(workerId)))
        );
        target.requireSuccessful("Adapter close-current");
        Map<String, Object> payload = Jsons.parseObject(
                target.opaqueResultPayload()
        );
        Map<String, Object> outcomes = JsonValues.object(
                payload.get("outcomeByWorkerId"),
                "close-current outcomes"
        );
        if (!outcomes.keySet().equals(Set.of(workerId))
                || !(outcomes.get(workerId) instanceof String outcome)) {
            throw new ProofFailure(
                    "adapter.close-current.contract",
                    "Adapter close-current result is invalid"
            );
        }
        return outcome;
    }

    TaskCall callItem(
            String eventName,
            Map<String, Object> payload,
            Map<String, Object> workerSelector,
            long waitTimeoutMillis
    ) {
        return callItems(
                List.of(new TaskItemCall(eventName, payload, workerSelector)),
                waitTimeoutMillis
        ).get(0);
    }

    List<TaskCall> callItems(
            List<TaskItemCall> calls,
            long waitTimeoutMillis
    ) {
        if (calls == null || calls.isEmpty() || calls.size() > 100) {
            throw new IllegalArgumentException("calls must contain 1..100 items");
        }
        List<Map<String, Object>> items = new java.util.ArrayList<>();
        List<String> messageIds = new java.util.ArrayList<>();
        for (TaskItemCall call : calls) {
            String messageId = UUID.randomUUID().toString();
            messageIds.add(messageId);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("messageId", messageId);
            item.put("eventCode", call.eventName());
            item.put("payload", call.payload());
            item.put("workerSelector", call.workerSelector());
            items.add(Map.copyOf(item));
        }
        JsonHttpClient.Response response = http.send(
                "POST",
                "/api/v1/tasks/"
                        + segment(rpcTaskId())
                        + "/items:call",
                Map.of(
                        "items", List.copyOf(items),
                        "waitTimeoutMillis", waitTimeoutMillis
                ),
                "androidWorker.items.call"
        );
        requireStatus(response, 200, "Task items:call");
        Map<String, Object> results = response.body();
        Set<String> expectedIds = Set.copyOf(messageIds);
        if (!results.keySet().equals(expectedIds)) {
            throw new ProofFailure(
                    "task-call.identities",
                    "Task call result identities do not match",
                    expectedIds.stream()
                            .filter(id -> !results.containsKey(id))
                            .toList(),
                    results.keySet().stream()
                            .filter(id -> !expectedIds.contains(id))
                            .toList(),
                    List.of()
            );
        }
        List<TaskCall> resolved = new java.util.ArrayList<>();
        for (String messageId : messageIds) {
            Map<String, Object> result = JsonValues.object(
                    results.get(messageId),
                    "Task call result"
            );
            CallStatus status = checkedResult(result);
            remember(messageId, status, result);
            resolved.add(new TaskCall(messageId, status));
        }
        return List.copyOf(resolved);
    }

    CallStatus resultStatus(String messageId) {
        if (received.get(messageId) == CallStatus.SUCCEEDED) return CallStatus.SUCCEEDED;
        JsonHttpClient.Response response = http.send(
                "POST",
                "/api/v1/tasks/"
                        + segment(rpcTaskId())
                        + "/results:take",
                List.of(messageId),
                "androidWorker.results.take"
        );
        requireStatus(response, 200, "Task results:take");
        Map<String, Object> results = response.body();
        if (!results.keySet().equals(Set.of(messageId))) {
            throw identityFailure(
                    "task-result.identities",
                    "Task loaded result identities do not match",
                    messageId,
                    results.keySet()
            );
        }
        Map<String, Object> result = JsonValues.object(
                results.get(messageId),
                "Task loaded result"
        );
        CallStatus status = checkedResult(result);
        remember(messageId, status, result);
        return received.getOrDefault(messageId, status);
    }

    private void remember(String messageId, CallStatus status, Map<String, Object> result) {
        if (status != CallStatus.NOT_OBSERVED && received.get(messageId) != CallStatus.SUCCEEDED) {
            received.put(messageId, status);
            if (status == CallStatus.SUCCEEDED) {
                receivedPayloads.put(messageId, (String) result.get("opaqueResultPayload"));
            }
        }
    }

    String successfulPayload(String messageId) {
        if (received.get(messageId) != CallStatus.SUCCEEDED || !receivedPayloads.containsKey(messageId)) {
            throw new ProofFailure("task-result.content", "Successful RPC content was not retained");
        }
        return receivedPayloads.get(messageId);
    }

    private static CallStatus checkedResult(Map<String, Object> result) {
        var status = CallStatus.fromWire(JsonValues.requiredString(result, "status"));
        Set<String> fields = status == CallStatus.SUCCEEDED ? Set.of("status", "opaqueResultPayload") : Set.of("status");
        if (!result.keySet().equals(fields) || status == CallStatus.SUCCEEDED && !(result.get("opaqueResultPayload") instanceof String))
            throw new IllegalArgumentException("Task Result payload boundary changed");
        return status;
    }

    void requirePropertiesRelation(
            String endpointManagerId,
            String workerId
    ) {
        requirePropertiesRelation(endpointManagerId, workerId, Map.of());
    }

    void requirePropertiesRelation(
            String endpointManagerId,
            String workerId,
            Map<String, Object> expectedProperties
    ) {
        DirectTarget worker = callWorker(
                endpointManagerId,
                workerId,
                AndroidWorkerProofConstants.WORKER_PROPERTIES_EVENT,
                "null"
        );
        worker.requireSuccessful("Worker properties snapshot");
        Map<String, Object> workerSnapshot = Jsons.parseObject(
                worker.opaqueResultPayload()
        );
        Map<String, Object> workerProperties = JsonValues.object(
                workerSnapshot.get("properties"),
                "Worker properties"
        );

        DirectTarget adapter = callAdapter(
                endpointManagerId,
                AndroidWorkerProofConstants.ADAPTER_PROPERTIES_EVENT,
                Jsons.toJson(Map.of("workerIds", List.of(workerId)))
        );
        adapter.requireSuccessful("Adapter properties snapshot");
        Map<String, Object> adapterSnapshot = Jsons.parseObject(
                adapter.opaqueResultPayload()
        );
        Map<String, Object> observations = JsonValues.object(
                adapterSnapshot.get("propertiesByWorkerId"),
                "Adapter properties observations"
        );
        if (!observations.keySet().equals(Set.of(workerId))) {
            throw identityFailure(
                    "properties.adapter-identities",
                    "Adapter properties identities do not match",
                    workerId,
                    observations.keySet()
            );
        }
        Map<String, Object> observation = JsonValues.object(
                observations.get(workerId),
                "Adapter Worker properties observation"
        );
        JsonValues.requiredLong(observation, "updatedAtMillis");
        Map<String, Object> adapterProperties = JsonValues.object(
                observation.get("properties"),
                "Adapter cached Worker properties"
        );
        if (!workerProperties.equals(adapterProperties)) {
            throw new ProofFailure(
                    "properties.relation",
                    "Worker and Adapter properties snapshots differ",
                    List.of(),
                    List.of(),
                    List.of(workerId)
            );
        }
        for (Map.Entry<String, Object> expected : Map.copyOf(
                expectedProperties
        ).entrySet()) {
            if (!Objects.equals(
                    expected.getValue(),
                    workerProperties.get(expected.getKey())
            )) {
                throw new ProofFailure(
                        "properties.expected",
                        "Worker properties do not contain the expected value",
                        List.of(),
                        List.of(),
                        List.of(workerId)
                );
            }
        }
    }

    private String observedState(
            String path,
            String workerId,
            String operation
    ) {
        JsonHttpClient.Response response = http.send(
                "POST",
                path,
                List.of(workerId),
                operation
        );
        requireStatus(response, 200, operation);
        Map<String, Object> states = JsonValues.object(
                response.body().get("statesByWorkerId"),
                "Worker states"
        );
        if (!states.keySet().stream().allMatch(workerId::equals)) {
            throw identityFailure(
                    operation + ".identities",
                    operation + " returned unexpected identities",
                    workerId,
                    states.keySet()
            );
        }
        Object state = states.get(workerId);
        if (state == null) {
            return null;
        }
        if (!(state instanceof String text) || text.isBlank()) {
            throw new ProofFailure(
                    operation + ".state",
                    operation + " returned an invalid state"
            );
        }
        return text;
    }

    private DirectCall directCall(
            String endpointManagerId,
            Map<String, Object> body
    ) {
        JsonHttpClient.Response response = http.send(
                "POST",
                "/api/v1/worker-delivery/endpoint-managers/"
                        + segment(endpointManagerId)
                        + "/direct-calls",
                body,
                "workerDelivery.directCall"
        );
        requireStatus(response, 200, "Worker Delivery Direct Call");
        String status = JsonValues.requiredString(response.body(), "status");
        Map<String, Object> rawTargets = JsonValues.object(
                response.body().get("results"),
                "Direct Call results"
        );
        Map<String, DirectTarget> targets = new LinkedHashMap<>();
        rawTargets.forEach((targetId, rawTarget) -> {
            Map<String, Object> target = JsonValues.object(
                    rawTarget,
                    "Direct Call target"
            );
            targets.put(targetId, new DirectTarget(
                    JsonValues.requiredString(target, "status"),
                    JsonValues.optionalString(target.get("messageType"), "messageType"),
                    JsonValues.optionalString(
                            target.get("diagnosticCode"),
                            "diagnosticCode"
                    ),
                    JsonValues.optionalString(
                            target.get("opaqueResultPayload"),
                            "opaqueResultPayload"
                    )
            ));
        });
        return new DirectCall(status, Map.copyOf(targets));
    }

    private static void requireStatus(
            JsonHttpClient.Response response,
            int expected,
            String operation
    ) {
        if (response.statusCode() != expected) {
            throw new ProofFailure(
                    "runtime-api.http",
                    operation + " returned HTTP " + response.statusCode()
            );
        }
    }

    private static ProofFailure identityFailure(
            String invariant,
            String message,
            String expected,
            Set<String> actual
    ) {
        return new ProofFailure(
                invariant,
                message,
                actual.contains(expected) ? List.of() : List.of(expected),
                actual.stream().filter(value -> !expected.equals(value)).toList(),
                List.of()
        );
    }

    private volatile String preparedRpcTaskId;

    void prepareRpcTask() {
        var response = http.send("POST", "/api/v1/tasks/rpc",
                Map.of("projectId", "android-demo", "workerGroupId", AndroidWorkerProofConstants.WORKER_GROUP_ID), "rpc.prepare");
        requireStatus(response, 200, "prepare RPC Task");
        preparedRpcTaskId = JsonValues.requiredString(response.body(), "taskId");
    }

    private String rpcTaskId() {
        String id = preparedRpcTaskId;
        if (id == null) {
            throw new IllegalStateException("RPC Task has not been prepared");
        }
        return id;
    }

    private static String segment(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("identifier must be non-blank");
        }
        return URLEncoder.encode(value, StandardCharsets.UTF_8)
                .replace("+", "%20");
    }

    record DirectCall(String status, Map<String, DirectTarget> targets) {
    }

    record DirectTarget(
            String status,
            String messageType,
            String diagnosticCode,
            String opaqueResultPayload
    ) {
        void requireSuccessful(String operation) {
            if (!"observed".equals(status)
                    || !("platform.worker.command.succeeded".equals(messageType)
                    || "platform.adapter.command.succeeded".equals(messageType))
                    || opaqueResultPayload == null) {
                throw new ProofFailure(
                        "direct-call.outcome",
                        operation + " was not observed successfully"
                );
            }
        }
    }

    record TaskCall(String messageId, CallStatus status) {
    }

    record TaskItemCall(
            String eventName,
            Map<String, Object> payload,
            Map<String, Object> workerSelector
    ) {
        TaskItemCall {
            if (eventName == null || eventName.isBlank()) {
                throw new IllegalArgumentException("eventName must be non-blank");
            }
            payload = Map.copyOf(Objects.requireNonNull(payload, "payload"));
            workerSelector = Map.copyOf(Objects.requireNonNull(workerSelector, "workerSelector"));
        }
    }

    enum CallStatus {
        SUCCEEDED,
        FAILED,
        NOT_OBSERVED;

        private static CallStatus fromWire(String value) {
            return switch (value) {
                case "succeeded" -> SUCCEEDED;
                case "failed" -> FAILED;
                case "not_observed" -> NOT_OBSERVED;
                default -> throw new ProofFailure(
                        "task-call.status",
                        "Task call status is invalid"
                );
            };
        }
    }
}
