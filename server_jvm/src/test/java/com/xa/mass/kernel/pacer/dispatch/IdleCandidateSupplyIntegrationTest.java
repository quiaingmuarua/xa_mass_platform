package com.xa.mass.kernel.pacer.dispatch;

import com.xa.mass.kernel.assignment.*;
import com.xa.mass.kernel.score.redis.RedisWorkerScoreCore;
import com.xa.mass.kernel.task.TaskRuntime.*;
import com.xa.mass.server.testsupport.RedisTestScope;
import com.xa.mass.workermatching.*;
import com.xa.mass.workermatching.buckets.TupleBuckets;
import com.xa.mass.workermatching.storage.FactsIndexStore;
import io.lettuce.core.RedisClient;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import static com.xa.mass.kernel.score.redis.WorkerScoreRedisFixture.*;
import static com.xa.mass.kernel.score.WorkerScoreCore.WorkerScoreTransitionStatus.*;
import static com.xa.mass.server.testsupport.ServerIntegrationProfile.REDIS_URL;
import static org.assertj.core.api.Assertions.assertThat;

@Tag("redis-owner")
class IdleCandidateSupplyIntegrationTest {
    private static final String GROUP = "capabilities";
    private static final String POOL = "resources";
    private static final String FUNCTION = "worker.capability";
    private static final List<String> GROUPS = List.of(GROUP);

    private static RefillTarget target(String capability, int count) {
        return new RefillTarget(POOL, new EligibilityQuery(Map.of("capability", List.of(capability))), count);
    }

    private static WorkerQuery query(String capability) {
        return new WorkerQuery(FUNCTION, Map.of("capability", List.of(capability)));
    }

    @Test
    void rejectedWorkersCanServeLaterDemandWithoutWaitingThirtySeconds() {
        var scope = RedisTestScope.create("late_demand");
        var client = RedisClient.create(REDIS_URL);
        var now = new AtomicLong(slotStart(System.currentTimeMillis()));
        var definition = new TargetPoolDefinition(POOL, FUNCTION, List.of(
                new TupleBuckets.Dimension("capability", TupleBuckets.Source.WORKER, "capability", true)), null, null);
        try (var connection = client.connect(); var scores = new RedisWorkerScoreCore(client, scope.keyspace(), now::get);
                var composition = new MatchingComposition(new FactsIndexStore(client, scope.keyspace(), Map.of()),
                        Map.of(GROUP, new MatchingGroup(Set.of(POOL), Set.of(FUNCTION))), now::get,
                        List.of(PoolRegistrations.targetPool(definition)))) {
            var redis = connection.sync();
            try {
                var facts = new LinkedHashMap<String, Map<String, String>>();
                for (int i = 0; i < 10; i++) facts.put("w" + i, Map.of("capability", i == 0 ? "blue" : "other"));
                composition.properties().upsertWorkerFactsBatch(GROUP, facts);
                // Retained HOT age starts at 50 ms. The restricted Worker is offline.
                long hot = dueOrdinaryScore(now.get() + 950);
                facts.keySet().forEach(id -> redis.zadd(scope.keyspace().base() + ":worker:score:" + GROUP, hot, id));
                var config = Map.of("priority", "0", "maxRetryTimes", "1");
                var restricted = new TaskDescriptor("restricted", GROUP, TaskIdleDisposition.PARK_WHEN_IDLE,
                        config, List.of(target("restricted", 10)), null, Map.of());
                var invoice = new TaskDescriptor("invoice", GROUP, TaskIdleDisposition.PARK_WHEN_IDLE,
                        config, List.of(target("blue", 1)), null, Map.of());
                var matching = composition.catalog();
                var policy = new WorkerEligibilityRefillPolicy(scores, matching, null, 100, now::get);
                var hints = new CandidateRecycleHints(() -> TimeUnit.MILLISECONDS.toNanos(now.get()));
                assertThat(policy.refill(GROUPS, List.of(restricted), hints)).isZero();
                var ids = List.copyOf(facts.keySet());
                var rejected = readScores(redis, scope.keyspace(), GROUP, ids);
                assertThat(rejected.values()).allMatch(score -> mark(score) == 1);
                var both = List.of(restricted, invoice);
                for (int i = 0; i < 19; i++) {
                    now.addAndGet(50);
                    assertThat(policy.refill(GROUPS, both, hints)).isZero();
                }
                assertThat(readScores(redis, scope.keyspace(), GROUP, ids)).isEqualTo(rejected);
                now.addAndGet(50);
                assertThat(policy.refill(GROUPS, both, hints)).isZero(); // Recycle into the current slot.
                now.addAndGet(50);
                assertThat(policy.refill(GROUPS, both, hints)).isOne();
                var blue = matching.take(GROUP, Map.of("invoice", query("blue"))).get("invoice");
                assertThat(blue.workerId()).isEqualTo("w0");
                long until = now.get() + 5000;
                assertThat(scores.acquireObservedHotScoreLeases(GROUP, Map.of("w0", rejected.get("w0")), until)
                        .get("w0").status()).isEqualTo(STALE);
                var lease = scores.acquireObservedHotScoreLeases(GROUP, Map.of("w0", blue.expectedScore()), until).get("w0");
                assertThat(lease.status()).isEqualTo(TRANSITIONED);
                now.addAndGet(1500);
                policy.refill(GROUPS, both, hints);
                assertThat(readScores(redis, scope.keyspace(), GROUP, ids)).containsEntry("w0", lease.score());
            } finally { scope.cleanup(redis); }
        } finally { client.shutdown(); }
    }

    @ParameterizedTest
    @CsvSource({"A,2,65000,0,1,30000", "B,2,65000,0,1,30000", "A,1,65000,0,1,30000", "B,1,65000,0,1,30000",
            "A,2,1000,0,1,30000", "A,2,1000,28750,1,30000", "A,2,1000,29100,1,30000",
            "B,2,1000,59000,1,30000", "B,2,1000,60100,1,30000", "A,1,1000,0,35,30000",
            "A,2,500,0,1,1000", "B,2,1000,0,1,1000", "A,1,1000,0,35,1000"})
    void activeTargetDoesNotStrandIdlePeer(String first, int replicas, int idle, int resident, int executions, int age) {
        var scope = RedisTestScope.create("idle_candidates");
        var client = RedisClient.create(REDIS_URL);
        var now = new AtomicLong(slotStart(System.currentTimeMillis()));
        var definition = new TargetPoolDefinition(POOL, FUNCTION, List.of(
                new TupleBuckets.Dimension("capability", TupleBuckets.Source.WORKER, "capability", true)), null, null);
        try (var connection = client.connect(); var scores = new RedisWorkerScoreCore(client, scope.keyspace(), now::get);
                var composition = new MatchingComposition(new FactsIndexStore(client, scope.keyspace(), Map.of()),
                        Map.of(GROUP, new MatchingGroup(Set.of(POOL), Set.of(FUNCTION))), now::get,
                        List.of(PoolRegistrations.targetPool(definition)))) {
            var redis = connection.sync();
            try {
                var facts = new LinkedHashMap<String, Map<String, String>>();
                facts.put("a1", Map.of("capability", "A"));
                if (replicas == 2) facts.put("a2", Map.of("capability", "A"));
                facts.put("b1", Map.of("capability", "B"));
                composition.properties().upsertWorkerFactsBatch(GROUP, facts);
                // dueOrdinaryScore places the ordinary coordinate one second behind its argument.
                long hot = dueOrdinaryScore(now.get() + 1000 - idle);
                if (age == 30_000) addBusyHotWorkers(redis, scope.keyspace(), GROUP, now.get());
                facts.keySet().forEach(id -> redis.zadd(scope.keyspace().base() + ":worker:score:" + GROUP, hot, id));
                var targets = List.of(target("A", replicas), target("B", 1));
                var tasks = List.of(new TaskDescriptor("idle", GROUP, TaskIdleDisposition.PARK_WHEN_IDLE,
                        Map.of("priority", "0", "maxRetryTimes", "1"), targets, null, Map.of()));
                var matching = composition.catalog();
                var policy = new WorkerEligibilityRefillPolicy(scores, matching, null, 100, now::get);
                var hints = new CandidateRecycleHints(() -> TimeUnit.MILLISECONDS.toNanos(now.get()));
                assertThat(policy.refill(GROUPS, tasks, hints)).isEqualTo(facts.size());
                var ids = List.copyOf(facts.keySet());
                var initial = readScores(redis, scope.keyspace(), GROUP, ids);
                for (int i = 0; i < executions; i++) {
                    var active = matching.take(GROUP, Map.of("first", query(first))).get("first");
                    var hold = scores.acquireObservedHotScoreLeases(GROUP, Map.of(active.workerId(), active.expectedScore()),
                            now.get() + resident + 5000).get(active.workerId());
                    assertThat(hold.status()).isEqualTo(TRANSITIONED);
                    // An open deficit for the first target drives supply from the same Group.
                    now.addAndGet(resident);
                    for (int round = 0; round < 5; round++) {
                        now.addAndGet(50);
                        policy.refill(GROUPS, tasks, hints);
                    }
                    if (i + 1 < executions) {
                        assertThat(scores.releaseObservedHotScoreHolds(GROUP, Map.of(active.workerId(), hold.score()),
                                now.get()).get(active.workerId()).status()).isEqualTo(TRANSITIONED);
                        now.addAndGet(750);
                        policy.refill(GROUPS, tasks, hints);
                    }
                }
                var current = readScores(redis, scope.keyspace(), GROUP, ids);
                var second = first.equals("A") ? "B" : "A";
                var selected = matching.take(GROUP, Map.of("second", query(second))).get("second");
                assertThat(hints.pending()).as("no requalified peer deferred behind its own occurrence").isZero();
                assertThat(selected).isNotNull();
                assertThat(facts.get(selected.workerId())).containsEntry("capability", second);
                String id = selected.workerId();
                assertThat(selected.expectedScore()).isEqualTo(current.get(id));
                if (idle + resident + 250 + (executions - 1) * 1000 > age) {
                    assertThat(current.get(id)).isNotEqualTo(initial.get(id));
                    assertThat(scores.acquireObservedHotScoreLeases(GROUP, Map.of(id, initial.get(id)),
                            now.get() + 5000).get(id).status()).isEqualTo(STALE);
                } else {
                    assertThat(current.get(id)).isEqualTo(initial.get(id));
                }
                assertThat(scores.acquireObservedHotScoreLeases(GROUP, Map.of(selected.workerId(), selected.expectedScore()),
                        now.get() + 5000).get(selected.workerId()).status()).isEqualTo(TRANSITIONED);
            } finally { scope.cleanup(redis); }
        } finally { client.shutdown(); }
    }
}
