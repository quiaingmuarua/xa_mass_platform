package com.xa.mass.workermatching.refill;

import static org.junit.jupiter.api.Assertions.*;

import com.xa.mass.kernel.assignment.EligibilityQuery;
import com.xa.mass.workermatching.QualityPoolDefinition;
import com.xa.mass.workermatching.QualityThreshold;
import com.xa.mass.workermatching.WorkerProperties.WorkerFacts;
import com.xa.mass.workermatching.pool.CandidateBudget;
import com.xa.mass.workermatching.pool.PoolQualificationMetrics;
import com.xa.mass.workermatching.pool.WorkerCandidatePool;
import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.Test;

class QualityPoolPolicyTest {

    @Test
    void qualifiesInclusiveScoreRangeFromPlatformPropertiesOnlyAndSkipsMalformed() {
        var budget = new CandidateBudget();
        var pool = new WorkerCandidatePool(() -> 1_000L, budget);
        var metrics = new PoolQualificationMetrics();
        var def = new QualityPoolDefinition(
                "high-quality", "pool.high-quality",
                new QualityThreshold("qualityScore", new BigDecimal("80"), new BigDecimal("95.5"))
        );

        var facts = new LinkedHashMap<String, WorkerFacts>();
        // Exact lower bound -> qualified
        facts.put("w-min", new WorkerFacts("w-min", "g", Map.of(), Map.of("qualityScore", 80)));
        // Exact decimal upper bound -> qualified
        facts.put("w-max", new WorkerFacts("w-max", "g", Map.of(), Map.of("qualityScore", 95.5d)));
        // Below lower bound -> skippedQualityThreshold
        facts.put("w-low", new WorkerFacts("w-low", "g", Map.of(), Map.of("qualityScore", 79.99d)));
        // Above upper bound -> skippedQualityThreshold
        facts.put("w-high", new WorkerFacts("w-high", "g", Map.of(), Map.of("qualityScore", 96)));
        // Worker-reported score only (PlatformProperties missing) -> NOT trusted, skippedQualityThreshold!
        facts.put("w-spoof", new WorkerFacts("w-spoof", "g", Map.of("qualityScore", "90"), Map.of()));
        // Malformed string score in PlatformProperties -> skippedMalformed (does not abort batch)
        facts.put("w-bad-str", new WorkerFacts("w-bad-str", "g", Map.of(), Map.of("qualityScore", "90")));
        // Malformed NaN -> skippedMalformed
        facts.put("w-bad-nan", new WorkerFacts("w-bad-nan", "g", Map.of(), Map.of("qualityScore", Double.NaN)));

        var policy = new QualityPoolPolicy(pool, (g, ids) -> facts, def, metrics);
        var offered = new LinkedHashMap<String, Long>();
        for (String id : List.of("w-min", "w-max", "w-low", "w-high", "w-spoof", "w-missing", "w-bad-str", "w-bad-nan")) {
            offered.put(id, 100L);
        }

        var outcome = policy.refill("g", Map.of(new EligibilityQuery(Map.of()), 10), offered, 10);
        assertEquals(List.of("w-min", "w-max"), outcome.admittedWorkerIds());
        assertTrue(outcome.fullDeferredWorkerIds().isEmpty());

        var snap = metrics.snapshot("g");
        assertEquals(8L, snap.evaluated());
        assertEquals(2L, snap.admittedReady());
        assertEquals(4L, snap.skippedQualityThreshold());
        assertEquals(2L, snap.skippedMalformed());
        assertEquals(0L, snap.capacityRefused());
    }

    @Test
    void supportsNegativeMinScoreAndRejectsInvalidThresholdBounds() {
        var threshold = new QualityThreshold("delta", new BigDecimal("-10.5"));
        assertEquals(QualityThreshold.Outcome.QUALIFIED, threshold.evaluate(Map.of("delta", -10.5d)));
        assertEquals(QualityThreshold.Outcome.QUALIFIED, threshold.evaluate(Map.of("delta", 0)));
        assertEquals(QualityThreshold.Outcome.OUT_OF_RANGE, threshold.evaluate(Map.of("delta", -11)));

        assertThrows(IllegalArgumentException.class, () ->
                new QualityThreshold("score", new BigDecimal("80"), new BigDecimal("79")));
        assertThrows(IllegalArgumentException.class, () ->
                new QualityThreshold(" ", BigDecimal.ZERO));
    }
}
