package com.xa.mass.workermatching.refill;

import static org.junit.jupiter.api.Assertions.*;

import com.xa.mass.kernel.assignment.EligibilityQuery;
import com.xa.mass.kernel.assignment.WorkerMatching.WorkerCandidate;
import com.xa.mass.workermatching.FixedWindowPoolDefinition.WindowLimit;
import com.xa.mass.workermatching.QualityThreshold;
import com.xa.mass.workermatching.TargetPoolDefinition;
import com.xa.mass.workermatching.WorkerProperties.WorkerFacts;
import com.xa.mass.workermatching.buckets.TupleBuckets;
import com.xa.mass.workermatching.buckets.TupleBuckets.Dimension;
import com.xa.mass.workermatching.buckets.TupleBuckets.Source;
import com.xa.mass.workermatching.functions.TargetPoolQueryFunction;
import com.xa.mass.workermatching.pool.CandidateBudget;
import com.xa.mass.workermatching.pool.PoolQualificationMetrics;
import com.xa.mass.workermatching.pool.WorkerCandidatePool;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class TargetPoolPolicyTest {
    @Test
    void coverageCountsAllBucketsAndShowsUnfilledTargetEvenWhenAdmissionCapacityIsZero() {
        var now = new AtomicLong(100_000L);
        var budget = new CandidateBudget();
        var pool = new WorkerCandidatePool(now::get, budget);
        var def = new TargetPoolDefinition("models", "worker.models", List.of(
                new Dimension("model", Source.WORKER, "models", true, true),
                new Dimension("channel", Source.WORKER, "service", true)), null, null);
        var facts = new LinkedHashMap<String, WorkerFacts>();
        var offered = new LinkedHashMap<String, Long>();
        for (int i = 0; i < 1000; i++) {
            String id = "w" + i;
            facts.put(id, new WorkerFacts(id, "g", Map.of("models", "[\"Flash\",\"Pro\"]", "service", "s"+i), Map.of()));
            offered.put(id, i + 1L);
        }
        var policy = new TargetPoolPolicy(pool, (group, ids) -> facts, now::get, def, new PoolQualificationMetrics());
        var all = new EligibilityQuery(Map.of());
        var qwen = new EligibilityQuery(Map.of("model", List.of("Qwen")));
        var last = new EligibilityQuery(Map.of("model", List.of("Pro"), "channel", List.of("s999")));
        policy.refill("g", Map.of(all, 1000), offered, 1000);
        var before = pool.observe("g", null, 50, 50);
        assertEquals(0, policy.deficits("g", Map.of(qwen, 1)).get(qwen));
        var view = policy.observeCoverage("g", List.of(all, last, qwen));
        assertEquals(0, view.stock().remainingCapacity());
        assertEquals(List.of(1000, 1, 0), view.targets().stream().map(TargetPoolPolicy.Coverage::ready).toList());
        assertEquals(0, policy.deficits("g", Map.of(all, 100)).get(all));
        assertEquals(before, pool.observe("g", null, 50, 50));
        now.addAndGet(60_001);
        var expired = policy.observeCoverage("g", List.of(all)).targets().getFirst();
        assertEquals(0, expired.ready());
        assertEquals(1000, expired.expiredPending());
        assertEquals(1000, expired.counted());
        assertEquals(1000, budget.snapshot().resident());
    }

    @Test
    void overlappingCapabilitiesShareOneCandidateAcrossTargets() {
        var now = new AtomicLong(100_000L);
        var budget = new CandidateBudget();
        var pool = new WorkerCandidatePool(now::get, budget);
        var def = new TargetPoolDefinition("skills", "worker.skills", List.of(
                new Dimension("skill", Source.WORKER, "skills", true, true),
                new Dimension("region", Source.PLATFORM, "region", false)), null, null);
        var facts = new LinkedHashMap<String, WorkerFacts>();
        var offered = new LinkedHashMap<String, Long>();
        for (String value : List.of("[\"B\",\"A\",\"B\"]", "[\"A\",\"B\"]", "[\"B\",\"C\"]",
                "[]", "null", "[null]", "[true]", "[\"A\",1]", "[\" \"]", "invalid", "[\"A\"]true",
                "[" + "\"A\",".repeat(100) + "\"B\"]")) {
            String id = "w" + (facts.size() + 1);
            facts.put(id, new WorkerFacts(id, "g", Map.of("skills", value),
                    Map.of("region", id.equals("w3") ? "west" : "east")));
            offered.put(id, (long) facts.size());
        }
        var policy = new TargetPoolPolicy(pool, (group, ids) -> facts, now::get, def, new PoolQualificationMetrics());
        var a = new EligibilityQuery(Map.of("skill", List.of("A")));
        var b = new EligibilityQuery(Map.of("skill", List.of("B")));
        var c = new EligibilityQuery(Map.of("skill", List.of("C")));
        var targets = Map.of(a, 2, b, 3, c, 1);
        assertEquals(List.of("w1", "w2", "w3"), policy.refill("g", targets, offered, 100).admittedWorkerIds());
        assertEquals(3, budget.snapshot().resident());
        assertEquals(2, pool.countByKey("g").size());
        assertEquals(Map.of(a, 0, b, 0, c, 0), policy.deficits("g", targets));
        String key = policy.buckets().encode(facts.get("w1"));
        assertEquals(key, policy.buckets().encode(facts.get("w2")));
        assertEquals("[\"A\",\"B\"]", policy.buckets().formatDisplay(key).get("skill"));
        var fn = new TargetPoolQueryFunction(pool, def);
        assertTrue(fn.apply("g", Map.of("miss", Map.of("skill", List.of("C"), "region", List.of("east")))).isEmpty());
        assertEquals("w3", fn.apply("g", Map.of("x", Map.of("skill", List.of("B", "D"),
                "region", List.of("west")))).get("x").workerId());
        assertEquals(Map.of(a, 0, b, 1, c, 1), policy.deficits("g", targets));
        assertTrue(fn.apply("g", Map.of("gone", c.query())).isEmpty());
        assertEquals(2, fn.apply("g", Map.of("a", a.query(), "b", b.query(), "c", c.query())).size());
        assertEquals(0, budget.snapshot().resident());
    }

    @Test
    void onlyExplicitCollectionsInterpretJsonAndMissingOptionalDiffersFromMalformed() {
        var scalar = new TupleBuckets(List.of(new Dimension("item", Source.WORKER, "item", true)));
        var multi = new TupleBuckets(List.of(new Dimension("item", Source.WORKER, "item", false, true)));
        var facts = new WorkerFacts("w", "g", Map.of("item", "[\"A\"]"), Map.of());
        assertEquals("[\"[\\\"A\\\"]\"]", scalar.encode(facts));
        assertEquals("[null]", multi.encode(new WorkerFacts("w", "g", Map.of(), Map.of())));
        assertNull(multi.encode(new WorkerFacts("w", "g", Map.of("item", "bad"), Map.of())));
    }


    @Test
    void freshFenceReopensOnlyItsOwnBucketDuringAnotherTargetsShortage() {
        var now = new AtomicLong(100_000L);
        var budget = new CandidateBudget();
        var pool = new WorkerCandidatePool(now::get, budget);
        var def = new TargetPoolDefinition("regions", "worker.region",
                List.of(new Dimension("country", Source.WORKER, "country", true)), null, null);
        var facts = Map.of("a", new WorkerFacts("a", "g", Map.of("country", "CN"), Map.of()),
                "peer", new WorkerFacts("peer", "g", Map.of("country", "CN"), Map.of()),
                "other", new WorkerFacts("other", "g", Map.of("country", "US"), Map.of()));
        var policy = new TargetPoolPolicy(pool, (group, ids) -> facts, now::get, def, new PoolQualificationMetrics());
        var cn = new EligibilityQuery(Map.of("country", List.of("CN")));
        var us = new EligibilityQuery(Map.of("country", List.of("US")));
        var targets = Map.of(cn, 2, us, 1);
        policy.refill("g", targets, Map.of("a", 55L, "peer", 12L), 2);
        policy.refill("g2", targets, Map.of("a", 55L), 1);
        now.addAndGet(59_000);
        // Same fence cannot extend local life. A different fence need not compare greater.
        assertEquals(List.of("peer"), policy.refill("g", targets, Map.of("peer", 12L), 1).fullDeferredWorkerIds());
        var next = policy.refill("g", targets, Map.of("a", 41L), 1);
        assertEquals(List.of("a"), next.admittedWorkerIds());
        assertTrue(next.fullDeferredWorkerIds().isEmpty());
        assertEquals(3, budget.snapshot().resident());
        assertEquals(List.of(new WorkerCandidate("a", 55L)), pool.pollAnyBatch("g2", 1));
        now.addAndGet(1_000);
        assertEquals(List.of(new WorkerCandidate("a", 41L)), pool.pollAnyBatch("g", 10));
        assertEquals(0, budget.snapshot().resident());
        assertEquals(1, budget.snapshot().expiredUnused());
    }

    @Test
    void onlyRequalifiedSelectedOffersCanRetireStockAndCooldownStillApplies() {
        var now = new AtomicLong(100_000L);
        var pool = new WorkerCandidatePool(now::get, new CandidateBudget());
        var def = new TargetPoolDefinition("regions", "worker.region",
                List.of(new Dimension("country", Source.WORKER, "country", true)), null, "until");
        var facts = new LinkedHashMap<String, WorkerFacts>();
        var policy = new TargetPoolPolicy(pool, (group, ids) -> facts, now::get, def, new PoolQualificationMetrics());
        var cn = new EligibilityQuery(Map.of("country", List.of("CN")));
        var us = new EligibilityQuery(Map.of("country", List.of("US")));
        var targets = Map.of(cn, 1, us, 1);
        facts.put("a", new WorkerFacts("a", "g", Map.of("country", "CN"), Map.of()));
        policy.refill("g", targets, Map.of("a", 55L), 1);
        assertTrue(policy.refill("g", Map.of(us, 1), Map.of("a", 56L), 1).admittedWorkerIds().isEmpty());
        assertEquals(0, policy.deficits("g", targets).get(cn));
        facts.clear();
        assertTrue(policy.refill("g", targets, Map.of("a", 57L), 1).admittedWorkerIds().isEmpty());
        assertEquals(0, policy.deficits("g", targets).get(cn));
        facts.put("a", new WorkerFacts("a", "g", Map.of("country", "CN"), Map.of("until", 101_000L)));
        assertEquals(List.of("a"), policy.refill("g", targets, Map.of("a", 58L), 1).admittedWorkerIds());
        assertTrue(pool.pollAnyBatch("g", 1).isEmpty());
        now.addAndGet(1000);
        assertEquals(List.of(new WorkerCandidate("a", 58L)), pool.pollAnyBatch("g", 1));
    }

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

    @Test
    void satisfiedBroadTargetDoesNotAdmitUnneededBucketsOrStarveNarrowDeficitAndShortCircuitsWhenAllFull() {
        var now = new AtomicLong(120_000L);
        var pool = new WorkerCandidatePool(now::get, new CandidateBudget());
        var metrics = new PoolQualificationMetrics();
        var def = new TargetPoolDefinition(
                "app-target",
                "worker.app.target",
                List.of(
                        new Dimension("country", Source.WORKER, "country", true),
                        new Dimension("device", Source.WORKER, "device", true)
                ),
                null,
                "cooldownUntil"
        );
        var factsReads = new AtomicLong();
        Map<String, WorkerFacts> facts = new LinkedHashMap<>();
        facts.put("w-cn-1", new WorkerFacts("w-cn-1", "g", Map.of("country", "CN", "device", "ios"), Map.of()));
        facts.put("w-cn-2", new WorkerFacts("w-cn-2", "g", Map.of("country", "CN", "device", "ios"), Map.of()));
        facts.put("w-us-1", new WorkerFacts("w-us-1", "g", Map.of("country", "US", "device", "android"), Map.of()));
        facts.put("w-cn-3", new WorkerFacts("w-cn-3", "g", Map.of("country", "CN", "device", "ios"), Map.of()));
        facts.put("w-us-2", new WorkerFacts("w-us-2", "g", Map.of("country", "US", "device", "android"), Map.of()));

        var policy = new TargetPoolPolicy(pool, (g, ids) -> {
            factsReads.incrementAndGet();
            return facts;
        }, now::get, def, metrics);

        var broad = new EligibilityQuery(Map.of());
        var narrow = new EligibilityQuery(Map.of("country", List.of("US"), "device", List.of("android")));

        // Seed pool with 2 CN+ios workers -> broad target (count=2) is now satisfied, narrow target (count=1) still needs 1
        var offeredSeed = new LinkedHashMap<String, Long>();
        offeredSeed.put("w-cn-1", 10L);
        offeredSeed.put("w-cn-2", 11L);
        var first = policy.refill("g", Map.of(broad, 2), offeredSeed, 10);
        assertEquals(List.of("w-cn-1", "w-cn-2"), first.admittedWorkerIds());
        assertEquals(1L, factsReads.get());

        // Refill with both broad (satisfied) and narrow (deficit=1): CN+ios must NOT be admitted (goes to fullDeferred),
        // only US+android is admitted!
        var offeredMixed = new LinkedHashMap<String, Long>();
        offeredMixed.put("w-cn-3", 12L);
        offeredMixed.put("w-us-1", 13L);
        var second = policy.refill("g", Map.of(broad, 2, narrow, 1), offeredMixed, 10);
        assertEquals(List.of("w-us-1"), second.admittedWorkerIds());
        assertEquals(List.of("w-cn-3"), second.fullDeferredWorkerIds());
        assertEquals(2L, factsReads.get());

        // Now BOTH broad and narrow are satisfied -> short-circuits with ZERO Facts reads and returns fullDeferred
        var third = policy.refill("g", Map.of(broad, 2, narrow, 1), Map.of("w-us-2", 14L), 10);
        assertEquals(List.of(), third.admittedWorkerIds());
        assertEquals(List.of("w-us-2"), third.fullDeferredWorkerIds());
        assertEquals(2L, factsReads.get());
    }

    @Test
    void maxAcceptedCapsAdmissionsAfterFilteringRatherThanTruncatingOfferedInputs() {
        var now = new AtomicLong(120_000L);
        var pool = new WorkerCandidatePool(now::get, new CandidateBudget());
        var def = new TargetPoolDefinition(
                "app-target",
                "worker.app.target",
                List.of(new Dimension("country", Source.WORKER, "country", true)),
                null,
                "cooldownUntil"
        );
        Map<String, WorkerFacts> facts = new LinkedHashMap<>();
        facts.put("w-missing", new WorkerFacts("w-missing", "g", Map.of(), Map.of()));
        facts.put("w-long-cool", new WorkerFacts("w-long-cool", "g", Map.of("country", "US"), Map.of("cooldownUntil", 300_000L)));
        facts.put("w-ok-1", new WorkerFacts("w-ok-1", "g", Map.of("country", "US"), Map.of()));
        facts.put("w-ok-2", new WorkerFacts("w-ok-2", "g", Map.of("country", "US"), Map.of()));

        var policy = new TargetPoolPolicy(pool, (g, ids) -> facts, now::get, def, new PoolQualificationMetrics());
        var offered = new LinkedHashMap<String, Long>();
        offered.put("w-missing", 10L);
        offered.put("w-long-cool", 11L);
        offered.put("w-ok-1", 12L);
        offered.put("w-ok-2", 13L);

        // Even with maxAccepted=1 and 2 ineligible leading candidates, policy inspects past them and admits w-ok-1
        var outcome = policy.refill("g", Map.of(new EligibilityQuery(Map.of("country", List.of("US"))), 5), offered, 1);
        assertEquals(List.of("w-ok-1"), outcome.admittedWorkerIds());
    }

    @Test
    void combinesDimensionsQualityThresholdAndCooldown() {
        var budget = new CandidateBudget();
        var now = new AtomicLong(1_000_000L);
        var pool = new WorkerCandidatePool(now::get, budget);
        var metrics = new PoolQualificationMetrics();
        var def = new TargetPoolDefinition(
                "cn-quality-target", "pool.cn-quality-target",
                List.of(new Dimension("country", Source.WORKER, "country", true)),
                null,
                "cooldownUntil",
                new QualityThreshold("qualityScore", new BigDecimal("80"))
        );

        var facts = Map.of(
                "w-ok", new WorkerFacts("w-ok", "g", Map.of("country", "CN"), Map.of("qualityScore", 85, "cooldownUntil", 0L)),
                "w-low-score", new WorkerFacts("w-low-score", "g", Map.of("country", "CN"), Map.of("qualityScore", 50, "cooldownUntil", 0L)),
                "w-bad-score", new WorkerFacts("w-bad-score", "g", Map.of("country", "CN"), Map.of("qualityScore", "not-a-num")),
                "w-wrong-country", new WorkerFacts("w-wrong-country", "g", Map.of("country", "US"), Map.of("qualityScore", 99))
        );
        var policy = new TargetPoolPolicy(pool, (g, ids) -> facts, now::get, def, metrics);
        var offered = new LinkedHashMap<String, Long>();
        offered.put("w-ok", 10L);
        offered.put("w-low-score", 11L);
        offered.put("w-bad-score", 12L);
        offered.put("w-wrong-country", 13L);

        var outcome = policy.refill("g", Map.of(new EligibilityQuery(Map.of("country", List.of("CN"))), 5), offered, 5);
        assertEquals(List.of("w-ok"), outcome.admittedWorkerIds());
        var snap = metrics.snapshot("g");
        assertEquals(4L, snap.evaluated());
        assertEquals(1L, snap.admittedReady());
        assertEquals(1L, snap.skippedQualityThreshold());
        assertEquals(1L, snap.skippedMalformed());
    }
}
