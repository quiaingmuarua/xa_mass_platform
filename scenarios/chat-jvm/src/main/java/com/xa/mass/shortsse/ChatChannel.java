package com.xa.mass.shortsse;

import com.xa.mass.kernel.assignment.RefillTarget;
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
    private final TaskRpcPreparationService preparations;
    final TaskCaller service;
    private String taskId;

    ChatChannel(TaskRpcPreparationService preparations, ProjectDefinition definition) {
        this.preparations = preparations;
        service = TaskCaller.forProjectService(definition);
    }

    synchronized String taskId() {
        if (taskId == null) {
            var refill = RefillTarget.parse(Map.of("poolName", "any", "target", Map.of(), "count", 16));
            taskId = preparations.prepareServiceChannel(service, PROJECT, "project-rpc-chat-workers",
                    new TaskRpcPrepareRequest(PROJECT, GROUP, null, Map.of(), List.of(refill))).taskId();
        }
        return taskId;
    }
}
