package com.xa.mass.shortsse;

import com.xa.mass.kernel.assignment.RefillTarget;
import com.xa.mass.kernel.assignment.WorkerQuery;
import java.util.List;
import java.util.Map;
import java.util.Set;
import com.xa.mass.server.task.directory.TaskUserId;

/** The application declaration is readable before the lazy RPC channel exists. */
public record ChatResources(String projectId, String workerGroupId, String eventCode,
                            String defaultModel, String poolName, int candidateCount,
                            int maxActiveSessions, int maxRequestBytes, int maxInflightInputBytes,
                            long executionLeaseMillis, List<Model> models) {
    public record Declaration(String id, List<String> allowedUserIds, boolean codingOnly, List<String> allowedSourceIds) {}
    public record Model(String modelId, String queryFunction, Map<String, List<String>> target,
                        Set<String> allowedUserIds, boolean codingOnly) {
        List<String> sources() { return target.get("source"); }

        WorkerQuery selector(String preferred) {
            if (sources() == null || sources().size() < 2) return new WorkerQuery(queryFunction, target);
            var input = new java.util.LinkedHashMap<String, Object>(target);
            input.put("$order", preferred == null ? Map.of("dimension", "source")
                    : Map.of("dimension", "source", "preferred", preferred));
            return new WorkerQuery(queryFunction, input);
        }

        boolean allows(String userId) {
            return userId != null && (sources() == null || !sources().isEmpty())
                    && (allowedUserIds == null || allowedUserIds.contains(userId));
        }
    }

    public static ChatResources declare(String defaultModel, List<Declaration> declarations,
                                        int candidateCount, int maxActiveSessions, long executionLeaseMillis) {
        return declare(defaultModel, declarations, candidateCount, maxActiveSessions, 262144, 16777216, executionLeaseMillis);
    }

    public static ChatResources declare(String defaultModel, List<Declaration> declarations, int candidateCount,
                                        int maxActiveSessions, int maxRequestBytes, int maxInflightInputBytes,
                                        long executionLeaseMillis) {
        ShortSseSessions.validateLimit(maxActiveSessions);
        MessageInputs.validate(maxRequestBytes, maxInflightInputBytes);
        if (declarations == null || declarations.isEmpty()) throw new IllegalArgumentException("Declare LLM models");
        var ids = new java.util.HashSet<String>();
        var models = declarations.stream().map(d -> {
            if (d == null || d.id() == null || !d.id().matches("(?=.{1,128}$)(?![.]{1,2}(?:/|$))[a-zA-Z0-9_.-]+(?:/(?![.]{1,2}(?:/|$))[a-zA-Z0-9_.-]+)*") || !ids.add(d.id()))
                throw new IllegalArgumentException("Invalid or duplicate model ID");
            var allowed = d.allowedUserIds() == null ? null :
                    d.allowedUserIds().stream().map(TaskUserId::normalize)
                            .collect(java.util.stream.Collectors.toUnmodifiableSet());
            var sources = d.allowedSourceIds();
            var target = Map.of("model", List.of(d.id()));
            if (sources != null) {
                if (sources.size() > 100 || sources.stream().anyMatch(id -> id == null || !id.matches("[A-Za-z0-9_-]{1,64}"))
                        || new java.util.HashSet<>(sources).size() != sources.size())
                    throw new IllegalArgumentException("Invalid or duplicate LLM source");
                target = Map.of("model", List.of(d.id()), "source", List.copyOf(sources));
            }
            return new Model(d.id(), "worker.chat.model", target, allowed, d.codingOnly());
        }).toList();
        if (!ids.contains(defaultModel)) throw new IllegalArgumentException("Default model must be declared");
        var resources = new ChatResources(ChatChannel.PROJECT, ChatChannel.GROUP, ChatChannel.EVENT,
                defaultModel, "chat-model-target", candidateCount, maxActiveSessions, maxRequestBytes, maxInflightInputBytes,
                executionLeaseMillis, models);
        resources.refill(); // Apply the same count and target validation before serving the first request.
        return resources;
    }


    List<RefillTarget> refill() {
        return List.of(RefillTarget.parse(Map.of("poolName", poolName, "target", Map.of(), "count", candidateCount)));
    }
}
