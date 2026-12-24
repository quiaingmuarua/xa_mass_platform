package com.xa.mass.kernel.pacer.dispatch;

import com.xa.mass.kernel.assignment.WorkerMatching;
import com.xa.mass.kernel.assignment.RefillTarget;
import com.xa.mass.kernel.assignment.EligibilityQuery;
import com.xa.mass.kernel.pacer.KernelPacerRuntime;
import com.xa.mass.kernel.task.TaskRuntime.TaskDescriptor;
import com.xa.mass.kernel.task.TaskRuntime.TaskIdleDisposition;
import com.xa.mass.kernel.assignment.WorkerMatching.RefillOutcome;
import com.xa.mass.kernel.score.WorkerScoreCore;
import com.xa.mass.kernel.score.WorkerScoreCore.WorkerScoreTransitionResult;
import com.xa.mass.kernel.score.WorkerScoreCore.WorkerScoreTransitionStatus;
import java.util.*;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WorkerEligibilityRefillPolicyTest {
    final WorkerScoreCore scores=mock(WorkerScoreCore.class);
    final WorkerMatching index=mock(WorkerMatching.class, invocation -> invocation.getMethod().getName().equals("refill")
            ? new RefillOutcome(List.of(), List.of()) : org.mockito.Answers.RETURNS_DEFAULTS.answer(invocation));
    final List<com.xa.mass.kernel.task.TaskRuntime.TaskDescriptor> tasks=tasks(List.of("g"));
    static List<com.xa.mass.kernel.task.TaskRuntime.TaskDescriptor> tasks(List<String> groups) {
        return groups.stream().map(group -> new com.xa.mass.kernel.task.TaskRuntime.TaskDescriptor(
                "task-"+group,group,com.xa.mass.kernel.task.TaskRuntime.TaskIdleDisposition.PARK_WHEN_IDLE,
                Map.of("priority","0","maxRetryTimes","1"),
                List.of(new com.xa.mass.kernel.assignment.RefillTarget("any", new com.xa.mass.kernel.assignment.EligibilityQuery(Map.of()), 100)), null, java.util.Map.of())).toList();
    }
    final List<com.xa.mass.kernel.assignment.RefillTarget> targets=List.of(new com.xa.mass.kernel.assignment.RefillTarget("any", new com.xa.mass.kernel.assignment.EligibilityQuery(Map.of()), 100));
    final java.util.concurrent.atomic.AtomicLong clock=new java.util.concurrent.atomic.AtomicLong(1000);
    final WorkerEligibilityRefillPolicy policy=new WorkerEligibilityRefillPolicy(scores,index,500L,100,clock::get);

    @BeforeEach void smallGroup() {
        when(scores.summarizeGroupStates(anyString())).thenReturn(new WorkerScoreCore.GroupStateSummary(10,10,0,0,0,0));
    }

    @Test void oneManagedServiceAcrossRotationPreservesOtherDemandAndPinsRevisionForWholeRound() {
        var control = new KernelPacerRuntime.RefillControl();
        var shared = new EligibilityQuery(Map.of());
        var original = new RefillTarget("pool", shared, 512);
        var other = new RefillTarget("pool", shared, 300);
        var managed = List.of(new RefillTarget("pool", shared, 100),
                new RefillTarget("pool", new EligibilityQuery(Map.of("kind", List.of("rare"))), 1));
        var keys = Map.of("project", "service", "owner", "service");
        var fields = Map.of("project", "service", "owner", "service", "created", "1");
        var config = tasks.getFirst().config();
        var parked = TaskIdleDisposition.PARK_WHEN_IDLE;
        var a = new TaskDescriptor("a", "g", parked, config, List.of(original), null, fields);
        var b = new TaskDescriptor("b", "g", parked, config, List.of(original), null, fields);
        var raw = new TaskDescriptor("raw", "g", parked, config, List.of(other), null, Map.of("owner", "raw"));
        var roots = List.of(a, raw, b);
        var plan = new KernelPacerRuntime.RefillPlan("g", keys, "user", "created", original, 7, managed);
        assertFalse(plan.owns(new TaskDescriptor("finite", "g", TaskIdleDisposition.CLOSE_WHEN_IDLE,
                config, List.of(original), null, fields)));
        assertFalse(plan.owns(new TaskDescriptor("user", "g", parked, config, List.of(original), null,
                Map.of("project", "service", "owner", "service", "user", "42"))));
        assertFalse(plan.owns(new TaskDescriptor("manager", "managers", parked, config, List.of(), null, fields)));
        control.publish(plan);
        var refill = new WorkerEligibilityRefillPolicy(scores, index, 500L, 100, 30_000, clock::get, () -> true, control);
        var hints = new CandidateRecycleHints(System::nanoTime);
        var combined = List.of(managed.getFirst(), managed.getLast(), other);
        when(index.observeRefillDeficits(Map.of("g", combined))).thenAnswer(invocation -> {
            control.publish(new KernelPacerRuntime.RefillPlan("g", keys, "user", "created", original, 8, List.of()));
            return Map.of("g", 1);
        });
        when(scores.observeDueHotScoreCandidates("g", 500L, 1)).thenReturn(Map.of("w", 10L));
        when(scores.candidateizeObservedHotScores("g", Map.of("w", 10L))).thenReturn(Map.of("w", changed(20L)));
        refill.refill(List.of("g"), roots, hints);
        verify(index).refill(eq("g"), eq(combined), anyMap());
        assertEquals(7, control.lastRound().revision());
        assertEquals(List.of(other), control.lastRound().others());
        refill.refill(List.of("g"), roots, hints);
        verify(index).observeRefillDeficits(Map.of("g", List.of(original, other)));
        assertEquals(8, control.lastRound().revision());
        assertEquals(List.of(original), a.refill());
        control.publish(new KernelPacerRuntime.RefillPlan("g", keys, "user", "created", original, 9, managed));
        refill.observeIdle();
        assertEquals(8, control.lastRound().revision());
        assertFalse(control.lastRound().active());
        assertTrue(control.lastRound().others().isEmpty());
        refill.refill(List.of(), List.of(), hints);
        assertEquals(8, control.lastRound().revision());
        assertFalse(control.lastRound().active());
        verify(index).observeRefillDeficits(Map.of());
    }

    static WorkerScoreTransitionResult changed(long score) {
        return new WorkerScoreTransitionResult(WorkerScoreTransitionStatus.TRANSITIONED,score);
    }
    static Map<String,Integer> deficits(List<String> groups,int count) {
        var result=new LinkedHashMap<String,Integer>();
        groups.forEach(group->result.put(group,count));
        return result;
    }
    void oneIssuedWorker() {
        when(index.observeRefillDeficits(anyMap())).thenReturn(Map.of("g",100));
        when(scores.observeDueHotScoreCandidates("g",500L,100)).thenReturn(Map.of("w",10L));
        when(scores.candidateizeObservedHotScores("g", Map.of("w",10L))).thenReturn(Map.of("w",changed(20L)));
    }

    @Test void pacerCandidateizesBeforeMatchingAndSuppliesOnlyTheNewOpaqueFence() {
        oneIssuedWorker();
        when(index.refill(eq("g"), anyList(), anyMap())).thenAnswer(call->{
            Map<String, Long> offered=call.getArgument(2);
            assertEquals(Map.ofEntries(Map.entry("w", (long) (20L))),offered);
            verify(scores).candidateizeObservedHotScores("g", Map.of("w",10L));
            assertThrows(UnsupportedOperationException.class,()->offered.clear());
            return new RefillOutcome(List.of("w"), List.of());
        });
        assertEquals(1,policy.refill(List.of("g"),tasks, new CandidateRecycleHints(System::nanoTime)));
        var order=inOrder(scores,index);
        order.verify(index).observeRefillDeficits(Map.of("g",targets));
        order.verify(scores).summarizeGroupStates("g");
        order.verify(scores).observeDueHotScoreCandidates("g",500L,100);
        order.verify(scores).candidateizeObservedHotScores("g", Map.of("w",10L));
        order.verify(index).refill("g",targets,Map.ofEntries(Map.entry("w", (long) (20L))));
        verify(scores,atLeastOnce()).observeHotCandidateScoresBefore(eq("g"),eq(500L),anyLong(),eq(100));
        verifyNoMoreInteractions(scores);
        verify(index,times(1)).observeRefillDeficits(Map.of("g",targets));
    }

    @Test void partialCandidateizationOffersOnlySuccessfullyCandidateizedSuppliedIdentities() {
        oneIssuedWorker();
        var observed=Map.of("w",10L,"lost",11L,"same",12L);
        when(scores.observeDueHotScoreCandidates("g",500L,100)).thenReturn(observed);
        when(scores.candidateizeObservedHotScores("g", observed)).thenReturn(Map.of(
                "w",changed(20L),"lost",new WorkerScoreTransitionResult(WorkerScoreTransitionStatus.STALE,30L),
                "same",changed(12L),"outside",changed(40L)));
        policy.refill(List.of("g"),tasks, new CandidateRecycleHints(System::nanoTime));
        verify(index).refill("g",targets,Map.ofEntries(Map.entry("w", (long) (20L))));
        verify(scores,times(1)).observeDueHotScoreCandidates("g",500L,100);
        verify(scores,times(1)).candidateizeObservedHotScores("g", observed);
        verify(scores).summarizeGroupStates("g");
        verify(scores,atLeastOnce()).observeHotCandidateScoresBefore(eq("g"),eq(500L),anyLong(),eq(100));
        verifyNoMoreInteractions(scores);
    }

    @Test void partialAdmissionDoesNotReadAgainOrResubmitTheCandidate() {
        when(index.observeRefillDeficits(anyMap())).thenReturn(Map.of("g", 4));
        when(scores.observeDueHotScoreCandidates("g", 500L, 4)).thenReturn(Map.of("new", 10L));
        when(scores.candidateizeObservedHotScores("g", Map.of("new", 10L))).thenReturn(Map.of("new", changed(20L)));
        when(index.refill("g", targets, Map.of("new", 20L))).thenReturn(new RefillOutcome(List.of("new"), List.of()));
        assertEquals(1, policy.refill(List.of("g"), tasks, new CandidateRecycleHints(System::nanoTime)));
        var order = inOrder(index, scores);
        order.verify(scores).observeDueHotScoreCandidates("g", 500L, 4);
        order.verify(scores).candidateizeObservedHotScores("g", Map.of("new", 10L));
        order.verify(index).refill("g", targets, Map.of("new", 20L));
        verify(index, times(1)).observeRefillDeficits(anyMap());
        verify(scores).summarizeGroupStates("g");
        verify(scores).observeHotCandidateScoresBefore(eq("g"), eq(500L), anyLong(), eq(100));
        verifyNoMoreInteractions(index, scores);
    }

    @Test void emptyOrdinaryHeadDoesNotAskMatchingForOtherStock() {
        when(index.observeRefillDeficits(anyMap())).thenReturn(Map.of("g", 1));
        assertEquals(0, policy.refill(List.of("g"), tasks, new CandidateRecycleHints(System::nanoTime)));
        verify(scores).observeHotCandidateScoresBefore(eq("g"), eq(500L), anyLong(), eq(100));
        verify(scores).observeDueHotScoreCandidates("g", 500L, 1);
        verify(scores).summarizeGroupStates("g");
        verifyNoMoreInteractions(scores);
        verify(index).observeRefillDeficits(Map.of("g", targets));
        verifyNoMoreInteractions(index);
    }

    @Test void satisfiedInventoryAndForeignGroupDemandNeverAcquireWorkers() {
        when(index.observeRefillDeficits(anyMap())).thenReturn(Map.of("outside",100));
        assertEquals(0,policy.refill(List.of("g"),tasks, new CandidateRecycleHints(System::nanoTime)));
        when(index.observeRefillDeficits(anyMap())).thenReturn(Map.of());
        assertEquals(0,policy.refill(List.of("g"),tasks, new CandidateRecycleHints(System::nanoTime)));
        assertEquals(0,policy.refill(List.of(),List.of(), new CandidateRecycleHints(System::nanoTime)));
        verify(scores,times(2)).observeHotCandidateScoresBefore(eq("g"),eq(500L),anyLong(),eq(100));
        verifyNoMoreInteractions(scores);
        verify(index,never()).refill(anyString(), anyList(), anyMap());
    }

    @Test void emptyRoundsRotateAcrossMoreGroupsThanTheGlobalBudget() {
        var groups=IntStream.range(0,15).mapToObj(i->"g"+i).toList();
        when(index.observeRefillDeficits(anyMap())).thenReturn(deficits(groups,100));
        var attempted=new ArrayList<String>();
        when(scores.observeDueHotScoreCandidates(anyString(),eq(500L),eq(100))).thenAnswer(call->{
            attempted.add(call.getArgument(0));return Map.of();
        });
        policy.refill(groups,tasks(groups), new CandidateRecycleHints(System::nanoTime));
        assertEquals(groups.subList(0,10),attempted);
        policy.refill(groups,tasks(groups), new CandidateRecycleHints(System::nanoTime));
        assertEquals(groups.subList(10,15),attempted.subList(10,15));
        assertEquals(20,attempted.size());
        verify(index,times(2)).observeRefillDeficits(anyMap());
        verify(scores,never()).candidateizeObservedHotScores(anyString(), anyMap());
    }

    @ParameterizedTest
    @CsvSource({"0,0", "1,1", "99,99", "100,100", "101,100", "1000,100"})
    void observedDeficitBoundsTheRawReadWithoutChangingTheRecycleBudget(int deficit,int limit) {
        when(index.observeRefillDeficits(anyMap())).thenReturn(deficit==0 ? Map.of() : Map.of("g",deficit));
        if(limit>0) {
            when(scores.observeDueHotScoreCandidates("g",500L,limit)).thenReturn(Map.of("w",10L));
            when(scores.candidateizeObservedHotScores("g",Map.of("w",10L))).thenReturn(Map.of("w",changed(20L)));
        }
        assertEquals(0,policy.refill(List.of("g"),tasks, new CandidateRecycleHints(System::nanoTime))); // Matching may decline the single offered generation.
        verify(index).observeRefillDeficits(Map.of("g",targets));
        verify(scores).observeHotCandidateScoresBefore(eq("g"),eq(500L),anyLong(),eq(100));
        if(limit>0) {
            verify(scores).summarizeGroupStates("g");
            verify(scores).observeDueHotScoreCandidates("g",500L,limit);
            verify(scores).candidateizeObservedHotScores("g",Map.of("w",10L));
            verify(index).refill("g",targets,Map.of("w",20L));
        }
        verifyNoMoreInteractions(scores,index);
    }

    @Test void smallDeficitsChargeRequestedRowsAndRecyclingRotatesIndependently() {
        var groups=IntStream.range(0,15).mapToObj(i->"g"+i).toList();
        when(index.observeRefillDeficits(anyMap())).thenReturn(deficits(groups,1));
        var attempted=new ArrayList<String>();
        var recycled=new ArrayList<String>();
        when(scores.observeDueHotScoreCandidates(anyString(),eq(500L),eq(1))).thenAnswer(call->{
            attempted.add(call.getArgument(0)); return Map.of();
        });
        when(scores.observeHotCandidateScoresBefore(anyString(),eq(500L),anyLong(),eq(100))).thenAnswer(call->{
            recycled.add(call.getArgument(0)); return Map.of();
        });
        assertEquals(0, policy.refill(groups,tasks(groups), new CandidateRecycleHints(System::nanoTime)));
        assertEquals(groups,attempted);
        assertEquals(groups.subList(0,10),recycled);
        assertEquals(0, policy.refill(groups,tasks(groups), new CandidateRecycleHints(System::nanoTime)));
        assertEquals(groups,attempted.subList(15,30));
        assertEquals(groups.subList(10,15),recycled.subList(10,15));
        assertEquals(20,recycled.size());
        verify(scores,never()).candidateizeObservedHotScores(anyString(),anyMap());
    }

    @ParameterizedTest
    @CsvSource({"1,1", "100,100", "101,101", "333,333", "1000,1000"})
    void ceilingAndRoundRemainderBoundRawRowsEvenWhenAllQualificationIsRejected(int ceiling,int first) {
        var groups=IntStream.range(0,15).mapToObj(i->"g"+i).toList();
        when(index.observeRefillDeficits(anyMap())).thenReturn(deficits(groups,1000));
        var attempted=new ArrayList<String>();
        var limits=new ArrayList<Integer>();
        when(scores.observeDueHotScoreCandidates(anyString(),eq(500L),anyInt())).thenAnswer(call->{
            attempted.add(call.getArgument(0)); limits.add(call.getArgument(2));
            return Map.of("rejected",10L);
        });
        when(scores.candidateizeObservedHotScores(anyString(),anyMap())).thenReturn(Map.of("rejected",changed(20L)));
        var configured=new WorkerEligibilityRefillPolicy(scores,index,500L,ceiling,clock::get);
        assertEquals(0,configured.refill(groups,tasks(groups), new CandidateRecycleHints(System::nanoTime)));
        assertEquals(first,limits.getFirst());
        assertEquals(Math.min(1000,15*ceiling),limits.stream().mapToInt(Integer::intValue).sum());
        assertTrue(limits.stream().allMatch(value->value<=ceiling));
        if(ceiling==333)assertEquals(List.of(333,333,333,1),limits);
        int visits=attempted.size();
        configured.refill(groups,tasks(groups), new CandidateRecycleHints(System::nanoTime));
        assertEquals(groups.get(visits%groups.size()),attempted.get(visits));
        verify(index,times(attempted.size())).refill(anyString(),anyList(),anyMap());
    }

    @Test void thousandCeilingStillReadsOnlyTheTwentyMissingCandidates() {
        when(index.observeRefillDeficits(anyMap())).thenReturn(Map.of("g",20));
        new WorkerEligibilityRefillPolicy(scores,index,500L,1000,clock::get).refill(List.of("g"),tasks, new CandidateRecycleHints(System::nanoTime));
        verify(scores).observeDueHotScoreCandidates("g",500L,20);
        verify(scores).summarizeGroupStates("g");
        verify(scores).observeHotCandidateScoresBefore(eq("g"),eq(500L),anyLong(),eq(100));
        verifyNoMoreInteractions(scores);
    }

    @Test void noMatchKeepsTheSingleCandidateizationWithoutRenewalOrRelease() {
        oneIssuedWorker();
        when(scores.summarizeGroupStates("g")).thenThrow(new IllegalStateException("stats unavailable"));
        assertEquals(0,policy.refill(List.of("g"),tasks, new CandidateRecycleHints(System::nanoTime)));
        verify(scores).summarizeGroupStates("g");
        verify(index).refill("g",targets,Map.ofEntries(Map.entry("w", (long) (20L))));
        verify(scores).observeDueHotScoreCandidates("g",500L,100);
        verify(scores).candidateizeObservedHotScores("g", Map.of("w",10L));
        verify(scores,atLeastOnce()).observeHotCandidateScoresBefore(eq("g"),eq(500L),anyLong(),eq(100));
        verifyNoMoreInteractions(scores);
    }

    @Test void projectionFailureLeavesTheCandidateForNormalRecycling() {
        oneIssuedWorker();
        when(index.refill(eq("g"), anyList(), anyMap())).thenThrow(new IllegalStateException("projection"));
        assertThrows(IllegalStateException.class,()->policy.refill(List.of("g"),tasks, new CandidateRecycleHints(System::nanoTime)));
        verify(scores).summarizeGroupStates("g");
        verify(scores).observeDueHotScoreCandidates("g",500L,100);
        verify(scores).candidateizeObservedHotScores("g", Map.of("w",10L));
        verify(scores,atLeastOnce()).observeHotCandidateScoresBefore(eq("g"),eq(500L),anyLong(),eq(100));
        verifyNoMoreInteractions(scores);
    }

    @Test void failedCandidateizationsNeverReachMatching() {
        oneIssuedWorker();
        for(var status:List.of(WorkerScoreTransitionStatus.NOOP,WorkerScoreTransitionStatus.STALE,WorkerScoreTransitionStatus.INVALID)) {
            when(scores.candidateizeObservedHotScores("g", Map.of("w",10L)))
                    .thenReturn(Map.of("w",new WorkerScoreTransitionResult(status,20L)));
            assertEquals(0,policy.refill(List.of("g"),tasks, new CandidateRecycleHints(System::nanoTime)));
        }
        verify(index,never()).refill(anyString(), anyList(), anyMap());
    }

    @Test void ambiguousCandidateizationDoesNotReachMatchingOrRetryWithinTheRound() {
        oneIssuedWorker();
        when(scores.candidateizeObservedHotScores(anyString(), anyMap())).thenThrow(new IllegalStateException("response lost"));
        assertThrows(IllegalStateException.class,()->policy.refill(List.of("g"),tasks, new CandidateRecycleHints(System::nanoTime)));
        verify(index,never()).refill(anyString(), anyList(), anyMap());
        verify(scores,times(1)).candidateizeObservedHotScores(anyString(), anyMap());
    }

    @Test void qualificationNeverReceivesOrRenewsAWorkerDeadline() {
        oneIssuedWorker();
        when(index.refill(eq("g"),anyList(),anyMap())).thenAnswer(call->{
            clock.set(9000);
            assertEquals(Map.of("w",20L),call.getArgument(2)); return new RefillOutcome(List.of(), List.of());
        });
        assertEquals(0,policy.refill(List.of("g"),tasks, new CandidateRecycleHints(System::nanoTime)));
        verify(scores).candidateizeObservedHotScores("g",Map.of("w",10L));
        verify(scores,never()).acquireObservedHotScoreLeases(anyString(),anyMap(),anyLong());
    }

    @Test void oldCandidatesAreRecycledWithoutDeficitsAndUseAnIndependentBudget() {
        var groups=IntStream.range(0,15).mapToObj(i->"g"+i).toList();
        when(index.observeRefillDeficits(anyMap())).thenReturn(Map.of());
        var attempts=new ArrayList<String>();
        when(scores.observeHotCandidateScoresBefore(anyString(),eq(500L),anyLong(),eq(100))).thenAnswer(call->{
            attempts.add(call.getArgument(0)); return Map.of("old",22L);
        });
        policy.refill(groups,tasks(groups), new CandidateRecycleHints(System::nanoTime));
        policy.refill(groups,tasks(groups), new CandidateRecycleHints(System::nanoTime));
        assertEquals(groups.subList(0,10),attempts.subList(0,10));
        assertEquals(groups.subList(10,15),attempts.subList(10,15));
        assertEquals(20,attempts.size());
        verify(scores,times(20)).recycleObservedHotCandidates(anyString(),eq(Map.of("old",22L)));
        verify(scores,never()).observeDueHotScoreCandidates(anyString(),anyLong(),anyInt());
    }

    @Test void noMatchAndProjectionFailureDoNotRescanWithinTheRound() {
        when(index.observeRefillDeficits(anyMap())).thenReturn(Map.of("g",100));
        when(scores.observeDueHotScoreCandidates("g",500L,100))
                .thenReturn(Map.of("a",11L),Map.of("b",12L),Map.of("c",13L));
        when(scores.candidateizeObservedHotScores(eq("g"), anyMap())).thenAnswer(call->{
            Map<String,Long> observed=call.getArgument(1);
            return Map.of(observed.keySet().iterator().next(),changed(20L));
        });
        when(index.refill(eq("g"), anyList(), anyMap())).thenReturn(new RefillOutcome(List.of(), List.of())).thenThrow(new IllegalStateException("projection")).thenReturn(new RefillOutcome(List.of(), List.of()));
        var hints = new CandidateRecycleHints(System::nanoTime);
        policy.refill(List.of("g"),tasks, hints);
        assertThrows(IllegalStateException.class,()->policy.refill(List.of("g"),tasks, hints));
        policy.refill(List.of("g"),tasks, hints);
        verify(scores).summarizeGroupStates("g");
        verify(scores,times(3)).observeDueHotScoreCandidates("g",500L,100);
        for(String id:List.of("a","b","c")) {
            verify(index).refill("g",targets,Map.ofEntries(Map.entry(id, (long) (20L))));
        }
        verify(scores,times(3)).candidateizeObservedHotScores(eq("g"), anyMap());
        verify(scores,atLeastOnce()).observeHotCandidateScoresBefore(eq("g"),eq(500L),anyLong(),eq(100));
        verifyNoMoreInteractions(scores);
    }

    @Test void observationFailureStillRotatesToTheNextGroup() {
        var groups=List.of("a","b");
        when(index.observeRefillDeficits(anyMap())).thenReturn(deficits(groups,100));
        var attempted=new ArrayList<String>();
        when(scores.observeDueHotScoreCandidates(anyString(),eq(500L),eq(100))).thenAnswer(call->{
            String group=call.getArgument(0);attempted.add(group);
            if(attempted.size()==1)throw new IllegalStateException("read");
            return Map.of();
        });
        assertThrows(IllegalStateException.class,()->policy.refill(groups,tasks(groups), new CandidateRecycleHints(System::nanoTime)));
        policy.refill(groups,tasks(groups), new CandidateRecycleHints(System::nanoTime));
        assertEquals(List.of("a","b","a"),attempted);
        verify(scores,never()).candidateizeObservedHotScores(anyString(), anyMap());
    }

    @Test void observationFailureDoesNotAcquireOrRescan() {
        oneIssuedWorker();
        when(scores.observeDueHotScoreCandidates("g",500L,100)).thenThrow(new IllegalStateException("read"))
                .thenReturn(Map.of());
        assertThrows(IllegalStateException.class,()->policy.refill(List.of("g"),tasks, new CandidateRecycleHints(System::nanoTime)));
        assertEquals(0,policy.refill(List.of("g"),tasks, new CandidateRecycleHints(System::nanoTime)));
        verify(scores,times(2)).observeDueHotScoreCandidates("g",500L,100);
    }
}
