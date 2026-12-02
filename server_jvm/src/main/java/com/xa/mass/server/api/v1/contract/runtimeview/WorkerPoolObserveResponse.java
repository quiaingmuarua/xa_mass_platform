package com.xa.mass.server.api.v1.contract.runtimeview;

import com.xa.mass.server.worker.observation.WorkerGroupBindings;
import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

public record WorkerPoolObserveResponse(
        String workerGroupId,
        String poolName,
        String poolKind,
        List<String> queryFunctions,
        WorkerGroupBindings.@Nullable WindowPool fixedWindow,
        @Nullable TargetPoolMetaView targetPool,
        Instant observedAt,
        boolean processLocal,
        long candidateTtlMillis,
        WorkerPoolStockView summary,
        PoolQualificationView qualification,
        List<WorkerPoolBucketSummaryView> buckets,
        boolean bucketsTruncated,
        List<WorkerPoolSampledWorkerView> samples,
        boolean samplesTruncated
) {
    public WorkerPoolObserveResponse {
        queryFunctions = List.copyOf(queryFunctions);
        buckets = List.copyOf(buckets);
        samples = List.copyOf(samples);
    }
}
