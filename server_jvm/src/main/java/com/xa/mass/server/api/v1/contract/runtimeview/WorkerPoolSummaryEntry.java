package com.xa.mass.server.api.v1.contract.runtimeview;

import com.xa.mass.server.worker.observation.WorkerGroupBindings;
import java.util.List;
import org.jspecify.annotations.Nullable;

public record WorkerPoolSummaryEntry(
        String workerGroupId,
        String poolName,
        String poolKind,
        List<String> queryFunctions,
        WorkerGroupBindings.@Nullable WindowPool fixedWindow,
        @Nullable TargetPoolMetaView targetPool,
        @Nullable QualityThresholdView quality,
        WorkerPoolStockView stock,
        PoolQualificationView qualification,
        @Nullable String refillSource
) {
    public WorkerPoolSummaryEntry(
            String workerGroupId,
            String poolName,
            String poolKind,
            List<String> queryFunctions,
            WorkerGroupBindings.@Nullable WindowPool fixedWindow,
            @Nullable TargetPoolMetaView targetPool,
            WorkerPoolStockView stock,
            PoolQualificationView qualification
    ) {
        this(workerGroupId, poolName, poolKind, queryFunctions, fixedWindow, targetPool, null, stock, qualification, null);
    }

    public WorkerPoolSummaryEntry {
        queryFunctions = List.copyOf(queryFunctions);
    }
}
