package com.xa.mass.kernel.worker;

import com.xa.mass.kernel.score.WorkerScoreCore;
import com.xa.mass.kernel.score.WorkerScoreCore.WorkerScoreTransitionResult;
import com.xa.mass.kernel.score.WorkerScoreCore.WorkerScoreTransitionStatus;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Fixed Worker execution result mechanism used by production Kernel Pacers. */
public final class DefaultWorkerExecutionResultEvents
        implements WorkerExecutionResultEvents {

    private final WorkerScoreCore workerScores;

    public DefaultWorkerExecutionResultEvents(WorkerScoreCore workerScores) {
        this.workerScores = Objects.requireNonNull(
                workerScores,
                "workerScores"
        );
    }

    @Override
    public Set<String> onTaskSucceeded(
            String workerGroupId,
            Map<String, WorkerLeaseReference> leasesByWorkerId,
            long observedAtMillis
    ) {
        Map<String, Long> scores = encodedScores(
                workerGroupId,
                leasesByWorkerId,
                observedAtMillis
        );
        if (scores.isEmpty()) {
            return Set.of();
        }
        return transitionedWorkers(workerScores.releaseObservedHotScoreHolds(
                workerGroupId,
                scores,
                observedAtMillis
        ));
    }

    @Override
    public Set<String> onTaskFailed(
            String workerGroupId,
            Map<String, WorkerLeaseReference> leasesByWorkerId,
            long observedAtMillis
    ) {
        Map<String, Long> scores = encodedScores(
                workerGroupId,
                leasesByWorkerId,
                observedAtMillis
        );
        if (scores.isEmpty()) {
            return Set.of();
        }
        return transitionedWorkers(workerScores.releaseScoreHolds(
                workerGroupId,
                scores,
                observedAtMillis
        ));
    }

    private static Set<String> transitionedWorkers(
            Map<String, WorkerScoreTransitionResult> results
    ) {
        if (results == null || results.isEmpty()) {
            return Set.of();
        }
        var transitioned = new LinkedHashSet<String>();
        results.forEach((workerId, result) -> {
            if (result != null
                    && result.status() == WorkerScoreTransitionStatus.TRANSITIONED) {
                transitioned.add(workerId);
            }
        });
        return Collections.unmodifiableSet(transitioned);
    }

    private static Map<String, Long> encodedScores(
            String workerGroupId,
            Map<String, WorkerLeaseReference> leasesByWorkerId,
            long observedAtMillis
    ) {
        requireNonBlank(workerGroupId, "workerGroupId");
        if (observedAtMillis <= 0) {
            throw new IllegalArgumentException(
                    "observedAtMillis must be positive"
            );
        }
        Objects.requireNonNull(leasesByWorkerId, "leasesByWorkerId");
        LinkedHashMap<String, Long> scores = new LinkedHashMap<>();
        leasesByWorkerId.forEach((workerId, reference) -> {
            requireNonBlank(workerId, "workerId");
            scores.put(
                    workerId,
                    Objects.requireNonNull(reference, "lease reference")
                            .encodedScore()
            );
        });
        return scores;
    }

    private static void requireNonBlank(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must be non-blank");
        }
    }
}
