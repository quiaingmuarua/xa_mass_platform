package com.xa.mass.client;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Administrator provisioning and owner calls on Server-managed RPC channels. */
public final class Rpc {
    private static final Duration MAX_SERVER_WAIT = Duration.ofSeconds(60);
    private final RuntimeClient client;

    Rpc(RuntimeClient client) {
        this.client = client;
    }

    /** A null owner selects the caller. A null refill selects the configured Group default. */
    public String prepare(String project, String group, String ownerUserId, List<? extends Map<String, ?>> refill) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("projectId", project);
        request.put("workerGroupId", group);
        if (ownerUserId != null) request.put("ownerUserId", ownerUserId);
        if (refill != null) request.put("refill", List.copyOf(refill));
        Object value = client.post("/api/v1/tasks/rpc", request).get("taskId");
        if (!(value instanceof String taskId) || taskId.isBlank()) {
            throw RuntimeClient.malformed(200, true);
        }
        return taskId;
    }

    /** Submits once. A null wait selects the Server default. A not_observed Item may still execute. */
    public Map<String, Result> call(String taskId, List<Item> items, Duration wait) {
        return call(taskId, items, wait, requestTimeout(wait));
    }

    Duration requestTimeout(Duration wait) {
        // When the Server selects the wait, its configured value is unknown to this client.
        return (wait == null ? MAX_SERVER_WAIT : wait).plus(client.timeout());
    }

    /** Allows callers with an end-to-end deadline to bound the entire HTTP exchange. */
    public Map<String, Result> call(String taskId, List<Item> items, Duration wait, Duration requestTimeout) {
        if (items.isEmpty() || items.size() > 100) throw new IllegalArgumentException("RPC calls require 1..100 Items");
        Set<String> ids = new HashSet<>();
        List<Map<String, Object>> encoded = new ArrayList<>(items.size());
        for (Item item : items) {
            ids.add(item.messageId());
            encoded.add(Map.of("messageId", item.messageId(), "eventCode", item.eventCode(),
                    "payload", item.payload(), "workerSelector", item.workerSelector()));
        }
        var request = new LinkedHashMap<String, Object>();
        request.put("items", encoded);
        if (wait != null) {
            long millis = wait.toMillis();
            if (millis < 1 || millis > MAX_SERVER_WAIT.toMillis()) throw new IllegalArgumentException("Expected a wait of 1..60000 ms");
            request.put("waitTimeoutMillis", millis);
        }
        Map<String, Object> response = client.post("/api/v1/tasks/" + RuntimeClient.segment(taskId) + "/items:call",
                request, requestTimeout);
        return decodeResults(response, ids);
    }

    /** Consumes stored raw RPC Results once. A lost response may follow successful consumption. */
    public Map<String, Result> take(String taskId, List<String> messageIds) {
        if (messageIds.isEmpty() || messageIds.size() > 1000
                || messageIds.stream().anyMatch(id -> id == null || id.isBlank())) {
            throw new IllegalArgumentException("RPC take requires 1..1000 non-blank message IDs");
        }
        var ids = List.copyOf(messageIds);
        var response = client.post("/api/v1/tasks/" + RuntimeClient.segment(taskId) + "/results:take", ids);
        return decodeResults(response, new HashSet<>(ids));
    }

    private static Map<String, Result> decodeResults(Map<String, Object> response, Set<String> ids) {
        if (!response.keySet().equals(ids)) throw RuntimeClient.malformed(200, true);
        var results = new LinkedHashMap<String, Result>();
        response.forEach((id, value) -> {
            if (!(value instanceof Map<?, ?> row) || !(row.get("status") instanceof String status)) {
                throw RuntimeClient.malformed(200, true);
            }
            Object payload = row.get("opaqueResultPayload");
            if (!Set.of("succeeded", "failed", "not_observed").contains(status)
                    || (payload != null && !(payload instanceof String))
                    || "succeeded".equals(status) != (payload != null)) {
                throw RuntimeClient.malformed(200, true);
            }
            results.put(id, new Result(status, (String) payload));
        });
        return Collections.unmodifiableMap(results);
    }

    public record Item(String messageId, String eventCode, Map<String, Object> payload,
                       Map<String, Object> workerSelector) {
        public Item {
            if (messageId == null || messageId.isBlank() || eventCode == null || eventCode.isBlank()) {
                throw new IllegalArgumentException("RPC Item requires messageId and eventCode");
            }
            // Opaque JSON objects can contain explicit null property values.
            payload = Collections.unmodifiableMap(new LinkedHashMap<>(Objects.requireNonNull(payload)));
            workerSelector = Collections.unmodifiableMap(new LinkedHashMap<>(Objects.requireNonNull(workerSelector)));
        }
    }

    public record Result(String status, String opaqueResultPayload) {}
}
