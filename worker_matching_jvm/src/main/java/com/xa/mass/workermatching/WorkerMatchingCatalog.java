package com.xa.mass.workermatching;

import com.xa.mass.kernel.assignment.RefillTarget;
import com.xa.mass.kernel.assignment.WorkerMatching;
import com.xa.mass.kernel.assignment.WorkerQuery;
import com.xa.mass.workermatching.pool.CandidateBudget;
import com.xa.mass.workermatching.pool.WorkerCandidatePool;
import java.util.List;
import java.util.Set;

/** Query and Pool supply admission alongside bounded Pacer operations. */
public interface WorkerMatchingCatalog extends WorkerMatching {
    enum PoolKind {
        BUILTIN,
        FIXED_WINDOW,
        QUALIFIED_COUNTRY,
        PARTITIONED_LEASE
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
            WorkerCandidatePool.StockSummary stock
    ) {
        public GroupPoolSummary {
            queryFunctions = List.copyOf(queryFunctions);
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
            WorkerCandidatePool.Observation observation
    ) {
        public GroupPoolObservation {
            queryFunctions = List.copyOf(queryFunctions);
        }
    }

    /** Startup enablement only; does not read Facts, inspect stock or promise executable Workers. */
    Capabilities capabilities(String workerGroupId);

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
