package com.xa.mass.kernel.delivery;

import com.xa.mass.kernel.worker.WorkerLeaseReference;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

public final class ResultContextCodec {

    private final JsonMapper mapper = JsonMapper.builder().build();

    public String encode(ResultContext context) {
        java.util.Objects.requireNonNull(context, "context");
        try {
            Map<String, Object> payload = new TreeMap<>();
            payload.put("taskId", context.taskId());
            payload.put("messageId", context.messageId());
            payload.put("workerId", context.workerId());
            payload.put("workerGroupId", context.workerGroupId());
            payload.put("workerLeaseScore", context.workerLeaseScore());
            if (context.messageEventName() != null && !context.messageEventName().isEmpty()) {
                payload.put("messageEventName", context.messageEventName());
            }
            return mapper.writeValueAsString(payload);
        } catch (JacksonException error) {
            throw new IllegalStateException(
                    "Result context could not be encoded",
                    error
            );
        }
    }

    /** Match an already-decided Command to its Task, Item and physical Worker without exposing its lease. */
    public boolean matchesExecution(String forward, String taskId, String messageId, String workerId) {
        return decodeForRouting(forward).filter(context -> context.taskId().equals(taskId)
                && context.messageId().equals(messageId) && context.workerId().equals(workerId)).isPresent();
    }

    /** Classify late execution evidence by the event originally bound into its opaque context. */
    public boolean isExecutionEvent(String forward, String event) {
        return decodeForRouting(forward).filter(context -> event.equals(context.messageEventName())).isPresent();
    }

    public Optional<RoutedResultContext> decodeForRouting(String value) {
        if (value == null) {
            return Optional.empty();
        }
        try {
            JsonNode payload = mapper.readTree(value);
            if (payload == null || !payload.isObject()) {
                return Optional.empty();
            }
            String taskId = nonEmptyText(payload.get("taskId"));
            String messageId = nonEmptyText(payload.get("messageId"));
            String workerId = nonEmptyText(payload.get("workerId"));
            String workerGroupId = nonEmptyText(
                    payload.get("workerGroupId")
            );
            Long workerLeaseScore = positiveIntegralLong(
                    payload.get("workerLeaseScore")
            );
            if (taskId == null
                    || messageId == null
                    || workerId == null
                    || workerGroupId == null
                    || workerLeaseScore == null) {
                return Optional.empty();
            }
            String messageEventName = nonEmptyText(
                    payload.get("messageEventName")
            );
            return Optional.of(new RoutedResultContext(
                    taskId,
                    messageId,
                    workerId,
                    workerGroupId,
                    WorkerLeaseReference.fromEncodedScore(workerLeaseScore),
                    messageEventName
            ));
        } catch (JacksonException | IllegalArgumentException error) {
            return Optional.empty();
        }
    }

    private static String nonEmptyText(JsonNode value) {
        return value != null
                && value.isTextual()
                && !value.textValue().isEmpty()
                ? value.textValue()
                : null;
    }

    private static Long positiveIntegralLong(JsonNode value) {
        if (value == null
                || !value.isIntegralNumber()
                || !value.canConvertToLong()) {
            return null;
        }
        long decoded = value.longValue();
        return decoded > 0 ? decoded : null;
    }

    public record ResultContext(
            String taskId,
            String messageId,
            String workerId,
            String workerGroupId,
            long workerLeaseScore,
            @org.jspecify.annotations.Nullable String messageEventName
    ) {
        public ResultContext(
                String taskId,
                String messageId,
                String workerId,
                String workerGroupId,
                long workerLeaseScore
        ) {
            this(taskId, messageId, workerId, workerGroupId, workerLeaseScore, null);
        }

        public ResultContext {
            requireNonBlank(taskId, "taskId");
            requireNonBlank(messageId, "messageId");
            requireNonBlank(workerId, "workerId");
            requireNonBlank(workerGroupId, "workerGroupId");
            if (workerLeaseScore <= 0) {
                throw new IllegalArgumentException(
                        "workerLeaseScore must be positive"
                );
            }
            if (messageEventName != null && messageEventName.isBlank()) {
                messageEventName = null;
            }
        }

        private static void requireNonBlank(String value, String name) {
            if (value == null || value.isEmpty()) {
                throw new IllegalArgumentException(
                        name + " must be non-empty"
                );
            }
        }
    }

    public record RoutedResultContext(
            String taskId,
            String messageId,
            String workerId,
            String workerGroupId,
            WorkerLeaseReference workerLease,
            @org.jspecify.annotations.Nullable String messageEventName
    ) {
        public RoutedResultContext(
                String taskId,
                String messageId,
                String workerId,
                String workerGroupId,
                WorkerLeaseReference workerLease
        ) {
            this(taskId, messageId, workerId, workerGroupId, workerLease, null);
        }

        public RoutedResultContext {
            ResultContext.requireNonBlank(taskId, "taskId");
            ResultContext.requireNonBlank(messageId, "messageId");
            ResultContext.requireNonBlank(workerId, "workerId");
            ResultContext.requireNonBlank(workerGroupId, "workerGroupId");
            java.util.Objects.requireNonNull(workerLease, "workerLease");
            if (messageEventName != null && messageEventName.isBlank()) {
                messageEventName = null;
            }
        }
    }
}
