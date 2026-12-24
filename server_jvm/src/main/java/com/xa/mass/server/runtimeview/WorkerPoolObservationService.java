package com.xa.mass.server.runtimeview;

import com.xa.mass.server.api.v1.contract.runtimeview.CandidateBudgetView;
import com.xa.mass.server.api.v1.contract.runtimeview.PoolQualificationView;
import com.xa.mass.server.api.v1.contract.runtimeview.QualityThresholdView;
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
import com.xa.mass.server.pool.PoolInstanceDirectory;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.worker.observation.WorkerGroupBindings;
import com.xa.mass.workermatching.WorkerMatchingCatalog;
import com.xa.mass.workermatching.buckets.TupleBuckets;
import com.xa.mass.workermatching.pool.WorkerCandidatePool;
import java.time.Instant;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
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

    @Autowired(required = false)
    private com.xa.mass.server.pool.PoolRefillDirectory refill;
    private final WorkerMatchingCatalog matching;
    private final WorkerGroupBindings bindings;
    private final @Nullable ObjectProvider<PoolInstanceDirectory> poolDirectoryProvider;

    @Autowired
    public WorkerPoolObservationService(
            WorkerMatchingCatalog matching,
            WorkerGroupBindings bindings,
            @Nullable ObjectProvider<PoolInstanceDirectory> poolDirectoryProvider
    ) {
        this.matching = matching;
        this.bindings = bindings;
        this.poolDirectoryProvider = poolDirectoryProvider;
    }

    public WorkerPoolObservationService(WorkerMatchingCatalog matching, WorkerGroupBindings bindings) {
        this(matching, bindings, null);
    }

    public WorkerPoolSummaryResponse summarize(TaskCaller caller) {
        caller.requirePermission("runtime.view");
        var snapshot = matching.observePoolInventory();
        var windowCache = new HashMap<String, Map<String, WorkerGroupBindings.WindowPool>>();
        var targetCache = new HashMap<String, Map<String, WorkerGroupBindings.TargetPoolView>>();
        var entries = snapshot.entries().stream().map(entry -> {
            var windowsByPool = windowCache.computeIfAbsent(entry.workerGroupId(), this::indexFixedWindows);
            var targetsByPool = targetCache.computeIfAbsent(entry.workerGroupId(), this::indexTargetPools);
            var windowView = windowsByPool.get(entry.poolName());
            if (windowView == null) {
                windowView = dynamicWindowView(entry.workerGroupId(), entry.poolName());
            }
            var targetView = targetsByPool.get(entry.poolName());
            if (targetView == null) {
                targetView = dynamicTargetView(entry.workerGroupId(), entry.poolName());
            }
            return new WorkerPoolSummaryEntry(
                    entry.workerGroupId(),
                    entry.poolName(),
                    formatKind(entry.kind()),
                    entry.queryFunctions(),
                    windowView,
                    TargetPoolMetaView.from(entry.targetPool(), targetView),
                    QualityThresholdView.from(entry.quality()),
                    WorkerPoolStockView.from(entry.stock()),
                    PoolQualificationView.from(entry.qualification()),
                    refill == null ? null : refill.source(caller, entry.workerGroupId(), entry.poolName())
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
        boolean platform = caller.hasPermission("platform.use");
        if (!platform && bucketKey != null)
            throw new ServerException(ServerErrorCode.TASK_ACCESS_DENIED, OBSERVE_OPERATION, null, null);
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
        if (fixedWindow == null) {
            fixedWindow = dynamicWindowView(result.workerGroupId(), result.poolName());
        }
        var targetBinding = indexTargetPools(result.workerGroupId()).get(result.poolName());
        if (targetBinding == null) {
            targetBinding = dynamicTargetView(result.workerGroupId(), result.poolName());
        }
        var targetMeta = TargetPoolMetaView.from(result.targetPool(), targetBinding);
        // Bucket keys encode arbitrary Worker properties. Restrict them to the current sample's ordinals.
        var labels = new java.util.LinkedHashMap<String, String>();
        java.util.function.Function<String, String> label = key ->
                labels.computeIfAbsent(key, ignored -> "#" + (labels.size() + 1));
        TupleBuckets decoder = platform && result.targetPool() != null && !result.targetPool().dimensions().isEmpty()
                ? new TupleBuckets(result.targetPool().dimensions())
                : null;
        return new WorkerPoolObserveResponse(
                result.workerGroupId(),
                result.poolName(),
                formatKind(result.kind()),
                result.queryFunctions(),
                fixedWindow,
                targetMeta,
                QualityThresholdView.from(result.quality()),
                Instant.ofEpochMilli(obs.observedAtMillis()),
                true,
                obs.candidateTtlMillis(),
                WorkerPoolStockView.from(obs.summary()),
                PoolQualificationView.from(result.qualification()),
                obs.buckets().stream()
                        .map(b -> !platform ? new WorkerPoolBucketSummaryView(label.apply(b.bucketKey()), Map.of(),
                                b.totalEntries(), b.readyEntries(), b.deferredEntries(), b.expiredPendingEntries())
                                : WorkerPoolBucketSummaryView.from(
                                b, decoder == null ? Map.of() : decoder.formatDisplay(b.bucketKey())))
                        .toList(),
                obs.bucketsTruncated(),
                obs.samples().stream().map(WorkerPoolSampledWorkerView::from)
                        .map(w -> platform ? w : new WorkerPoolSampledWorkerView(w.workerId(), label.apply(w.bucketKey()),
                                w.admittedAt(), w.ttlRemainingMillis(), w.ready(), w.availableAt(), w.expiredPending())).toList(),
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

    private WorkerGroupBindings.@Nullable WindowPool dynamicWindowView(String workerGroupId, String poolName) {
        PoolInstanceDirectory dir = poolDirectoryProvider == null ? null : poolDirectoryProvider.getIfAvailable();
        return dir == null ? null : dir.windowView(workerGroupId, poolName);
    }

    private WorkerGroupBindings.@Nullable TargetPoolView dynamicTargetView(String workerGroupId, String poolName) {
        PoolInstanceDirectory dir = poolDirectoryProvider == null ? null : poolDirectoryProvider.getIfAvailable();
        return dir == null ? null : dir.targetView(workerGroupId, poolName);
    }

    private static String formatKind(WorkerMatchingCatalog.PoolKind kind) {
        return kind.name().toLowerCase(Locale.ROOT);
    }
}
