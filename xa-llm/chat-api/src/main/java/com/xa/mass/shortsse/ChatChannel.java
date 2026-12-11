package com.xa.mass.shortsse;

import com.xa.mass.kernel.assignment.RefillTarget;
import com.xa.mass.kernel.assignment.WorkerQuery;
import com.xa.mass.server.api.v1.contract.task.TaskRpcPrepareRequest;
import com.xa.mass.server.project.ProjectDefinition;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.task.call.TaskRpcPreparationService;
import java.util.List;
import java.util.Map;

/** A single service-owned RPC Task admits Chat Items; each HTTP turn keeps its actual caller. */
final class ChatChannel {
    static final String PROJECT = "chat";
    static final String GROUP = "chat-workers";
    static final String EVENT = "extension.worker.chat.turn";
    static final String MODEL_POOL = "chat-model-target";
    static final String MODEL_QUERY = "worker.chat.model";
    private static final String SMALL_MODEL = "qwen3-0.6b";
    private static final String LARGE_MODEL = "qwen3-1.7b";
    private final TaskRpcPreparationService preparations;
    private final boolean referenceWorkload;
    final TaskCaller service;
    private String taskId;

    ChatChannel(TaskRpcPreparationService preparations, ProjectDefinition definition, boolean referenceWorkload) {
        this.preparations = preparations;
        this.referenceWorkload = referenceWorkload;
        service = TaskCaller.forProjectService(definition);
    }

    List<String> models() {
        return referenceWorkload ? List.of(SMALL_MODEL, LARGE_MODEL) : List.of("preview-chat");
    }

    WorkerQuery selector(String requestedModel) {
        var models = models();
        String model = requestedModel == null ? models.getFirst() : requestedModel;
        if (!models.contains(model)) throw ChatTurnRequest.invalid();
        return referenceWorkload ? new WorkerQuery(MODEL_QUERY, modelTarget(model))
                : new WorkerQuery("worker.any", Map.of());
    }

    private static Map<String, List<String>> modelTarget(String model) {
        return Map.of("model", List.of(model));
    }

    synchronized String taskId() {
        if (taskId == null) {
            var refill = referenceWorkload
                    ? List.of(RefillTarget.parse(Map.of("poolName", MODEL_POOL, "target", modelTarget(SMALL_MODEL), "count", 2)),
                              RefillTarget.parse(Map.of("poolName", MODEL_POOL, "target", modelTarget(LARGE_MODEL), "count", 1)))
                    : List.of(RefillTarget.parse(Map.of("poolName", "any", "target", Map.of(), "count", 16)));
            String channelId = referenceWorkload ? "project-rpc-chat-workers-model" : "project-rpc-chat-workers";
            taskId = preparations.prepareServiceChannel(service, PROJECT, channelId,
                    new TaskRpcPrepareRequest(PROJECT, GROUP, null, Map.of(), refill)).taskId();
        }
        return taskId;
    }
}
