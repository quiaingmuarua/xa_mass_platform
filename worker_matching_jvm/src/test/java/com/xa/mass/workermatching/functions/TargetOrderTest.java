package com.xa.mass.workermatching.functions;

import com.xa.mass.kernel.assignment.WorkerMatching.WorkerCandidate;
import com.xa.mass.workermatching.TargetPoolDefinition;
import com.xa.mass.workermatching.buckets.TupleBuckets.Dimension;
import com.xa.mass.workermatching.pool.CandidateBudget;
import com.xa.mass.workermatching.pool.WorkerCandidatePool;
import java.util.*;
import static com.xa.mass.workermatching.buckets.TupleBuckets.Source.WORKER;
import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class TargetOrderTest {
    final WorkerCandidatePool pool = new WorkerCandidatePool(() -> 1000, new CandidateBudget());
    final TargetPoolQueryFunction function = query("region");

    TargetPoolQueryFunction query(String name) {
        return new TargetPoolQueryFunction(pool, new TargetPoolDefinition("p", "f", List.of(
                new Dimension("apps", WORKER, "apps", true, true),
                new Dimension(name, WORKER, "region", false)), null, null));
    }

    Object input(Map<String, ?> order) {
        return function.normalizeInput("g", Map.of("apps", List.of("X"), "$order", order));
    }

    void stock(String key, String... ids) {
        pool.offerBatch("g", key, Arrays.stream(ids).map(id -> new WorkerCandidate(id, 1000L + id.hashCode())).toList());
    }

    @Test void allPreferredAttributesMustMatchWithinTheQualifiedSet() {
        var f = new TargetPoolQueryFunction(pool, new TargetPoolDefinition("p", "f", List.of(
                new Dimension("apps", WORKER, "apps", true, true),
                new Dimension("host", WORKER, "host", true),
                new Dimension("node", WORKER, "node", true)), null, null));
        stock("[[\"X\"],\"a\",\"2\"]", "ordinary1");
        stock("[[\"X\"],\"b\",\"1\"]", "ordinary2");
        stock("[[\"X\"],\"b\",\"2\"]", "p1", "p2");
        stock("[[\"Y\"],\"b\",\"2\"]", "wrong");
        var order = Map.of("preferred", Map.of("host", "b", "node", "2"));
        var pref = f.normalizeInput("g", Map.of("apps", List.of("X"), "$order", order));
        assertEquals(pref, f.normalizeInput("g", pref));
        var batch = new LinkedHashMap<String, Object>();
        for (int i = 1; i <= 5; i++) batch.put("job" + i, pref);
        assertEquals(List.of("p1", "p2", "ordinary1", "ordinary2"),
                f.apply("g", batch).values().stream().map(WorkerCandidate::workerId).toList());
        assertEquals(1, pool.summarize("g").totalEntries());
    }

    @Test void randomOrderHonorsTheSameHardFilter() {
        stock("[[\"X\"],\"a\"]", "eligible");
        stock("[[\"Z\"],\"a\"]", "wrong");
        var random = input(Map.of("random", true));
        assertEquals(random, function.normalizeInput("g", random));
        var picked = function.apply("g", Map.of("i", random, "j", random));
        assertEquals(1, picked.size());
        assertEquals("eligible", picked.values().iterator().next().workerId());
    }

    @Test void competingOrdersTakeOneGenerationAndDropItsSharedReferences() throws Exception {
        var left = "[[\"X\"],\"a\"]";
        var shared = "[[\"X\",\"Y\"],\"a\"]";
        pool.offerSharedBatch("g", Map.of(new WorkerCandidate("w", 42L), Map.of(left, 1L, shared, 1L)),
                Map.of(left, 1, shared, 1));
        var prefer = input(Map.of("preferred", Map.of("region", "a")));
        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var calls = java.util.stream.IntStream.range(0, 20)
                    .mapToObj(i -> executor.submit(() -> function.apply("g", Map.of("job", prefer)))).toList();
            var taken = new ArrayList<WorkerCandidate>();
            for (var call : calls) taken.addAll(call.get().values());
            assertEquals(List.of(new WorkerCandidate("w", 42L)), taken);
        }
        assertEquals(0, pool.summarize("g").totalEntries());
    }

    @Test void deferredPreferredSupplyCannotDelayAnEligibleAlternative() {
        var key = "[[\"X\"],\"b\"]";
        pool.offerSharedBatch("g", Map.of(new WorkerCandidate("deferred", 33L), Map.of(key, 2000L)), Map.of(key, 1));
        stock("[[\"X\"],\"a\"]", "w");
        var prefer = input(Map.of("preferred", Map.of("region", "b")));
        assertEquals("w", function.apply("g", Map.of("n", prefer)).get("n").workerId());
        assertEquals(1, pool.summarize("g").deferredEntries());
    }

    @Test void optionalPreferenceCombinesWithWeightedDispatchWithoutExpandingEligibility() {
        var query = input(Map.of("random", true, "preferred", Map.of("region", "b")));
        assertEquals(query, function.normalizeInput("g", query));
        stock("[[\"X\"],\"a\"]", "ordinary");
        stock("[[\"X\"],\"b\"]", "preferred");
        stock("[[\"Y\"],\"b\"]", "ineligible");
        assertEquals("preferred", function.apply("g", Map.of("first", query)).get("first").workerId());
        assertEquals("ordinary", function.apply("g", Map.of("next", query)).get("next").workerId());
        assertTrue(function.apply("g", Map.of("empty", query)).isEmpty());
        assertEquals(1, pool.summarize("g").totalEntries());
    }

    @Test void invalidOrdersFailBeforePollingAndLegacyDimensionKeepsItsArrayMeaning() {
        for (var invalid : List.<Map<String, ?>>of(Map.of(), Map.of("random", false), Map.of("random", "true"),
                Map.of("random", false, "preferred", Map.of("region", "a")), Map.of("dimension", "region"),
                Map.of("preferred", Map.of()), Map.of("preferred", Map.of("app", "X")),
                Map.of("preferred", Map.of("apps", "X")), Map.of("preferred", Map.of("region", List.of("a")))))
            assertThrows(IllegalArgumentException.class, () -> input(invalid));
        assertThrows(IllegalArgumentException.class, () -> function.normalizeInput("g", Map.of(
                "region", List.of("a"), "$order", Map.of("preferred", Map.of("region", "b")))));
        var legacy = query("$order");
        var old = Map.of("$order", List.of("z"));
        assertEquals(old, legacy.normalizeInput("g", old));
        assertThrows(IllegalArgumentException.class, () ->
                legacy.normalizeInput("g", Map.of("$order", Map.of("random", true))));
    }
}
