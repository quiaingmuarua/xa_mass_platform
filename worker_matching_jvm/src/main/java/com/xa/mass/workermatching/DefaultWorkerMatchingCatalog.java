package com.xa.mass.workermatching;

import com.xa.mass.kernel.assignment.RefillTarget;
import com.xa.mass.kernel.assignment.WorkerQuery;
import com.xa.mass.workermatching.pool.CandidateBudget;
import com.xa.mass.workermatching.pool.PoolQualificationMetrics;
import com.xa.mass.workermatching.pool.WorkerCandidatePool;
import java.util.*;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.jspecify.annotations.Nullable;

/** Pure query admission/correlation with caller-driven Pool supply coordination. */
public final class DefaultWorkerMatchingCatalog implements WorkerMatchingCatalog {
    private static final int MAX_TAKE_REQUESTS = 1_000;
    private static final int MAX_REFILL_CANDIDATES = 1_000;

    private final CandidateBudget budget;
    private final LongSupplier clock;
    private final PoolRefillCoordinator refillCoordinator;
    private final Consumer<String> groupPurger;
    private final BiConsumer<String, String> workerPurger;
    private volatile CatalogSnapshot state;

    public DefaultWorkerMatchingCatalog(CandidateBudget budget, Map<String, WorkerCandidatePool> pools,
            LongSupplier clock, Map<String, PoolRefillPolicy> poolPolicies,
            Map<String, QueryFunction> queryFunctions, Map<String, MatchingGroup> groups,
            List<String> poolOrder, Set<String> globalFunctions, Map<String, String> poolByFunction) {
        this(budget, pools, clock, poolPolicies, queryFunctions, groups, poolOrder, globalFunctions, poolByFunction,
                Map.of(), Map.of(), Map.of(),
                group -> pools.values().forEach(pool -> pool.clearGroup(group)),
                (group, workerId) -> pools.values().forEach(pool -> pool.removeWorker(group, workerId)));
    }

    public DefaultWorkerMatchingCatalog(CandidateBudget budget, Map<String, WorkerCandidatePool> pools,
            LongSupplier clock, Map<String, PoolRefillPolicy> poolPolicies,
            Map<String, QueryFunction> queryFunctions, Map<String, MatchingGroup> groups,
            List<String> poolOrder, Set<String> globalFunctions, Map<String, String> poolByFunction,
            Consumer<String> groupPurger, BiConsumer<String, String> workerPurger) {
        this(budget, pools, clock, poolPolicies, queryFunctions, groups, poolOrder, globalFunctions, poolByFunction,
                Map.of(), Map.of(), Map.of(), groupPurger, workerPurger);
    }

    public DefaultWorkerMatchingCatalog(CandidateBudget budget, Map<String, WorkerCandidatePool> pools,
            LongSupplier clock, Map<String, PoolRefillPolicy> poolPolicies,
            Map<String, QueryFunction> queryFunctions, Map<String, MatchingGroup> groups,
            List<String> poolOrder, Set<String> globalFunctions, Map<String, String> poolByFunction,
            Map<String, PoolKind> poolKinds,
            Consumer<String> groupPurger, BiConsumer<String, String> workerPurger) {
        this(budget, pools, clock, poolPolicies, queryFunctions, groups, poolOrder, globalFunctions, poolByFunction,
                poolKinds, Map.of(), Map.of(), groupPurger, workerPurger);
    }

    public DefaultWorkerMatchingCatalog(CandidateBudget budget, Map<String, WorkerCandidatePool> pools,
            LongSupplier clock, Map<String, PoolRefillPolicy> poolPolicies,
            Map<String, QueryFunction> queryFunctions, Map<String, MatchingGroup> groups,
            List<String> poolOrder, Set<String> globalFunctions, Map<String, String> poolByFunction,
            Map<String, PoolKind> poolKinds,
            Map<String, TargetPoolMeta> targetPoolMeta,
            Map<String, PoolQualificationMetrics> qualificationMetrics,
            Consumer<String> groupPurger, BiConsumer<String, String> workerPurger) {
        this(budget, pools, clock, poolPolicies, queryFunctions, groups, poolOrder, globalFunctions, poolByFunction,
                poolKinds, targetPoolMeta, qualificationMetrics, Map.of(), groupPurger, workerPurger);
    }

    public DefaultWorkerMatchingCatalog(CandidateBudget budget, Map<String, WorkerCandidatePool> pools,
            LongSupplier clock, Map<String, PoolRefillPolicy> poolPolicies,
            Map<String, QueryFunction> queryFunctions, Map<String, MatchingGroup> groups,
            List<String> poolOrder, Set<String> globalFunctions, Map<String, String> poolByFunction,
            Map<String, PoolKind> poolKinds,
            Map<String, TargetPoolMeta> targetPoolMeta,
            Map<String, PoolQualificationMetrics> qualificationMetrics,
            Map<String, QualityThreshold> qualityThresholds,
            Consumer<String> groupPurger, BiConsumer<String, String> workerPurger) {
        this(budget, clock, CatalogSnapshot.build(pools, poolPolicies, queryFunctions, groups, poolOrder,
                globalFunctions, poolByFunction, poolKinds, targetPoolMeta, qualificationMetrics, qualityThresholds),
                groupPurger, workerPurger);
    }

    DefaultWorkerMatchingCatalog(CandidateBudget budget, LongSupplier clock, CatalogSnapshot initial,
            Consumer<String> groupPurger, BiConsumer<String, String> workerPurger) {
        this.budget = Objects.requireNonNull(budget, "budget");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.state = Objects.requireNonNull(initial, "initial");
        this.groupPurger = Objects.requireNonNull(groupPurger, "groupPurger");
        this.workerPurger = Objects.requireNonNull(workerPurger, "workerPurger");
        this.refillCoordinator = new PoolRefillCoordinator(this.budget, this.clock);
    }

    CatalogSnapshot snapshot() {
        return state;
    }

    void swapSnapshot(CatalogSnapshot next) {
        this.state = Objects.requireNonNull(next, "next");
    }

    @Override public Set<String> groupsForPool(String poolName) {
        if (poolName == null || poolName.isBlank()) {
            return Set.of();
        }
        return state.groupsByPool().getOrDefault(poolName, Set.of());
    }

    @Override public Capabilities capabilities(String group) {
        requireNonBlank(group, "workerGroupId");
        CatalogSnapshot snap = state;
        var enabled = snap.groups().getOrDefault(group, new MatchingGroup(Set.of(), Set.of()));
        var functions = new TreeSet<>(snap.globalFunctions());
        functions.addAll(enabled.functions());
        return new Capabilities(enabled.pools(), functions.stream()
                .map(name -> new FunctionCapability(name, snap.poolByFunction().get(name))).toList());
    }

    @Override public @Nullable TargetPoolMeta targetPoolMeta(String poolName) {
        if (poolName == null || poolName.isBlank()) {
            return null;
        }
        return state.targetPoolMeta().get(poolName);
    }

    private static QueryFunction requireFunction(CatalogSnapshot snap, String group, String name) {
        requireNonBlank(group, "workerGroupId");
        requireNonBlank(name, "executorName");
        var function = snap.queryFunctions().get(name);
        if (function == null || !snap.globalFunctions().contains(name)
                && !snap.groups().getOrDefault(group, new MatchingGroup(Set.of(), Set.of())).functions().contains(name)) {
            throw new IllegalArgumentException("unavailable Matching function");
        }
        return function;
    }

    @Override public WorkerQuery normalizeQuery(String group, WorkerQuery query) {
        Objects.requireNonNull(query, "query");
        CatalogSnapshot snap = state;
        var function = requireFunction(snap, group, query.executorName());
        return new WorkerQuery(query.executorName(), function.normalizeInput(group, query.input()));
    }

    @Override public Map<String, WorkerCandidate> take(String group, Map<String, WorkerQuery> queriesByMessageId) {
        requireNonBlank(group, "workerGroupId");
        Objects.requireNonNull(queriesByMessageId, "queriesByMessageId");
        if (queriesByMessageId.size() > MAX_TAKE_REQUESTS) {
            throw new IllegalArgumentException("at most " + MAX_TAKE_REQUESTS + " Item queries");
        }
        CatalogSnapshot snap = state;
        var captured = new LinkedHashMap<String, WorkerQuery>();
        queriesByMessageId.forEach((id, query) -> {
            requireNonBlank(id, "messageId");
            captured.put(id, Objects.requireNonNull(query, "query"));
        });
        // Complete every function's pure admission before any executor can consume inventory.
        var grouped = new LinkedHashMap<String, Map<String, Object>>();
        captured.forEach((id, query) -> {
            var function = requireFunction(snap, group, query.executorName());
            var normalized = new WorkerQuery(query.executorName(), function.normalizeInput(group, query.input()));
            grouped.computeIfAbsent(normalized.executorName(), ignored -> new LinkedHashMap<>()).put(id, normalized.input());
        });
        var assigned = new HashMap<String, WorkerCandidate>();
        var workers = new HashSet<String>();
        grouped.forEach((name, inputs) -> {
            var result = Objects.requireNonNull(snap.queryFunctions().get(name).apply(group, Collections.unmodifiableMap(inputs)), "executor result");
            for (var row : result.entrySet()) {
                if (!inputs.containsKey(row.getKey()) || row.getValue() == null) {
                    throw new IllegalStateException("executor returned an unrequested or null candidate");
                }
            }
            inputs.keySet().forEach(id -> {
                var candidate = result.get(id);
                if (candidate != null && workers.add(candidate.workerId())) assigned.put(id, candidate);
            });
        });
        var result = new LinkedHashMap<String, WorkerCandidate>();
        captured.keySet().forEach(id -> { if (assigned.containsKey(id)) result.put(id, assigned.get(id)); });
        return Collections.unmodifiableMap(result);
    }

    @Override public Map<String, Integer> observeRefillDeficits(Map<String, List<RefillTarget>> supplied) {
        return refillCoordinator.observeRefillDeficits(state, supplied);
    }

    @Override public RefillOutcome refill(String group, List<RefillTarget> declarations, Map<String, Long> offered) {
        Objects.requireNonNull(offered, "offeredCandidates");
        if (offered.size() > MAX_REFILL_CANDIDATES) {
            throw new IllegalArgumentException("at most " + MAX_REFILL_CANDIDATES + " candidate Workers");
        }
        return refillCoordinator.refill(state, group, declarations, offered);
    }

    @Override public int discardRecycledCandidates(String group, Map<String, Long> recycledFences) {
        requireNonBlank(group, "workerGroupId");
        if (recycledFences.size() > 100) throw new IllegalArgumentException("at most 100 recycled candidates");
        var fences = Map.copyOf(recycledFences);
        fences.forEach((id, fence) -> {
            requireNonBlank(id, "Worker ID");
            if (fence == 0) throw new IllegalArgumentException("strict candidate required");
        });
        var snap = state;
        var binding = snap.groups().get(group);
        if (binding == null || fences.isEmpty()) return 0;
        int removed = 0;
        for (String name : binding.pools()) {
            var pool = snap.pools().get(name);
            if (pool != null) removed += pool.discardRecycled(group, fences);
        }
        return removed;
    }

    @Override public List<RefillTarget> normalizeRefill(String group, List<RefillTarget> declarations) {
        return refillCoordinator.normalizeRefill(state, group, declarations);
    }

    @Override public void purgeWorkerGroup(String workerGroupId) {
        requireNonBlank(workerGroupId, "workerGroupId");
        groupPurger.accept(workerGroupId);
    }

    @Override public void purgeWorker(String workerGroupId, String workerId) {
        requireNonBlank(workerGroupId, "workerGroupId");
        requireNonBlank(workerId, "workerId");
        workerPurger.accept(workerGroupId, workerId);
    }

    @Override public PoolInventorySnapshot observePoolInventory() {
        long now = clock.getAsLong();
        CatalogSnapshot snap = state;
        CandidateBudget.Snapshot budgetSnapshot = budget.snapshot();
        var orderedPoolNames = new LinkedHashSet<>(snap.poolOrder());
        new TreeSet<>(snap.pools().keySet()).forEach(orderedPoolNames::add);
        var definitions = new ArrayList<PoolDefinition>(orderedPoolNames.size());
        for (String poolName : orderedPoolNames) {
            if (!snap.pools().containsKey(poolName)) continue;
            definitions.add(new PoolDefinition(
                    poolName,
                    snap.poolKinds().getOrDefault(poolName, PoolKind.BUILTIN),
                    functionsForPool(snap, poolName, null)
            ));
        }
        var entries = new ArrayList<GroupPoolSummary>();
        for (String group : new TreeSet<>(snap.groups().keySet())) {
            MatchingGroup config = snap.groups().get(group);
            if (config == null || config.pools().isEmpty()) continue;
            var groupPools = new LinkedHashSet<String>();
            for (String poolName : orderedPoolNames) {
                if (config.pools().contains(poolName)) groupPools.add(poolName);
            }
            new TreeSet<>(config.pools()).forEach(groupPools::add);
            for (String poolName : groupPools) {
                WorkerCandidatePool pool = snap.pools().get(poolName);
                if (pool == null) continue;
                PoolQualificationMetrics qm = snap.qualificationMetrics().get(poolName);
                entries.add(new GroupPoolSummary(
                        group,
                        poolName,
                        snap.poolKinds().getOrDefault(poolName, PoolKind.BUILTIN),
                        functionsForPool(snap, poolName, config),
                        pool.summarize(group),
                        snap.targetPoolMeta().get(poolName),
                        qm == null ? PoolQualificationMetrics.Snapshot.EMPTY : qm.snapshot(group),
                        snap.qualityThresholds().get(poolName)
                ));
            }
        }
        return new PoolInventorySnapshot(
                now,
                WorkerCandidatePool.CANDIDATE_TTL_MILLIS,
                budgetSnapshot,
                definitions,
                entries
        );
    }

    @Override public GroupPoolObservation observePool(
            String workerGroupId,
            String poolName,
            @Nullable String bucketKey,
            int maxBuckets,
            int maxSamples
    ) {
        requireNonBlank(workerGroupId, "workerGroupId");
        requireNonBlank(poolName, "poolName");
        CatalogSnapshot snap = state;
        MatchingGroup config = snap.groups().get(workerGroupId);
        if (config == null || !config.pools().contains(poolName)) {
            throw new IllegalArgumentException(
                    "Pool " + poolName + " is not enabled for WorkerGroup " + workerGroupId
            );
        }
        WorkerCandidatePool pool = snap.pools().get(poolName);
        if (pool == null) {
            throw new IllegalArgumentException("Pool " + poolName + " is not configured");
        }
        WorkerCandidatePool.Observation observation = pool.observe(workerGroupId, bucketKey, maxBuckets, maxSamples);
        PoolQualificationMetrics qm = snap.qualificationMetrics().get(poolName);
        return new GroupPoolObservation(
                workerGroupId,
                poolName,
                snap.poolKinds().getOrDefault(poolName, PoolKind.BUILTIN),
                functionsForPool(snap, poolName, config),
                observation,
                snap.targetPoolMeta().get(poolName),
                qm == null ? PoolQualificationMetrics.Snapshot.EMPTY : qm.snapshot(workerGroupId),
                snap.qualityThresholds().get(poolName)
        );
    }

    private static List<String> functionsForPool(CatalogSnapshot snap, String poolName, @Nullable MatchingGroup config) {
        var result = new TreeSet<String>();
        snap.poolByFunction().forEach((fn, targetPool) -> {
            if (!poolName.equals(targetPool)) return;
            if (config == null || snap.globalFunctions().contains(fn) || config.functions().contains(fn)) {
                result.add(fn);
            }
        });
        return List.copyOf(result);
    }

    private static void requireNonBlank(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must be non-blank");
        }
    }
}
