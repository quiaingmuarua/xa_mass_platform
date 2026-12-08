package com.xa.mass.workermatching;

import com.xa.mass.kernel.redis.RedisKeyspace;
import com.xa.mass.workermatching.functions.IdentityQueryFunction;
import com.xa.mass.workermatching.functions.PhoneQueryFunction;
import com.xa.mass.workermatching.index.NetworkEvidenceTimestamps;
import com.xa.mass.workermatching.index.PropertyIndex;
import com.xa.mass.workermatching.index.RedisHashPropertyIndex;
import com.xa.mass.workermatching.pool.CandidateBudget;
import com.xa.mass.workermatching.pool.PoolQualificationMetrics;
import com.xa.mass.workermatching.pool.WorkerCandidatePool;
import com.xa.mass.workermatching.storage.FactsIndexStore;
import com.xa.mass.workermatching.storage.RedisPlatformLeaseState;
import io.lettuce.core.RedisClient;
import java.util.*;
import java.util.function.BiFunction;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** Fixed resource wiring; resource construction and startup precede every Pacer caller. */
public final class MatchingComposition implements AutoCloseable {
    private static final String GLOBAL_IDENTITY_FUNCTION = "workerId";
    private static final String DIRECT_PHONE_FUNCTION = "worker.phone";

    private final FactsIndexStore storage;
    private final NetworkEvidenceTimestamps networkEvidenceTimestamps;
    private final PlatformLeaseState platformLeases;
    private final LongSupplier clock;
    private final CandidateBudget budget = new CandidateBudget();
    private final Map<String, MatchingGroup> groups;
    private final Map<String, WorkerCandidatePool> pools;
    private final Map<String, PoolRefillPolicy> policies;
    private final Map<String, QueryFunction> functions;
    private final Map<String, PoolQualificationMetrics> qualificationMetrics;
    private final Map<String, Supplier<Object>> leaseMetricSuppliers;
    private final List<String> poolOrder;
    private final Set<String> globalFunctions = Set.of(GLOBAL_IDENTITY_FUNCTION);
    private final DefaultWorkerMatchingCatalog catalog;
    private boolean closed;

    public MatchingComposition(FactsIndexStore storage, Map<String, MatchingGroup> groups, LongSupplier clock,
            Collection<FixedWindowPoolDefinition> definitions,
            Collection<QualifiedCountryDefinition> qualifiedDefinitions,
            Collection<PartitionedLeasePoolDefinition> leaseDefinitions) {
        this(storage, groups, clock, definitions, qualifiedDefinitions, leaseDefinitions, List.of());
    }

    public MatchingComposition(FactsIndexStore storage, Map<String, MatchingGroup> groups, LongSupplier clock,
            Collection<FixedWindowPoolDefinition> definitions,
            Collection<QualifiedCountryDefinition> qualifiedDefinitions,
            Collection<PartitionedLeasePoolDefinition> leaseDefinitions,
            Collection<TargetPoolDefinition> targetPoolDefinitions) {
        this(storage, groups, clock, PoolRegistrations.standard(
                definitions, qualifiedDefinitions, leaseDefinitions, targetPoolDefinitions));
    }

    public MatchingComposition(FactsIndexStore storage, Map<String, MatchingGroup> groups, LongSupplier clock,
            Collection<PoolRegistration> registrations) {
        this.storage = Objects.requireNonNull(storage);
        try {
            this.networkEvidenceTimestamps = new NetworkEvidenceTimestamps(storage::commands, storage.keyspace());
            this.clock = Objects.requireNonNull(clock);
            this.groups = Map.copyOf(Objects.requireNonNull(groups));
            var captured = List.copyOf(Objects.requireNonNull(registrations));

            var poolNames = new HashSet<String>();
            var functionNames = new HashSet<>(Set.of(GLOBAL_IDENTITY_FUNCTION, DIRECT_PHONE_FUNCTION));
            var dependencies = new HashMap<String, String>();
            var leasePoolNames = new HashSet<String>();

            for (var registration : captured) {
                Objects.requireNonNull(registration, "registration");
                String poolName = requireNonBlank(registration.poolName(), "poolName");
                Objects.requireNonNull(registration.kind(), "kind");
                if (!poolNames.add(poolName)) {
                    throw new IllegalArgumentException("duplicate or reserved Pool name: " + poolName);
                }
                var declaredPoolFunctions = Set.copyOf(Objects.requireNonNull(registration.poolFunctionNames(), "poolFunctionNames"));
                for (String fnName : declaredPoolFunctions) {
                    requireNonBlank(fnName, "poolFunctionName");
                    if (!functionNames.add(fnName)) {
                        throw new IllegalArgumentException("duplicate or reserved function name: " + fnName);
                    }
                    dependencies.put(fnName, poolName);
                }
                var companions = Map.copyOf(Objects.requireNonNull(
                        registration.companionFunctionPropertyIndexes(), "companionFunctionPropertyIndexes"));
                companions.forEach((fnName, requiredProps) -> {
                    requireNonBlank(fnName, "companionFunctionName");
                    Objects.requireNonNull(requiredProps, "requiredPropertyIndexes");
                    for (String prop : requiredProps) {
                        requireNonBlank(prop, "propertyIndexName");
                    }
                    if (!functionNames.add(fnName)) {
                        throw new IllegalArgumentException("duplicate or reserved function name: " + fnName);
                    }
                });
                registration.validateGroups(this.groups);
                if (registration.usesPlatformLease()) {
                    leasePoolNames.add(poolName);
                }
            }

            var enabledPools = new HashSet<String>();
            var enabledFunctions = new HashSet<String>();
            var leaseResources = new HashMap<String, Set<String>>();
            this.groups.forEach((group, config) -> {
                for (String name : config.pools()) {
                    if (!poolNames.contains(name)) throw new IllegalArgumentException("Unknown Pool: " + name);
                }
                for (String name : config.functions()) {
                    if (!functionNames.contains(name)) throw new IllegalArgumentException("Unknown function: " + name);
                    String required = dependencies.get(name);
                    if (required != null && !config.pools().contains(required)) {
                        throw new IllegalArgumentException("Function " + name + " requires Pool " + required);
                    }
                }
                enabledPools.addAll(config.pools());
                enabledFunctions.addAll(config.functions());
                var resources = new HashSet<>(config.pools());
                resources.retainAll(leasePoolNames);
                leaseResources.put(group, resources);
            });

            var leaseStore = new RedisPlatformLeaseState(storage::commands, storage.keyspace(), leaseResources);
            this.platformLeases = leaseStore;

            var propertyIndexes = new HashMap<String, PropertyIndex>();
            PoolAssemblyContext assemblyContext = new PoolAssemblyContext() {
                @Override public LongSupplier clock() { return MatchingComposition.this.clock; }
                @Override public BiFunction<String, List<String>, Map<String, Map<String, Object>>> workerFactsReader() {
                    return MatchingComposition.this.storage::readWorkerFacts;
                }
                @Override public BiFunction<String, List<String>, Map<String, WorkerProperties.WorkerFacts>> factsSnapshotReader() {
                    return MatchingComposition.this.storage::readFactsSnapshot;
                }
                @Override public PlatformLeaseState platformLeases() { return leaseStore; }
                @Override public PropertyIndex propertyIndex(String propertyName) {
                    requireNonBlank(propertyName, "propertyName");
                    return propertyIndexes.computeIfAbsent(propertyName,
                            name -> new RedisHashPropertyIndex(MatchingComposition.this.storage::commands,
                                    MatchingComposition.this.storage.keyspace(), name));
                }
            };

            var orderedRegistrations = captured.stream()
                    .sorted(Comparator.comparingInt(PoolRegistration::refillOrder)
                            .thenComparing(PoolRegistration::poolName))
                    .toList();

            var pools = new LinkedHashMap<String, WorkerCandidatePool>();
            var policies = new LinkedHashMap<String, PoolRefillPolicy>();
            var functions = new LinkedHashMap<String, QueryFunction>();
            var kinds = new LinkedHashMap<String, WorkerMatchingCatalog.PoolKind>();
            var qualificationMetricsMap = new LinkedHashMap<String, PoolQualificationMetrics>();
            var targetMetaMap = new LinkedHashMap<String, WorkerMatchingCatalog.TargetPoolMeta>();
            var leaseMetricsMap = new LinkedHashMap<String, Supplier<Object>>();
            var order = new ArrayList<String>();

            functions.put(GLOBAL_IDENTITY_FUNCTION, new IdentityQueryFunction());
            var enabledFunctionsView = Set.copyOf(enabledFunctions);

            for (var registration : orderedRegistrations) {
                String poolName = registration.poolName();
                if (enabledPools.contains(poolName)) {
                    var pool = new WorkerCandidatePool(this.clock, budget);
                    var assembled = Objects.requireNonNull(
                            registration.assemble(pool, assemblyContext), "assembled pool");
                    var expectedFunctions = Set.copyOf(registration.poolFunctionNames());
                    if (!assembled.poolFunctions().keySet().equals(expectedFunctions)) {
                        throw new IllegalArgumentException("Pool " + poolName
                                + " assembled functions " + assembled.poolFunctions().keySet()
                                + " do not match declared " + expectedFunctions);
                    }
                    pools.put(poolName, pool);
                    policies.put(poolName, assembled.policy());
                    functions.putAll(assembled.poolFunctions());
                    kinds.put(poolName, registration.kind());
                    order.add(poolName);
                    if (assembled.targetPoolMeta() != null) {
                        targetMetaMap.put(poolName, assembled.targetPoolMeta());
                    }
                    if (assembled.qualificationMetrics() != null) {
                        qualificationMetricsMap.put(poolName, assembled.qualificationMetrics());
                    }
                    if (assembled.leaseMetrics() != null) {
                        leaseMetricsMap.put(poolName, assembled.leaseMetrics());
                    }
                }
                var declaredCompanions = registration.companionFunctionPropertyIndexes().keySet();
                var enabledCompanions = new HashSet<String>();
                for (String fnName : declaredCompanions) {
                    if (enabledFunctionsView.contains(fnName)) enabledCompanions.add(fnName);
                }
                if (!enabledCompanions.isEmpty()) {
                    var assembledCompanions = Map.copyOf(Objects.requireNonNull(
                            registration.assembleCompanionFunctions(assemblyContext, enabledFunctionsView),
                            "assembled companion functions"));
                    if (!assembledCompanions.keySet().equals(enabledCompanions)) {
                        throw new IllegalArgumentException("Pool " + poolName
                                + " assembled companion functions " + assembledCompanions.keySet()
                                + " do not match enabled " + enabledCompanions);
                    }
                    functions.putAll(assembledCompanions);
                }
            }

            if (enabledFunctionsView.contains(DIRECT_PHONE_FUNCTION)) {
                functions.put(DIRECT_PHONE_FUNCTION, new PhoneQueryFunction(assemblyContext.propertyIndex("phone")));
            }

            if (!this.groups.keySet().containsAll(storage.indexedGroups())) {
                throw new IllegalArgumentException("Index Group unavailable");
            }

            this.pools = Map.copyOf(pools);
            this.policies = Map.copyOf(policies);
            this.functions = Map.copyOf(functions);
            this.qualificationMetrics = Map.copyOf(qualificationMetricsMap);
            this.leaseMetricSuppliers = Map.copyOf(leaseMetricsMap);
            this.poolOrder = List.copyOf(order);
            this.catalog = new DefaultWorkerMatchingCatalog(budget, this.pools, this.clock, this.policies,
                    this.functions, this.groups, this.poolOrder, globalFunctions, dependencies, kinds,
                    targetMetaMap, this.qualificationMetrics,
                    group -> {
                        this.pools.values().forEach(pool -> pool.clearGroup(group));
                        storage.deleteGroup(group);
                        this.networkEvidenceTimestamps.deleteGroup(group);
                        leaseStore.deleteGroup(group);
                    },
                    (group, workerId) -> {
                        this.pools.values().forEach(pool -> pool.removeWorker(group, workerId));
                        storage.deleteWorker(group, workerId);
                        this.networkEvidenceTimestamps.deleteWorker(group, workerId);
                    });
        } catch (RuntimeException | Error failure) {
            try { storage.close(); }
            catch (RuntimeException closeFailure) { failure.addSuppressed(closeFailure); }
            throw failure;
        }
    }

    /** Fixed dependencies, independent of Task demand or current Pool inventory. */
    public static Map<String, Set<String>> indexedProperties(Map<String, MatchingGroup> groups,
            Collection<QualifiedCountryDefinition> definitions) {
        var registrations = List.copyOf(definitions).stream()
                .map(PoolRegistrations::qualifiedCountry)
                .toList();
        return indexedPropertiesForRegistrations(groups, registrations);
    }

    /** Fixed dependencies derived from startup {@link PoolRegistration} units. */
    public static Map<String, Set<String>> indexedPropertiesForRegistrations(Map<String, MatchingGroup> groups,
            Collection<PoolRegistration> registrations) {
        var captured = List.copyOf(Objects.requireNonNull(registrations));
        var indexes = new LinkedHashMap<String, Set<String>>();
        groups.forEach((group, config) -> {
            var required = new LinkedHashSet<String>();
            if (config.functions().contains(DIRECT_PHONE_FUNCTION)) {
                required.add("phone");
            }
            for (var registration : captured) {
                registration.companionFunctionPropertyIndexes().forEach((fnName, props) -> {
                    if (config.functions().contains(fnName)) {
                        required.addAll(props);
                    }
                });
            }
            indexes.put(group, Set.copyOf(required));
        });
        return Collections.unmodifiableMap(indexes);
    }

    public Map<String, WorkerCandidatePool> pools() { return pools; }
    public CandidateBudget budget() { return budget; }
    public Map<String, PoolRefillPolicy> policies() { return policies; }
    public Map<String, QueryFunction> functions() { return functions; }
    public List<String> poolOrder() { return poolOrder; }
    public Set<String> globalFunctions() { return globalFunctions; }

    public DefaultWorkerMatchingCatalog catalog() {
        return catalog;
    }

    public WorkerProperties properties() { return storage; }
    public PlatformLeaseState platformLeases() { return platformLeases; }

    public Map<String, Object> leaseMetrics() {
        var result = new LinkedHashMap<String, Object>();
        leaseMetricSuppliers.forEach((name, supplier) -> result.put(name, supplier.get()));
        result.put("inventory", budget.diagnostics());
        return Collections.unmodifiableMap(result);
    }

    public Map<String, PoolQualificationMetrics> qualificationMetrics() { return qualificationMetrics; }

    public NetworkEvidenceTimestamps networkEvidenceTimestamps() { return networkEvidenceTimestamps; }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        System.getLogger(getClass().getName()).log(System.Logger.Level.INFO, "Matching stopped " + budget.diagnostics());
        storage.close();
    }

    public static MatchingComposition create(RedisClient client, RedisKeyspace keyspace,
            Map<String, MatchingGroup> groups, Collection<FixedWindowPoolDefinition> definitions,
            Collection<QualifiedCountryDefinition> qualifiedDefinitions,
            Collection<PartitionedLeasePoolDefinition> leaseDefinitions) {
        return create(client, keyspace, groups, definitions, qualifiedDefinitions, leaseDefinitions, List.of());
    }

    public static MatchingComposition create(RedisClient client, RedisKeyspace keyspace,
            Map<String, MatchingGroup> groups, Collection<FixedWindowPoolDefinition> definitions,
            Collection<QualifiedCountryDefinition> qualifiedDefinitions,
            Collection<PartitionedLeasePoolDefinition> leaseDefinitions,
            Collection<TargetPoolDefinition> targetPoolDefinitions) {
        return create(client, keyspace, groups, PoolRegistrations.standard(
                definitions, qualifiedDefinitions, leaseDefinitions, targetPoolDefinitions));
    }

    public static MatchingComposition create(RedisClient client, RedisKeyspace keyspace,
            Map<String, MatchingGroup> groups, Collection<PoolRegistration> registrations) {
        var captured = List.copyOf(Objects.requireNonNull(registrations));
        var storage = new FactsIndexStore(client, keyspace, indexedPropertiesForRegistrations(groups, captured));
        return new MatchingComposition(storage, groups, System::currentTimeMillis, captured);
    }

    private static String requireNonBlank(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must be non-blank");
        }
        return value;
    }
}
