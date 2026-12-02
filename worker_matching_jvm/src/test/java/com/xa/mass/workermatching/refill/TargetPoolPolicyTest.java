package com.xa.mass.workermatching.refill;

import static org.junit.jupiter.api.Assertions.*;

import com.xa.mass.kernel.assignment.EligibilityQuery;
import com.xa.mass.workermatching.FixedWindowPoolDefinition.WindowLimit;
import com.xa.mass.workermatching.TargetPoolDefinition;
import com.xa.mass.workermatching.WorkerProperties.WorkerFacts;
import com.xa.mass.workermatching.buckets.TupleBuckets;
import com.xa.mass.workermatching.buckets.TupleBuckets.Dimension;
import com.xa.mass.workermatching.buckets.TupleBuckets.Source;
import com.xa.mass.workermatching.functions.TargetPoolQueryFunction;
import com.xa.mass.workermatching.pool.CandidateBudget;
import com.xa.mass.workermatching.pool.PoolQualificationMetrics;
import com.xa.mass.workermatching.pool.WorkerCandidatePool;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class TargetPoolPolicyTest {

    @Test
    void supportsMultiDimensionInFilteringFixedWindowCooldownDeferredAndQualificationMetrics() {
        var now = new AtomicLong(120_000L);
        var budget = new CandidateBudget();
        var pool = new WorkerCandidatePool(now::get, budget);
        var metrics = new PoolQualificationMetrics();

        var def = new TargetPoolDefinition(
                "app-target",
                "worker.app.target",
                List.of(
                        new Dimension("country", Source.WORKER, "country", true),
                        new Dimension("device", Source.WORKER, "device", true)
                ),
                new TargetPoolDefinition.FixedWindowSpec(
                        "lastAssignedAt",
                        "windowCount",
                        Map.of("group-a", new WindowLimit(60_000L, 5L))
                ),
                "cooldownUntil"
        );

        Map<String, WorkerFacts> facts = new LinkedHashMap<>();
        // 1. Ready US+android
        facts.put("w-us-android", new WorkerFacts(
                "w-us-android",
                "group-a",
                Map.of("country", "US", "device", "android"),
                Map.of("lastAssignedAt", 120_000L, "windowCount", 2L)
        ));
        // 2. Ready GB+ios
        facts.put("w-gb-ios", new WorkerFacts(
                "w-gb-ios",
                "group-a",
                Map.of("country", "GB", "device", "ios"),
                Map.of()
        ));
        // 3. Short cooldown (15s remaining <= 60s TTL) -> admitted as deferred with availableAt=135_000L
        facts.put("w-us-cool-short", new WorkerFacts(
                "w-us-cool-short",
                "group-a",
                Map.of("country", "US", "device", "android"),
                Map.of("cooldownUntil", 135_000L)
        ));
        // 4. Long cooldown (90s remaining > 60s TTL) -> skippedLongCooldown
        facts.put("w-us-cool-long", new WorkerFacts(
                "w-us-cool-long",
                "group-a",
                Map.of("country", "US", "device", "android"),
                Map.of("cooldownUntil", 210_000L)
        ));
        // 5. Window full (5/5 in current window) -> skippedWindowLimit
        facts.put("w-us-window-full", new WorkerFacts(
                "w-us-window-full",
                "group-a",
                Map.of("country", "US", "device", "android"),
                Map.of("lastAssignedAt", 120_000L, "windowCount", 5L)
        ));
        // 6. Missing required device dimension -> skippedMissingDimension
        facts.put("w-missing-dim", new WorkerFacts(
                "w-missing-dim",
                "group-a",
                Map.of("country", "US"),
                Map.of()
        ));
        // 7. Malformed cooldownUntil -> skippedMalformed
        facts.put("w-malformed", new WorkerFacts(
                "w-malformed",
                "group-a",
                Map.of("country", "US", "device", "android"),
                Map.of("cooldownUntil", "not-a-number")
        ));

        var policy = new TargetPoolPolicy(pool, (g, ids) -> facts, now::get, def, metrics);
        var queryFn = new TargetPoolQueryFunction(pool, def);

        var offered = new LinkedHashMap<String, Long>();
        long score = 100L;
        for (String id : facts.keySet()) {
            offered.put(id, score++);
        }

        // Empty target {} matches all buckets
        var outcome = policy.refill("group-a", Map.of(new EligibilityQuery(Map.of()), 10), offered, 100);
        assertEquals(List.of("w-us-android", "w-gb-ios", "w-us-cool-short"), outcome.admittedWorkerIds());
        assertEquals(List.of(), outcome.fullDeferredWorkerIds());

        var qSnap = metrics.snapshot("group-a");
        assertEquals(7L, qSnap.evaluated());
        assertEquals(2L, qSnap.admittedReady());
        assertEquals(1L, qSnap.admittedDeferred());
        assertEquals(1L, qSnap.skippedMissingDimension());
        assertEquals(1L, qSnap.skippedWindowLimit());
        assertEquals(1L, qSnap.skippedLongCooldown());
        assertEquals(1L, qSnap.skippedMalformed());
        assertEquals(0L, qSnap.capacityRefused());

        // Pool observation shows 2 ready + 1 deferred (w-us-cool-short with availableAt=135_000)
        var obs = pool.observe("group-a", null, 20, 20);
        assertEquals(2, obs.summary().readyEntries());
        assertEquals(1, obs.summary().deferredEntries());
        assertEquals(2, obs.summary().bucketCount());
        assertEquals(
                Map.of("country", "US", "device", "android"),
                policy.buckets().formatDisplay("[\"US\",\"android\"]")
        );

        // Partial multi-dimension IN query: country=[US], device=[android] gets only w-us-android now
        var normalized = queryFn.normalizeInput("group-a", Map.of("country", List.of("US"), "device", List.of("android")));
        var batch1 = new LinkedHashMap<String, Object>();
        batch1.put("m-1", normalized);
        batch1.put("m-2", normalized);
        var taken1 = queryFn.apply("group-a", batch1);
        assertEquals(1, taken1.size());
        assertEquals("w-us-android", taken1.get("m-1").workerId());
        assertEquals(100L, taken1.get("m-1").expectedScore());

        // Advance clock past short cooldown (135_000L): w-us-cool-short automatically becomes ready with zero Redis reads!
        now.set(136_000L);
        var taken2 = queryFn.apply("group-a", Map.of("m-3", normalized));
        assertEquals(1, taken2.size());
        assertEquals("w-us-cool-short", taken2.get("m-3").workerId());

        // Partial query omitting device (only country=[GB]) matches w-gb-ios
        var gbOnly = queryFn.normalizeInput("group-a", Map.of("country", List.of("GB")));
        var taken3 = queryFn.apply("group-a", Map.of("m-4", gbOnly));
        assertEquals(1, taken3.size());
        assertEquals("w-gb-ios", taken3.get("m-4").workerId());
    }

    @Test
    void rejectsUnknownDimensionsAndEmptyFilterArrays() {
        var def = new TargetPoolDefinition(
                "country-only",
                "worker.country.target",
                List.of(new Dimension("country", Source.WORKER, "country", true)),
                null,
                null
        );
        var pool = new WorkerCandidatePool(() -> 1_000L, new CandidateBudget());
        var policy = new TargetPoolPolicy(pool, (g, ids) -> Map.of(), () -> 1_000L, def, new PoolQualificationMetrics());
        var queryFn = new TargetPoolQueryFunction(pool, def);

        assertThrows(IllegalArgumentException.class,
                () -> policy.normalizeQuery("g", new EligibilityQuery(Map.of("unknown", List.of("x")))));
        assertThrows(IllegalArgumentException.class,
                () -> policy.normalizeQuery("g", new EligibilityQuery(Map.of("country", List.of()))));
        assertThrows(IllegalArgumentException.class,
                () -> queryFn.normalizeInput("g", Map.of("country", List.of())));
        assertThrows(IllegalArgumentException.class,
                () -> queryFn.normalizeInput("g", Map.of("device", List.of("ios"))));
    }
}
