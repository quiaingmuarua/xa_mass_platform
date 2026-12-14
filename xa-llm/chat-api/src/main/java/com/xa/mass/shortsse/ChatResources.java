package com.xa.mass.shortsse;

import com.xa.mass.kernel.assignment.RefillTarget;
import com.xa.mass.kernel.assignment.WorkerQuery;
import java.util.List;
import java.util.Map;

/** The application declaration is readable before the lazy RPC channel exists. */
public record ChatResources(String projectId, String workerGroupId, String eventCode,
                            String defaultModel, String poolName, List<Model> models) {
    public record Declaration(String id, int refillCount) {}
    public record Model(String modelId, String queryFunction, Map<String, List<String>> target, int refillCount) {}

    public static ChatResources declare(String defaultModel, List<Declaration> declarations) {
        if (declarations == null || declarations.isEmpty()) throw new IllegalArgumentException("Declare LLM models");
        var ids = new java.util.HashSet<String>();
        var models = declarations.stream().map(d -> {
            if (d == null || d.id() == null || !d.id().matches("(?=.{1,128}$)(?![.]{1,2}(?:/|$))[a-zA-Z0-9_.-]+(?:/(?![.]{1,2}(?:/|$))[a-zA-Z0-9_.-]+)*") || !ids.add(d.id()))
                throw new IllegalArgumentException("Invalid or duplicate model ID");
            return new Model(d.id(), "worker.chat.model", Map.of("model", List.of(d.id())), d.refillCount());
        }).toList();
        if (!ids.contains(defaultModel)) throw new IllegalArgumentException("Default model must be declared");
        var resources = new ChatResources(ChatChannel.PROJECT, ChatChannel.GROUP, ChatChannel.EVENT,
                defaultModel, "chat-model-target", models);
        resources.refill(); // Apply the same count and target validation before serving the first request.
        return resources;
    }

    WorkerQuery selector(String requestedModel) {
        var selected = models.stream().filter(m -> m.modelId().equals(requestedModel)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown model"));
        return new WorkerQuery(selected.queryFunction(), selected.target());
    }

    List<RefillTarget> refill() {
        return models.stream().map(m -> RefillTarget.parse(Map.of(
                "poolName", poolName, "target", m.target(), "count", m.refillCount()))).toList();
    }
}
