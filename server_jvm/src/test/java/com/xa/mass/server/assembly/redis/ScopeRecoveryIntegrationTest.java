package com.xa.mass.server.assembly.redis;

import static com.xa.mass.server.testsupport.ServerIntegrationProfile.REDIS_URL;
import static org.assertj.core.api.Assertions.*;

import com.xa.mass.server.testsupport.RedisTestScope;
import com.xa.mass.server.worker.identity.WorkerIdentityService;
import io.lettuce.core.RedisClient;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@Tag("redis-owner")
class ScopeRecoveryIntegrationTest {
    @Test void restoreIsBoundToOneStoppedDeploymentAndCannotOverwrite(@TempDir Path dir) throws Exception {
        var first = RedisTestScope.create("accounts");
        var second = RedisTestScope.create("neighbor");
        var file = dir.resolve("redis.scope");
        var client = RedisClient.create(REDIS_URL);
        try (var connection = client.connect()) {
            var redis = connection.sync();
            var hash = first.keyspace().base() + ":worker:identity:g";
            var expiry = first.keyspace().base() + ":expiring";
            var outside = second.keyspace().base() + ":unrelated";
            try {
                redis.hset(hash, "owner:worker", "host1");
                redis.hset(hash, "provider:host1:registration", "worker");
                redis.hset(second.keyspace().base() + ":worker:identity:g", "owner:other", "host2");
                assertThat(WorkerIdentityService.registeredProviders(first.keyspace(), REDIS_URL)).containsExactly("host1");
                redis.setex(expiry, 600, "volatile");
                redis.set(outside, "unrelated");
                long deadline = redis.pexpiretime(expiry);
                ScopeRecovery.run("accounts", first.keyspace(), REDIS_URL, new String[]{"db","backup-scope", file.toString()});
                var sum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
                var restore = new String[]{"db","restore-scope", file.toString(), sum};
                assertThatThrownBy(() -> ScopeRecovery.run("accounts", first.keyspace(), REDIS_URL, restore))
                        .isInstanceOf(IOException.class);
                first.cleanup(redis);
                assertThatThrownBy(() -> ScopeRecovery.run("accounts", first.keyspace(), REDIS_URL,
                        new String[]{"db", "restore-scope", file.toString(), "wrong-checksum"}))
                        .isInstanceOf(IOException.class);
                assertThatThrownBy(() -> ScopeRecovery.run("other", first.keyspace(), REDIS_URL, restore))
                        .isInstanceOf(IOException.class);
                assertThatThrownBy(() -> ScopeRecovery.run("accounts", second.keyspace(), REDIS_URL, restore))
                        .isInstanceOf(IOException.class);
                assertThat(redis.exists(hash, expiry)).isZero();
                ScopeRecovery.run("accounts", first.keyspace(), REDIS_URL, restore);
                assertThat(redis.hget(hash,"owner:worker")).isEqualTo("host1");
                assertThat(redis.pexpiretime(expiry)).isEqualTo(deadline);
                assertThat(redis.get(outside)).isEqualTo("unrelated");
            } finally {
                first.cleanup(redis);
                second.cleanup(redis);
            }
        } finally { client.shutdown(); }
    }
}
