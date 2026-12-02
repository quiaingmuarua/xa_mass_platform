package com.xa.mass.server.api.v1.contract.runtimeview;

import com.xa.mass.workermatching.pool.WorkerCandidatePool;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

public record WorkerPoolSampledWorkerView(
        String workerId,
        String bucketKey,
        Instant admittedAt,
        long ttlRemainingMillis,
        boolean ready,
        @Nullable Instant availableAt,
        boolean expiredPending
) {
    public static WorkerPoolSampledWorkerView from(WorkerCandidatePool.SampledWorker sampled) {
        return new WorkerPoolSampledWorkerView(
                sampled.workerId(),
                sampled.bucketKey(),
                Instant.ofEpochMilli(sampled.admittedAtMillis()),
                sampled.ttlRemainingMillis(),
                sampled.ready(),
                sampled.availableAtMillis() == null ? null : Instant.ofEpochMilli(sampled.availableAtMillis()),
                sampled.expiredPending()
        );
    }
}
