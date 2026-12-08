package com.xa.mass.workermatching;

import com.xa.mass.workermatching.functions.CountryQueryFunction;
import com.xa.mass.workermatching.functions.EmptyInputPoolQueryFunction;
import com.xa.mass.workermatching.functions.PartitionedLeaseQueryFunction;
import com.xa.mass.workermatching.functions.ProofFactsQueryFunction;
import com.xa.mass.workermatching.functions.QualifiedCountryPhoneQueryFunction;
import com.xa.mass.workermatching.functions.QualifiedCountryQueryFunction;
import com.xa.mass.workermatching.functions.TargetPoolQueryFunction;
import com.xa.mass.workermatching.pool.PoolQualificationMetrics;
import com.xa.mass.workermatching.pool.WorkerCandidatePool;
import com.xa.mass.workermatching.refill.AnyPoolPolicy;
import com.xa.mass.workermatching.refill.CountryPoolPolicy;
import com.xa.mass.workermatching.refill.FixedWindowPoolPolicy;
import com.xa.mass.workermatching.refill.PartitionedLeasePoolPolicy;
import com.xa.mass.workermatching.refill.ProofFactsPoolPolicy;
import com.xa.mass.workermatching.refill.QualifiedCountryPoolPolicy;
import com.xa.mass.workermatching.refill.QualityPoolPolicy;
import com.xa.mass.workermatching.refill.TargetPoolPolicy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/** Built-in and standard declaration adapters producing {@link PoolRegistration} units. */
public final class PoolRegistrations {
    static final int ORDER_PROOF_FACTS = 10;
    static final int ORDER_COUNTRY = 20;
    static final int ORDER_FIXED_WINDOW = 30;
    static final int ORDER_QUALITY = 35;
    static final int ORDER_TARGET_POOL = PoolRegistration.ORDER_SELECTIVE;
    static final int ORDER_PARTITIONED_LEASE = 50;
    static final int ORDER_ANY = PoolRegistration.ORDER_FALLBACK;
    static final int ORDER_QUALIFIED_COUNTRY = 70;

    private PoolRegistrations() {}

    /** Standard built-in Pools: {@code proof-facts}, {@code country}, and {@code any}. */
    public static List<PoolRegistration> builtins() {
        return List.of(proofFacts(), country(), any());
    }

    public static PoolRegistration any() {
        return any("any", "worker.any");
    }

    /** Creates an unconditional fallback {@code ANY} Pool registration with explicit names. */
    public static PoolRegistration any(String poolName, String functionName) {
        if (poolName == null || poolName.isBlank()) {
            throw new IllegalArgumentException("poolName must be non-blank");
        }
        if (functionName == null || functionName.isBlank()) {
            throw new IllegalArgumentException("functionName must be non-blank");
        }
        return new PoolRegistration() {
            @Override public String poolName() { return poolName; }
            @Override public WorkerMatchingCatalog.PoolKind kind() { return WorkerMatchingCatalog.PoolKind.BUILTIN; }
            @Override public Set<String> poolFunctionNames() { return Set.of(functionName); }
            @Override public int refillOrder() { return ORDER_ANY; }
            @Override public AssembledPool assemble(WorkerCandidatePool pool, PoolAssemblyContext context) {
                return new AssembledPool(
                        new AnyPoolPolicy(pool),
                        Map.of(functionName, new EmptyInputPoolQueryFunction(pool))
                );
            }
        };
    }

    public static PoolRegistration country() {
        return new PoolRegistration() {
            @Override public String poolName() { return "country"; }
            @Override public WorkerMatchingCatalog.PoolKind kind() { return WorkerMatchingCatalog.PoolKind.BUILTIN; }
            @Override public Set<String> poolFunctionNames() { return Set.of("worker.country"); }
            @Override public int refillOrder() { return ORDER_COUNTRY; }
            @Override public AssembledPool assemble(WorkerCandidatePool pool, PoolAssemblyContext context) {
                return new AssembledPool(
                        new CountryPoolPolicy(pool, context.workerFactsReader()),
                        Map.of("worker.country", new CountryQueryFunction(pool))
                );
            }
        };
    }

    public static PoolRegistration proofFacts() {
        return new PoolRegistration() {
            @Override public String poolName() { return "proof-facts"; }
            @Override public WorkerMatchingCatalog.PoolKind kind() { return WorkerMatchingCatalog.PoolKind.BUILTIN; }
            @Override public Set<String> poolFunctionNames() { return Set.of("proof.worker.facts"); }
            @Override public int refillOrder() { return ORDER_PROOF_FACTS; }
            @Override public AssembledPool assemble(WorkerCandidatePool pool, PoolAssemblyContext context) {
                return new AssembledPool(
                        new ProofFactsPoolPolicy(pool, context.factsSnapshotReader()),
                        Map.of("proof.worker.facts", new ProofFactsQueryFunction(pool))
                );
            }
        };
    }

    public static PoolRegistration fixedWindow(FixedWindowPoolDefinition definition) {
        Objects.requireNonNull(definition, "definition");
        return new PoolRegistration() {
            @Override public String poolName() { return definition.poolName(); }
            @Override public WorkerMatchingCatalog.PoolKind kind() { return WorkerMatchingCatalog.PoolKind.FIXED_WINDOW; }
            @Override public Set<String> poolFunctionNames() { return Set.of(definition.functionName()); }
            @Override public int refillOrder() { return ORDER_FIXED_WINDOW; }

            @Override public void validateGroups(Map<String, MatchingGroup> groups) {
                if (!groups.keySet().containsAll(definition.limitsByGroup().keySet())) {
                    var missing = new TreeSet<>(definition.limitsByGroup().keySet());
                    missing.removeAll(groups.keySet());
                    throw new IllegalArgumentException("window Pool " + definition.poolName() + " names unknown Groups: " + missing);
                }
                groups.forEach((group, config) -> {
                    if (config.pools().contains(definition.poolName()) != definition.limitsByGroup().containsKey(group)) {
                        throw new IllegalArgumentException("window Pool " + definition.poolName() + " and Group " + group
                                + " configuration must be enabled together");
                    }
                });
            }

            @Override public AssembledPool assemble(WorkerCandidatePool pool, PoolAssemblyContext context) {
                return new AssembledPool(
                        new FixedWindowPoolPolicy(pool, context.factsSnapshotReader(), context.clock(), definition),
                        Map.of(definition.functionName(), new EmptyInputPoolQueryFunction(pool))
                );
            }
        };
    }

    public static PoolRegistration quality(QualityPoolDefinition definition) {
        Objects.requireNonNull(definition, "definition");
        return new PoolRegistration() {
            @Override public String poolName() { return definition.poolName(); }
            @Override public WorkerMatchingCatalog.PoolKind kind() { return WorkerMatchingCatalog.PoolKind.QUALITY; }
            @Override public Set<String> poolFunctionNames() { return Set.of(definition.functionName()); }
            @Override public int refillOrder() { return ORDER_QUALITY; }

            @Override public AssembledPool assemble(WorkerCandidatePool pool, PoolAssemblyContext context) {
                var metrics = new PoolQualificationMetrics();
                return new AssembledPool(
                        new QualityPoolPolicy(pool, context.factsSnapshotReader(), definition, metrics),
                        Map.of(definition.functionName(), new EmptyInputPoolQueryFunction(pool)),
                        null,
                        metrics,
                        null,
                        definition.threshold()
                );
            }
        };
    }

    public static PoolRegistration targetPool(TargetPoolDefinition definition) {
        Objects.requireNonNull(definition, "definition");
        return new PoolRegistration() {
            @Override public String poolName() { return definition.poolName(); }
            @Override public WorkerMatchingCatalog.PoolKind kind() { return WorkerMatchingCatalog.PoolKind.TARGET_POOL; }
            @Override public Set<String> poolFunctionNames() { return Set.of(definition.functionName()); }
            @Override public int refillOrder() { return ORDER_TARGET_POOL; }

            @Override public void validateGroups(Map<String, MatchingGroup> groups) {
                if (definition.fixedWindow() == null) return;
                var windowLimits = definition.fixedWindow().limitsByGroup();
                if (!groups.keySet().containsAll(windowLimits.keySet())) {
                    var missing = new TreeSet<>(windowLimits.keySet());
                    missing.removeAll(groups.keySet());
                    throw new IllegalArgumentException("TargetPool " + definition.poolName() + " names unknown Groups: " + missing);
                }
                groups.forEach((group, config) -> {
                    if (config.pools().contains(definition.poolName()) != windowLimits.containsKey(group)) {
                        throw new IllegalArgumentException("TargetPool " + definition.poolName() + " and Group " + group
                                + " fixed-window configuration must be enabled together");
                    }
                });
            }

            @Override public AssembledPool assemble(WorkerCandidatePool pool, PoolAssemblyContext context) {
                var metrics = new PoolQualificationMetrics();
                var policy = new TargetPoolPolicy(pool, context.factsSnapshotReader(), context.clock(), definition, metrics);
                var meta = new WorkerMatchingCatalog.TargetPoolMeta(
                        definition.dimensions(), definition.cooldownUntilProperty(), definition.quality());
                return new AssembledPool(
                        policy,
                        Map.of(definition.functionName(), new TargetPoolQueryFunction(pool, definition)),
                        meta,
                        metrics,
                        null
                );
            }
        };
    }

    public static PoolRegistration partitionedLease(PartitionedLeasePoolDefinition definition) {
        Objects.requireNonNull(definition, "definition");
        return new PoolRegistration() {
            @Override public String poolName() { return definition.poolName(); }
            @Override public WorkerMatchingCatalog.PoolKind kind() { return WorkerMatchingCatalog.PoolKind.PARTITIONED_LEASE; }
            @Override public Set<String> poolFunctionNames() { return Set.of(definition.functionName()); }
            @Override public int refillOrder() { return ORDER_PARTITIONED_LEASE; }
            @Override public boolean usesPlatformLease() { return true; }

            @Override public AssembledPool assemble(WorkerCandidatePool pool, PoolAssemblyContext context) {
                var policy = new PartitionedLeasePoolPolicy(
                        pool, context.workerFactsReader(), context.platformLeases(), definition, context.clock());
                return new AssembledPool(
                        policy,
                        Map.of(definition.functionName(), new PartitionedLeaseQueryFunction(pool, definition)),
                        null,
                        null,
                        policy::metrics
                );
            }
        };
    }

    public static PoolRegistration qualifiedCountry(QualifiedCountryDefinition definition) {
        Objects.requireNonNull(definition, "definition");
        var eligibility = new QualifiedCountryEligibility(definition);
        return new PoolRegistration() {
            @Override public String poolName() { return definition.poolName(); }
            @Override public WorkerMatchingCatalog.PoolKind kind() { return WorkerMatchingCatalog.PoolKind.QUALIFIED_COUNTRY; }
            @Override public Set<String> poolFunctionNames() { return Set.of(definition.poolFunctionName()); }
            @Override public Map<String, Set<String>> companionFunctionPropertyIndexes() {
                return Map.of(definition.phoneFunctionName(), Set.of("phone"));
            }
            @Override public int refillOrder() { return ORDER_QUALIFIED_COUNTRY; }

            @Override public AssembledPool assemble(WorkerCandidatePool pool, PoolAssemblyContext context) {
                return new AssembledPool(
                        new QualifiedCountryPoolPolicy(pool, context.workerFactsReader(), eligibility),
                        Map.of(definition.poolFunctionName(), new QualifiedCountryQueryFunction(pool))
                );
            }

            @Override public Map<String, QueryFunction> assembleCompanionFunctions(
                    PoolAssemblyContext context, Set<String> enabledFunctions) {
                if (!enabledFunctions.contains(definition.phoneFunctionName())) return Map.of();
                return Map.of(definition.phoneFunctionName(), new QualifiedCountryPhoneQueryFunction(
                        context.propertyIndex("phone"), context.workerFactsReader(), eligibility));
            }
        };
    }

    /** Combines built-in Pools and all four standard declaration families into one registration list. */
    public static List<PoolRegistration> standard(
            Collection<FixedWindowPoolDefinition> fixedWindows,
            Collection<QualifiedCountryDefinition> qualifiedCountries,
            Collection<PartitionedLeasePoolDefinition> partitionedLeases,
            Collection<TargetPoolDefinition> targetPools) {
        var result = new ArrayList<PoolRegistration>();
        result.addAll(builtins());
        for (var definition : List.copyOf(fixedWindows)) result.add(fixedWindow(definition));
        for (var definition : List.copyOf(qualifiedCountries)) result.add(qualifiedCountry(definition));
        for (var definition : List.copyOf(partitionedLeases)) result.add(partitionedLease(definition));
        for (var definition : List.copyOf(targetPools)) result.add(targetPool(definition));
        return List.copyOf(result);
    }
}
