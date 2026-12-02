package com.xa.mass.server.runtimeview;

import com.xa.mass.server.api.v1.contract.runtimeview.CandidateBudgetView;
import com.xa.mass.server.api.v1.contract.runtimeview.PoolQualificationView;
import com.xa.mass.server.api.v1.contract.runtimeview.TargetPoolMetaView;
import com.xa.mass.server.api.v1.contract.runtimeview.WorkerPoolBucketSummaryView;
import com.xa.mass.server.api.v1.contract.runtimeview.WorkerPoolObserveRequest;
import com.xa.mass.server.api.v1.contract.runtimeview.WorkerPoolObserveResponse;
import com.xa.mass.server.api.v1.contract.runtimeview.WorkerPoolSampledWorkerView;
import com.xa.mass.server.api.v1.contract.runtimeview.WorkerPoolStockView;
import com.xa.mass.server.api.v1.contract.runtimeview.WorkerPoolSummaryEntry;
import com.xa.mass.server.api.v1.contract.runtimeview.WorkerPoolSummaryResponse;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.worker.observation.WorkerGroupBindings;
import com.xa.mass.workermatching.WorkerMatchingCatalog;
import com.xa.mass.workermatching.buckets.TupleBuckets;
import com.xa.mass.workermatching.pool.WorkerCandidatePool;
import java.time.Instant;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * Pure read-only, process-local WorkerPool observation service.
 * Performs zero Redis I/O, never mutates Pool stock or CandidateBudget, and never exposes opaque Scores.
 */
@Service
public final class WorkerPoolObservationService {
    public static final int DEFAULT_BUCKET_LIMIT = 20;
    public static final int DEFAULT_SAMPLE_LIMIT = 20;
    private static final String OBSERVE_OPERATION = "runtimeView.observeWorkerPool";

    private final WorkerMatchingCatalog matching;
    private final WorkerGroupBindings bindings;

    public WorkerPoolObservationService(WorkerMatchingCatalog matching, WorkerGroupBindings bindings) {
        this.matching = matching;
        this.bindings = bindings;
    }

    public WorkerPoolSummaryResponse summarize(TaskCaller caller) {
        caller.requirePermission("runtime.view");
        var snapshot = matching.observePoolInventory();
        var windowCache = new HashMap<String, Map<String, WorkerGroupBindings.WindowPool>>();
        var targetCache = new HashMap<String, Map<String, WorkerGroupBindings.TargetPoolView>>();
        var entries = snapshot.entries().stream().map(entry -> {
            var windowsByPool = windowCache.computeIfAbsent(entry.workerGroupId(), this::indexFixedWindows);
            var targetsByPool = targetCache.computeIfAbsent(entry.workerGroupId(), this::indexTargetPools);
            return new WorkerPoolSummaryEntry(
                    entry.workerGroupId(),
                    entry.poolName(),
                    formatKind(entry.kind()),
                    entry.queryFunctions(),
                    windowsByPool.get(entry.poolName()),
                    TargetPoolMetaView.from(entry.targetPool(), targetsByPool.get(entry.poolName())),
                    WorkerPoolStockView.from(entry.stock()),
                    PoolQualificationView.from(entry.qualification())
            );
        }).toList();
        return new WorkerPoolSummaryResponse(
                Instant.ofEpochMilli(snapshot.observedAtMillis()),
                true,
                snapshot.candidateTtlMillis(),
                CandidateBudgetView.from(snapshot.budget()),
                entries
        );
    }

    public WorkerPoolObserveResponse observe(
            TaskCaller caller,
            String workerGroupId,
            WorkerPoolObserveRequest request
    ) {
        caller.requirePermission("runtime.view");
        if (workerGroupId == null || workerGroupId.isBlank()) {
            throw new ServerException(
                    ServerErrorCode.MALFORMED_REQUEST,
                    OBSERVE_OPERATION,
                    "workerGroupId must be non-blank",
                    null
            );
        }
        if (request == null || request.poolName() == null || request.poolName().isBlank()) {
            throw new ServerException(
                    ServerErrorCode.MALFORMED_REQUEST,
                    OBSERVE_OPERATION,
                    "poolName must be non-blank",
                    null
            );
        }
        int bucketLimit = request.bucketLimit() == null ? DEFAULT_BUCKET_LIMIT : request.bucketLimit();
        int sampleLimit = request.sampleLimit() == null ? DEFAULT_SAMPLE_LIMIT : request.sampleLimit();
        if (bucketLimit < 1 || bucketLimit > WorkerCandidatePool.MAX_OBSERVE_BUCKETS) {
            throw new ServerException(
                    ServerErrorCode.MALFORMED_REQUEST,
                    OBSERVE_OPERATION,
                    "bucketLimit must be between 1 and " + WorkerCandidatePool.MAX_OBSERVE_BUCKETS,
                    null
            );
        }
        if (sampleLimit < 1 || sampleLimit > WorkerCandidatePool.MAX_OBSERVE_SAMPLES) {
            throw new ServerException(
                    ServerErrorCode.MALFORMED_REQUEST,
                    OBSERVE_OPERATION,
                    "sampleLimit must be between 1 and " + WorkerCandidatePool.MAX_OBSERVE_SAMPLES,
                    null
            );
        }
        String bucketKey = request.bucketKey() == null || request.bucketKey().isBlank()
                ? null
                : request.bucketKey().trim();
        final WorkerMatchingCatalog.GroupPoolObservation result;
        try {
            result = matching.observePool(workerGroupId, request.poolName().trim(), bucketKey, bucketLimit, sampleLimit);
        } catch (IllegalArgumentException invalid) {
            throw new ServerException(
                    ServerErrorCode.MALFORMED_REQUEST,
                    OBSERVE_OPERATION,
                    invalid.getMessage(),
                    invalid
            );
        }
        var obs = result.observation();
        var fixedWindow = indexFixedWindows(result.workerGroupId()).get(result.poolName());
        var targetBinding = indexTargetPools(result.workerGroupId()).get(result.poolName());
        var targetMeta = TargetPoolMetaView.from(result.targetPool(), targetBinding);
        TupleBuckets decoder = result.targetPool() != null && !result.targetPool().dimensions().isEmpty()
                ? new TupleBuckets(result.targetPool().dimensions())
                : null;
        return new WorkerPoolObserveResponse(
                result.workerGroupId(),
                result.poolName(),
                formatKind(result.kind()),
                result.queryFunctions(),
                fixedWindow,
                targetMeta,
                Instant.ofEpochMilli(obs.observedAtMillis()),
                true,
                obs.candidateTtlMillis(),
                WorkerPoolStockView.from(obs.summary()),
                PoolQualificationView.from(result.qualification()),
                obs.buckets().stream()
                        .map(b -> WorkerPoolBucketSummaryView.from(
                                b, decoder == null ? Map.of() : decoder.formatDisplay(b.bucketKey())))
                        .toList(),
                obs.bucketsTruncated(),
                obs.samples().stream().map(WorkerPoolSampledWorkerView::from).toList(),
                obs.samplesTruncated()
        );
    }

    private Map<String, WorkerGroupBindings.WindowPool> indexFixedWindows(String workerGroupId) {
        var result = new HashMap<String, WorkerGroupBindings.WindowPool>();
        for (var window : bindings.group(workerGroupId).fixedWindowPools()) {
            result.put(window.poolName(), window);
        }
        return result;
    }

    private Map<String, WorkerGroupBindings.TargetPoolView> indexTargetPools(String workerGroupId) {
        var result = new HashMap<String, WorkerGroupBindings.TargetPoolView>();
        for (var target : bindings.group(workerGroupId).targetPools()) {
            result.put(target.poolName(), target);
        }
        return result;
    }

    private static String formatKind(WorkerMatchingCatalog.PoolKind kind) {
        return kind.name().toLowerCase(Locale.ROOT);
    }
}
