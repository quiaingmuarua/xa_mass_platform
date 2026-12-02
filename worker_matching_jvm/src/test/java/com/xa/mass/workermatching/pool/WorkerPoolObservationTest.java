package com.xa.mass.workermatching.pool;

import static org.junit.jupiter.api.Assertions.*;

import com.xa.mass.kernel.assignment.WorkerMatching.WorkerCandidate;
import com.xa.mass.workermatching.DefaultWorkerMatchingCatalog;
import com.xa.mass.workermatching.MatchingGroup;
import com.xa.mass.workermatching.WorkerMatchingCatalog;
import com.xa.mass.workermatching.functions.EmptyInputPoolQueryFunction;
import com.xa.mass.workermatching.refill.AnyPoolPolicy;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class WorkerPoolObservationTest {

    @Test
    void observeIsStrictlyReadOnlyAndNeverReclaimsExpiredOrConsumesReadyEntries() {
        var now = new AtomicLong(10_000L);
        var budget = new CandidateBudget();
        var pool = new WorkerCandidatePool(now::get, budget);

        pool.offerBatch("group-a", "default", List.of(new WorkerCandidate("w-expired", 101L)));
        now.set(80_000L); // 70s elapsed -> w-expired is expiredPending (> 60s TTL)

        var shared = new LinkedHashMap<WorkerCandidate, Map<String, Long>>();
        shared.put(new WorkerCandidate("w-ready", 202L), Map.of("us", 80_000L));
        shared.put(new WorkerCandidate("w-deferred", 303L), Map.of("us", 95_000L));
        pool.offerSharedBatch("group-a", shared, Map.of("us", 10));
        // Re-add an old entry, then advance clock past 60s TTL so w-old, w-ready, w-deferred become expiredPending
        now.set(80_000L);
        pool.offerBatch("group-a", "old", List.of(new WorkerCandidate("w-old", 404L)));
        now.set(145_000L);
        pool.offerBatch("group-a", "fresh", List.of(new WorkerCandidate("w-fresh", 505L)));

        var beforeBudget = budget.snapshot();
        var summary = pool.summarize("group-a");
        var obs = pool.observe("group-a", null, 20, 20);
        var afterBudget = budget.snapshot();

        assertEquals(beforeBudget, afterBudget);
        assertEquals(1L, beforeBudget.expiredUnused());
        assertEquals(4, summary.totalEntries());
        assertEquals(1, summary.readyEntries());
        assertEquals(0, summary.deferredEntries());
        assertEquals(3, summary.expiredPendingEntries());
        assertEquals(3, summary.bucketCount());
        assertEquals(summary, obs.summary());
        assertFalse(obs.bucketsTruncated());
        assertFalse(obs.samplesTruncated());
        assertEquals(4, obs.samples().size());
        // Ready entries come first before expiredPending entries
        var first = obs.samples().get(0);
        assertEquals("w-fresh", first.workerId());
        assertTrue(first.ready());
        assertEquals(WorkerCandidatePool.CANDIDATE_TTL_MILLIS, first.ttlRemainingMillis());
        assertNull(first.availableAtMillis());
        assertFalse(first.expiredPending());

        // Verify w-fresh is still consumable after observe()
        var taken = pool.pollBatch("group-a", Set.of("fresh"), 1);
        assertEquals(List.of("w-fresh"), taken.stream().map(WorkerCandidate::workerId).toList());
    }

    @Test
    void observeEnforcesBucketAndSampleBoundsAndSupportsBucketFilter() {
        var now = new AtomicLong(100_000L);
        var budget = new CandidateBudget();
        var pool = new WorkerCandidatePool(now::get, budget);

        for (int b = 1; b <= 5; b++) {
            String bucket = "b-" + b;
            pool.offerBatch("g1", bucket, List.of(
                    new WorkerCandidate("w-" + b + "-1", b * 10L + 1),
                    new WorkerCandidate("w-" + b + "-2", b * 10L + 2)
            ));
        }

        var bounded = pool.observe("g1", null, 2, 3);
        assertEquals(5, bounded.summary().bucketCount());
        assertEquals(10, bounded.summary().totalEntries());
        assertEquals(2, bounded.buckets().size());
        assertTrue(bounded.bucketsTruncated());
        assertEquals(3, bounded.samples().size());
        assertTrue(bounded.samplesTruncated());

        var filtered = pool.observe("g1", "b-3", 20, 1);
        assertEquals(1, filtered.samples().size());
        assertEquals("b-3", filtered.samples().get(0).bucketKey());
        assertEquals("w-3-1", filtered.samples().get(0).workerId());
        assertTrue(filtered.samplesTruncated());

        assertThrows(IllegalArgumentException.class, () -> pool.observe("g1", null, 0, 10));
        assertThrows(IllegalArgumentException.class, () -> pool.observe("g1", null, 51, 10));
        assertThrows(IllegalArgumentException.class, () -> pool.observe("g1", null, 10, 51));
    }

    @Test
    void observePrioritizesReadyBeforeDeferredAndExposesAvailableAtOnlyForDeferred() {
        var now = new AtomicLong(100_000L);
        var budget = new CandidateBudget();
        var pool = new WorkerCandidatePool(now::get, budget);

        var shared = new LinkedHashMap<WorkerCandidate, Map<String, Long>>();
        shared.put(new WorkerCandidate("w-deferred", 111L), Map.of("us", 115_000L));
        shared.put(new WorkerCandidate("w-ready", 222L), Map.of("us", 100_000L));
        pool.offerSharedBatch("g2", shared, Map.of("us", 10));

        var obs = pool.observe("g2", "us", 10, 10);
        assertEquals(2, obs.samples().size());
        assertEquals("w-ready", obs.samples().get(0).workerId());
        assertTrue(obs.samples().get(0).ready());
        assertNull(obs.samples().get(0).availableAtMillis());

        assertEquals("w-deferred", obs.samples().get(1).workerId());
        assertFalse(obs.samples().get(1).ready());
        assertEquals(115_000L, obs.samples().get(1).availableAtMillis());
    }

    @Test
    void catalogObservesInventoryAndRejectsDisabledGroupOrPool() {
        var now = new AtomicLong(50_000L);
        var budget = new CandidateBudget();
        var anyPool = new WorkerCandidatePool(now::get, budget);
        anyPool.offerBatch("demo-sim", "default", List.of(new WorkerCandidate("w-1", 777L)));

        var catalog = new DefaultWorkerMatchingCatalog(
                budget,
                Map.of("any", anyPool),
                now::get,
                Map.of("any", new AnyPoolPolicy(anyPool)),
                Map.of("worker.any", new EmptyInputPoolQueryFunction(anyPool)),
                Map.of(
                        "demo-sim", new MatchingGroup(Set.of("any"), Set.of("worker.any")),
                        "empty-sim", new MatchingGroup(Set.of(), Set.of())
                ),
                List.of("any"),
                Set.of(),
                Map.of("worker.any", "any"),
                Map.of("any", WorkerMatchingCatalog.PoolKind.BUILTIN),
                g -> {},
                (g, w) -> {}
        );

        var inv = catalog.observePoolInventory();
        assertEquals(50_000L, inv.observedAtMillis());
        assertEquals(WorkerCandidatePool.CANDIDATE_TTL_MILLIS, inv.candidateTtlMillis());
        assertEquals(1, inv.budget().resident());
        assertEquals(10_000, inv.budget().processCapacity());
        assertEquals(1_000, inv.budget().perEligibilityCapacity());
        assertEquals(1, inv.entries().size());
        assertEquals("demo-sim", inv.entries().get(0).workerGroupId());
        assertEquals("any", inv.entries().get(0).poolName());
        assertEquals(WorkerMatchingCatalog.PoolKind.BUILTIN, inv.entries().get(0).kind());
        assertEquals(List.of("worker.any"), inv.entries().get(0).queryFunctions());
        assertEquals(1, inv.entries().get(0).stock().readyEntries());

        var sampled = catalog.observePool("demo-sim", "any", null, 20, 20);
        assertEquals("demo-sim", sampled.workerGroupId());
        assertEquals(
                List.of("w-1"),
                sampled.observation().samples().stream().map(WorkerCandidatePool.SampledWorker::workerId).toList()
        );

        assertThrows(IllegalArgumentException.class, () -> catalog.observePool("empty-sim", "any", null, 20, 20));
        assertThrows(IllegalArgumentException.class, () -> catalog.observePool("unknown", "any", null, 20, 20));
    }
}
