package com.xa.mass.client;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Project, Task, account and Worker operations authorized for the current caller. */
public final class RuntimeOperations {
    private final RuntimeClient client;

    RuntimeOperations(RuntimeClient client) {
        this.client = client;
    }

    /** Registers a Group's declared metadata and full event names. Requires an administrator. */
    public Map<String, Object> registerWorkerGroup(String groupId, Map<String, ?> attributes, List<String> eventCodes) {
        return client.post("/api/v1/worker-groups/" + RuntimeClient.segment(groupId) + ":register",
                Map.of("attributes", attributes, "eventCodes", eventCodes));
    }

    public Map<String, Object> workerGroups(List<String> ids) {
        return client.postRead("/api/v1/runtime-view/worker-groups:batch-get", List.copyOf(ids));
    }

    /** Replaces the full registered Group descriptor, including its event list. */
    public Map<String, Object> updateWorkerGroup(String groupId, Map<String, ?> attributes, List<String> eventCodes) {
        return client.put("/api/v1/worker-groups/" + RuntimeClient.segment(groupId),
                Map.of("attributes", attributes, "eventCodes", List.copyOf(eventCodes)));
    }

    public Map<String, Object> pools() {
        return client.get("/api/v1/pools");
    }

    /** Instantiates an existing Pool type on registered Groups. A null functionName selects the Server default. */
    public Map<String, Object> createPool(String poolName, String type, String functionName,
                                          List<String> workerGroupIds, Map<String, ?> spec) {
        var request = new LinkedHashMap<String, Object>();
        request.put("poolName", poolName);
        request.put("type", type);
        if (functionName != null) request.put("functionName", functionName);
        request.put("workerGroupIds", workerGroupIds);
        request.put("spec", spec);
        return client.post("/api/v1/pools", request);
    }

    /** Creates a control-plane Project with the supplied Pool and unpooled Targeted bindings. */
    public Map<String, Object> createProject(String projectId, List<? extends Map<String, ?>> poolBindings,
                                             List<? extends Map<String, ?>> targetedBindings) {
        return client.post("/api/v1/projects", Map.of("projectId", projectId, "poolBindings", poolBindings,
                "targetedBindings", targetedBindings));
    }

    /** Replaces both binding lists of an editable Project with the supplied configuration. */
    public Map<String, Object> updateProject(String projectId, List<? extends Map<String, ?>> poolBindings,
                                             List<? extends Map<String, ?>> targetedBindings) {
        return client.put(projectPath(projectId), Map.of("poolBindings", poolBindings, "targetedBindings", targetedBindings));
    }

    /** Creates a user with initial Project grants. The access key is issued separately. */
    public Map<String, Object> createUser(String userId, String displayName, String role, List<String> projectIds) {
        return client.post("/api/v1/users", Map.of("userId", userId, "displayName", displayName,
                "role", role, "projectIds", projectIds));
    }

    public List<String> providerGroups() { return client.providerGroups(); }

    public Map<String, Object> replaceWorkerGroups(String userId, List<String> groups) {
        return client.put("/api/v1/users/" + RuntimeClient.segment(userId) + "/worker-groups",
                Map.of("workerGroupIds", List.copyOf(groups)));
    }

    public Map<String, Object> updateUser(String userId, String displayName, String role, List<String> projectIds) {
        return client.put("/api/v1/users/" + RuntimeClient.segment(userId), Map.of("displayName", displayName,
                "role", role, "projectIds", projectIds));
    }

    /** @deprecated Create without grants and call replaceWorkerGroups. */
    @Deprecated
    public Map<String, Object> createUser(String userId, String displayName, String role, List<String> projectIds,
                                          boolean workerProvider) {
        return client.post("/api/v1/users", Map.of("userId", userId, "displayName", displayName,
                "role", role, "projectIds", projectIds, "workerProvider", workerProvider));
    }

    /** @deprecated Only an unchanged workerProvider value is accepted. */
    @Deprecated
    public Map<String, Object> updateUser(String userId, String displayName, String role, List<String> projectIds,
                                          boolean workerProvider) {
        return client.put("/api/v1/users/" + RuntimeClient.segment(userId), Map.of("displayName", displayName,
                "role", role, "projectIds", projectIds, "workerProvider", workerProvider));
    }

    /** Issues another user's access key. A confirmed issuance replaces any previous key. */
    public String issueAccessKey(String userId) {
        var response = client.post("/api/v1/users/" + RuntimeClient.segment(userId) + "/access-key", null);
        if (!userId.equals(response.get("userId")) || !(response.get("accessKey") instanceof String key) || key.isBlank()) {
            throw RuntimeClient.malformed(200, true);
        }
        return key;
    }

    public Map<String, Object> adjustCredits(String userId, String requestId, long deltaMicros, String reason) {
        return client.post("/api/v1/credits/accounts/" + RuntimeClient.segment(userId) + "/adjustments",
                Map.of("requestId", requestId, "kind", "correction", "amountPoints", BatchChecks.points(deltaMicros), "reason", reason));
    }

    public Map<String, Object> projectTasks(String projectId, int limit) {
        return client.get(projectPath(projectId) + "/tasks?limit=" + limit);
    }

    public Map<String, Object> projectTask(String projectId, String taskId) {
        return client.get(projectPath(projectId) + "/tasks/" + RuntimeClient.segment(taskId));
    }

    public Map<String, Object> projectTaskStats(String projectId, List<String> taskIds) {
        return client.postRead(projectPath(projectId) + "/tasks:stats", taskIds);
    }

    public Map<String, Object> loadResults(String taskId, List<String> messageIds) {
        return client.postRead(taskPath(taskId) + "/results:load", messageIds);
    }

    /** Reads the bounded raw preview of Task Items and their stored Results. */
    public Map<String, Object> previewResults(String taskId) {
        return client.get(taskPath(taskId) + "/results:preview");
    }

    public Map<String, Object> itemStates(String taskId, List<String> messageIds) {
        return client.postRead(taskPath(taskId) + "/items:states", messageIds);
    }

    public Map<String, Object> runtimeWorkerPreview(String workerGroupId, int limit) {
        return runtimeWorkerPreview(workerGroupId, limit, client.timeout());
    }

    public Map<String, Object> runtimeWorkerPreview(String workerGroupId, int limit, Duration timeout) {
        return client.postRead("/api/v1/runtime-view/worker-groups/" + RuntimeClient.segment(workerGroupId)
                + "/workers:preview", limit, timeout);
    }

    public Map<String, Object> observeNetwork(String endpointManagerId, List<String> workerIds, Duration timeout) {
        return client.postRead("/api/v1/runtime-view/endpoint-managers/" + RuntimeClient.segment(endpointManagerId)
                + "/workers:network-observe", workerIds, timeout);
    }

    /** Reads scheduling states for the supplied bounded list in one Worker Group. */
    public Map<String, Object> observeScheduling(String workerGroupId, List<String> workerIds) {
        return client.postRead("/api/v1/runtime-view/worker-groups/" + RuntimeClient.segment(workerGroupId)
                + "/workers:scheduling-observe", workerIds);
    }

    public Map<String, Object> callWorkers(String endpointManagerId, String workerGroupId,
                                           Map<String, String> workerPayloads, String messageType, Duration wait) {
        return client.post(directCallPath(endpointManagerId), Map.of("workerGroupId", workerGroupId,
                "workerPayloads", workerPayloads, "messageType", messageType, "waitTimeoutMillis", wait.toMillis()));
    }

    public Map<String, Object> callAdapter(String endpointManagerId, String messageType, String opaquePayload,
                                           Duration wait, Duration requestTimeout) {
        return client.post(directCallPath(endpointManagerId), Map.of("messageType", messageType,
                "opaquePayload", opaquePayload, "waitTimeoutMillis", wait.toMillis()), requestTimeout);
    }

    private static String projectPath(String projectId) {
        return "/api/v1/projects/" + RuntimeClient.segment(projectId);
    }

    private static String taskPath(String taskId) {
        return "/api/v1/tasks/" + RuntimeClient.segment(taskId);
    }

    private static String directCallPath(String endpointManagerId) {
        return "/api/v1/worker-delivery/endpoint-managers/" + RuntimeClient.segment(endpointManagerId) + "/direct-calls";
    }
}
