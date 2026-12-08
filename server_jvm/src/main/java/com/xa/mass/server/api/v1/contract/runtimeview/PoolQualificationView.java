package com.xa.mass.server.api.v1.contract.runtimeview;

import com.xa.mass.workermatching.pool.PoolQualificationMetrics;

public record PoolQualificationView(
        long evaluated,
        long admittedReady,
        long admittedDeferred,
        long skippedMissingDimension,
        long skippedWindowLimit,
        long skippedQualityThreshold,
        long skippedLongCooldown,
        long skippedMalformed,
        long capacityRefused
) {
    public static PoolQualificationView from(PoolQualificationMetrics.Snapshot snapshot) {
        return new PoolQualificationView(
                snapshot.evaluated(),
                snapshot.admittedReady(),
                snapshot.admittedDeferred(),
                snapshot.skippedMissingDimension(),
                snapshot.skippedWindowLimit(),
                snapshot.skippedQualityThreshold(),
                snapshot.skippedLongCooldown(),
                snapshot.skippedMalformed(),
                snapshot.capacityRefused()
        );
    }
}
