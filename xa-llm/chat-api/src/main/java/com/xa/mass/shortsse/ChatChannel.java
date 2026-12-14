package com.xa.mass.shortsse;

import com.xa.mass.kernel.assignment.WorkerQuery;
import com.xa.mass.server.api.v1.contract.task.TaskRpcPrepareRequest;
import com.xa.mass.server.project.ProjectDefinition;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.task.call.TaskRpcPreparationService;
import java.util.Map;

/** A single service-owned RPC Task admits Messages Items; each HTTP request keeps its actual caller. */
final class ChatChannel {
    static final String PROJECT = "chat";
    static final String GROUP = "chat-workers";
    static final String EVENT = "extension.worker.chat.turn";
    private final TaskRpcPreparationService preparations;
    final ChatResources resources;
    final TaskCaller service;
    private String taskId;

    ChatChannel(TaskRpcPreparationService preparations, ProjectDefinition definition, ChatResources resources) {
        this.preparations = preparations;
        this.resources = resources;
        service = TaskCaller.forProjectService(definition);
    }

    ChatResources.Model model(String id) {
        return resources.models().stream().filter(m -> m.modelId().equals(id)).findFirst().orElse(null);
    }

    WorkerQuery selector(String requestedModel) {
        return resources.selector(requestedModel);
    }

    synchronized String taskId() {
        if (taskId == null) {
            taskId = preparations.prepareServiceChannel(service, PROJECT, "project-rpc-llm-inference",
                    new TaskRpcPrepareRequest(PROJECT, GROUP, null, Map.of(), resources.refill())).taskId();
        }
        return taskId;
    }
}
