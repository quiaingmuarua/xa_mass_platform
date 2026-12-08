package com.xa.mass.workermatching;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.xa.mass.kernel.assignment.EligibilityQuery;
import com.xa.mass.kernel.assignment.RefillTarget;
import com.xa.mass.kernel.assignment.WorkerMatching.WorkerCandidate;
import com.xa.mass.kernel.assignment.WorkerQuery;
import com.xa.mass.kernel.redis.RedisKeyspace;
import com.xa.mass.workermatching.FixedWindowPoolDefinition.WindowLimit;
import com.xa.mass.workermatching.WorkerProperties.WorkerFacts;
import com.xa.mass.workermatching.buckets.TupleBuckets;
import com.xa.mass.workermatching.storage.FactsIndexStore;
import io.lettuce.core.RedisClient;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class MatchingDynamicPoolHotSwapTest {
    private static final long NOW = 1_700_000_000_000L;
    private static final RedisKeyspace KEYSPACE = new RedisKeyspace("test_dynamic_pool_hotswap");

    @Test
    void registersAndUnregistersAnyWindowAndTargetPoolsWithoutDisturbingStaticStock() {
        var client = mock(RedisClient.class);
        var store = spy(new FactsIndexStore(client, KEYSPACE, Map.of()));
        doAnswer(inv -> {
            String group = inv.getArgument(0);
            List<String> ids = inv.getArgument(1);
            var out = new LinkedHashMap<String, WorkerFacts>();
            for (String id : ids) {
                out.put(id, new WorkerFacts(id, group,
                        Map.of("country", "CN"),
                        Map.of("winAt", NOW, "winCnt", 1, "cdUntil", NOW - 1_000L)));
            }
            return out;
        }).when(store).readFactsSnapshot(anyString(), anyList());

        var staticGroups = Map.of("g-static", new MatchingGroup(Set.of("any"), Set.of("worker.any")));
        try (var composition = new MatchingComposition(store, staticGroups, () -> NOW, PoolRegistrations.builtins())) {
            var catalog = composition.catalog();

            // Pre-populate static 'any' pool stock.
            assertEquals(List.of("w-static"), catalog.refill("g-static",
                    List.of(new RefillTarget("any", new EligibilityQuery(Map.of()), 5)),
                    Map.of("w-static", 777L)).admittedWorkerIds());
            assertEquals(9_999, composition.budget().available());

            // 1. Register dynamic ANY on a brand-new WorkerGroup 'g-dyn' (not in startup YAML!).
            var dynAny = PoolRegistrations.any("general-workers", "pool.general-workers");
            composition.registerDynamicPool(dynAny, Set.of("g-dyn"));
            assertTrue(catalog.capabilities("g-dyn").pools().contains("general-workers"));
            assertEquals(Set.of("g-dyn"), catalog.groupsForPool("general-workers"));

            // 2. Register dynamic WINDOW on 'g-static' and 'g-dyn'.
            var winDef = new FixedWindowPoolDefinition("reg-window", "pool.reg-window", "winAt", "winCnt",
                    Map.of("g-static", new WindowLimit(60_000L, 10), "g-dyn", new WindowLimit(60_000L, 5)));
            composition.registerDynamicPool(PoolRegistrations.fixedWindow(winDef), Set.of("g-static", "g-dyn"));

            // 3. Register dynamic TARGET on 'g-dyn'.
            var targetDef = new TargetPoolDefinition("cn-target", "pool.cn-target",
                    List.of(new TupleBuckets.Dimension("country", TupleBuckets.Source.WORKER, "country", true)),
                    null, "cdUntil");
            composition.registerDynamicPool(PoolRegistrations.targetPool(targetDef), Set.of("g-dyn"));

            // Deterministic rotation: reg-window (30) -> cn-target (40) -> any (60) -> general-workers (60).
            assertEquals(List.of("reg-window", "cn-target", "any", "general-workers"), composition.poolOrder());

            // Refill & take on dynamic TARGET and WINDOW pools work immediately.
            assertEquals(List.of("w-cn"), catalog.refill("g-dyn",
                    List.of(new RefillTarget("cn-target", new EligibilityQuery(Map.of("country", List.of("CN"))), 5)),
                    Map.of("w-cn", 101L)).admittedWorkerIds());
            assertEquals(List.of("w-win"), catalog.refill("g-dyn",
                    List.of(new RefillTarget("reg-window", new EligibilityQuery(Map.of()), 5)),
                    Map.of("w-win", 202L)).admittedWorkerIds());
            assertEquals(List.of("w-gen"), catalog.refill("g-dyn",
                    List.of(new RefillTarget("general-workers", new EligibilityQuery(Map.of()), 5)),
                    Map.of("w-gen", 303L)).admittedWorkerIds());
            assertEquals(9_996, composition.budget().available());

            // Observation immediately sees all dynamic pools.
            var obs = catalog.observePool("g-dyn", "cn-target", null, 10, 10);
            assertEquals(1, obs.observation().summary().readyEntries());

            // Capture reference to removed pool to verify close() prevents racing budget leaks.
            var removedTargetPool = composition.pools().get("cn-target");
            assertNotNull(removedTargetPool);

            // Unregister dynamic TARGET pool -> reclaims its 1 budget slot and closes the pool.
            composition.unregisterDynamicPool("cn-target");
            assertEquals(9_997, composition.budget().available());
            assertFalse(catalog.capabilities("g-dyn").pools().contains("cn-target"));
            assertTrue(catalog.groupsForPool("cn-target").isEmpty());
            assertThrows(IllegalArgumentException.class, () -> catalog.normalizeQuery("g-dyn",
                    new WorkerQuery("pool.cn-target", Map.of())));

            // Racing offerBatch on the closed pool must admit nothing and leak zero budget.
            assertTrue(removedTargetPool.offerBatch("g-dyn", "k", List.of(new WorkerCandidate("w-race", 999L))).isEmpty());
            assertEquals(9_997, composition.budget().available());

            // Unregister remaining dynamic pools -> budget returns to 9_999 (static 'w-static' untouched!).
            composition.unregisterDynamicPool("reg-window");
            composition.unregisterDynamicPool("general-workers");
            assertEquals(9_999, composition.budget().available());
            assertEquals(Map.of("m1", new WorkerCandidate("w-static", 777L)),
                    catalog.take("g-static", Map.of("m1", new WorkerQuery("worker.any", Map.of()))));
            assertEquals(10_000, composition.budget().available());
        }
        verifyNoInteractions(client);
    }

    @Test
    void rejectsInvalidDynamicRegistrationsAndProtectsStaticPools() {
        var client = mock(RedisClient.class);
        var store = new FactsIndexStore(client, KEYSPACE, Map.of());
        var staticGroups = Map.of("g1", new MatchingGroup(Set.of("any"), Set.of("worker.any")));
        try (var composition = new MatchingComposition(store, staticGroups, () -> NOW, PoolRegistrations.builtins())) {
            // Static pool name collision.
            assertThrows(IllegalArgumentException.class, () -> composition.registerDynamicPool(
                    PoolRegistrations.any("any", "pool.any2"), Set.of("g1")));
            assertThrows(IllegalArgumentException.class, () -> composition.registerDynamicPool(
                    PoolRegistrations.any("country", "pool.country2"), Set.of("g1")));
            // Reserved/static function name collision.
            assertThrows(IllegalArgumentException.class, () -> composition.registerDynamicPool(
                    PoolRegistrations.any("alt-any", "worker.any"), Set.of("g1")));
            assertThrows(IllegalArgumentException.class, () -> composition.registerDynamicPool(
                    PoolRegistrations.any("alt-phone", "worker.phone"), Set.of("g1")));
            // PlatformLease and companion property-index pools are forbidden dynamically.
            var leaseDef = new PartitionedLeasePoolDefinition("dyn-lease", "pool.dyn-lease", "phone", "country", Set.of("A"));
            assertThrows(IllegalArgumentException.class, () -> composition.registerDynamicPool(
                    PoolRegistrations.partitionedLease(leaseDef), Set.of("g1")));
            var qualDef = new QualifiedCountryDefinition("dyn-qual", "pool.dyn-qual", "pool.dyn-qual.phone", "k", "v", "country");
            assertThrows(IllegalArgumentException.class, () -> composition.registerDynamicPool(
                    PoolRegistrations.qualifiedCountry(qualDef), Set.of("g1")));
            // Empty groups rejected.
            assertThrows(IllegalArgumentException.class, () -> composition.registerDynamicPool(
                    PoolRegistrations.any("empty-groups", "pool.empty-groups"), Set.of()));
            // Unregister static or unknown pool rejected.
            assertThrows(IllegalArgumentException.class, () -> composition.unregisterDynamicPool("any"));
            assertThrows(IllegalArgumentException.class, () -> composition.unregisterDynamicPool("unknown"));
        }
        verifyNoInteractions(client);
    }

    @Test
    void concurrentHotSwapsAndReadsRemainConsistentAndLeakNoBudget() throws Exception {
        var client = mock(RedisClient.class);
        var store = new FactsIndexStore(client, KEYSPACE, Map.of());
        var staticGroups = Map.of("g1", new MatchingGroup(Set.of("any"), Set.of("worker.any")));
        try (var composition = new MatchingComposition(store, staticGroups, () -> NOW, PoolRegistrations.builtins())) {
            var catalog = composition.catalog();
            var running = new AtomicBoolean(true);
            var failure = new AtomicReference<Throwable>();
            var executor = Executors.newFixedThreadPool(3);
            try {
                Future<?> reader = executor.submit(() -> {
                    while (running.get() && failure.get() == null) {
                        try {
                            catalog.observePoolInventory();
                            catalog.capabilities("g1");
                            catalog.refill("g1", List.of(new RefillTarget("any", new EligibilityQuery(Map.of()), 5)),
                                    Map.of("w-static", 11L));
                            catalog.take("g1", Map.of("m1", new WorkerQuery("worker.any", Map.of())));
                        } catch (Throwable error) {
                            failure.compareAndSet(null, error);
                        }
                    }
                });
                Future<?> writer = executor.submit(() -> {
                    try {
                        for (int i = 0; i < 40 && failure.get() == null; i++) {
                            String poolName = "dyn-" + i;
                            String fnName = "pool." + poolName;
                            composition.registerDynamicPool(PoolRegistrations.any(poolName, fnName), Set.of("g1"));
                            catalog.refill("g1", List.of(new RefillTarget(poolName, new EligibilityQuery(Map.of()), 2)),
                                    Map.of("wd-" + i, 50L + i));
                            composition.unregisterDynamicPool(poolName);
                        }
                    } catch (Throwable error) {
                        failure.compareAndSet(null, error);
                    } finally {
                        running.set(false);
                    }
                });
                writer.get(15, TimeUnit.SECONDS);
                reader.get(15, TimeUnit.SECONDS);
            } finally {
                executor.shutdownNow();
            }
            assertNull(failure.get(), () -> "Unexpected concurrency error: " + failure.get());
            composition.pools().values().forEach(pool -> pool.clearGroup("g1"));
            assertEquals(10_000, composition.budget().available());
        }
    }
}
