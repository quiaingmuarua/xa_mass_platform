package com.xa.mass.batchchecks.proof;

import static com.xa.mass.batchchecks.proof.ProofSupport.*;
import com.xa.mass.kernel.redis.RedisKeyspace;
import com.xa.mass.kernel.redis.TaskRedisKeys;
import com.xa.mass.workerdelivery.json.Jsons;
import com.xa.mass.workermatching.WorkerProperties.WorkerFacts;
import com.xa.mass.workermatching.storage.FactsIndexStore;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import java.util.*;

/**
 * Narrow white-box audit for this Scenario proof, separate from HTTP business actions.
 * Only known IDs, <=100 per read. Reuses Owner key construction/Facts decoding; no inventory,
 * Score, Report, write, or scan. No equivalent full Item point-read exists in the public API.
 */
final class RuntimeAudit implements AutoCloseable {
    private final RedisKeyspace keys;
    private final RedisClient client;
    private final StatefulRedisConnection<String,String> connection;
    private final FactsIndexStore facts;
    RuntimeAudit(String url, String scope) {
        require(scope.startsWith("test_"), "audit-requires-test-scope");
        keys = new RedisKeyspace(scope); client = RedisClient.create(url);
        connection = client.connect(); facts = new FactsIndexStore(client, keys, Map.of());
    }
    Map<String,WorkerFacts> facts(String group, List<String> ids) {
        require(!ids.isEmpty() && ids.size() <= 100, "facts-point-read-bound");
        return facts.loadWorkerFacts(group, ids);
    }
    Map<String,Map<String,Object>> items(String task, List<String> ids) {
        require(!ids.isEmpty() && ids.size() <= 100, "item-point-read-bound");
        var result = new LinkedHashMap<String,Map<String,Object>>();
        connection.sync().hmget(TaskRedisKeys.items(keys, task), ids.toArray(String[]::new)).forEach(row -> {
            if (row.hasValue()) result.put(row.getKey(), Jsons.parseObject(row.getValue()));
        });
        return result;
    }
    boolean payloadsReleased(String task) {
        return connection.sync().exists(TaskRedisKeys.items(keys, task), TaskRedisKeys.results(keys, task)) == 0;
    }
    @Override public void close() { facts.close(); connection.close(); client.shutdown(); }
}
