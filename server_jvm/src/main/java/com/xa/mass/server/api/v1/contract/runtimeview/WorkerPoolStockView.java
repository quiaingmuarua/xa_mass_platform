package com.xa.mass.server.api.v1.contract.runtimeview;

import com.xa.mass.workermatching.pool.WorkerCandidatePool;

public record WorkerPoolStockView(
        int bucketCount,
        int totalEntries,
        int readyEntries,
        int deferredEntries,
        int expiredPendingEntries,
        int remainingCapacity
) {
    public static WorkerPoolStockView from(WorkerCandidatePool.StockSummary summary) {
        return new WorkerPoolStockView(
                summary.bucketCount(),
                summary.totalEntries(),
                summary.readyEntries(),
                summary.deferredEntries(),
                summary.expiredPendingEntries(),
                summary.remainingCapacity()
        );
    }
}
