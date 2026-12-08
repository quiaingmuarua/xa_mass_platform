package com.xa.mass.workermatching;

import com.xa.mass.workermatching.WorkerMatchingCatalog.PoolKind;
import com.xa.mass.workermatching.WorkerMatchingCatalog.TargetPoolMeta;
import com.xa.mass.workermatching.pool.PoolQualificationMetrics;
import com.xa.mass.workermatching.pool.WorkerCandidatePool;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/** Immutable atomic snapshot of compiled Matching pools, policies, functions, and Group capabilities. */
record CatalogSnapshot(
        Map<String, WorkerCandidatePool> pools,
        Map<String, PoolRefillPolicy> policies,
        Map<String, QueryFunction> queryFunctions,
        Map<String, MatchingGroup> groups,
        Map<String, Set<String>> groupsByPool,
        Set<String> globalFunctions,
        Map<String, String> poolByFunction,
        List<String> poolOrder,
        Map<String, Integer> poolPositions,
        Map<String, PoolKind> poolKinds,
        Map<String, TargetPoolMeta> targetPoolMeta,
        Map<String, PoolQualificationMetrics> qualificationMetrics,
        Map<String, QualityThreshold> qualityThresholds
) {
    static CatalogSnapshot build(
            Map<String, WorkerCandidatePool> pools,
            Map<String, PoolRefillPolicy> policies,
            Map<String, QueryFunction> queryFunctions,
            Map<String, MatchingGroup> groups,
            List<String> poolOrder,
            Set<String> globalFunctions,
            Map<String, String> poolByFunction,
            Map<String, PoolKind> poolKinds,
            Map<String, TargetPoolMeta> targetPoolMeta,
            Map<String, PoolQualificationMetrics> qualificationMetrics
    ) {
        return build(pools, policies, queryFunctions, groups, poolOrder, globalFunctions,
                poolByFunction, poolKinds, targetPoolMeta, qualificationMetrics, Map.of());
    }

    static CatalogSnapshot build(
            Map<String, WorkerCandidatePool> pools,
            Map<String, PoolRefillPolicy> policies,
            Map<String, QueryFunction> queryFunctions,
            Map<String, MatchingGroup> groups,
            List<String> poolOrder,
            Set<String> globalFunctions,
            Map<String, String> poolByFunction,
            Map<String, PoolKind> poolKinds,
            Map<String, TargetPoolMeta> targetPoolMeta,
            Map<String, PoolQualificationMetrics> qualificationMetrics,
            Map<String, QualityThreshold> qualityThresholds
    ) {
        var copiedPools = Map.copyOf(Objects.requireNonNull(pools, "pools"));
        var copiedPolicies = Map.copyOf(Objects.requireNonNull(policies, "poolPolicies"));
        var copiedFunctions = Map.copyOf(Objects.requireNonNull(queryFunctions, "queryFunctions"));
        var copiedGroups = Map.copyOf(Objects.requireNonNull(groups, "groups"));
        var copiedOrder = List.copyOf(Objects.requireNonNull(poolOrder, "poolOrder"));
        var copiedGlobal = Set.copyOf(Objects.requireNonNull(globalFunctions, "globalFunctions"));
        var copiedPoolByFunction = Map.copyOf(Objects.requireNonNull(poolByFunction, "poolByFunction"));
        var copiedKinds = Map.copyOf(Objects.requireNonNull(poolKinds, "poolKinds"));
        var copiedTargetMeta = Map.copyOf(Objects.requireNonNull(targetPoolMeta, "targetPoolMeta"));
        var copiedQualMetrics = Map.copyOf(Objects.requireNonNull(qualificationMetrics, "qualificationMetrics"));
        var copiedQualityThresholds = Map.copyOf(Objects.requireNonNull(qualityThresholds, "qualityThresholds"));

        if (!copiedFunctions.keySet().containsAll(copiedGlobal)) {
            throw new IllegalArgumentException("unknown global function");
        }
        copiedFunctions.keySet().forEach(id -> requireNonBlank(id, "executorName"));

        var positions = new LinkedHashMap<String, Integer>();
        for (String name : copiedOrder) {
            if (positions.putIfAbsent(name, positions.size()) != null) {
                throw new IllegalArgumentException("duplicate Pool in rotation order");
            }
        }
        if (!positions.keySet().equals(copiedPolicies.keySet())) {
            throw new IllegalArgumentException("rotation order must name every Pool policy exactly once");
        }
        copiedPolicies.keySet().forEach(id -> requireNonBlank(id, "Pool name"));

        var instances = Collections.newSetFromMap(new IdentityHashMap<PoolRefillPolicy, Boolean>());
        copiedPolicies.values().forEach(handler -> {
            if (!instances.add(handler)) {
                throw new IllegalArgumentException("one Pool name per maintenance instance");
            }
        });

        var byPool = new LinkedHashMap<String, TreeSet<String>>();
        copiedGroups.forEach((group, configuration) -> {
            requireNonBlank(group, "WorkerGroup");
            for (String poolName : configuration.pools()) {
                if (!copiedPolicies.containsKey(poolName)) {
                    throw new IllegalArgumentException("Unknown Pool: " + poolName);
                }
                byPool.computeIfAbsent(poolName, ignored -> new TreeSet<>()).add(group);
            }
            for (String fnName : configuration.functions()) {
                if (!copiedFunctions.containsKey(fnName)) {
                    throw new IllegalArgumentException("Unknown function: " + fnName);
                }
            }
        });
        var immutableByPool = new LinkedHashMap<String, Set<String>>();
        byPool.forEach((pool, groupSet) -> immutableByPool.put(pool, Collections.unmodifiableSet(groupSet)));

        return new CatalogSnapshot(
                copiedPools,
                copiedPolicies,
                copiedFunctions,
                copiedGroups,
                Collections.unmodifiableMap(immutableByPool),
                copiedGlobal,
                copiedPoolByFunction,
                copiedOrder,
                Map.copyOf(positions),
                copiedKinds,
                copiedTargetMeta,
                copiedQualMetrics,
                copiedQualityThresholds
        );
    }

    private static void requireNonBlank(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must be non-blank");
        }
    }
}
