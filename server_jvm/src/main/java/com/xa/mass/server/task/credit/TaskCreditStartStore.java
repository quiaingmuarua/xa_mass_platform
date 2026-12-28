package com.xa.mass.server.task.credit;

import com.xa.mass.kernel.redis.RedisKeyspace;
import com.xa.mass.server.credits.PlatformWallet;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import io.lettuce.core.RedisClient;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.StatefulRedisConnection;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

/** Atomic Task-scoped intent storage. The application owns the content and its validation. */
@Component
public final class TaskCreditStartStore implements AutoCloseable {
    private static final String SCRIPT = """
            local kind = redis.call('TYPE', KEYS[1]).ok
            if kind ~= 'none' and kind ~= 'hash' then return redis.error_reply('Task credit intent is corrupt') end
            local active = redis.call('HGET', KEYS[1], 'active')
            if kind == 'hash' and (not active or not redis.call('HGET', KEYS[1], 'request:' .. active)) then
              return redis.error_reply('Task credit intent is incomplete')
            end
            if ARGV[1] == 'read' then
              if not active then return nil end
              return redis.call('HGET', KEYS[1], 'request:' .. (ARGV[2] == '' and active or ARGV[2]))
            end
            local previous = redis.call('HGET', KEYS[1], 'request:' .. ARGV[2])
            if previous then return previous end
            if (active or '') ~= ARGV[4] then return 'conflict' end
            redis.call('HSET', KEYS[1], 'active', ARGV[2], 'request:' .. ARGV[2], ARGV[3])
            return ARGV[3]
            """;
    private final RedisClient redis;
    private final RedisKeyspace keyspace;
    private StatefulRedisConnection<String, String> connection;
    private boolean closed;
    public TaskCreditStartStore(RedisClient redis, RedisKeyspace keyspace) { this.redis = redis; this.keyspace = keyspace; }
    public @Nullable String read(String taskId, @Nullable String requestId) {
        return evaluate(taskId, "read", requestId == null ? "" : PlatformWallet.requestId(requestId));
    }
    public String reserve(String taskId, String requestId, String content, @Nullable String expectedActive) {
        var result = evaluate(taskId, "reserve", PlatformWallet.requestId(requestId), content,
                expectedActive == null ? "" : PlatformWallet.requestId(expectedActive));
        if (result == null) throw unavailable(null);
        return result;
    }
    public void remove(String taskId) {
        try { connection().sync().unlink(key(taskId)); }
        catch (RuntimeException failed) { throw unavailable(failed); }
    }
    private @Nullable String evaluate(String taskId, String... args) {
        try {
            String encoded = connection().sync().eval(SCRIPT, ScriptOutputType.VALUE, new String[]{key(taskId)}, args);
            if (encoded == null) return null;
            if (encoded.equals("conflict")) throw new ServerException(ServerErrorCode.CREDIT_ADJUSTMENT_CONFLICT, "taskCredits.reserve", null, null);
            return encoded;
        } catch (ServerException known) { throw known;
        } catch (RuntimeException failed) { throw unavailable(failed); }
    }
    private String key(String taskId) {
        return keyspace.base() + ":server:task-credit-start:" + UUID.nameUUIDFromBytes(taskId.getBytes(StandardCharsets.UTF_8));
    }
    private synchronized StatefulRedisConnection<String, String> connection() {
        if (closed) throw new IllegalStateException("Task credit store is closed");
        if (connection == null || !connection.isOpen()) connection = redis.connect();
        return connection;
    }
    @Override public synchronized void close() { closed = true; if (connection != null) connection.close(); }
    private static ServerException unavailable(Throwable cause) {
        return new ServerException(ServerErrorCode.CREDIT_UNAVAILABLE, "taskCredits.store", null, cause);
    }
}
