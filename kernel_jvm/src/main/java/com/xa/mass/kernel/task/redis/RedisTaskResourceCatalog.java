package com.xa.mass.kernel.task.redis;

import com.xa.mass.kernel.assignment.RefillTarget;

import com.xa.mass.kernel.redis.RedisKeyspace;
import com.xa.mass.kernel.task.TaskResourceCatalog;
import com.xa.mass.kernel.task.TaskRuntime.TaskIdleDisposition;
import com.xa.mass.kernel.task.TaskRuntime.TaskDescriptor;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import io.lettuce.core.codec.StringCodec;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

public final class RedisTaskResourceCatalog
        implements TaskResourceCatalog, AutoCloseable {

    private final RedisClient redisClient;
    private final ObjectMapper mapper = JsonMapper.builder().build();
    private final RedisKeyspace keyspace;
    private volatile StatefulRedisConnection<String, String> connection;

    public RedisTaskResourceCatalog(
            RedisClient redisClient,
            RedisKeyspace keyspace
    ) {
        this.redisClient = redisClient;
        this.keyspace = java.util.Objects.requireNonNull(
                keyspace,
                "keyspace"
        );
    }

    @Override
    public Map<String, TaskDescriptor> loadTaskAllocationDescriptors(
            List<String> taskIds
    ) {
        if (taskIds == null) {
            throw new IllegalArgumentException("taskIds must be present");
        }
        var descriptors = new LinkedHashMap<String, TaskDescriptor>();
        for (String taskId : taskIds) {
            if (taskId == null || taskId.isEmpty()) {
                throw new IllegalArgumentException(
                        "taskIds must be non-empty"
                );
            }
            Map<String, String> fields = commands().hgetall(
                    taskDescriptorKey(taskId)
            );
            descriptors.put(
                    taskId,
                    fields.isEmpty() ? null : decode(taskId, fields)
            );
        }
        return descriptors;
    }

    private TaskDescriptor decode(
            String taskId,
            Map<String, String> fields
    ) {
        try {
            if (!fields.keySet().containsAll(Set.of(
                    "workerGroupId",
                    "idleDisposition",
                    "configJson",
                    "refillJson", "dataPhase"
            )) || !Set.of("workerGroupId", "idleDisposition", "configJson", "refillJson", "name", "metadataJson", "dataPhase", "frozenAtMillis", "rpcRetired")
                    .containsAll(fields.keySet())) {
                throw new IllegalArgumentException(
                        "Task descriptor fields are invalid"
                );
            }
            com.xa.mass.kernel.task.TaskRuntime.TaskDataPhase.valueOf(required(fields, "dataPhase"));
            if (fields.containsKey("rpcRetired") && (!"1".equals(fields.get("rpcRetired"))
                    || !"PARK_WHEN_IDLE".equals(fields.get("idleDisposition"))))
                throw new IllegalArgumentException("Invalid RPC retirement marker");
            String workerGroupId = required(
                    fields,
                    "workerGroupId"
            );
            TaskIdleDisposition idleDisposition =
                    TaskIdleDisposition.valueOf(required(
                            fields,
                            "idleDisposition"
                    ));
            Map<String, String> config = mapper.readValue(
                    required(fields, "configJson"),
                    new TypeReference<>() {
                    }
            );
            List<Map<String, Object>> targets = mapper.readValue(
                    required(fields, "refillJson"), new TypeReference<>() {});
            if (targets == null) throw new IllegalArgumentException("refillJson must be an array");
            var declarations = new java.util.ArrayList<RefillTarget>();
            for (var target : targets) {
                if (target == null || !target.keySet().equals(Set.of("poolName", "target", "count"))
                        || !(target.get("target") instanceof Map<?, ?>)) {
                    throw new IllegalArgumentException("refill target fields are invalid");
                }
                declarations.add(RefillTarget.parse(target));
            }
            Map<String, String> metadata = new LinkedHashMap<>();
            if (fields.containsKey("metadataJson")) {
                Map<String, Object> decoded = mapper.readValue(fields.get("metadataJson"), new TypeReference<>() {});
                if (decoded == null) throw new IllegalArgumentException("Task metadata must be an object");
                decoded.forEach((key, value) -> {
                    if (!(value instanceof String text)) throw new IllegalArgumentException("Task metadata values must be strings");
                    metadata.put(key, text);
                });
            }
            return new TaskDescriptor(
                    taskId,
                    workerGroupId,
                    idleDisposition,
                    config,
                    declarations,
                    fields.get("name"), metadata
            );
        } catch (JacksonException | IllegalArgumentException error) {
            throw new IllegalStateException(
                    "Task descriptor is corrupt",
                    error
            );
        }
    }

    private RedisCommands<String, String> commands() {
        return connection().sync();
    }

    private StatefulRedisConnection<String, String> connection() {
        StatefulRedisConnection<String, String> current = connection;
        if (current == null || !current.isOpen()) {
            synchronized (this) {
                current = connection;
                if (current == null || !current.isOpen()) {
                    current = redisClient.connect(StringCodec.UTF8);
                    connection = current;
                }
            }
        }
        return current;
    }

    @Override
    public void close() {
        StatefulRedisConnection<String, String> current = connection;
        if (current != null) {
            current.close();
        }
    }

    private String taskDescriptorKey(String taskId) {
        return keyspace.base() + ":task:" + taskId + ":descriptor";
    }

    private static String required(
            Map<String, String> fields,
            String name
    ) {
        String value = fields.get(name);
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException(name + " is missing");
        }
        return value;
    }
}
