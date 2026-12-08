package com.xa.mass.workermatching;

import com.xa.mass.kernel.assignment.RefillTarget;
import com.xa.mass.kernel.assignment.WorkerMatching;
import com.xa.mass.kernel.assignment.WorkerQuery;
import com.xa.mass.workermatching.buckets.TupleBuckets;
import com.xa.mass.workermatching.pool.CandidateBudget;
import com.xa.mass.workermatching.pool.PoolQualificationMetrics;
import com.xa.mass.workermatching.pool.WorkerCandidatePool;
import java.util.List;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/** Query and Pool supply admission alongside bounded Pacer operations. */
public interface WorkerMatchingCatalog extends WorkerMatching {
    enum PoolKind {
        BUILTIN,
        FIXED_WINDOW,
        QUALIFIED_COUNTRY,
        PARTITIONED_LEASE,
        TARGET_POOL,
        QUALITY
    }

    record TargetPoolMeta(
            List<TupleBuckets.Dimension> dimensions,
            @Nullable String cooldownUntilProperty,
            @Nullable QualityThreshold quality
    ) {
        public TargetPoolMeta(
                List<TupleBuckets.Dimension> dimensions,
                @Nullable String cooldownUntilProperty
        ) {
            this(dimensions, cooldownUntilProperty, null);
        }

        public TargetPoolMeta {
            dimensions = List.copyOf(dimensions);
        }
    }

    record PoolDefinition(String poolName, PoolKind kind, List<String> queryFunctions) {
        public PoolDefinition {
            queryFunctions = List.copyOf(queryFunctions);
        }
    }

    record GroupPoolSummary(
            String workerGroupId,
            String poolName,
            PoolKind kind,
            List<String> queryFunctions,
            WorkerCandidatePool.StockSummary stock,
            @Nullable TargetPoolMeta targetPool,
            PoolQualificationMetrics.Snapshot qualification,
            @Nullable QualityThreshold quality
    ) {
        public GroupPoolSummary(
                String workerGroupId,
                String poolName,
                PoolKind kind,
                List<String> queryFunctions,
                WorkerCandidatePool.StockSummary stock
        ) {
            this(workerGroupId, poolName, kind, queryFunctions, stock, null, PoolQualificationMetrics.Snapshot.EMPTY, null);
        }

        public GroupPoolSummary(
                String workerGroupId,
                String poolName,
                PoolKind kind,
                List<String> queryFunctions,
                WorkerCandidatePool.StockSummary stock,
                @Nullable TargetPoolMeta targetPool,
                PoolQualificationMetrics.Snapshot qualification
        ) {
            this(workerGroupId, poolName, kind, queryFunctions, stock, targetPool, qualification, null);
        }

        public GroupPoolSummary {
            queryFunctions = List.copyOf(queryFunctions);
            qualification = qualification == null ? PoolQualificationMetrics.Snapshot.EMPTY : qualification;
        }
    }

    record PoolInventorySnapshot(
            long observedAtMillis,
            long candidateTtlMillis,
            CandidateBudget.Snapshot budget,
            List<PoolDefinition> definitions,
            List<GroupPoolSummary> entries
    ) {
        public PoolInventorySnapshot {
            definitions = List.copyOf(definitions);
            entries = List.copyOf(entries);
        }
    }

    record GroupPoolObservation(
            String workerGroupId,
            String poolName,
            PoolKind kind,
            List<String> queryFunctions,
            WorkerCandidatePool.Observation observation,
            @Nullable TargetPoolMeta targetPool,
            PoolQualificationMetrics.Snapshot qualification,
            @Nullable QualityThreshold quality
    ) {
        public GroupPoolObservation(
                String workerGroupId,
                String poolName,
                PoolKind kind,
                List<String> queryFunctions,
                WorkerCandidatePool.Observation observation
        ) {
            this(workerGroupId, poolName, kind, queryFunctions, observation, null, PoolQualificationMetrics.Snapshot.EMPTY, null);
        }

        public GroupPoolObservation(
                String workerGroupId,
                String poolName,
                PoolKind kind,
                List<String> queryFunctions,
                WorkerCandidatePool.Observation observation,
                @Nullable TargetPoolMeta targetPool,
                PoolQualificationMetrics.Snapshot qualification
        ) {
            this(workerGroupId, poolName, kind, queryFunctions, observation, targetPool, qualification, null);
        }

        public GroupPoolObservation {
            queryFunctions = List.copyOf(queryFunctions);
            qualification = qualification == null ? PoolQualificationMetrics.Snapshot.EMPTY : qualification;
        }
    }

    /** Pool and function enablement from the current catalog snapshot, independent of Facts and stock. */
    Capabilities capabilities(String workerGroupId);

    /** WorkerGroups enabling the named Pool in the current catalog snapshot, sorted canonically. */
    default Set<String> groupsForPool(String poolName) {
        return Set.of();
    }

    /** TargetPool metadata from the current catalog snapshot, or {@code null} for other or absent Pools. */
    default @Nullable TargetPoolMeta targetPoolMeta(String poolName) {
        return null;
    }

    record FunctionCapability(String name, @org.jspecify.annotations.Nullable String poolName) {}

    record Capabilities(Set<String> pools, List<FunctionCapability> functions) {
        public Capabilities {
            pools = java.util.Collections.unmodifiableSet(new java.util.TreeSet<>(pools));
            functions = functions.stream().sorted(java.util.Comparator.comparing(FunctionCapability::name)).toList();
        }
    }

    /** Idempotent Server admission, without Redis reads or stock changes. */
    WorkerQuery normalizeQuery(String workerGroupId, WorkerQuery query);

    /** Normalizes explicit immutable supply, including an empty list, without defaults, Redis or stock access. */
    List<RefillTarget> normalizeRefill(String workerGroupId, List<RefillTarget> declarations);

    /** Pure read-only in-memory snapshot of process CandidateBudget and per-(Group, Pool) resident counts. */
    default PoolInventorySnapshot observePoolInventory() {
        return new PoolInventorySnapshot(
                System.currentTimeMillis(),
                WorkerCandidatePool.CANDIDATE_TTL_MILLIS,
                new CandidateBudget().snapshot(),
                List.of(),
                List.of()
        );
    }

    /** Pure read-only bounded sample of one configured (Group, Pool) without Redis reads or stock mutation. */
    default GroupPoolObservation observePool(
            String workerGroupId,
            String poolName,
            @org.jspecify.annotations.Nullable String bucketKey,
            int maxBuckets,
            int maxSamples
    ) {
        throw new UnsupportedOperationException("Pool observation is not supported by this catalog");
    }

    /** Purges Matching runtime state (Facts, indexes, timestamps, leases and resident pools) for one Group. */
    default void purgeWorkerGroup(String workerGroupId) {}

    /** Purges Matching runtime state (Facts, indexes, timestamps and resident pools) for one offline Worker. */
    default void purgeWorker(String workerGroupId, String workerId) {}
}
