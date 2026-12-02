package com.xa.mass.server.api.v1.contract.runtimeview;

import com.xa.mass.workermatching.pool.WorkerCandidatePool;
import java.util.Map;

public record WorkerPoolBucketSummaryView(
        String bucketKey,
        Map<String, String> dimensions,
        int totalEntries,
        int readyEntries,
        int deferredEntries,
        int expiredPendingEntries
) {
    public WorkerPoolBucketSummaryView {
        dimensions = dimensions == null ? Map.of() : Map.copyOf(dimensions);
    }

    public static WorkerPoolBucketSummaryView from(
            WorkerCandidatePool.BucketSummary summary,
            Map<String, String> dimensions
    ) {
        return new WorkerPoolBucketSummaryView(
                summary.bucketKey(),
                dimensions,
                summary.totalEntries(),
                summary.readyEntries(),
                summary.deferredEntries(),
                summary.expiredPendingEntries()
        );
    }
}
