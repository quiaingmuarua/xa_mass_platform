package com.xa.mass.shortsse;

import com.xa.mass.kernel.assignment.RefillTarget;
import com.xa.mass.kernel.assignment.WorkerQuery;
import java.util.List;
import java.util.Map;

/** The application declaration is readable before the lazy RPC channel exists. */
public record ChatResources(String projectId, String workerGroupId, String eventCode,
                            String mode, String poolName, List<Model> models) {
    public record Model(String modelId, String queryFunction, Map<String, List<String>> target, int refillCount) {
        private static Model reference(String id, int count) {
            return new Model(id, "worker.chat.model", Map.of("model", List.of(id)), count);
        }
    }

    static ChatResources forMode(boolean reference) {
        return new ChatResources(ChatChannel.PROJECT, ChatChannel.GROUP, ChatChannel.EVENT,
                reference ? "reference" : "single", reference ? "chat-model-target" : "any",
                reference ? List.of(Model.reference("qwen3-0.6b", 2), Model.reference("qwen3-1.7b", 1))
                        : List.of(new Model("preview-chat", "worker.any", Map.of(), 16)));
    }

    ChatResources messages(List<String> ids, int refillCount) {
        if (!mode.equals("reference") || refillCount < 1 || ids.isEmpty() || ids.stream().distinct().count() != ids.size())
            throw new IllegalArgumentException("Messages requires distinct models and exact Matching");
        for (String id : ids) {
            if (!id.matches("[a-zA-Z0-9_.-]{1,128}") || "preview-chat".equals(id)
                    || models.stream().anyMatch(old -> old.modelId.equals(id)))
                throw new IllegalArgumentException("Invalid or overlapping Messages model");
        }
        return new ChatResources(projectId, workerGroupId, eventCode, "messages", poolName,
                ids.stream().map(id -> Model.reference(id, refillCount)).toList());
    }

    WorkerQuery selector(String requestedModel) {
        var model = requestedModel == null ? models.getFirst() : models.stream()
                .filter(m -> m.modelId().equals(requestedModel)).findFirst().orElseThrow(ChatTurnRequest::invalid);
        return new WorkerQuery(model.queryFunction(), model.target());
    }

    List<RefillTarget> refill() {
        return models.stream().map(m -> RefillTarget.parse(Map.of(
                "poolName", poolName, "target", m.target(), "count", m.refillCount()))).toList();
    }

    String channelId() {
        if (mode.equals("messages")) return "project-rpc-llm-messages";
        return mode.equals("reference") ? "project-rpc-chat-workers-model" : "project-rpc-chat-workers";
    }
}
