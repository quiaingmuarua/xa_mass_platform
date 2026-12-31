package com.xa.mass.batchchecks.proof;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static com.xa.mass.batchchecks.proof.ConfiguredCheckExecution.Expected.*;
import static com.xa.mass.batchchecks.proof.ConfiguredCheckProof.*;
import static com.xa.mass.batchchecks.proof.ProofData.object;
import static org.junit.jupiter.api.Assertions.*;

class ConfiguredCheckProofTest {
    @Test void arbitraryCheckNamesPreserveTheExistingDocumentAndPinBothQueryAndSupply() {
        var baseline = Map.of("workerGroupId", GROUP, "label", "Baseline", "checkType", TYPE, "unitPricePoints", "0.000001",
                "execution", Map.of("eventCode", EVENT, "refill", refill(Map.of()), "workerSelector", selector(Map.of()), "seedsPerItem", 1L));
        var fixture = Map.<String,Object>of("common", Map.of("typeDefaults", Map.of()), "checks", Map.of(BASELINE, baseline));
        for (String id : List.of("first-name", "another-name")) {
            var copy = addCheck(fixture, id, "GB");
            assertEquals(Set.of(BASELINE), object(fixture.get("checks")).keySet());
            assertEquals(baseline, object(copy.get("checks")).get(BASELINE));
            var check = object(object(copy.get("checks")).get(id));
            assertTrue(binding(check, Map.of("country", List.of("GB"))));
            assertFalse(binding(check, Map.of()));
            assertEquals("CI " + id, check.get("label"));
            assertThrows(IllegalStateException.class, () -> addCheck(copy, id, "GB"));
        }
    }

    @Test void findsUniqueIntersectionFromObservedCoordinatesInsteadOfWorkerOrder() {
        var gbIos = new Worker("third", "GB", "ios");
        var gbAndroid = new Worker("first", "GB", "android");
        var usIos = new Worker("second", "US", "ios");
        assertEquals(gbIos, intersection(List.of(gbAndroid, usIos, gbIos)));
        assertThrows(IllegalStateException.class, () -> intersection(List.of(gbIos, gbAndroid, new Worker("new", "CN", "android-tv"))));
        assertThrows(IllegalStateException.class, () -> intersection(List.of(gbIos, usIos, new Worker("third", "GB", "android"))));
    }

    @Test void chosenTechnicalFailuresAndValidNegativeAnswersAreDisjointForEveryCandidate() {
        var settings = Map.<String,Object>of("ranges", Map.of("registered", List.of(0L, 350L),
                "unregistered", List.of(350L, 750L), "failed", List.of(750L, 1000L)));
        var workers = Set.of("replica-a", "replica-b");
        var intents = List.of(MATCHED, UNMATCHED, FAILED);
        var selected = ConfiguredCheckExecution.selectSeeds(settings, "test-salt", intents, workers);
        assertEquals(intents, List.copyOf(selected.values()));
        selected.forEach((seed, expected) -> workers.forEach(worker -> {
            long bucket = SeedOracle.bucket("outcome", worker, "test-salt", seed, 1000);
            assertEquals(expected, bucket < 350 ? MATCHED : bucket < 750 ? UNMATCHED : FAILED);
        }));
    }

    @Test void mixedTaskSelectsNonoverlappingPredictionsForTheSameSaltAndWorker() {
        var original = new ConfiguredCheckExecution.Check("previous", "Old", GROUP, 1, Map.of("ranges",
                Map.of("registered", List.of(0, 500), "unregistered", List.of(500, 900), "failed", List.of(900, 1000))), Map.of());
        var added = new ConfiguredCheckExecution.Check("added", "New", GROUP, 3, Map.of("ranges",
                Map.of("registered", List.of(0, 350), "unregistered", List.of(350, 750), "failed", List.of(750, 1000))), Map.of());
        String worker = "target";
        var comparison = new ConfiguredCheckExecution.Comparison(original, worker, Map.of(UNMATCHED, MATCHED, FAILED, UNMATCHED));
        var fleet = Set.of(worker, "country-only", "device-only");
        for (String salt : List.of("first-task", "second-task", "third-task")) {
            var selected = ConfiguredCheckExecution.selectSeeds(added.parameters(), salt, List.of(MATCHED, UNMATCHED, FAILED),
                    fleet, comparison);
            var inputs = List.copyOf(selected.keySet());
            for (String candidate : fleet) {
                assertEquals(List.of(MATCHED, UNMATCHED, FAILED), inputs.stream()
                        .map(seed -> ConfiguredCheckExecution.outcome(added.parameters(), salt, candidate, seed)).toList());
            }
            long negative = SeedOracle.bucket("outcome", worker, salt, inputs.get(1), 1000);
            long failure = SeedOracle.bucket("outcome", worker, salt, inputs.get(2), 1000);
            assertTrue(negative >= 350 && negative < 500);
            assertTrue(failure >= 750 && failure < 900);
            var task = new ConfiguredCheckExecution.Pending("t", "create-t", added, salt, Map.of(), selected, List.of(), "d");
            var comparisonEvidence = comparison.evidence(task);
            assertEquals(task.taskId(), comparisonEvidence.get("taskId"));
            assertEquals(Set.of("UNMATCHED", "FAILED"), object(comparisonEvidence.get("pairs")).keySet());
            var wrong = new ConfiguredCheckExecution.Comparison(added, worker, comparison.originalOutcomes());
            assertThrows(IllegalStateException.class, () -> wrong.evidence(task));
        }
    }

    @Test void oneEarlyResultOrOneTerminalItemInvalidatesTheWholeBlockedTask() {
        var ids = List.of("positive", "negative", "technical-failure");
        var states = new java.util.LinkedHashMap<String,Object>();
        var results = new java.util.LinkedHashMap<String,Object>();
        for (String id : ids) {
            states.put(id, Map.of("band", "active", "tag", 1L, "timeMillis", 100L));
            results.put(id, Map.of("status", "not_observed"));
        }
        NoEligibleWorkerProof.requirePending(ids, states, results);
        for (String id : ids) {
            var completed = new java.util.LinkedHashMap<>(states);
            completed.put(id, Map.of("band", "terminal", "tag", 5L));
            assertThrows(IllegalStateException.class, () -> NoEligibleWorkerProof.requirePending(ids, completed, results));
            var observed = new java.util.LinkedHashMap<>(results);
            observed.put(id, Map.of("status", "failed"));
            assertThrows(IllegalStateException.class, () -> NoEligibleWorkerProof.requirePending(ids, states, observed));
        }
    }
}
