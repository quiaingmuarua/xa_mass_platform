package com.xa.mass.workermatching;

import com.xa.mass.workermatching.WorkerMatchingCatalog.TargetPoolMeta;
import com.xa.mass.workermatching.pool.PoolQualificationMetrics;
import com.xa.mass.workermatching.pool.WorkerCandidatePool;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * Startup-immutable registration unit for one Worker Matching Pool strategy.
 * MatchingComposition owns candidate pool creation, shared CandidateBudget,
 * name-uniqueness validation, rotation ordering, and lifecycle purge.
 */
public interface PoolRegistration {
    /** Default refill rotation slot for selective Pools (ahead of fallback {@code any}). */
    int ORDER_SELECTIVE = 40;
    /** Refill rotation slot for unselective fallback Pools such as {@code any}. */
    int ORDER_FALLBACK = 60;

    String poolName();

    WorkerMatchingCatalog.PoolKind kind();

    /** QueryFunction names that require this Pool to be enabled in a MatchingGroup. */
    Set<String> poolFunctionNames();

    /**
     * Optional non-pool direct QueryFunctions registered alongside this strategy,
     * mapped to the exact property index names each function requires in FactsIndexStore.
     */
    default Map<String, Set<String>> companionFunctionPropertyIndexes() {
        return Map.of();
    }

    /** Deterministic rotation priority; ties break canonically by {@link #poolName()}. */
    default int refillOrder() {
        return ORDER_SELECTIVE;
    }

    /** Whether this Pool participates in per-Group {@link PlatformLeaseState} storage and purge. */
    default boolean usesPlatformLease() {
        return false;
    }

    /** Optional startup validation against all configured MatchingGroups. */
    default void validateGroups(Map<String, MatchingGroup> groups) {}

    /**
     * Assembles the refill policy and Pool-consuming QueryFunctions using the
     * composition-owned {@link WorkerCandidatePool}. Invoked only when at least
     * one MatchingGroup enables {@link #poolName()}.
     */
    AssembledPool assemble(WorkerCandidatePool pool, PoolAssemblyContext context);

    /**
     * Assembles enabled companion direct QueryFunctions declared in
     * {@link #companionFunctionPropertyIndexes()}, even when this Pool itself is disabled.
     */
    default Map<String, QueryFunction> assembleCompanionFunctions(
            PoolAssemblyContext context, Set<String> enabledFunctions) {
        return Map.of();
    }

    record AssembledPool(
            PoolRefillPolicy policy,
            Map<String, QueryFunction> poolFunctions,
            @Nullable TargetPoolMeta targetPoolMeta,
            @Nullable PoolQualificationMetrics qualificationMetrics,
            @Nullable Supplier<Object> leaseMetrics,
            @Nullable QualityThreshold qualityThreshold
    ) {
        public AssembledPool {
            Objects.requireNonNull(policy, "policy");
            poolFunctions = Map.copyOf(Objects.requireNonNull(poolFunctions, "poolFunctions"));
        }

        public AssembledPool(PoolRefillPolicy policy, Map<String, QueryFunction> poolFunctions) {
            this(policy, poolFunctions, null, null, null, null);
        }

        public AssembledPool(
                PoolRefillPolicy policy,
                Map<String, QueryFunction> poolFunctions,
                @Nullable TargetPoolMeta targetPoolMeta,
                @Nullable PoolQualificationMetrics qualificationMetrics,
                @Nullable Supplier<Object> leaseMetrics
        ) {
            this(policy, poolFunctions, targetPoolMeta, qualificationMetrics, leaseMetrics, null);
        }
    }
}
