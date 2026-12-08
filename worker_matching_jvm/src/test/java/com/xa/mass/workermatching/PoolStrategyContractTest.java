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
import com.xa.mass.workermatching.functions.EmptyInputPoolQueryFunction;
import com.xa.mass.workermatching.pool.WorkerCandidatePool;
import com.xa.mass.workermatching.refill.PoolMaintenance;
import com.xa.mass.workermatching.storage.FactsIndexStore;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import io.lettuce.core.codec.StringCodec;
import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Parameterized Pool Strategy Contract Test Suite (TCK).
 * Every built-in, standard, and custom {@link PoolRegistration} must satisfy these invariants.
 */
class PoolStrategyContractTest {
    private static final String GROUP_A = "group-a";
    private static final String GROUP_B = "group-b";
    private static final long NOW = 1_700_000_000_000L;
    private static final RedisKeyspace KEYSPACE = new RedisKeyspace("test_pool_strategy_tck");

    record PoolContractFixture(
            String name,
            PoolRegistration registration,
            String poolFunction,
            boolean readsFacts,
            RefillTarget validRefillTarget,
            EligibilityQuery invalidRefillQuery,
            WorkerQuery validQuery,
            WorkerQuery invalidQuery,
            Map<String, Object> qualifiedWorkerProps,
            Map<String, Object> qualifiedPlatformProps
    ) {
        @Override public String toString() {
            return name;
        }
    }

    static Stream<PoolContractFixture> allPoolFixtures() {
        var windowDef = new FixedWindowPoolDefinition(
                "tck-window", "tck.window", "windowAt", "windowCount",
                Map.of(GROUP_A, new WindowLimit(60_000L, 10), GROUP_B, new WindowLimit(60_000L, 10))
        );
        var targetDef = new TargetPoolDefinition(
                "tck-target", "tck.target",
                List.of(new TupleBuckets.Dimension("country", TupleBuckets.Source.WORKER, "country", true)),
                new TargetPoolDefinition.FixedWindowSpec(
                        "tckAt", "tckCount",
                        Map.of(GROUP_A, new WindowLimit(60_000L, 10), GROUP_B, new WindowLimit(60_000L, 10))
                ),
                "tckCooldownUntil"
        );
        var leaseDef = new PartitionedLeasePoolDefinition(
                "tck-lease", "tck.lease", "phone", "country", Set.of("appA")
        );
        var qualifiedDef = new QualifiedCountryDefinition(
                "tck-qualified", "tck.qualified", "tck.qualified.phone",
                "tck.enabled", "yes", "country"
        );
        var qualityDef = new QualityPoolDefinition(
                "tck-quality", "tck.quality",
                new QualityThreshold("qualityScore", new BigDecimal("80"))
        );

        return Stream.of(
                new PoolContractFixture(
                        "any",
                        PoolRegistrations.any(),
                        "worker.any",
                        false,
                        new RefillTarget("any", new EligibilityQuery(Map.of()), 5),
                        new EligibilityQuery(Map.of("worker.country", List.of("CN"))),
                        new WorkerQuery("worker.any", Map.of()),
                        new WorkerQuery("worker.any", Map.of("unexpected", "x")),
                        Map.of(),
                        Map.of()
                ),
                new PoolContractFixture(
                        "country",
                        PoolRegistrations.country(),
                        "worker.country",
                        true,
                        new RefillTarget("country", new EligibilityQuery(Map.of("worker.country", List.of("CN"))), 5),
                        new EligibilityQuery(Map.of("workerId", List.of("w1"))),
                        new WorkerQuery("worker.country", List.of("CN")),
                        new WorkerQuery("worker.country", List.of("invalid-country")),
                        Map.of("country", "CN"),
                        Map.of()
                ),
                new PoolContractFixture(
                        "proof-facts",
                        PoolRegistrations.proofFacts(),
                        "proof.worker.facts",
                        true,
                        new RefillTarget("proof-facts", new EligibilityQuery(Map.of("worker.proofPool", List.of("p1"))), 5),
                        new EligibilityQuery(Map.of("unknownField", List.of("x"))),
                        new WorkerQuery("proof.worker.facts", Map.of("proofPool", "p1")),
                        new WorkerQuery("proof.worker.facts", Map.of("unknownField", "x")),
                        Map.of("proofPool", "p1", "proofTarget", "t1"),
                        Map.of("proofEnabled", "true")
                ),
                new PoolContractFixture(
                        "fixed-window",
                        PoolRegistrations.fixedWindow(windowDef),
                        windowDef.functionName(),
                        true,
                        new RefillTarget(windowDef.poolName(), new EligibilityQuery(Map.of()), 5),
                        new EligibilityQuery(Map.of("worker.country", List.of("CN"))),
                        new WorkerQuery(windowDef.functionName(), Map.of()),
                        new WorkerQuery(windowDef.functionName(), Map.of("country", "CN")),
                        Map.of(),
                        Map.of("windowAt", NOW, "windowCount", 1)
                ),
                new PoolContractFixture(
                        "target-pool",
                        PoolRegistrations.targetPool(targetDef),
                        targetDef.functionName(),
                        true,
                        new RefillTarget(targetDef.poolName(), new EligibilityQuery(Map.of("country", List.of("CN"))), 5),
                        new EligibilityQuery(Map.of("unknownDim", List.of("CN"))),
                        new WorkerQuery(targetDef.functionName(), Map.of("country", List.of("CN"))),
                        new WorkerQuery(targetDef.functionName(), Map.of("unknownDim", List.of("CN"))),
                        Map.of("country", "CN"),
                        Map.of("tckAt", NOW, "tckCount", 1, "tckCooldownUntil", NOW - 1_000L)
                ),
                new PoolContractFixture(
                        "partitioned-lease",
                        PoolRegistrations.partitionedLease(leaseDef),
                        leaseDef.functionName(),
                        true,
                        new RefillTarget(leaseDef.poolName(),
                                new EligibilityQuery(Map.of("partition", List.of("appA"), "worker.country", List.of("CN"))), 5),
                        new EligibilityQuery(Map.of("partition", List.of("unknownApp"), "worker.country", List.of("CN"))),
                        new WorkerQuery(leaseDef.functionName(), Map.of("partition", "appA", "country", "CN")),
                        new WorkerQuery(leaseDef.functionName(), Map.of("partition", "unknownApp", "country", "CN")),
                        Map.of("phone", "+8613800000001", "country", "CN"),
                        Map.of()
                ),
                new PoolContractFixture(
                        "qualified-country",
                        PoolRegistrations.qualifiedCountry(qualifiedDef),
                        qualifiedDef.poolFunctionName(),
                        true,
                        new RefillTarget(qualifiedDef.poolName(), new EligibilityQuery(Map.of("worker.country", List.of("CN"))), 5),
                        new EligibilityQuery(Map.of("worker.phone", List.of("+8613800000001"))),
                        new WorkerQuery(qualifiedDef.poolFunctionName(), Map.of("country", List.of("CN"))),
                        new WorkerQuery(qualifiedDef.poolFunctionName(), Map.of("unknown", "x")),
                        Map.of("tck.enabled", "yes", "country", "CN"),
                        Map.of()
                ),
                new PoolContractFixture(
                        "quality",
                        PoolRegistrations.quality(qualityDef),
                        qualityDef.functionName(),
                        true,
                        new RefillTarget(qualityDef.poolName(), new EligibilityQuery(Map.of()), 5),
                        new EligibilityQuery(Map.of("worker.country", List.of("CN"))),
                        new WorkerQuery(qualityDef.functionName(), Map.of()),
                        new WorkerQuery(qualityDef.functionName(), Map.of("unexpected", "x")),
                        Map.of(),
                        Map.of("qualityScore", 88)
                ),
                new PoolContractFixture(
                        "custom-threshold",
                        customThresholdRegistration("tck-custom-threshold", "tck.custom.threshold", 80),
                        "tck.custom.threshold",
                        true,
                        new RefillTarget("tck-custom-threshold", new EligibilityQuery(Map.of()), 5),
                        new EligibilityQuery(Map.of("unsupported", List.of("x"))),
                        new WorkerQuery("tck.custom.threshold", Map.of()),
                        new WorkerQuery("tck.custom.threshold", Map.of("unsupported", "x")),
                        Map.of(),
                        Map.of("qualityScore", 95)
                )
        );
    }

    @ParameterizedTest
    @MethodSource("allPoolFixtures")
    void normalizationIsIdempotentRejectsInvalidInputsAndDoesNotTouchFactsOrStock(PoolContractFixture fixture) {
        try (var harness = Harness.create(fixture)) {
            var catalog = harness.catalog();
            int initialBudget = harness.composition.budget().available();

            var normalizedQuery = catalog.normalizeQuery(GROUP_A, fixture.validQuery());
            assertEquals(normalizedQuery, catalog.normalizeQuery(GROUP_A, normalizedQuery));

            var normalizedRefill = catalog.normalizeRefill(GROUP_A, List.of(fixture.validRefillTarget()));
            assertEquals(normalizedRefill, catalog.normalizeRefill(GROUP_A, normalizedRefill));

            assertThrows(IllegalArgumentException.class, () -> catalog.normalizeQuery(GROUP_A, fixture.invalidQuery()));
            assertThrows(IllegalArgumentException.class, () -> catalog.normalizeQuery("unknown-group", fixture.validQuery()));
            assertThrows(IllegalArgumentException.class, () -> catalog.normalizeRefill(GROUP_A,
                    List.of(new RefillTarget(fixture.registration().poolName(), fixture.invalidRefillQuery(), 1))));
            assertThrows(IllegalArgumentException.class, () -> catalog.normalizeRefill("unknown-group",
                    List.of(fixture.validRefillTarget())));

            assertEquals(0, harness.factsReadCount.get());
            assertEquals(initialBudget, harness.composition.budget().available());
            verifyNoInteractions(harness.client);
        }
    }

    @ParameterizedTest
    @MethodSource("allPoolFixtures")
    void emptyRefillAndEmptyTakeAreNoOpsWithoutFactsReads(PoolContractFixture fixture) {
        try (var harness = Harness.create(fixture)) {
            var catalog = harness.catalog();
            int initialBudget = harness.composition.budget().available();

            var outcome = catalog.refill(GROUP_A, List.of(fixture.validRefillTarget()), Map.of());
            assertTrue(outcome.admittedWorkerIds().isEmpty());
            assertTrue(outcome.fullDeferredWorkerIds().isEmpty());
            assertTrue(catalog.take(GROUP_A, Map.of()).isEmpty());

            assertEquals(0, harness.factsReadCount.get());
            assertEquals(initialBudget, harness.composition.budget().available());
            verifyNoInteractions(harness.client);
        }
    }

    @ParameterizedTest
    @MethodSource("allPoolFixtures")
    void opaqueKernelFenceIsPreservedVerbatimAndZeroScoreIsRejected(PoolContractFixture fixture) {
        try (var harness = Harness.create(fixture)) {
            var catalog = harness.catalog();
            long opaqueFence = 987_654_321_012L;

            assertThrows(IllegalArgumentException.class, () -> catalog.refill(
                    GROUP_A, List.of(fixture.validRefillTarget()), Map.of("w-zero", 0L)));

            var outcome = catalog.refill(GROUP_A, List.of(fixture.validRefillTarget()), Map.of("w1", opaqueFence));
            assertEquals(List.of("w1"), outcome.admittedWorkerIds());

            var taken = catalog.take(GROUP_A, Map.of("msg-1", fixture.validQuery()));
            assertEquals(Map.of("msg-1", new WorkerCandidate("w1", opaqueFence)), taken);
            assertEquals(10_000, harness.composition.budget().available());
        }
    }

    @ParameterizedTest
    @MethodSource("allPoolFixtures")
    void refillTakeAndPurgeMaintainStrictGroupIsolation(PoolContractFixture fixture) {
        try (var harness = Harness.create(fixture)) {
            var catalog = harness.catalog();

            assertEquals(List.of("wa"), catalog.refill(
                    GROUP_A, List.of(fixture.validRefillTarget()), Map.of("wa", 101L)).admittedWorkerIds());
            assertEquals(List.of("wb"), catalog.refill(
                    GROUP_B, List.of(fixture.validRefillTarget()), Map.of("wb", 202L)).admittedWorkerIds());

            catalog.purgeWorkerGroup(GROUP_A);

            assertTrue(catalog.take(GROUP_A, Map.of("m-a", fixture.validQuery())).isEmpty());
            assertEquals(Map.of("m-b", new WorkerCandidate("wb", 202L)),
                    catalog.take(GROUP_B, Map.of("m-b", fixture.validQuery())));
            assertEquals(10_000, harness.composition.budget().available());
        }
    }

    @ParameterizedTest
    @MethodSource("allPoolFixtures")
    void factsReadFailureLeavesStockAndBudgetUntouched(PoolContractFixture fixture) {
        if (!fixture.readsFacts()) return;
        try (var harness = Harness.create(fixture)) {
            harness.failFactsReads = true;
            int initialBudget = harness.composition.budget().available();

            assertThrows(IllegalStateException.class, () -> harness.catalog().refill(
                    GROUP_A, List.of(fixture.validRefillTarget()), Map.of("w1", 55L)));

            assertEquals(initialBudget, harness.composition.budget().available());
            assertEquals(0, harness.composition.pools().get(fixture.registration().poolName())
                    .summarize(GROUP_A).totalEntries());
        }
    }

    @ParameterizedTest
    @MethodSource("allPoolFixtures")
    void refillRespectsMaxAcceptedAndReturnsDisjointAdmittedAndDeferredSubsets(PoolContractFixture fixture) {
        try (var harness = Harness.create(fixture)) {
            var poolName = fixture.registration().poolName();
            var policy = harness.composition.policies().get(poolName);
            var offered = new LinkedHashMap<String, Long>();
            for (int i = 1; i <= 5; i++) {
                offered.put("w" + i, 100L + i);
            }
            var outcome = policy.refill(GROUP_A, Map.of(fixture.validRefillTarget().target(), 5), offered, 2);

            assertEquals(2, outcome.admittedWorkerIds().size());
            assertTrue(offered.keySet().containsAll(outcome.admittedWorkerIds()));
            assertTrue(offered.keySet().containsAll(outcome.fullDeferredWorkerIds()));
            for (String admitted : outcome.admittedWorkerIds()) {
                assertFalse(outcome.fullDeferredWorkerIds().contains(admitted));
            }
        }
    }

    @ParameterizedTest
    @MethodSource("allPoolFixtures")
    void poolObservationIsReadOnlyAndDoesNotLeakExpectedScore(PoolContractFixture fixture) {
        try (var harness = Harness.create(fixture)) {
            var catalog = harness.catalog();
            long secretFence = 444_555_666L;
            catalog.refill(GROUP_A, List.of(fixture.validRefillTarget()), Map.of("w1", secretFence));

            int readsBefore = harness.factsReadCount.get();
            int budgetBefore = harness.composition.budget().available();

            var inventory = catalog.observePoolInventory();
            var detail = catalog.observePool(GROUP_A, fixture.registration().poolName(), null, 10, 10);

            assertEquals(readsBefore, harness.factsReadCount.get());
            assertEquals(budgetBefore, harness.composition.budget().available());
            assertFalse(inventory.entries().isEmpty());
            assertEquals(1, detail.observation().summary().readyEntries());
            assertFalse(detail.toString().contains(Long.toString(secretFence)));
            assertFalse(inventory.toString().contains(Long.toString(secretFence)));
        }
    }

    @ParameterizedTest
    @MethodSource("allPoolFixtures")
    void purgeWorkerAndPurgeGroupRemoveStockAndRestoreCandidateBudget(PoolContractFixture fixture) {
        try (var harness = Harness.create(fixture)) {
            var catalog = harness.catalog();
            var offered = new LinkedHashMap<String, Long>();
            offered.put("w1", 11L);
            offered.put("w2", 22L);
            assertEquals(List.of("w1", "w2"), catalog.refill(
                    GROUP_A, List.of(fixture.validRefillTarget()), offered).admittedWorkerIds());

            int budgetWithTwo = harness.composition.budget().available();
            assertTrue(budgetWithTwo < 10_000);

            catalog.purgeWorker(GROUP_A, "w1");
            assertTrue(harness.composition.budget().available() > budgetWithTwo);
            assertEquals(1, harness.composition.pools().get(fixture.registration().poolName())
                    .summarize(GROUP_A).totalEntries());

            catalog.purgeWorkerGroup(GROUP_A);
            assertEquals(10_000, harness.composition.budget().available());
            assertEquals(0, harness.composition.pools().get(fixture.registration().poolName())
                    .summarize(GROUP_A).totalEntries());
        }
    }

    @Test
    void registrationFailsFastOnDuplicateNamesInvalidGroupWiringAndMismatchedAssembly() {
        var client = mock(RedisClient.class);
        var customA = customThresholdRegistration("dup-pool", "tck.dup.a", 50);
        var customDupPool = customThresholdRegistration("dup-pool", "tck.dup.b", 50);
        var customDupFn = customThresholdRegistration("other-pool", "tck.dup.a", 50);
        var customReservedFn = customThresholdRegistration("reserved-fn-pool", "worker.phone", 50);

        assertThrows(IllegalArgumentException.class, () -> MatchingComposition.create(
                client, KEYSPACE, Map.of(), List.of(customA, customDupPool)));
        assertThrows(IllegalArgumentException.class, () -> MatchingComposition.create(
                client, KEYSPACE, Map.of(), List.of(customA, customDupFn)));
        assertThrows(IllegalArgumentException.class, () -> MatchingComposition.create(
                client, KEYSPACE, Map.of(), List.of(customReservedFn)));
        assertThrows(IllegalArgumentException.class, () -> MatchingComposition.create(
                client, KEYSPACE,
                Map.of(GROUP_A, new MatchingGroup(Set.of(), Set.of("tck.dup.a"))),
                List.of(customA)));
        assertThrows(IllegalArgumentException.class, () -> MatchingComposition.create(
                client, KEYSPACE,
                Map.of(GROUP_A, new MatchingGroup(Set.of("nonexistent-pool"), Set.of())),
                List.of(customA)));

        PoolRegistration mismatchedAssembly = new PoolRegistration() {
            @Override public String poolName() { return "broken-pool"; }
            @Override public WorkerMatchingCatalog.PoolKind kind() { return WorkerMatchingCatalog.PoolKind.BUILTIN; }
            @Override public Set<String> poolFunctionNames() { return Set.of("declared.fn"); }
            @Override public AssembledPool assemble(WorkerCandidatePool pool, PoolAssemblyContext context) {
                return new AssembledPool(new com.xa.mass.workermatching.refill.AnyPoolPolicy(pool),
                        Map.of("wrong.fn", new EmptyInputPoolQueryFunction(pool)));
            }
        };
        assertThrows(IllegalArgumentException.class, () -> MatchingComposition.create(
                client, KEYSPACE,
                Map.of(GROUP_A, new MatchingGroup(Set.of("broken-pool"), Set.of("declared.fn"))),
                List.of(mismatchedAssembly)));

        verifyNoInteractions(client);
    }

    @Test
    void poolOrderIsDeterministicIndependentOfInputOrderAndPlacesSelectiveBeforeAny() {
        var client = mock(RedisClient.class);
        var custom = customThresholdRegistration("custom-quality", "tck.custom.quality", 80);
        var window = new FixedWindowPoolDefinition("win-a", "tck.win.a", "at", "count",
                Map.of(GROUP_A, new WindowLimit(60_000L, 10)));
        var qualified = new QualifiedCountryDefinition("qual-a", "tck.qual.a", "tck.qual.a.phone",
                "ok", "yes", "country");

        var forward = List.of(
                PoolRegistrations.proofFacts(),
                PoolRegistrations.country(),
                PoolRegistrations.fixedWindow(window),
                custom,
                PoolRegistrations.any(),
                PoolRegistrations.qualifiedCountry(qualified)
        );
        var reversed = new ArrayList<>(forward);
        Collections.reverse(reversed);

        var group = new MatchingGroup(
                Set.of("proof-facts", "country", "win-a", "custom-quality", "any", "qual-a"),
                Set.of("proof.worker.facts", "worker.country", "tck.win.a", "tck.custom.quality", "worker.any", "tck.qual.a")
        );
        var expected = List.of("proof-facts", "country", "win-a", "custom-quality", "any", "qual-a");

        try (var first = MatchingComposition.create(client, KEYSPACE, Map.of(GROUP_A, group), forward);
             var second = MatchingComposition.create(client, KEYSPACE, Map.of(GROUP_A, group), reversed)) {
            assertEquals(expected, first.poolOrder());
            assertEquals(expected, second.poolOrder());
        }
        verifyNoInteractions(client);
    }

    private static PoolRegistration customThresholdRegistration(String poolName, String functionName, int minScore) {
        return new PoolRegistration() {
            @Override public String poolName() { return poolName; }
            @Override public WorkerMatchingCatalog.PoolKind kind() { return WorkerMatchingCatalog.PoolKind.BUILTIN; }
            @Override public Set<String> poolFunctionNames() { return Set.of(functionName); }
            @Override public AssembledPool assemble(WorkerCandidatePool pool, PoolAssemblyContext context) {
                return new AssembledPool(
                        new ThresholdPoolPolicy(pool, context.factsSnapshotReader(), minScore),
                        Map.of(functionName, new EmptyInputPoolQueryFunction(pool))
                );
            }
        };
    }

    private static final class ThresholdPoolPolicy extends PoolMaintenance<Boolean> {
        private final BiFunction<String, List<String>, Map<String, WorkerFacts>> readFacts;
        private final int minScore;

        ThresholdPoolPolicy(WorkerCandidatePool pool,
                BiFunction<String, List<String>, Map<String, WorkerFacts>> readFacts,
                int minScore) {
            super(pool);
            this.readFacts = readFacts;
            this.minScore = minScore;
        }

        @Override protected EligibilityQuery normalize(String group, EligibilityQuery query) {
            if (!query.query().isEmpty()) {
                throw new IllegalArgumentException("threshold pool requires an empty target");
            }
            return query;
        }

        @Override protected Map<String, Boolean> readQualifications(String group, List<String> ids) {
            var snapshots = readFacts.apply(group, ids);
            var qualified = new LinkedHashMap<String, Boolean>();
            for (String id : ids) {
                var snapshot = snapshots.get(id);
                if (snapshot == null) continue;
                Object raw = snapshot.platformProperties().get("qualityScore");
                if (raw instanceof Number n && n.intValue() >= minScore) {
                    qualified.put(id, true);
                }
            }
            return qualified;
        }

        @Override protected @Nullable String bucketKey(String group, String workerId, @Nullable Boolean qualified) {
            return Boolean.TRUE.equals(qualified) ? "qualified" : null;
        }

        @Override protected Map<EligibilityQuery, Set<String>> matchingKeys(String group,
                Collection<EligibilityQuery> queries, Set<String> keys) {
            var matched = keys.contains("qualified") ? Set.of("qualified") : Set.<String>of();
            var result = new LinkedHashMap<EligibilityQuery, Set<String>>();
            for (var q : queries) result.put(q, matched);
            return result;
        }
    }

    private static final class Harness implements AutoCloseable {
        final RedisClient client;
        final FactsIndexStore store;
        final MatchingComposition composition;
        final AtomicInteger factsReadCount = new AtomicInteger();
        boolean failFactsReads;

        @SuppressWarnings("unchecked")
        static Harness create(PoolContractFixture fixture) {
            var client = mock(RedisClient.class);
            var connection = (StatefulRedisConnection<String, String>) mock(StatefulRedisConnection.class);
            var commands = (RedisCommands<String, String>) mock(RedisCommands.class);
            when(client.connect(StringCodec.UTF8)).thenReturn(connection);
            when(connection.sync()).thenReturn(commands);
            when(commands.zmscore(anyString(), any(String[].class))).thenAnswer(inv -> {
                int memberCount = Math.max(0, inv.getArguments().length - 1);
                return Collections.nCopies(memberCount, null);
            });
            when(commands.del(any(String[].class))).thenReturn(1L);
            when(commands.hdel(anyString(), any(String[].class))).thenReturn(1L);

            var group = new MatchingGroup(Set.of(fixture.registration().poolName()), Set.of(fixture.poolFunction()));
            var groups = Map.of(GROUP_A, group, GROUP_B, group);
            var registrations = List.of(fixture.registration());
            var store = spy(new FactsIndexStore(client, KEYSPACE,
                    MatchingComposition.indexedPropertiesForRegistrations(groups, registrations)));

            var harness = new Harness(client, store, groups, registrations, fixture);
            doAnswer(inv -> {
                harness.factsReadCount.incrementAndGet();
                if (harness.failFactsReads) throw new IllegalStateException("simulated facts read failure");
                List<String> ids = inv.getArgument(1);
                var result = new LinkedHashMap<String, Map<String, Object>>();
                for (String id : ids) result.put(id, fixture.qualifiedWorkerProps());
                return result;
            }).when(store).readWorkerFacts(anyString(), anyList());

            doAnswer(inv -> {
                harness.factsReadCount.incrementAndGet();
                if (harness.failFactsReads) throw new IllegalStateException("simulated snapshot read failure");
                String grp = inv.getArgument(0);
                List<String> ids = inv.getArgument(1);
                var result = new LinkedHashMap<String, WorkerFacts>();
                for (String id : ids) {
                    result.put(id, new WorkerFacts(id, grp,
                            fixture.qualifiedWorkerProps(), fixture.qualifiedPlatformProps()));
                }
                return result;
            }).when(store).readFactsSnapshot(anyString(), anyList());

            doNothing().when(store).deleteGroup(anyString());
            doNothing().when(store).deleteWorker(anyString(), anyString());

            return harness;
        }

        private Harness(RedisClient client, FactsIndexStore store, Map<String, MatchingGroup> groups,
                Collection<PoolRegistration> registrations, PoolContractFixture fixture) {
            this.client = client;
            this.store = store;
            this.composition = new MatchingComposition(store, groups, () -> NOW, registrations);
        }

        DefaultWorkerMatchingCatalog catalog() {
            return composition.catalog();
        }

        @Override public void close() {
            composition.close();
        }
    }
}
