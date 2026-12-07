package com.xa.mass.client;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/** Project, Task, account and Worker operations authorized for the current caller. */
public final class RuntimeOperations {
    private final RuntimeClient client;

    RuntimeOperations(RuntimeClient client) {
        this.client = client;
    }

    public Map<String, Object> adjustCredits(String userId, String requestId, long delta, String reason) {
        return client.post("/api/v1/users/" + RuntimeClient.segment(userId) + "/credits/adjustments",
                Map.of("requestId", requestId, "delta", delta, "reason", reason));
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
