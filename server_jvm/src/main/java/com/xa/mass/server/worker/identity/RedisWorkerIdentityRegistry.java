package com.xa.mass.server.worker.identity;

import com.xa.mass.kernel.redis.RedisKeyspace;
import io.lettuce.core.RedisClient;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import io.lettuce.core.codec.StringCodec;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

final class RedisWorkerIdentityRegistry
        implements WorkerIdentityRegistry, AutoCloseable {

    private static final String REGISTER_SCRIPT = """
            local result = {}
            local owner = ARGV[1]
            for i = 2, #ARGV, 2 do
              local current = redis.call('HGET', KEYS[1], ARGV[i])
              if not current then
                current = ARGV[i + 1]
                if owner == '' then
                  redis.call('HSET', KEYS[1], ARGV[i], current)
                else
                  redis.call('HSET', KEYS[1], ARGV[i], current, 'owner:' .. current, owner)
                end
              elseif owner ~= '' and redis.call('HGET', KEYS[1], 'owner:' .. current) ~= owner then
                return redis.error_reply('Worker provider ownership is inconsistent')
              end
              result[#result + 1] = current
            end
            return result
            """;

    private final RedisClient redisClient;
    private final RedisKeyspace keyspace;
    private volatile StatefulRedisConnection<String, String> connection;

    RedisWorkerIdentityRegistry(
            RedisClient redisClient,
            RedisKeyspace keyspace
    ) {
        this.redisClient = Objects.requireNonNull(redisClient, "redisClient");
        this.keyspace = Objects.requireNonNull(keyspace, "keyspace");
    }

    @Override
    public List<String> registerAll(String workerGroupId, List<String> registrationKeys) {
        return registerAll(workerGroupId, registrationKeys, "");
    }

    @Override
    public List<String> registerAll(String workerGroupId, List<String> registrationKeys, String providerUserId) {
        List<String> arguments = new ArrayList<>(1 + registrationKeys.size() * 2);
        arguments.add(providerUserId);
        String prefix = providerUserId.isEmpty() ? "" : "provider:" + providerUserId + ":";
        for (String registrationKey : registrationKeys) {
            arguments.add(prefix + registrationKey);
            arguments.add(UUID.randomUUID().toString());
        }
        return commands().eval(REGISTER_SCRIPT, ScriptOutputType.MULTI,
                new String[]{workerIdsKey(workerGroupId)}, arguments.toArray(String[]::new));
    }

    @Override
    public CompletableFuture<Map<String, String>> providerOwners(String group, List<String> workerIds) {
        String[] fields = workerIds.stream().map(id -> "owner:" + id).toArray(String[]::new);
        return connection().async().hmget(workerIdsKey(group), fields).toCompletableFuture().thenApply(rows -> {
            Map<String, String> owners = new LinkedHashMap<>();
            rows.forEach(row -> {
                if (row.hasValue()) owners.put(row.getKey().substring("owner:".length()), row.getValue());
            });
            return Map.copyOf(owners);
        });
    }

    @Override
    public boolean matches(String group, String user, String coordinate, String worker) {
        return worker.equals(commands().hget(workerIdsKey(group), "provider:" + user + ":" + coordinate));
    }

    @Override
    public void deleteGroup(String workerGroupId) {
        commands().unlink(workerIdsKey(workerGroupId));
    }

    static String registrationPrefix(RedisKeyspace keyspace) { return keyspace.base() + ":worker:identity:"; }

    private String workerIdsKey(String workerGroupId) {
        return registrationPrefix(keyspace) + workerGroupId;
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
}
