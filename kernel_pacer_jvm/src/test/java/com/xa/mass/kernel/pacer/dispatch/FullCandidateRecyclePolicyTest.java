package com.xa.mass.kernel.pacer.dispatch;

import com.xa.mass.kernel.assignment.WorkerMatching;
import com.xa.mass.kernel.assignment.WorkerMatching.RefillOutcome;
import com.xa.mass.kernel.score.WorkerScoreCore;
import com.xa.mass.kernel.score.WorkerScoreCore.WorkerScoreTransitionResult;
import com.xa.mass.kernel.score.WorkerScoreCore.WorkerScoreTransitionStatus;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class FullCandidateRecyclePolicyTest {
    final WorkerScoreCore scores = mock(WorkerScoreCore.class);
    final WorkerMatching matching = mock(WorkerMatching.class);
    final AtomicLong nanos = new AtomicLong();
    final CandidateRecycleHints hints = new CandidateRecycleHints(nanos::get);
    final WorkerEligibilityRefillPolicy policy = new WorkerEligibilityRefillPolicy(scores, matching, null, 100, () -> 50_000);
    static WorkerScoreTransitionResult changed(long fence) {
        return new WorkerScoreTransitionResult(WorkerScoreTransitionStatus.TRANSITIONED, fence);
    }
    private static WorkerScoreCore.GroupStateSummary summary(long hot) {
        return new WorkerScoreCore.GroupStateSummary(hot + 40_000, hot, 10_000, 10_000, 10_000, 10_000);
    }

    @ParameterizedTest
    @CsvSource({"0,1000", "11,1000", "200,1000", "201,1005", "1000,5000", "2000,10000", "6000,30000", "100000,30000"})
    void shortageCutoffUsesOnlyGroupHotCount(long hot, long age) {
        var groups = List.of("g", "other");
        when(matching.observeRefillDeficits(anyMap())).thenReturn(Map.of("g", 1, "other", 100));
        when(scores.summarizeGroupStates("g")).thenReturn(summary(hot));
        when(scores.summarizeGroupStates("other")).thenReturn(summary(500));
        policy.refill(groups, WorkerEligibilityRefillPolicyTest.tasks(groups), hints);
        verify(scores).observeHotCandidateScoresBefore("g", null, 50_000 - age, 100);
        verify(scores).observeHotCandidateScoresBefore("other", null, 47_500, 100);
    }

    @Test void sampleIsRateLimitedEvenAfterFailureAndExpiresWithRunRoots() {
        var groups = List.of("g");
        var tasks = WorkerEligibilityRefillPolicyTest.tasks(groups);
        when(matching.observeRefillDeficits(anyMap())).thenReturn(Map.of("g", 1));
        when(scores.summarizeGroupStates("g")).thenThrow(new IllegalStateException())
                .thenReturn(summary(11)).thenThrow(new IllegalStateException())
                .thenReturn(summary(6000), summary(1000), summary(300));
        for (long seconds : List.of(0L, 4L, 5L, 9L, 10L, 14L, 15L)) {
            nanos.set(TimeUnit.SECONDS.toNanos(seconds));
            policy.refill(groups, tasks, hints);
        }
        verify(scores, times(4)).summarizeGroupStates("g");
        verify(scores, times(3)).observeHotCandidateScoresBefore("g", null, 20_000, 100);
        verify(scores, times(4)).observeHotCandidateScoresBefore("g", null, 49_000, 100);
        hints.retainGroups(List.of());
        policy.refill(groups, tasks, hints);
        verify(scores).observeHotCandidateScoresBefore("g", null, 45_000, 100);
        policy.refill(groups, tasks, new CandidateRecycleHints(nanos::get));
        verify(scores).observeHotCandidateScoresBefore("g", null, 48_500, 100);
    }

    @Test void boundaryPresetSkipsSamplingAndKeepsItsFixedAge() {
        var groups = List.of("g");
        when(matching.observeRefillDeficits(anyMap())).thenReturn(Map.of("g", 1));
        new WorkerEligibilityRefillPolicy(scores, matching, null, 100, 1_000, () -> 50_000, () -> false)
                .refill(groups, WorkerEligibilityRefillPolicyTest.tasks(groups), hints);
        verify(scores, never()).summarizeGroupStates(anyString());
        verify(scores).observeHotCandidateScoresBefore("g", null, 49_000, 100);
    }

    @Test void fullFeedbackRecyclesOriginalFenceAfterTenSecondsEvenWithNoDeficit() {
        var tasks = WorkerEligibilityRefillPolicyTest.tasks(List.of("g"));
        when(scores.summarizeGroupStates("g")).thenReturn(summary(11));
        when(matching.observeRefillDeficits(anyMap())).thenReturn(Map.of("g", 1));
        when(scores.observeDueHotScoreCandidates("g", null, 1)).thenReturn(Map.of("w", 10L));
        when(scores.candidateizeObservedHotScores("g", Map.of("w", 10L))).thenReturn(Map.of("w", changed(20L)));
        when(matching.refill(eq("g"), anyList(), anyMap())).thenReturn(new RefillOutcome(List.of(), List.of("w")));
        assertEquals(0, policy.refill(List.of("g"), tasks, hints));
        when(matching.observeRefillDeficits(anyMap())).thenReturn(Map.of());
        nanos.set(TimeUnit.SECONDS.toNanos(9)); policy.refill(List.of("g"), tasks, hints);
        verify(scores).observeHotCandidateScoresBefore("g", null, 20_000, 100);
        verify(scores).summarizeGroupStates("g");
        verify(scores, never()).recycleObservedHotCandidates(anyString(), anyMap());
        when(scores.recycleObservedHotCandidates("g", Map.of("w", 20L))).thenReturn(Map.of("w", changed(30L)));
        nanos.set(TimeUnit.SECONDS.toNanos(10)); policy.refill(List.of("g"), tasks, hints);
        verify(scores).recycleObservedHotCandidates("g", Map.of("w", 20L));
        verify(matching).discardRecycledCandidates("g", Map.of("w", 20L));
        verify(matching, times(1)).refill(anyString(), anyList(), anyMap());
        assertEquals(0, hints.pending());
    }
    @Test void ordinaryObservationWinsAndFailureDoesNotReplayHints() {
        hints.offer("g", Map.of("w", 20L), List.of("w")); nanos.set(TimeUnit.SECONDS.toNanos(10));
        when(scores.observeHotCandidateScoresBefore("g", null, 20_000, 99)).thenReturn(Map.of("w", 40L));
        when(scores.recycleObservedHotCandidates("g", Map.of("w", 40L))).thenThrow(new IllegalStateException("Redis unavailable"));
        assertThrows(IllegalStateException.class, () -> policy.refill(List.of("g"), WorkerEligibilityRefillPolicyTest.tasks(List.of("g")), hints));
        assertEquals(0, hints.pending());
        policy.refill(List.of("g"), WorkerEligibilityRefillPolicyTest.tasks(List.of("g")), hints);
        verify(scores, times(1)).recycleObservedHotCandidates(anyString(), anyMap());
        verify(matching, never()).discardRecycledCandidates(anyString(), anyMap());
        verify(scores).observeHotCandidateScoresBefore("g", null, 20_000, 100);
    }
    @Test void onlyConfirmedOldFencesAreDiscardedAndLosingTheHintDoesNotBlockSupply() {
        when(scores.summarizeGroupStates("g")).thenReturn(summary(6000));
        var head = Map.of("a", 11L, "b", 12L, "stale", 13L, "missing", 14L);
        when(scores.observeHotCandidateScoresBefore("g", null, 20_000, 100)).thenReturn(head);
        when(scores.recycleObservedHotCandidates("g", head)).thenReturn(Map.of(
                "a", changed(31L), "b", changed(32L),
                "stale", new WorkerScoreTransitionResult(WorkerScoreTransitionStatus.STALE, 33L)));
        when(matching.discardRecycledCandidates(anyString(), anyMap())).thenThrow(new IllegalStateException());
        when(matching.observeRefillDeficits(anyMap())).thenReturn(Map.of("g", 1));
        when(scores.observeDueHotScoreCandidates("g", null, 1)).thenReturn(Map.of("next", 18L));
        when(scores.candidateizeObservedHotScores("g", Map.of("next", 18L))).thenReturn(Map.of("next", changed(28L)));
        when(matching.refill(eq("g"), anyList(), anyMap())).thenReturn(new RefillOutcome(List.of("next"), List.of()));
        assertEquals(1, policy.refill(List.of("g"), WorkerEligibilityRefillPolicyTest.tasks(List.of("g")), hints));
        verify(matching).discardRecycledCandidates("g", Map.of("a", 11L, "b", 12L));
        verify(matching, times(1)).discardRecycledCandidates(anyString(), anyMap());
    }
    @Test void bothPathsShareRoundBudgetAndOrdinaryHeadsKeepHalfOfEachGroup() {
        var groups = new ArrayList<String>(); var offered = new LinkedHashMap<String, Long>();
        for (int i = 0; i < 100; i++) offered.put("hint" + i, 20L);
        for (int g = 0; g < 11; g++) { groups.add("g" + g); hints.offer("g" + g, offered, List.copyOf(offered.keySet())); }
        nanos.set(TimeUnit.SECONDS.toNanos(10));
        when(scores.observeHotCandidateScoresBefore(anyString(), isNull(), anyLong(), anyInt())).thenAnswer(call -> {
            int limit = call.getArgument(3); assertEquals(50, limit);
            var old = new LinkedHashMap<String, Long>(); for (int i = 0; i < limit; i++) old.put("old" + i, 30L); return old;
        });
        var visited = new ArrayList<String>(); var counts = new ArrayList<Integer>();
        when(scores.recycleObservedHotCandidates(anyString(), anyMap())).thenAnswer(call -> {
            visited.add(call.getArgument(0)); Map<String, Long> batch = call.getArgument(1); counts.add(batch.size()); return Map.of();
        });
        policy.refill(groups, WorkerEligibilityRefillPolicyTest.tasks(groups), hints);
        assertEquals(1000, counts.stream().mapToInt(Integer::intValue).sum());
        assertFalse(visited.contains("g10"));
        policy.refill(groups, WorkerEligibilityRefillPolicyTest.tasks(groups), hints);
        assertEquals("g10", visited.get(10));
        assertTrue(counts.stream().allMatch(count -> count <= 100));
    }
}
