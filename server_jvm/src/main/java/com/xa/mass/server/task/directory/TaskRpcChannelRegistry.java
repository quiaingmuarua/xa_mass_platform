package com.xa.mass.server.task.directory;

import com.xa.mass.kernel.redis.RedisKeyspace;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import io.lettuce.core.RedisClient;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.StatefulRedisConnection;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/**
 * Active Server-owned RPC channel slot mapping {@code (projectId, ownerUserId, workerGroupId, poolKey)}
 * to one Server-minted {@code rpc-<32-hex>} Task ID.
 *
 * <p>Deduplicates active raw channel provisioning when configuration matches and rejects conflicting
 * configuration explicitly.
 */
@Service
public class TaskRpcChannelRegistry implements AutoCloseable {
    public static final String METADATA_KEY = "server.rpcChannelKey";
    public static final String NO_POOL_KEY = "none";

    public static String poolKey(@Nullable String poolName) {
        if (poolName == null || poolName.isBlank()) {
            return NO_POOL_KEY;
        }
        return "pool:" + poolName;
    }

    private static final String RESERVE = """
            if redis.call('EXISTS', KEYS[1]) == 1 then
              local row = redis.call('HMGET', KEYS[1], 'taskId', 'fingerprint', 'inputOwner')
              if not row[1] or not row[2] or not row[3] then return redis.error_reply('RPC channel slot is corrupt') end
              return row
            end
            redis.call('HSET', KEYS[1], 'taskId', ARGV[1], 'fingerprint', ARGV[2], 'inputOwner', ARGV[3])
            return {ARGV[1], ARGV[2], ARGV[3]}
            """;

    private static final String REMOVE = """
            if redis.call('HGET', KEYS[1], 'taskId') ~= ARGV[1] then return 0 end
            return redis.call('UNLINK', KEYS[1])
            """;

    private final RedisClient redis;
    private final RedisKeyspace space;
    private StatefulRedisConnection<String, String> connection;
    private boolean closed;

    public TaskRpcChannelRegistry(RedisClient redis, RedisKeyspace space) {
        this.redis = redis;
        this.space = space;
    }

    public record Claim(String key, String taskId) {}

    // A separate, single service record survives retiring Task directory removal.
    // Its identity excludes the mutable declaration so a configuration change cannot hide an old Task.
    public enum Phase { SINGLE, PREPARING, RETIRING }

    public record ServiceSlot(String fingerprint, long revision, String current, String other, Phase phase) {
        public ServiceSlot {
            if (revision < 1 || !fingerprint.matches("[a-f0-9]{64}") || phase == null
                    || (phase == Phase.SINGLE) != other.isEmpty() || current.equals(other)
                    || current.isEmpty() && phase != Phase.PREPARING)
                throw new IllegalArgumentException("Invalid RPC service slot");
        }
        public ServiceSlot next(String serving, String second, Phase state) {
            return new ServiceSlot(fingerprint, Math.incrementExact(revision), serving, second, state);
        }
    }

    private static final String PUBLISH = """
            local prior = redis.call('HGET', KEYS[1], 'revision')
            if ARGV[1] == '0' then
              if redis.call('EXISTS', KEYS[1]) == 1 then return 0 end
            elseif prior ~= ARGV[1] or redis.call('HGET', KEYS[1], 'fingerprint') ~= ARGV[2]
                or redis.call('HGET', KEYS[1], 'current') ~= ARGV[3]
                or redis.call('HGET', KEYS[1], 'other') ~= ARGV[4]
                or redis.call('HGET', KEYS[1], 'phase') ~= ARGV[5] then return 0 end
            redis.call('HSET', KEYS[1], 'fingerprint', ARGV[2], 'revision', ARGV[6],
                       'current', ARGV[7], 'other', ARGV[8], 'phase', ARGV[9])
            return 1
            """;

    private String serviceKey(String project, String owner) {
        return space.base() + ":server:rpc-service:" + identity(project, owner);
    }

    public @Nullable ServiceSlot readService(String project, String owner) {
        var row = connection().sync().hgetall(serviceKey(project, owner));
        if (row.isEmpty()) return null;
        if (row.size() != 5) throw new IllegalStateException("Invalid RPC service slot");
        return new ServiceSlot(row.get("fingerprint"), Long.parseLong(row.get("revision")),
                row.get("current"), row.get("other"), Phase.valueOf(row.get("phase")));
    }

    public void publishService(String project, String owner, @Nullable ServiceSlot previous, ServiceSlot next) {
        if (previous != null && !previous.fingerprint().equals(next.fingerprint()))
            throw new IllegalArgumentException("RPC service configuration changed");
        Long changed = connection().sync().eval(PUBLISH, ScriptOutputType.INTEGER,
                new String[]{serviceKey(project, owner)}, previous == null ? "0" : Long.toString(previous.revision()),
                next.fingerprint(), previous == null ? "" : previous.current(), previous == null ? "" : previous.other(),
                previous == null ? "" : previous.phase().name(), Long.toString(next.revision()),
                next.current(), next.other(), next.phase().name());
        if (changed == null || changed != 1)
            throw new ServerException(ServerErrorCode.TASK_STATE_CONFLICT, "taskRpc.publish",
                    "RPC service identity changed", null);
    }

    /** Creates the real candidate identity without reserving any durable channel state. */
    public Claim candidate(String projectId, String ownerUserId, String workerGroupId, String poolKey) {
        return new Claim(identity(projectId, ownerUserId, workerGroupId, poolKey),
                "rpc-" + UUID.randomUUID().toString().replace("-", ""));
    }

    public Claim reserve(Claim candidate, String inputOwner, String fingerprint) {
        try {
            List<?> row = connection().sync().eval(
                    RESERVE,
                    ScriptOutputType.MULTI,
                    new String[]{key(candidate.key())},
                    candidate.taskId(),
                    fingerprint,
                    inputOwner
            );
            if (!fingerprint.equals(row.get(1)) || !inputOwner.equals(row.get(2))) {
                throw new ServerException(
                        ServerErrorCode.TASK_CALL_REGISTRATION_CONFLICT,
                        "taskRpc.prepare",
                        "RPC channel already exists with different configuration",
                        null
                );
            }
            return new Claim(candidate.key(), String.valueOf(row.getFirst()));
        } catch (ServerException known) {
            throw known;
        } catch (RuntimeException failure) {
            throw new ServerException(
                    ServerErrorCode.TASK_CALL_REGISTRATION_UNAVAILABLE,
                    "taskRpc.prepare",
                    "RPC channel slot is unconfirmed",
                    failure
            );
        }
    }

    public boolean isCurrent(Claim claim) {
        return claim.taskId().equals(connection().sync().hget(key(claim.key()), "taskId"));
    }

    public void remove(String slotKey, String taskId) {
        Long removed = connection().sync().eval(REMOVE, ScriptOutputType.INTEGER, new String[]{key(slotKey)}, taskId);
        if (removed == null) {
            throw new IllegalStateException("RPC channel slot removal is unconfirmed");
        }
    }

    static String identity(String... parts) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            for (String part : parts) {
                byte[] value = part.getBytes(StandardCharsets.UTF_8);
                digest.update(ByteBuffer.allocate(4).putInt(value.length).array());
                digest.update(value);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private String key(String identity) {
        if (identity == null || !identity.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("Invalid RPC channel slot key");
        }
        return space.base() + ":server:rpc-channel:" + identity;
    }

    private synchronized StatefulRedisConnection<String, String> connection() {
        if (closed) {
            throw new IllegalStateException("RPC channel registry is closed");
        }
        if (connection == null || !connection.isOpen()) {
            connection = redis.connect();
        }
        return connection;
    }

    @Override
    public synchronized void close() {
        closed = true;
        if (connection != null) {
            connection.close();
        }
    }
}
