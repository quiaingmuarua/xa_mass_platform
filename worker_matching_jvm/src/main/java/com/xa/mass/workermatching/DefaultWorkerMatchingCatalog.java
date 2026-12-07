package com.xa.mass.workermatching;

import com.xa.mass.workermatching.pool.CandidateBudget;
import com.xa.mass.workermatching.pool.PoolQualificationMetrics;
import com.xa.mass.workermatching.pool.WorkerCandidatePool;
import com.xa.mass.kernel.assignment.RefillTarget;
import com.xa.mass.kernel.assignment.WorkerQuery;
import java.util.*;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.jspecify.annotations.Nullable;

/** Pure query admission/correlation with caller-driven Pool supply coordination. */
public final class DefaultWorkerMatchingCatalog implements WorkerMatchingCatalog {
    private static final int MAX_TAKE_REQUESTS = 1_000;
    private static final int MAX_REFILL_CANDIDATES = 1_000;
    private final Map<String, QueryFunction> queryFunctions;
    private final Map<String, MatchingGroup> groups;
    private final Map<String, Set<String>> groupsByPool;
    private final Set<String> globalFunctions;
    private final Map<String, String> poolByFunction;
    private final CandidateBudget budget;
    private final Map<String, WorkerCandidatePool> pools;
    private final LongSupplier clock;
    private final List<String> poolOrder;
    private final Map<String, PoolKind> poolKinds;
    private final Map<String, TargetPoolMeta> targetPoolMeta;
    private final Map<String, PoolQualificationMetrics> qualificationMetrics;
    private final PoolRefillCoordinator refillCoordinator;
    private final Consumer<String> groupPurger;
    private final BiConsumer<String, String> workerPurger;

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
        this.queryFunctions = Map.copyOf(queryFunctions);
        this.groups = Map.copyOf(groups);
        this.globalFunctions = Set.copyOf(globalFunctions);
        this.poolByFunction = Map.copyOf(poolByFunction);
        this.budget = Objects.requireNonNull(budget, "budget");
        this.pools = Map.copyOf(pools);
        this.clock = Objects.requireNonNull(clock, "clock");
        this.poolOrder = List.copyOf(poolOrder);
        this.poolKinds = Map.copyOf(poolKinds);
        this.targetPoolMeta = Map.copyOf(targetPoolMeta);
        this.qualificationMetrics = Map.copyOf(qualificationMetrics);
        this.groupPurger = Objects.requireNonNull(groupPurger, "groupPurger");
        this.workerPurger = Objects.requireNonNull(workerPurger, "workerPurger");
        if (!queryFunctions.keySet().containsAll(this.globalFunctions))
            throw new IllegalArgumentException("unknown global function");
        queryFunctions.keySet().forEach(id -> requireNonBlank(id, "executorName"));
        this.refillCoordinator = new PoolRefillCoordinator(budget, pools, clock, poolPolicies, groups, poolOrder);
        groups.forEach((group, configuration) -> {
            for (String name : configuration.functions())
                if (!queryFunctions.containsKey(name)) throw new IllegalArgumentException("Unknown function: " + name);
        });
        var byPool = new LinkedHashMap<String, TreeSet<String>>();
        this.groups.forEach((group, configuration) -> {
            for (String pool : configuration.pools()) {
                byPool.computeIfAbsent(pool, ignored -> new TreeSet<>()).add(group);
            }
        });
        var immutableByPool = new LinkedHashMap<String, Set<String>>();
        byPool.forEach((pool, groupSet) -> immutableByPool.put(pool, Collections.unmodifiableSet(groupSet)));
        this.groupsByPool = Collections.unmodifiableMap(immutableByPool);
    }

    @Override public Set<String> groupsForPool(String poolName) {
        if (poolName == null || poolName.isBlank()) {
            return Set.of();
        }
        return groupsByPool.getOrDefault(poolName, Set.of());
    }

    @Override public Capabilities capabilities(String group) {
        requireNonBlank(group, "workerGroupId");
        var enabled = groups.getOrDefault(group, new MatchingGroup(Set.of(), Set.of()));
        var functions = new TreeSet<>(globalFunctions);
        functions.addAll(enabled.functions());
        return new Capabilities(enabled.pools(), functions.stream()
                .map(name -> new FunctionCapability(name, poolByFunction.get(name))).toList());
    }

    @Override public @Nullable TargetPoolMeta targetPoolMeta(String poolName) {
        if (poolName == null || poolName.isBlank()) {
            return null;
        }
        return targetPoolMeta.get(poolName);
    }

    private QueryFunction requireFunction(String group, String name) {
        requireNonBlank(group, "workerGroupId"); requireNonBlank(name, "executorName");
        var function = queryFunctions.get(name);
        if (function == null || !globalFunctions.contains(name)
                && !groups.getOrDefault(group, new MatchingGroup(Set.of(),Set.of())).functions().contains(name))
            throw new IllegalArgumentException("unavailable Matching function");
        return function;
    }

    @Override public WorkerQuery normalizeQuery(String group, WorkerQuery query) {
        Objects.requireNonNull(query, "query");
        var function = requireFunction(group, query.executorName());
        return new WorkerQuery(query.executorName(), function.normalizeInput(group, query.input()));
    }

    @Override public Map<String,WorkerCandidate> take(String group, Map<String,WorkerQuery> queriesByMessageId) {
        requireNonBlank(group, "workerGroupId");
        Objects.requireNonNull(queriesByMessageId, "queriesByMessageId");
        if (queriesByMessageId.size() > MAX_TAKE_REQUESTS) throw new IllegalArgumentException("at most " + MAX_TAKE_REQUESTS + " Item queries");
        var captured = new LinkedHashMap<String,WorkerQuery>();
        queriesByMessageId.forEach((id, query) -> {
            requireNonBlank(id, "messageId"); captured.put(id, Objects.requireNonNull(query, "query"));
        });
        // Complete every function's pure admission before any executor can consume inventory.
        var grouped = new LinkedHashMap<String,Map<String,Object>>();
        captured.forEach((id, query) -> {
            var normalized = normalizeQuery(group, query);
            grouped.computeIfAbsent(normalized.executorName(), ignored -> new LinkedHashMap<>()).put(id, normalized.input());
        });
        var assigned = new HashMap<String,WorkerCandidate>();
        var workers = new HashSet<String>();
        grouped.forEach((name, inputs) -> {
            var result = Objects.requireNonNull(queryFunctions.get(name).apply(group, Collections.unmodifiableMap(inputs)), "executor result");
            for (var row : result.entrySet()) {
                if (!inputs.containsKey(row.getKey()) || row.getValue() == null)
                    throw new IllegalStateException("executor returned an unrequested or null candidate");
            }
            inputs.keySet().forEach(id -> {
                var candidate = result.get(id);
                if (candidate != null && workers.add(candidate.workerId())) assigned.put(id, candidate);
            });
        });
        var result = new LinkedHashMap<String,WorkerCandidate>();
        captured.keySet().forEach(id -> { if (assigned.containsKey(id)) result.put(id, assigned.get(id)); });
        return Collections.unmodifiableMap(result);
    }

    @Override public Map<String, Integer> observeRefillDeficits(Map<String, List<RefillTarget>> supplied) {
        return refillCoordinator.observeRefillDeficits(supplied);
    }

    @Override public RefillOutcome refill(String group, List<RefillTarget> declarations, Map<String, Long> offered) {
        Objects.requireNonNull(offered, "offeredCandidates");
        if (offered.size() > MAX_REFILL_CANDIDATES)
            throw new IllegalArgumentException("at most " + MAX_REFILL_CANDIDATES + " candidate Workers");
        return refillCoordinator.refill(group, declarations, offered);
    }

    @Override public List<RefillTarget> normalizeRefill(String group, List<RefillTarget> declarations) {
        return refillCoordinator.normalizeRefill(group, declarations);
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
        CandidateBudget.Snapshot budgetSnapshot = budget.snapshot();
        var orderedPoolNames = new LinkedHashSet<>(poolOrder);
        new TreeSet<>(pools.keySet()).forEach(orderedPoolNames::add);
        var definitions = new ArrayList<PoolDefinition>(orderedPoolNames.size());
        for (String poolName : orderedPoolNames) {
            if (!pools.containsKey(poolName)) continue;
            definitions.add(new PoolDefinition(
                    poolName,
                    poolKinds.getOrDefault(poolName, PoolKind.BUILTIN),
                    functionsForPool(poolName, null)
            ));
        }
        var entries = new ArrayList<GroupPoolSummary>();
        for (String group : new TreeSet<>(groups.keySet())) {
            MatchingGroup config = groups.get(group);
            if (config == null || config.pools().isEmpty()) continue;
            var groupPools = new LinkedHashSet<String>();
            for (String poolName : orderedPoolNames) {
                if (config.pools().contains(poolName)) groupPools.add(poolName);
            }
            new TreeSet<>(config.pools()).forEach(groupPools::add);
            for (String poolName : groupPools) {
                WorkerCandidatePool pool = pools.get(poolName);
                if (pool == null) continue;
                PoolQualificationMetrics qm = qualificationMetrics.get(poolName);
                entries.add(new GroupPoolSummary(
                        group,
                        poolName,
                        poolKinds.getOrDefault(poolName, PoolKind.BUILTIN),
                        functionsForPool(poolName, config),
                        pool.summarize(group),
                        targetPoolMeta.get(poolName),
                        qm == null ? PoolQualificationMetrics.Snapshot.EMPTY : qm.snapshot(group)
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
            @org.jspecify.annotations.Nullable String bucketKey,
            int maxBuckets,
            int maxSamples
    ) {
        requireNonBlank(workerGroupId, "workerGroupId");
        requireNonBlank(poolName, "poolName");
        MatchingGroup config = groups.get(workerGroupId);
        if (config == null || !config.pools().contains(poolName)) {
            throw new IllegalArgumentException(
                    "Pool " + poolName + " is not enabled for WorkerGroup " + workerGroupId
            );
        }
        WorkerCandidatePool pool = pools.get(poolName);
        if (pool == null) {
            throw new IllegalArgumentException("Pool " + poolName + " is not configured");
        }
        WorkerCandidatePool.Observation observation = pool.observe(workerGroupId, bucketKey, maxBuckets, maxSamples);
        PoolQualificationMetrics qm = qualificationMetrics.get(poolName);
        return new GroupPoolObservation(
                workerGroupId,
                poolName,
                poolKinds.getOrDefault(poolName, PoolKind.BUILTIN),
                functionsForPool(poolName, config),
                observation,
                targetPoolMeta.get(poolName),
                qm == null ? PoolQualificationMetrics.Snapshot.EMPTY : qm.snapshot(workerGroupId)
        );
    }

    private List<String> functionsForPool(String poolName, @org.jspecify.annotations.Nullable MatchingGroup config) {
        var result = new TreeSet<String>();
        poolByFunction.forEach((fn, targetPool) -> {
            if (!poolName.equals(targetPool)) return;
            if (config == null || globalFunctions.contains(fn) || config.functions().contains(fn)) {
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
