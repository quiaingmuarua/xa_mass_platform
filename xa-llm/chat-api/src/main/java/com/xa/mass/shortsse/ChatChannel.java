package com.xa.mass.shortsse;

import com.xa.mass.worker.javase.Consumption;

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
    final boolean providerAffinity;
    final TaskCaller service;
    final Consumption consumption;
    private final Map<String, ChatResources.Model> byName;
    private String taskId;

    ChatChannel(TaskRpcPreparationService preparations, ProjectDefinition definition, ChatResources resources,
                boolean providerAffinity) {
        this(preparations, definition, resources, providerAffinity, null);
    }

    ChatChannel(TaskRpcPreparationService preparations, ProjectDefinition definition, ChatResources resources,
                boolean providerAffinity, Consumption consumption) {
        this.consumption = consumption;
        this.providerAffinity = providerAffinity;
        var index = new java.util.LinkedHashMap<String, ChatResources.Model>();
        for (var model : resources.models()) {
            index.put(model.modelId(), model);
            for (String alias : model.aliases()) index.put(alias, model);
        }
        byName = Map.copyOf(index);
        this.preparations = preparations;
        this.resources = resources;
        service = TaskCaller.forProjectService(definition);
    }

    ChatResources.Model model(String id) {
        return byName.get(id);
    }

    synchronized String taskId() {
        if (taskId == null) {
            taskId = preparations.prepareServiceChannel(service, PROJECT, resources.channelId(),
                    new TaskRpcPrepareRequest(PROJECT, GROUP, null, Map.of(), resources.refill())).taskId();
        }
        return taskId;
    }
}
