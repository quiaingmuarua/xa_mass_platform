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
import org.jspecify.annotations.Nullable;

/** Fixed and dynamically registered Pool wiring; resource construction precedes Pacer callers. */
public final class MatchingComposition implements AutoCloseable {
    private static final String GLOBAL_IDENTITY_FUNCTION = "workerId";
    private static final String DIRECT_PHONE_FUNCTION = "worker.phone";

    private final FactsIndexStore storage;
    private final NetworkEvidenceTimestamps networkEvidenceTimestamps;
    private final PlatformLeaseState platformLeases;
    private final LongSupplier clock;
    private final CandidateBudget budget = new CandidateBudget();
    private final Set<String> globalFunctions = Set.of(GLOBAL_IDENTITY_FUNCTION);
    private final PoolAssemblyContext assemblyContext;

    // Startup-immutable registrations, direct functions, and Group enablement.
    private final List<PoolRegistration> staticRegistrations;
    private final Set<String> staticPoolNames;
    private final Set<String> staticFunctionNames;
    private final Map<String, String> staticDependencies;
    private final Map<String, MatchingGroup> staticGroups;
    private final Map<String, QueryFunction> staticDirectFunctions;
    private final Map<String, Supplier<Object>> leaseMetricSuppliers;

    // Synchronized dynamic Pool registrations & live assembled instances (reused across snapshot swaps).
    private final Map<String, PoolRegistration> dynamicRegistrations = new LinkedHashMap<>();
    private final Map<String, Set<String>> dynamicGroupsByPool = new LinkedHashMap<>();
    private final Map<String, WorkerCandidatePool> livePools = new LinkedHashMap<>();
    private final Map<String, PoolRegistration.AssembledPool> liveAssembled = new LinkedHashMap<>();

    private final DefaultWorkerMatchingCatalog catalog;
    private @Nullable QualificationMetricsListener qualificationMetricsListener;
    private boolean closed;

    /** Lifecycle observer notified when Pools with {@link PoolQualificationMetrics} are added or removed. */
    public interface QualificationMetricsListener {
        void onQualificationPoolAdded(String poolName, PoolQualificationMetrics metrics);
        void onQualificationPoolRemoved(String poolName);
    }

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
            this.staticGroups = Map.copyOf(Objects.requireNonNull(groups));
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
                registration.validateGroups(this.staticGroups);
                if (registration.usesPlatformLease()) {
                    leasePoolNames.add(poolName);
                }
            }

            var enabledPools = new HashSet<String>();
            var enabledFunctions = new HashSet<String>();
            var leaseResources = new HashMap<String, Set<String>>();
            this.staticGroups.forEach((group, config) -> {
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
            this.assemblyContext = new PoolAssemblyContext() {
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
                    synchronized (propertyIndexes) {
                        return propertyIndexes.computeIfAbsent(propertyName,
                                name -> new RedisHashPropertyIndex(MatchingComposition.this.storage::commands,
                                        MatchingComposition.this.storage.keyspace(), name));
                    }
                }
            };

            var orderedStatic = captured.stream()
                    .sorted(Comparator.comparingInt(PoolRegistration::refillOrder)
                            .thenComparing(PoolRegistration::poolName))
                    .toList();

            var directFunctions = new LinkedHashMap<String, QueryFunction>();
            var leaseMetricsMap = new LinkedHashMap<String, Supplier<Object>>();
            directFunctions.put(GLOBAL_IDENTITY_FUNCTION, new IdentityQueryFunction());
            var enabledFunctionsView = Set.copyOf(enabledFunctions);

            for (var registration : orderedStatic) {
                String poolName = registration.poolName();
                if (enabledPools.contains(poolName)) {
                    var pool = new WorkerCandidatePool(this.clock, budget);
                    var assembled = assembleChecked(registration, pool);
                    livePools.put(poolName, pool);
                    liveAssembled.put(poolName, assembled);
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
                    directFunctions.putAll(assembledCompanions);
                }
            }

            if (enabledFunctionsView.contains(DIRECT_PHONE_FUNCTION)) {
                directFunctions.put(DIRECT_PHONE_FUNCTION, new PhoneQueryFunction(assemblyContext.propertyIndex("phone")));
            }

            if (!this.staticGroups.keySet().containsAll(storage.indexedGroups())) {
                throw new IllegalArgumentException("Index Group unavailable");
            }

            this.staticRegistrations = orderedStatic;
            this.staticPoolNames = Set.copyOf(poolNames);
            this.staticFunctionNames = Set.copyOf(functionNames);
            this.staticDependencies = Map.copyOf(dependencies);
            this.staticDirectFunctions = Map.copyOf(directFunctions);
            this.leaseMetricSuppliers = Map.copyOf(leaseMetricsMap);

            CatalogSnapshot initial = buildSnapshotLocked();
            this.catalog = new DefaultWorkerMatchingCatalog(budget, this.clock, initial,
                    group -> {
                        pools().values().forEach(pool -> pool.clearGroup(group));
                        storage.deleteGroup(group);
                        this.networkEvidenceTimestamps.deleteGroup(group);
                        leaseStore.deleteGroup(group);
                    },
                    (group, workerId) -> {
                        pools().values().forEach(pool -> pool.removeWorker(group, workerId));
                        storage.deleteWorker(group, workerId);
                        this.networkEvidenceTimestamps.deleteWorker(group, workerId);
                    });
        } catch (RuntimeException | Error failure) {
            try { storage.close(); }
            catch (RuntimeException closeFailure) { failure.addSuppressed(closeFailure); }
            throw failure;
        }
    }

    /**
     * Registers (or clears) a lifecycle listener for Pools exposing {@link PoolQualificationMetrics}.
     * Immediately replays all currently active startup and dynamic Pools under synchronization.
     */
    public synchronized void setQualificationMetricsListener(@Nullable QualificationMetricsListener listener) {
        this.qualificationMetricsListener = listener;
        if (listener == null) {
            return;
        }
        catalog.snapshot().qualificationMetrics().forEach((poolName, metrics) ->
                notifyQualificationAdded(listener, poolName, metrics));
    }

    /** Startup-immutable Pool names that cannot be overwritten or deleted dynamically. */
    public Set<String> staticPoolNames() {
        return staticPoolNames;
    }

    /**
     * Validates a candidate dynamic {@link PoolRegistration} against current static and dynamic
     * namespaces without mutating live snapshots or allocating a Pool.
     */
    public synchronized void validateDynamicPool(PoolRegistration registration, Set<String> enabledGroups) {
        requireOpen();
        validateDynamicLocked(registration, enabledGroups);
    }

    /**
     * Atomically registers a pure in-memory dynamic {@link PoolRegistration} for the given
     * WorkerGroups, reusing all existing live Pools without interrupting in-flight stock.
     */
    public synchronized void registerDynamicPool(PoolRegistration registration, Set<String> enabledGroups) {
        requireOpen();
        var normalizedGroups = validateDynamicLocked(registration, enabledGroups);
        String poolName = registration.poolName();
        var pool = new WorkerCandidatePool(this.clock, budget);
        PoolRegistration.AssembledPool assembled;
        try {
            assembled = assembleChecked(registration, pool);
            dynamicRegistrations.put(poolName, registration);
            dynamicGroupsByPool.put(poolName, normalizedGroups);
            livePools.put(poolName, pool);
            liveAssembled.put(poolName, assembled);
            CatalogSnapshot next = buildSnapshotLocked();
            catalog.swapSnapshot(next);
        } catch (RuntimeException | Error failure) {
            dynamicRegistrations.remove(poolName);
            dynamicGroupsByPool.remove(poolName);
            livePools.remove(poolName);
            liveAssembled.remove(poolName);
            pool.close();
            throw failure;
        }
        if (assembled.qualificationMetrics() != null && qualificationMetricsListener != null) {
            notifyQualificationAdded(qualificationMetricsListener, poolName, assembled.qualificationMetrics());
        }
    }

    /**
     * Atomically removes a previously registered dynamic Pool from live snapshots and closes its
     * {@link WorkerCandidatePool} so all resident entries are returned to {@link CandidateBudget}.
     */
    public synchronized void unregisterDynamicPool(String poolName) {
        requireOpen();
        requireNonBlank(poolName, "poolName");
        if (staticPoolNames.contains(poolName)) {
            throw new IllegalArgumentException("Cannot unregister startup Pool: " + poolName);
        }
        if (!dynamicRegistrations.containsKey(poolName)) {
            throw new IllegalArgumentException("Unknown dynamic Pool: " + poolName);
        }
        var removedReg = dynamicRegistrations.remove(poolName);
        var removedGroups = dynamicGroupsByPool.remove(poolName);
        var removedAssembled = liveAssembled.remove(poolName);
        var removedPool = livePools.remove(poolName);
        try {
            CatalogSnapshot next = buildSnapshotLocked();
            catalog.swapSnapshot(next);
        } catch (RuntimeException | Error failure) {
            dynamicRegistrations.put(poolName, removedReg);
            dynamicGroupsByPool.put(poolName, removedGroups);
            liveAssembled.put(poolName, removedAssembled);
            livePools.put(poolName, removedPool);
            throw failure;
        }
        if (removedPool != null) {
            removedPool.close();
        }
        if (removedAssembled != null && removedAssembled.qualificationMetrics() != null && qualificationMetricsListener != null) {
            notifyQualificationRemoved(qualificationMetricsListener, poolName);
        }
    }

    private Set<String> validateDynamicLocked(PoolRegistration registration, Set<String> enabledGroups) {
        Objects.requireNonNull(registration, "registration");
        String poolName = requireNonBlank(registration.poolName(), "poolName");
        Objects.requireNonNull(registration.kind(), "kind");
        if (registration.usesPlatformLease()) {
            throw new IllegalArgumentException("Dynamic Pool cannot use PlatformLeaseState: " + poolName);
        }
        var companions = Objects.requireNonNull(registration.companionFunctionPropertyIndexes(),
                "companionFunctionPropertyIndexes");
        if (!companions.isEmpty()) {
            throw new IllegalArgumentException("Dynamic Pool cannot declare companion property-index functions: " + poolName);
        }
        var declaredFunctions = Set.copyOf(Objects.requireNonNull(registration.poolFunctionNames(), "poolFunctionNames"));
        if (declaredFunctions.isEmpty()) {
            throw new IllegalArgumentException("Dynamic Pool must declare at least one QueryFunction: " + poolName);
        }
        if (staticPoolNames.contains(poolName) || dynamicRegistrations.containsKey(poolName)) {
            throw new IllegalArgumentException("duplicate or reserved Pool name: " + poolName);
        }
        var existingFunctions = new HashSet<>(staticFunctionNames);
        dynamicRegistrations.values().forEach(reg -> existingFunctions.addAll(reg.poolFunctionNames()));
        for (String fnName : declaredFunctions) {
            requireNonBlank(fnName, "poolFunctionName");
            if (!existingFunctions.add(fnName)) {
                throw new IllegalArgumentException("duplicate or reserved function name: " + fnName);
            }
        }
        Objects.requireNonNull(enabledGroups, "enabledGroups");
        if (enabledGroups.isEmpty()) {
            throw new IllegalArgumentException("Dynamic Pool " + poolName + " requires at least one WorkerGroup");
        }
        var normalizedGroups = new TreeSet<String>();
        for (String group : enabledGroups) {
            normalizedGroups.add(requireNonBlank(group, "workerGroupId"));
        }
        var previewGroups = mergedGroupsLocked(poolName, declaredFunctions, normalizedGroups);
        registration.validateGroups(previewGroups);
        return Collections.unmodifiableSet(normalizedGroups);
    }

    private PoolRegistration.AssembledPool assembleChecked(PoolRegistration registration, WorkerCandidatePool pool) {
        var assembled = Objects.requireNonNull(registration.assemble(pool, assemblyContext), "assembled pool");
        var expectedFunctions = Set.copyOf(registration.poolFunctionNames());
        if (!assembled.poolFunctions().keySet().equals(expectedFunctions)) {
            throw new IllegalArgumentException("Pool " + registration.poolName()
                    + " assembled functions " + assembled.poolFunctions().keySet()
                    + " do not match declared " + expectedFunctions);
        }
        return assembled;
    }

    private Map<String, MatchingGroup> mergedGroupsLocked(
            @org.jspecify.annotations.Nullable String previewPool,
            @org.jspecify.annotations.Nullable Set<String> previewFunctions,
            @org.jspecify.annotations.Nullable Set<String> previewGroups) {
        var poolsByGroup = new TreeMap<String, TreeSet<String>>();
        var functionsByGroup = new TreeMap<String, TreeSet<String>>();
        staticGroups.forEach((group, cfg) -> {
            poolsByGroup.put(group, new TreeSet<>(cfg.pools()));
            functionsByGroup.put(group, new TreeSet<>(cfg.functions()));
        });
        dynamicRegistrations.forEach((poolName, reg) -> {
            var fnNames = reg.poolFunctionNames();
            for (String group : dynamicGroupsByPool.getOrDefault(poolName, Set.of())) {
                poolsByGroup.computeIfAbsent(group, ignored -> new TreeSet<>()).add(poolName);
                functionsByGroup.computeIfAbsent(group, ignored -> new TreeSet<>()).addAll(fnNames);
            }
        });
        if (previewPool != null && previewFunctions != null && previewGroups != null) {
            for (String group : previewGroups) {
                poolsByGroup.computeIfAbsent(group, ignored -> new TreeSet<>()).add(previewPool);
                functionsByGroup.computeIfAbsent(group, ignored -> new TreeSet<>()).addAll(previewFunctions);
            }
        }
        var merged = new LinkedHashMap<String, MatchingGroup>();
        poolsByGroup.forEach((group, pools) -> merged.put(
                group, new MatchingGroup(pools, functionsByGroup.getOrDefault(group, new TreeSet<>()))));
        return Collections.unmodifiableMap(merged);
    }

    private CatalogSnapshot buildSnapshotLocked() {
        var mergedGroups = mergedGroupsLocked(null, null, null);
        var allRegistrations = new ArrayList<PoolRegistration>(staticRegistrations.size() + dynamicRegistrations.size());
        allRegistrations.addAll(staticRegistrations);
        allRegistrations.addAll(dynamicRegistrations.values());
        allRegistrations.sort(Comparator.comparingInt(PoolRegistration::refillOrder)
                .thenComparing(PoolRegistration::poolName));

        var pools = new LinkedHashMap<String, WorkerCandidatePool>();
        var policies = new LinkedHashMap<String, PoolRefillPolicy>();
        var functions = new LinkedHashMap<String, QueryFunction>(staticDirectFunctions);
        var dependencies = new HashMap<String, String>(staticDependencies);
        var kinds = new LinkedHashMap<String, WorkerMatchingCatalog.PoolKind>();
        var targetMeta = new LinkedHashMap<String, WorkerMatchingCatalog.TargetPoolMeta>();
        var qualMetrics = new LinkedHashMap<String, PoolQualificationMetrics>();
        var qualityThresholds = new LinkedHashMap<String, QualityThreshold>();
        var order = new ArrayList<String>();

        for (var registration : allRegistrations) {
            String poolName = registration.poolName();
            WorkerCandidatePool pool = livePools.get(poolName);
            PoolRegistration.AssembledPool assembled = liveAssembled.get(poolName);
            if (pool == null || assembled == null) continue;
            pools.put(poolName, pool);
            policies.put(poolName, assembled.policy());
            functions.putAll(assembled.poolFunctions());
            for (String fnName : registration.poolFunctionNames()) {
                dependencies.put(fnName, poolName);
            }
            kinds.put(poolName, registration.kind());
            order.add(poolName);
            if (assembled.targetPoolMeta() != null) {
                targetMeta.put(poolName, assembled.targetPoolMeta());
            }
            if (assembled.qualificationMetrics() != null) {
                qualMetrics.put(poolName, assembled.qualificationMetrics());
            }
            if (assembled.qualityThreshold() != null) {
                qualityThresholds.put(poolName, assembled.qualityThreshold());
            }
        }

        return CatalogSnapshot.build(pools, policies, functions, mergedGroups, order,
                globalFunctions, dependencies, kinds, targetMeta, qualMetrics, qualityThresholds);
    }

    private static void notifyQualificationAdded(
            QualificationMetricsListener listener, String poolName, PoolQualificationMetrics metrics) {
        try {
            listener.onQualificationPoolAdded(poolName, metrics);
        } catch (RuntimeException ignored) {
            // Metrics observer failures must never disrupt Matching Pool lifecycle.
        }
    }

    private static void notifyQualificationRemoved(QualificationMetricsListener listener, String poolName) {
        try {
            listener.onQualificationPoolRemoved(poolName);
        } catch (RuntimeException ignored) {
            // Metrics observer failures must never disrupt Matching Pool lifecycle.
        }
    }

    private void requireOpen() {
        if (closed) {
            throw new IllegalStateException("MatchingComposition is closed");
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

    public Map<String, WorkerCandidatePool> pools() { return catalog.snapshot().pools(); }
    public CandidateBudget budget() { return budget; }
    public Map<String, PoolRefillPolicy> policies() { return catalog.snapshot().policies(); }
    public Map<String, QueryFunction> functions() { return catalog.snapshot().queryFunctions(); }
    public List<String> poolOrder() { return catalog.snapshot().poolOrder(); }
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

    public Map<String, PoolQualificationMetrics> qualificationMetrics() { return catalog.snapshot().qualificationMetrics(); }

    public NetworkEvidenceTimestamps networkEvidenceTimestamps() { return networkEvidenceTimestamps; }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        System.getLogger(getClass().getName()).log(System.Logger.Level.INFO, "Matching stopped " + budget.diagnostics());
        livePools.values().forEach(WorkerCandidatePool::close);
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
