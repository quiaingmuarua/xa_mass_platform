package com.xa.mass.server.api.v1.contract.runtimeview;

import com.xa.mass.workermatching.pool.WorkerCandidatePool;

public record WorkerPoolBucketSummaryView(
        String bucketKey,
        int totalEntries,
        int readyEntries,
        int deferredEntries,
        int expiredPendingEntries
) {
    public static WorkerPoolBucketSummaryView from(WorkerCandidatePool.BucketSummary summary) {
        return new WorkerPoolBucketSummaryView(
                summary.bucketKey(),
                summary.totalEntries(),
                summary.readyEntries(),
                summary.deferredEntries(),
                summary.expiredPendingEntries()
        );
    }
}
