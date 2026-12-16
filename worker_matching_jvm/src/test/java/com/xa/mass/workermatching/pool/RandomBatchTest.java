package com.xa.mass.workermatching.pool;

import com.xa.mass.kernel.assignment.WorkerMatching.WorkerCandidate;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RandomBatchTest {
    private static final Set<String> KEYS = new LinkedHashSet<>(List.of("A", "B", "C"));

    private static List<WorkerCandidate> candidates(String key, int count) {
        return IntStream.range(0, count).mapToObj(i -> new WorkerCandidate(key + i, 101L + i)).toList();
    }

    @Test void everyReadyTicketMapsToExactlyOneBucketAndKeepsFifo() {
        for (int[] counts : List.of(new int[]{1,1}, new int[]{8,2}, new int[]{1,2}, new int[]{0,4})) {
            int total = counts[0] + counts[1];
            for (int n = 0; n < total; n++) {
                var pool = new WorkerCandidatePool(() -> 1, new CandidateBudget());
                pool.offerBatch("g", "A", candidates("A", counts[0]));
                pool.offerBatch("g", "B", candidates("B", counts[1]));
                int ticket = n;
                assertEquals(candidates(n < counts[0] ? "A" : "B", 1),
                        pool.pollRandomBatch("g", KEYS, Set.of(), 1, bound -> {
                            assertEquals(total, bound);
                            return ticket;
                        }));
            }
        }
    }

    @Test void preferredStockIsExhaustedBeforeWeightedBorrowingInTheSameBatch() {
        for (int n = 0; n < 3; n++) {
            var pool = new WorkerCandidatePool(() -> 1, new CandidateBudget());
            pool.offerBatch("g", "A", candidates("A", 1));
            pool.offerBatch("g", "B", candidates("B", 2));
            pool.offerBatch("g", "C", candidates("C", 2));
            pool.offerBatch("g", "outside", candidates("wrong", 3));
            int ticket = n;
            var bounds = new ArrayList<Integer>();
            var result = pool.pollRandomBatch("g", KEYS, Set.of("C", "outside"), 4, bound -> {
                bounds.add(bound);
                return bound == 3 ? ticket : 0;
            });
            assertEquals(List.of(3, 2), bounds);
            assertEquals(candidates("C", 2), result.subList(0, 2));
            assertEquals(ticket == 0 ? "A0" : "B0", result.get(2).workerId());
            assertEquals(ticket == 0 ? "B0" : "A0", result.get(3).workerId());
            assertEquals(4, pool.summarize("g").totalEntries());
        }
    }

    @Test void preferredSharedClaimRemovesAllViewsBeforeTheDraw() {
        var pool = new WorkerCandidatePool(() -> 1, new CandidateBudget());
        var shared = new WorkerCandidate("shared", 12L);
        var deferred = new WorkerCandidate("later", 13L);
        pool.offerSharedBatch("g", Map.of(shared, Map.of("C", 1L, "A", 1L),
                deferred, Map.of("C", 2000L)), Map.of("C", 2, "A", 1));
        pool.offerBatch("g", "B", candidates("B", 1));
        var result = pool.pollRandomBatch("g", KEYS, Set.of("C"), 3, bound -> {
            assertEquals(1, bound);
            return 0;
        });
        assertEquals(List.of(shared, new WorkerCandidate("B0", 101L)), result);
        assertEquals(1, pool.summarize("g").deferredEntries());
    }

    @Test void sharedViewsDeferredAndExpiredStockDoNotInflateWeights() {
        var now = new AtomicLong(1);
        var budget = new CandidateBudget();
        var pool = new WorkerCandidatePool(now::get, budget);
        pool.offerBatch("g", "A", candidates("expired", 4));
        now.addAndGet(WorkerCandidatePool.CANDIDATE_TTL_MILLIS);
        var shared = new WorkerCandidate("shared", 42L);
        var later = new WorkerCandidate("deferred", 41L);
        pool.offerSharedBatch("g", Map.of(shared, Map.of("A", 1L, "B", 1L),
                later, Map.of("A", now.get() + 1)), Map.of("A", 10, "B", 10));
        pool.offerBatch("g", "B", candidates("B", 2));
        pool.offerBatch("g", "C", candidates("C", 1));
        var bounds = new ArrayList<Integer>();
        assertEquals(List.of(new WorkerCandidate("C0", 101L), new WorkerCandidate("B0", 101L),
                        new WorkerCandidate("B1", 102L), shared),
                pool.pollRandomBatch("g", KEYS, Set.of(), 10, n -> { bounds.add(n); return n - 1; }));
        assertEquals(List.of(4, 3, 2, 1), bounds);
        assertEquals(1, pool.summarize("g").deferredEntries());
        assertTrue(pool.pollRandomBatch("g", KEYS, Set.of(), 1, n -> fail("empty draw")).isEmpty());
        now.incrementAndGet();
        assertEquals(List.of(later), pool.pollRandomBatch("g", KEYS, Set.of(), 1));
        assertEquals(CandidateBudget.PROCESS, budget.available());
    }
}
