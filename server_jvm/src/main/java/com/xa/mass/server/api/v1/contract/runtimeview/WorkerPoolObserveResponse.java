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
        @Nullable QualityThresholdView quality,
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
    public WorkerPoolObserveResponse(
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
        this(workerGroupId, poolName, poolKind, queryFunctions, fixedWindow, targetPool, null,
                observedAt, processLocal, candidateTtlMillis, summary, qualification,
                buckets, bucketsTruncated, samples, samplesTruncated);
    }

    public WorkerPoolObserveResponse {
        queryFunctions = List.copyOf(queryFunctions);
        buckets = List.copyOf(buckets);
        samples = List.copyOf(samples);
    }
}
