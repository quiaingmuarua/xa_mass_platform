package com.xa.mass.server.api.v1.contract.runtimeview;

import com.xa.mass.workermatching.pool.CandidateBudget;

public record CandidateBudgetView(
        int resident,
        int peakResident,
        int processCapacity,
        int perEligibilityCapacity,
        int activeEligibilities,
        int maxEligibilities,
        long admitted,
        long consumed,
        long expiredUnused,
        long capacityLimited,
        long replacedDeferred
) {
    public static CandidateBudgetView from(CandidateBudget.Snapshot snapshot) {
        return new CandidateBudgetView(
                snapshot.resident(),
                snapshot.peakResident(),
                snapshot.processCapacity(),
                snapshot.perEligibilityCapacity(),
                snapshot.activeEligibilities(),
                snapshot.maxEligibilities(),
                snapshot.admitted(),
                snapshot.consumed(),
                snapshot.expiredUnused(),
                snapshot.capacityLimited(),
                snapshot.replacedDeferred()
        );
    }
}
