package com.xa.mass.shortsse;

import com.xa.mass.kernel.assignment.RefillTarget;
import com.xa.mass.kernel.assignment.WorkerQuery;
import com.xa.mass.server.task.call.TaskRpcStreamService;
import com.xa.mass.worker.javase.ApiProviderConfig;
import com.xa.mass.worker.javase.MessagesModelToken;
import java.util.List;
import java.util.Map;

/** The application declaration is readable before the lazy RPC channel exists. */
public record ChatResources(String projectId, String workerGroupId, String eventCode,
                            String defaultModel, String poolName, int candidateCount,
                            int maxActiveSessions, int maxRequestBytes, int maxInflightInputBytes, int maxQueuedOutputBytes,
                            long executionLeaseMillis, List<Model> models, String channelId, boolean usageEnabled) {
    public static final int DEFAULT_QUEUED_OUTPUT_BYTES = TaskRpcStreamService.Definition.DEFAULT_QUEUED_BYTES;
    public static final int DEFAULT_REQUEST_BYTES = 4 * 1024 * 1024;
    public static final int DEFAULT_INFLIGHT_INPUT_BYTES = 32 * 1024 * 1024;
    static final String QUERY_FUNCTION = "worker.chat.model";
    public static final String DEFAULT_CHANNEL = "project-rpc-llm-inference";
    public record Rotation(@org.springframework.boot.context.properties.bind.DefaultValue("false") boolean enabled,
                           @org.springframework.boot.context.properties.bind.DefaultValue("6h") java.time.Duration interval) {}

    public record Declaration(String id, List<String> aliases,
                              String modelProvider) {
        @org.springframework.boot.context.properties.bind.ConstructorBinding
        public Declaration {}

        public Declaration(String id, List<String> aliases) {
            this(id, aliases, null);
        }
    }
    public record Model(String modelId, String queryFunction, Map<String, List<String>> target,
                        List<String> aliases, String modelProvider) {
        // Every inference request uses ready stock. A session can only add a preference.
        WorkerQuery selector(ProviderAffinity.Provider preferred) {
            return selector(preferred, null);
        }

        WorkerQuery selector(ProviderAffinity.Provider preferred, String channel) {
            return selector(preferred, channel, null);
        }

        WorkerQuery selector(ProviderAffinity.Provider preferred, String channel, String protocol) {
            var order = preferred == null ? Map.of("random", true)
                    : Map.of("random", true, "preferred",
                            Map.of("host", preferred.hostKey(), "provider", preferred.providerId()));
            var input = new java.util.LinkedHashMap<String, Object>(target);
            if (channel != null) input.put("apiProvider", List.of(channel));
            if (protocol != null) input.put(switch (protocol) {
                case ApiProviderConfig.MESSAGES -> "messagesModel";
                case ApiProviderConfig.RESPONSES -> "responsesModel";
                default -> throw new IllegalArgumentException("Unsupported text protocol");
            }, List.of(modelId));
            input.put("$order", order);
            return new WorkerQuery(queryFunction, input);
        }

        public void validateQuery(java.util.function.Consumer<WorkerQuery> validator) {
            validator.accept(selector(null, "channel"));
        }

        public void validateShared(java.util.function.Consumer<WorkerQuery> validator) {
            validator.accept(selector(null, "channel", ApiProviderConfig.MESSAGES));
            validator.accept(selector(null, "channel", ApiProviderConfig.RESPONSES));
        }
    }

    public static ChatResources declare(String defaultModel, List<Declaration> declarations,
                                        int candidateCount, int maxActiveSessions, long executionLeaseMillis) {
        return declare(defaultModel, declarations, candidateCount, maxActiveSessions,
                DEFAULT_REQUEST_BYTES, DEFAULT_INFLIGHT_INPUT_BYTES,
                executionLeaseMillis, DEFAULT_CHANNEL, true);
    }

    public static ChatResources declare(String defaultModel, List<Declaration> declarations, int candidateCount,
                                        int maxActiveSessions, int maxRequestBytes, int maxInflightInputBytes,
                                        long executionLeaseMillis, String channelId, boolean usageEnabled) {
        return declare(defaultModel, declarations, candidateCount, maxActiveSessions, maxRequestBytes,
                maxInflightInputBytes, DEFAULT_QUEUED_OUTPUT_BYTES, executionLeaseMillis, channelId, usageEnabled);
    }

    public static ChatResources declare(String defaultModel, List<Declaration> declarations, int candidateCount,
                                        int maxActiveSessions, int maxRequestBytes, int maxInflightInputBytes,
                                        int maxQueuedOutputBytes, long executionLeaseMillis, String channelId,
                                        boolean usageEnabled) {
        if (channelId == null || !channelId.matches("project-rpc-llm-[a-z0-9][a-z0-9-]{0,47}"))
            throw new IllegalArgumentException("Invalid XA LLM channel-id");
        TaskRpcStreamService.Definition.validateCapacity(maxActiveSessions);
        TaskRpcStreamService.Definition.validateQueueBudget(maxQueuedOutputBytes);
        MessageInputs.validate(maxRequestBytes, maxInflightInputBytes);
        if (declarations == null) throw new IllegalArgumentException("Declare LLM models");
        var ids = new java.util.HashSet<String>();
        var models = declarations.stream().map(d -> {
            if (d == null || !validName(d.id()) || !ids.add(d.id()))
                throw new IllegalArgumentException("Invalid or duplicate model ID");
            if (d.modelProvider() != null && !ApiProviderConfig.validId(d.modelProvider()))
                throw new IllegalArgumentException("Invalid model-provider for " + d.id());
            var aliases = d.aliases() == null ? List.<String>of() : d.aliases();
            for (String alias : aliases) {
                if (!validName(alias) || !ids.add(alias))
                    throw new IllegalArgumentException("Invalid or duplicate model alias");
            }
            return new Model(d.id(), QUERY_FUNCTION, Map.of("model", List.of(d.id())),
                    List.copyOf(aliases), d.modelProvider());
        }).toList();
        if (!models.isEmpty() && models.stream().noneMatch(m -> m.modelId().equals(defaultModel)))
            throw new IllegalArgumentException("Default model must be declared");
        var resources = new ChatResources(ChatChannel.PROJECT, ChatChannel.GROUP, ChatChannel.EVENT,
                defaultModel, "chat-model-target", candidateCount, maxActiveSessions, maxRequestBytes, maxInflightInputBytes,
                maxQueuedOutputBytes, executionLeaseMillis, models, channelId, usageEnabled);
        resources.refill(); // Apply the same count and target validation before serving the first request.
        return resources;
    }

    static boolean validName(String id) {
        return MessagesModelToken.validName(id);
    }

    List<RefillTarget> refill() {
        return List.of(RefillTarget.parse(Map.of("poolName", poolName, "target", Map.of(), "count", candidateCount)));
    }
}
