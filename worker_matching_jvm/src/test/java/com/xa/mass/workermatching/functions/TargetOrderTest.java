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

    Object input(Map<String, String> order) {
        return function.normalizeInput("g", Map.of("apps", List.of("X"), "region", List.of("a", "b"), "$order", order));
    }

    void stock(String key, String... ids) {
        pool.offerBatch("g", key, Arrays.stream(ids).map(id -> new WorkerCandidate(id, 1000L + id.hashCode())).toList());
    }

    @Test void orderOnlyRanksMatchedReadyValuesAndRotatesAcrossCallsAndBatches() {
        stock("[[\"X\"],\"a\"]", "a1", "a2", "a3");
        stock("[[\"X\",\"Y\"],\"b\"]", "b1", "b2", "b3");
        stock("[[\"X\"],\"c\"]", "c");
        stock("[[\"Z\"],\"a\"]", "z");
        stock("[[\"X\"],null]", "missing");
        var rotate = input(Map.of("dimension", "region"));
        assertEquals(rotate, function.normalizeInput("g", rotate));
        assertEquals("a1", function.apply("g", Map.of("i", rotate)).get("i").workerId());
        var batch = new LinkedHashMap<String,Object>();
        batch.put("j", rotate); batch.put("k", rotate);
        var result = function.apply("g", batch);
        assertEquals("b1", result.get("j").workerId());
        assertEquals("a2", result.get("k").workerId());
        var prefer = input(Map.of("dimension", "region", "preferred", "b"));
        assertEquals("b2", function.apply("g", Map.of("l", prefer)).get("l").workerId());
        assertEquals("b3", function.apply("g", Map.of("m", prefer)).get("m").workerId());
        assertEquals("a3", function.apply("g", Map.of("n", prefer)).get("n").workerId());
        assertTrue(function.apply("g", Map.of("o", prefer)).isEmpty());
        assertEquals(3, pool.summarize("g").totalEntries());
    }

    @Test void competingOrdersTakeOneGenerationAndDropItsSharedReferences() throws Exception {
        var left = "[[\"X\"],\"a\"]";
        var shared = "[[\"X\",\"Y\"],\"a\"]";
        pool.offerSharedBatch("g", Map.of(new WorkerCandidate("w", 42L), Map.of(left, 1L, shared, 1L)),
                Map.of(left, 1, shared, 1));
        var prefer = input(Map.of("dimension", "region", "preferred", "a"));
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
        var prefer = input(Map.of("dimension","region","preferred","b"));
        assertEquals("w", function.apply("g", Map.of("n", prefer)).get("n").workerId());
        assertEquals(1, pool.summarize("g").deferredEntries());
    }

    @Test void invalidOrdersFailBeforePollingAndLegacyDimensionKeepsItsArrayMeaning() {
        for (var invalid : List.of(Map.<String,String>of(), Map.of("dimension","apps"),
                Map.of("dimension","bad"), Map.of("dimension","region","preferred","c"),
                Map.of("dimension","region","other","b")))
            assertThrows(IllegalArgumentException.class, () -> input(invalid));
        assertThrows(IllegalArgumentException.class, () ->
                function.normalizeInput("g", Map.of("$order", Map.of("dimension", "region"))));
        var legacy = query("$order");
        var old = Map.of("$order", List.of("z"));
        assertEquals(old, legacy.normalizeInput("g", old));
        assertThrows(IllegalArgumentException.class, () ->
                legacy.normalizeInput("g", Map.of("$order", Map.of("dimension","region"))));
    }
}
