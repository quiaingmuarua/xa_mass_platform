package com.xa.mass.kernel.pacer.dispatch;

import com.xa.mass.kernel.pacer.KernelPacerRuntime.RefillControl;
import com.xa.mass.kernel.pacer.KernelPacerRuntime.RefillRound;
import com.xa.mass.kernel.assignment.WorkerMatching;
import com.xa.mass.kernel.task.TaskRuntime.TaskDescriptor;
import com.xa.mass.kernel.assignment.RefillTarget;
import java.util.Collections;
import java.util.LinkedHashMap;
import com.xa.mass.kernel.score.WorkerScoreCore;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** Pacer changes the candidate lane before Matching qualifies a bounded Group batch. */
final class WorkerEligibilityRefillPolicy {
    private static final int RECYCLE_GROUP_BUDGET = 100;
    private static final int ROUND_BUDGET = 1_000;

    private final RefillControl control;
    private final WorkerScoreCore scores;
    private final WorkerMatching index;
    private final Long hotFloorMillis;
    private final LongSupplier clock;
    private final long maxAgeMillis;
    private final BooleanSupplier initialNetworkEvidencePending;
    private final int assignmentBatchLimit;
    private String lastAttemptedGroup;
    private String lastRecycledGroup;

    WorkerEligibilityRefillPolicy(WorkerScoreCore scores, WorkerMatching index,
            Long hotFloorMillis, int assignmentBatchLimit, LongSupplier clock) {
        this(scores, index, hotFloorMillis, assignmentBatchLimit, CandidateRecycleHints.MAX_AGE_MILLIS, clock, () -> false);
    }

    WorkerEligibilityRefillPolicy(WorkerScoreCore scores, WorkerMatching index,
            Long hotFloorMillis, int assignmentBatchLimit, long maxAgeMillis, LongSupplier clock,
            BooleanSupplier initialNetworkEvidencePending) {
        this(scores, index, hotFloorMillis, assignmentBatchLimit, maxAgeMillis, clock,
                initialNetworkEvidencePending, new RefillControl());
    }

    WorkerEligibilityRefillPolicy(WorkerScoreCore scores, WorkerMatching index,
            Long hotFloorMillis, int assignmentBatchLimit, long maxAgeMillis, LongSupplier clock,
            BooleanSupplier initialNetworkEvidencePending, RefillControl control) {
        this.control = Objects.requireNonNull(control);
        this.initialNetworkEvidencePending = Objects.requireNonNull(initialNetworkEvidencePending);
        if (maxAgeMillis <= 0) throw new IllegalArgumentException("maxAgeMillis must be positive");
        this.maxAgeMillis = maxAgeMillis;
        this.assignmentBatchLimit = assignmentBatchLimit;
        this.scores = Objects.requireNonNull(scores);
        this.index = Objects.requireNonNull(index);
        this.hotFloorMillis = hotFloorMillis;
        this.clock = Objects.requireNonNull(clock);
    }

    // Main skips the Producer altogether when there are no NORMAL roots. Retire only observation state.
    void observeIdle() {
        var last = control.lastRound();
        if (last != null && (last.active() || !last.others().isEmpty()))
            control.observed(new RefillRound(last.revision(), clock.getAsLong(), false, List.of()));
    }

    int refill(List<String> rootGroups, List<TaskDescriptor> tasks, CandidateRecycleHints hints) {
        var groups = new ArrayList<>(new LinkedHashSet<>(rootGroups));
        if (!groups.contains(lastAttemptedGroup)) lastAttemptedGroup = null;
        if (!groups.contains(lastRecycledGroup)) lastRecycledGroup = null;
        int start = lastAttemptedGroup == null ? 0 : (groups.indexOf(lastAttemptedGroup) + 1) % groups.size();
        var collected = new LinkedHashMap<String, List<RefillTarget>>();
        var plan = control.current();
        boolean active = false;
        var others = plan == null ? null : new ArrayList<RefillTarget>();
        for (var descriptor : tasks) {
            String group = descriptor.workerGroupId();
            if (!groups.contains(group)) throw new IllegalArgumentException("Task Group outside root input");
            if (descriptor.refill().isEmpty()) continue;
            var rows = descriptor.refill();
            if (plan != null && group.equals(plan.group())) {
                if (plan.owns(descriptor)) {
                    if (active) continue; // Two physical Tasks during service rotation, one contribution.
                    active = true;
                    if (!plan.replacements().isEmpty()) rows = plan.replacements();
                } else {
                    for (var row : rows)
                        if (plan.original().poolName().equals(row.poolName())) others.add(row);
                }
            }
            collected.computeIfAbsent(group, ignored -> new ArrayList<>()).addAll(rows);
        }
        var targets = new LinkedHashMap<String, List<RefillTarget>>();
        collected.forEach((group, declarations) -> targets.put(group, List.copyOf(declarations)));
        var deficits = index.observeRefillDeficits(Collections.unmodifiableMap(targets));
        if (plan != null) {
            var last = control.lastRound();
            long adopted = active ? plan.revision() : last == null ? -1 : last.revision();
            control.observed(new RefillRound(adopted, clock.getAsLong(), active, others));
        }
        int recycleStart = lastRecycledGroup == null ? 0 : (groups.indexOf(lastRecycledGroup) + 1) % groups.size();
        // Recycling advances HOT time and can fence out a queued disconnect from the previous run.
        // Ordinary candidateization preserves time and can continue during startup.
        int recycleBudget = initialNetworkEvidencePending.getAsBoolean() ? 0 : ROUND_BUDGET;
        int budget = ROUND_BUDGET, admitted = 0;
        for (int n = 0; n < groups.size() && (budget > 0 || recycleBudget > 0); n++) {
            // Independent rotations, interleaved so a later failure preserves earlier supply.
            if (recycleBudget > 0) {
                String recycledGroup = groups.get((recycleStart + n) % groups.size());
                lastRecycledGroup = recycledGroup;
                recycleBudget -= RECYCLE_GROUP_BUDGET;
                // Do not churn satisfied stock. Supply and recycle can visit different Groups.
                long ageMillis = maxAgeMillis;
                if (maxAgeMillis > CandidateRecycleHints.MIN_AGE_MILLIS && deficits.getOrDefault(recycledGroup, 0) > 0) {
                    ageMillis = Math.min(maxAgeMillis, hints.shortageAgeMillis(recycledGroup, scores));
                }
                long cutoff = Math.max(0, clock.getAsLong() - ageMillis);
                // A shortage can disappear before a full-deferral hint comes due.
                var due = maxAgeMillis > CandidateRecycleHints.DELAY_MILLIS
                        ? hints.pollDue(recycledGroup, RECYCLE_GROUP_BUDGET / 2) : Map.<String, Long>of();
                int ordinaryLimit = RECYCLE_GROUP_BUDGET - due.size();
                long recycleStarted = DispatchStageEvent.start();
                try {
                    var old = scores.observeHotCandidateScoresBefore(recycledGroup, hotFloorMillis, cutoff, ordinaryLimit);
                    DispatchStageEvent.batch(recycleStarted, "RECYCLE_OBSERVATION", ordinaryLimit, old.size(), false);
                    var merged = new LinkedHashMap<>(due);
                    merged.putAll(old);
                    if (!merged.isEmpty()) {
                        recycleStarted = DispatchStageEvent.start();
                        var recycled = scores.recycleObservedHotCandidates(recycledGroup, merged);
                        hints.completed(due, merged, recycled);
                        var retired = new LinkedHashMap<String, Long>();
                        merged.forEach((id, fence) -> {
                            if (changed(fence, recycled.get(id))) retired.put(id, fence);
                        });
                        DispatchStageEvent.batch(recycleStarted, "CANDIDATE_RECYCLE", merged.size(), retired.size(), false);
                        if (!retired.isEmpty()) discardRecycled(recycledGroup, retired);
                    }
                } catch (RuntimeException failure) {
                    hints.failed(due.size());
                    throw failure;
                }
            }
            if (budget == 0) continue;
            String group = groups.get((start + n) % groups.size());
            int deficit = deficits.getOrDefault(group, 0);
            if (deficit <= 0) continue;
            // Advance on attempts, including empty observations and infrastructure failure.
            lastAttemptedGroup = group;
            int limit = Math.min(Math.min(deficit, assignmentBatchLimit), budget);
            // Charge requested raw rows, even when reads or qualification yield no candidates.
            budget -= limit;
            long started = DispatchStageEvent.start();
            // Lane movement advances the head, including candidates Matching may reject.
            var observed = scores.observeDueHotScoreCandidates(group, hotFloorMillis, limit);
            DispatchStageEvent.batch(started, "REFILL_OBSERVATION", limit, observed.size(), false);
            int added = 0;
            if (!observed.isEmpty()) {
                long acquiredAt = DispatchStageEvent.start();
                Map<String, Long> candidates = Map.of();
                boolean failed = true;
                try {
                    candidates = transitioned(observed, scores.candidateizeObservedHotScores(group, observed));
                    failed = false;
                } finally {
                    DispatchStageEvent.batch(acquiredAt, "CANDIDATEIZE", observed.size(), candidates.size(), failed);
                }
                if (!candidates.isEmpty()) {
                    var outcome = index.refill(group, targets.get(group), candidates);
                    added = outcome.admittedWorkerIds().size();
                    if (maxAgeMillis > CandidateRecycleHints.DELAY_MILLIS)
                        hints.offer(group, candidates, outcome.fullDeferredWorkerIds());
                }
            }
            admitted += added;
        }
        return admitted;
    }

    private void discardRecycled(String group, Map<String, Long> retired) {
        // Redis has already committed. Losing this hint only leaves stale stock for exact take or TTL.
        long started = DispatchStageEvent.start();
        try {
            int removed = index.discardRecycledCandidates(group, retired);
            DispatchStageEvent.batch(started, "RECYCLED_STOCK_REMOVED", retired.size(), removed, false);
        } catch (RuntimeException failure) {
            DispatchStageEvent.batch(started, "RECYCLED_STOCK_REMOVED", retired.size(), 0, true);
            System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,
                    "Recycled stock cleanup failed for {0} candidates ({1})", retired.size(), failure.getClass().getName());
        }
    }

    private static boolean changed(long fence, WorkerScoreCore.WorkerScoreTransitionResult result) {
        return result != null && result.status() == WorkerScoreCore.WorkerScoreTransitionStatus.TRANSITIONED
                && result.score() != null && result.score() != fence;
    }

    private static Map<String, Long> transitioned(Map<String, Long> expected,
            Map<String, WorkerScoreCore.WorkerScoreTransitionResult> results) {
        var candidates = new LinkedHashMap<String, Long>();
        expected.forEach((id, score) -> {
            var result = results.get(id);
            if (changed(score, result)) {
                candidates.put(id, result.score());
            }
        });
        return Collections.unmodifiableMap(candidates);
    }

}
