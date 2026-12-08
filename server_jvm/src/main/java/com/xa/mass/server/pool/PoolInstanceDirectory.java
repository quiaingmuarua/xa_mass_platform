package com.xa.mass.server.pool;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.xa.mass.kernel.assignment.RefillTarget;
import com.xa.mass.kernel.score.TaskScoreBandCore;
import com.xa.mass.kernel.task.TaskResourceCatalog;
import com.xa.mass.kernel.worker.WorkerResourceCatalog;
import com.xa.mass.server.assembly.controlplane.ControlPlaneDatabase;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.project.ProjectDirectory;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.worker.observation.WorkerGroupBindings;
import com.xa.mass.workermatching.MatchingComposition;
import com.xa.mass.workermatching.PoolRegistration;
import com.xa.mass.workermatching.WorkerMatchingCatalog;
import io.swagger.v3.oas.annotations.media.Schema;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * Control-plane Pool Instance directory backed by {@code control-plane.sqlite}
 * and served from an immutable volatile snapshot synchronized with {@link MatchingComposition}.
 *
 * <p>Supports runtime registration and deletion of pure in-memory {@code ANY}, {@code WINDOW},
 * {@code TARGET}, and {@code QUALITY} Pool Instances with atomic {@link WorkerMatchingCatalog} snapshot hot-swap
 * and zero SQLite I/O on request or scheduling hot paths.</p>
 */
@Service
public final class PoolInstanceDirectory {
    public static final int MAX_DYNAMIC_POOLS = 64;
    private static final int TASK_SCAN_PAGE_SIZE = 200;
    private static final int MAX_TASK_SCAN_PAGES = 20;

    private final MatchingComposition matching;
    private final SqlitePoolDirectoryStore store;
    private final WorkerGroupVerifier groupVerifier;
    private final DeleteGuard deleteGuard;
    private volatile Snapshot snapshot;

    @FunctionalInterface
    public interface WorkerGroupVerifier {
        void verifyGroupsExist(List<String> workerGroupIds);
    }

    @FunctionalInterface
    public interface DeleteGuard {
        void verifyUnused(String poolName);
    }

    @Autowired
    public PoolInstanceDirectory(
            MatchingComposition matching,
            ObjectProvider<ControlPlaneDatabase> controlPlaneProvider,
            ObjectProvider<ObjectMapper> mapperProvider,
            ObjectProvider<WorkerResourceCatalog> workerCatalogProvider,
            ObjectProvider<ProjectDirectory> projectDirectoryProvider,
            ObjectProvider<TaskScoreBandCore> taskScoreCoreProvider,
            ObjectProvider<TaskResourceCatalog> taskCatalogProvider
    ) {
        this(
                matching,
                selectStore(controlPlaneProvider.getIfAvailable(), mapperProvider.getIfAvailable()),
                defaultGroupVerifier(workerCatalogProvider),
                defaultDeleteGuard(projectDirectoryProvider, taskScoreCoreProvider, taskCatalogProvider)
        );
    }

    public PoolInstanceDirectory(
            MatchingComposition matching,
            ControlPlaneDatabase controlPlane,
            ObjectMapper mapper,
            WorkerGroupVerifier groupVerifier,
            DeleteGuard deleteGuard
    ) {
        this(matching, selectStore(controlPlane, mapper), groupVerifier, deleteGuard);
    }

    PoolInstanceDirectory(
            MatchingComposition matching,
            SqlitePoolDirectoryStore store,
            WorkerGroupVerifier groupVerifier,
            DeleteGuard deleteGuard
    ) {
        this.matching = Objects.requireNonNull(matching, "matching");
        this.store = Objects.requireNonNull(store, "store");
        this.groupVerifier = Objects.requireNonNull(groupVerifier, "groupVerifier");
        this.deleteGuard = Objects.requireNonNull(deleteGuard, "deleteGuard");
        this.snapshot = loadAndReplayStartup();
    }

    public boolean isWritable() {
        return store.isWritable();
    }

    /** Pure in-memory listing of startup and control-plane Pool Instances (zero SQLite/Redis I/O). */
    public PoolDirectoryResponse list(TaskCaller caller) {
        Objects.requireNonNull(caller, "caller").requirePermission("runtime.view");
        Snapshot current = snapshot;
        var inventory = matching.catalog().observePoolInventory();
        var views = new ArrayList<PoolInstanceView>();
        var seen = new TreeSet<String>();

        for (var def : inventory.definitions()) {
            String poolName = def.poolName();
            seen.add(poolName);
            PoolInstanceDefinition dynamic = current.definitions().get(poolName);
            if (dynamic != null) {
                views.add(toControlPlaneView(dynamic));
            } else {
                var groups = List.copyOf(matching.catalog().groupsForPool(poolName));
                String fn = def.queryFunctions().isEmpty() ? "" : def.queryFunctions().getFirst();
                views.add(new PoolInstanceView(
                        poolName,
                        formatPoolKind(def.kind()),
                        fn,
                        groups,
                        Map.of(),
                        "startup",
                        false
                ));
            }
        }
        // Include any dynamic Pool present in snapshot even if not yet listed above (defensive consistency).
        current.definitions().forEach((poolName, def) -> {
            if (seen.add(poolName)) {
                views.add(toControlPlaneView(def));
            }
        });
        return new PoolDirectoryResponse(
                DynamicPoolType.supportedNames(),
                MAX_DYNAMIC_POOLS,
                store.isWritable(),
                List.copyOf(views)
        );
    }

    /** Registers a new declarative Pool Instance in control-plane SQLite and hot-swaps Matching snapshot. */
    public synchronized PoolInstanceView create(TaskCaller caller, @Nullable CreatePoolRequest request) {
        Objects.requireNonNull(caller, "caller").requireAdmin();
        if (!store.isWritable()) {
            throw new ServerException(
                    ServerErrorCode.POOL_DIRECTORY_CONFLICT,
                    "pool.create",
                    "Pool directory is read-only; enable control-plane.sqlite to manage Pools",
                    null
            );
        }
        if (request == null) {
            throw invalid("pool.create", "Pool creation request is required", null);
        }
        Snapshot current = snapshot;
        if (current.definitions().size() >= MAX_DYNAMIC_POOLS) {
            throw new ServerException(
                    ServerErrorCode.POOL_DIRECTORY_CONFLICT,
                    "pool.create",
                    "Maximum dynamic Pool limit reached (" + MAX_DYNAMIC_POOLS + ")",
                    null
            );
        }

        PoolInstanceDefinition definition;
        PoolRegistration registration;
        try {
            definition = PoolInstanceDefinition.create(
                    request.poolName(),
                    request.type(),
                    request.functionName(),
                    request.workerGroupIds(),
                    request.spec()
            );
            registration = definition.type().compile(definition);
        } catch (IllegalArgumentException invalid) {
            throw invalid("pool.create", invalid.getMessage(), invalid);
        }

        if (matching.staticPoolNames().contains(definition.poolName())
                || current.definitions().containsKey(definition.poolName())) {
            throw new ServerException(
                    ServerErrorCode.POOL_DIRECTORY_CONFLICT,
                    "pool.create",
                    "Pool already exists or collides with a startup Pool: " + definition.poolName(),
                    null
            );
        }

        var enabledGroups = Set.copyOf(definition.workerGroupIds());
        try {
            matching.validateDynamicPool(registration, enabledGroups);
        } catch (IllegalArgumentException conflict) {
            String message = conflict.getMessage() == null ? "" : conflict.getMessage();
            if (message.contains("duplicate") || message.contains("reserved")) {
                throw new ServerException(ServerErrorCode.POOL_DIRECTORY_CONFLICT, "pool.create", message, conflict);
            }
            throw invalid("pool.create", message, conflict);
        }

        groupVerifier.verifyGroupsExist(definition.workerGroupIds());

        try {
            store.createPool(definition);
        } catch (IOException failure) {
            throw new ServerException(
                    ServerErrorCode.POOL_DIRECTORY_UNAVAILABLE,
                    "pool.create",
                    "Failed to persist Pool in control-plane SQLite",
                    failure
            );
        }

        try {
            matching.registerDynamicPool(registration, enabledGroups);
        } catch (RuntimeException failure) {
            try {
                store.deletePool(definition.poolName());
            } catch (IOException rollbackFailure) {
                failure.addSuppressed(rollbackFailure);
            }
            throw new ServerException(
                    ServerErrorCode.POOL_DIRECTORY_UNAVAILABLE,
                    "pool.create",
                    "Failed to activate Pool in MatchingComposition: " + failure.getMessage(),
                    failure
            );
        }

        var nextDefs = new LinkedHashMap<>(current.definitions());
        nextDefs.put(definition.poolName(), definition);
        this.snapshot = buildSnapshot(nextDefs);
        return toControlPlaneView(definition);
    }

    /** Deletes an unused control-plane Pool Instance (admin only, idempotent when absent). */
    public synchronized void delete(TaskCaller caller, @Nullable String poolName) {
        Objects.requireNonNull(caller, "caller").requireAdmin();
        if (!store.isWritable()) {
            throw new ServerException(
                    ServerErrorCode.POOL_DIRECTORY_CONFLICT,
                    "pool.delete",
                    "Pool directory is read-only; enable control-plane.sqlite to manage Pools",
                    null
            );
        }
        if (poolName == null || poolName.isBlank()) {
            throw invalid("pool.delete", "poolName is required", null);
        }
        String trimmed = poolName.trim();
        if (matching.staticPoolNames().contains(trimmed)) {
            throw new ServerException(
                    ServerErrorCode.POOL_DIRECTORY_CONFLICT,
                    "pool.delete",
                    "Startup Pool cannot be deleted via API: " + trimmed,
                    null
            );
        }
        Snapshot current = snapshot;
        if (!current.definitions().containsKey(trimmed)) {
            return;
        }

        deleteGuard.verifyUnused(trimmed);

        try {
            store.deletePool(trimmed);
        } catch (IOException failure) {
            throw new ServerException(
                    ServerErrorCode.POOL_DIRECTORY_UNAVAILABLE,
                    "pool.delete",
                    "Failed to delete Pool from control-plane SQLite",
                    failure
            );
        }

        matching.unregisterDynamicPool(trimmed);

        var nextDefs = new LinkedHashMap<>(current.definitions());
        nextDefs.remove(trimmed);
        this.snapshot = buildSnapshot(nextDefs);
    }

    /** Dynamic Pool names currently binding the named WorkerGroup (pure in-memory). */
    public List<String> poolsForWorkerGroup(String workerGroupId) {
        if (workerGroupId == null || workerGroupId.isBlank()) {
            return List.of();
        }
        return snapshot.poolsByGroup().getOrDefault(workerGroupId, List.of());
    }

    /** Window metadata for a dynamic WINDOW Pool on a given WorkerGroup, if present. */
    public WorkerGroupBindings.@Nullable WindowPool windowView(String workerGroupId, String poolName) {
        var perGroup = snapshot.windowViewsByGroup().get(workerGroupId);
        return perGroup == null ? null : perGroup.get(poolName);
    }

    /** Target metadata for a dynamic TARGET Pool on a given WorkerGroup, if present. */
    public WorkerGroupBindings.@Nullable TargetPoolView targetView(String workerGroupId, String poolName) {
        var perGroup = snapshot.targetViewsByGroup().get(workerGroupId);
        return perGroup == null ? null : perGroup.get(poolName);
    }

    private Snapshot loadAndReplayStartup() {
        List<PoolInstanceDefinition> loaded;
        try {
            loaded = store.loadAll();
        } catch (IOException failure) {
            throw new UncheckedIOException("Failed to load control-plane pools from SQLite", failure);
        }
        var defs = new LinkedHashMap<String, PoolInstanceDefinition>();
        for (PoolInstanceDefinition def : loaded) {
            PoolRegistration reg = def.type().compile(def);
            matching.registerDynamicPool(reg, Set.copyOf(def.workerGroupIds()));
            defs.put(def.poolName(), def);
        }
        return buildSnapshot(defs);
    }

    private static Snapshot buildSnapshot(Map<String, PoolInstanceDefinition> definitions) {
        var poolsByGroup = new TreeMap<String, TreeSet<String>>();
        var windowsByGroup = new TreeMap<String, Map<String, WorkerGroupBindings.WindowPool>>();
        var targetsByGroup = new TreeMap<String, Map<String, WorkerGroupBindings.TargetPoolView>>();

        definitions.forEach((poolName, def) -> {
            for (String group : def.workerGroupIds()) {
                poolsByGroup.computeIfAbsent(group, ignored -> new TreeSet<>()).add(poolName);
            }
            if (def.type() == DynamicPoolType.WINDOW) {
                var cfg = DynamicPoolType.parseWindowConfig(def.spec(), def.workerGroupIds());
                cfg.limitsByGroup().forEach((group, limit) -> windowsByGroup
                        .computeIfAbsent(group, ignored -> new LinkedHashMap<>())
                        .put(poolName, new WorkerGroupBindings.WindowPool(
                                poolName,
                                def.functionName(),
                                cfg.timestampProperty(),
                                cfg.countProperty(),
                                limit.windowMillis(),
                                limit.maxCount(),
                                new WorkerGroupBindings.Feedback("worker.assigned", List.of())
                        )));
            } else if (def.type() == DynamicPoolType.TARGET) {
                var cfg = DynamicPoolType.parseTargetConfig(def.spec(), def.workerGroupIds());
                var dimViews = cfg.dimensions().stream()
                        .map(d -> new WorkerGroupBindings.TargetPoolDimension(
                                d.name(), d.source().name().toLowerCase(Locale.ROOT), d.propertyKey(), d.required()))
                        .toList();
                for (String group : def.workerGroupIds()) {
                    WorkerGroupBindings.TargetPoolWindow windowView = null;
                    if (cfg.windowConfig() != null) {
                        var limit = cfg.windowConfig().limitsByGroup().get(group);
                        if (limit != null) {
                            windowView = new WorkerGroupBindings.TargetPoolWindow(
                                    cfg.windowConfig().timestampProperty(),
                                    cfg.windowConfig().countProperty(),
                                    limit.windowMillis(),
                                    limit.maxCount()
                            );
                        }
                    }
                    targetsByGroup.computeIfAbsent(group, ignored -> new LinkedHashMap<>())
                            .put(poolName, new WorkerGroupBindings.TargetPoolView(
                                    poolName, def.functionName(), dimViews, windowView, cfg.cooldownUntilProperty()));
                }
            }
        });

        var immutableGroups = new LinkedHashMap<String, List<String>>();
        poolsByGroup.forEach((g, set) -> immutableGroups.put(g, List.copyOf(set)));

        var immutableWindows = new LinkedHashMap<String, Map<String, WorkerGroupBindings.WindowPool>>();
        windowsByGroup.forEach((g, m) -> immutableWindows.put(g, Collections.unmodifiableMap(m)));

        var immutableTargets = new LinkedHashMap<String, Map<String, WorkerGroupBindings.TargetPoolView>>();
        targetsByGroup.forEach((g, m) -> immutableTargets.put(g, Collections.unmodifiableMap(m)));

        return new Snapshot(
                Collections.unmodifiableMap(new LinkedHashMap<>(definitions)),
                Collections.unmodifiableMap(immutableGroups),
                Collections.unmodifiableMap(immutableWindows),
                Collections.unmodifiableMap(immutableTargets)
        );
    }

    private static SqlitePoolDirectoryStore selectStore(
            @Nullable ControlPlaneDatabase database,
            @Nullable ObjectMapper mapper
    ) {
        if (database == null || !database.isEnabled()) {
            return SqlitePoolDirectoryStore.readOnly();
        }
        return SqlitePoolDirectoryStore.backedBy(database, mapper != null ? mapper : new ObjectMapper());
    }

    private static WorkerGroupVerifier defaultGroupVerifier(ObjectProvider<WorkerResourceCatalog> provider) {
        return workerGroupIds -> {
            WorkerResourceCatalog workers = provider.getIfAvailable();
            if (workers == null) {
                return;
            }
            try {
                for (int offset = 0; offset < workerGroupIds.size(); offset += 100) {
                    var batch = workerGroupIds.subList(offset, Math.min(offset + 100, workerGroupIds.size()));
                    var descriptors = workers.getWorkerGroupDescriptors(batch);
                    for (String groupId : batch) {
                        if (descriptors == null || descriptors.get(groupId) == null) {
                            throw invalid("pool.create", "WorkerGroup was not found: " + groupId, null);
                        }
                    }
                }
            } catch (ServerException error) {
                throw error;
            } catch (RuntimeException error) {
                throw new ServerException(
                        ServerErrorCode.POOL_DIRECTORY_UNAVAILABLE,
                        "pool.create",
                        "Failed to verify WorkerGroups before creating Pool",
                        error
                );
            }
        };
    }

    private static DeleteGuard defaultDeleteGuard(
            ObjectProvider<ProjectDirectory> projectsProvider,
            ObjectProvider<TaskScoreBandCore> taskScoreCoreProvider,
            ObjectProvider<TaskResourceCatalog> taskCatalogProvider
    ) {
        return poolName -> {
            ProjectDirectory projects = projectsProvider.getIfAvailable();
            if (projects != null) {
                for (var project : projects.projects().values()) {
                    for (var binding : project.poolBindings()) {
                        if (poolName.equals(binding.poolName())) {
                            throw new ServerException(
                                    ServerErrorCode.POOL_IN_USE,
                                    "pool.delete",
                                    "Pool " + poolName + " is still bound by Project " + project.projectId(),
                                    null
                            );
                        }
                    }
                }
            }
            TaskScoreBandCore scoreCore = taskScoreCoreProvider.getIfAvailable();
            TaskResourceCatalog taskCatalog = taskCatalogProvider.getIfAvailable();
            if (scoreCore != null && taskCatalog != null) {
                try {
                    String cursor = "0";
                    for (int page = 0; page < MAX_TASK_SCAN_PAGES; page++) {
                        var scanned = scoreCore.scanNonTerminalTasks(cursor, TASK_SCAN_PAGE_SIZE);
                        var ids = scanned.tasks().stream().map(TaskScoreBandCore.TaskScoreState::taskId).toList();
                        for (int offset = 0; offset < ids.size(); offset += 100) {
                            var batch = ids.subList(offset, Math.min(offset + 100, ids.size()));
                            var descriptors = taskCatalog.loadTaskAllocationDescriptors(batch);
                            for (var entry : descriptors.entrySet()) {
                                var descriptor = entry.getValue();
                                if (descriptor == null) continue;
                                for (RefillTarget refill : descriptor.refill()) {
                                    if (poolName.equals(refill.poolName())) {
                                        throw new ServerException(
                                                ServerErrorCode.POOL_IN_USE,
                                                "pool.delete",
                                                "Pool " + poolName + " is still referenced by active Task " + entry.getKey(),
                                                null
                                        );
                                    }
                                }
                            }
                        }
                        cursor = scanned.nextCursor();
                        if ("0".equals(cursor)) {
                            return;
                        }
                    }
                    // Fail closed if active task scan exceeded bounded pages.
                    throw new ServerException(
                            ServerErrorCode.POOL_DIRECTORY_UNAVAILABLE,
                            "pool.delete",
                            "Active Task scan exceeded page limit while verifying Pool deletion safety",
                            null
                    );
                } catch (ServerException error) {
                    throw error;
                } catch (RuntimeException error) {
                    throw new ServerException(
                            ServerErrorCode.POOL_DIRECTORY_UNAVAILABLE,
                            "pool.delete",
                            "Failed to verify active Tasks before deleting Pool",
                            error
                    );
                }
            }
        };
    }

    private static PoolInstanceView toControlPlaneView(PoolInstanceDefinition def) {
        return new PoolInstanceView(
                def.poolName(),
                def.type().name(),
                def.functionName(),
                def.workerGroupIds(),
                def.spec(),
                "control_plane",
                true
        );
    }

    private static String formatPoolKind(WorkerMatchingCatalog.PoolKind kind) {
        return switch (kind) {
            case BUILTIN -> "BUILTIN";
            case FIXED_WINDOW -> "WINDOW";
            case TARGET_POOL -> "TARGET";
            case QUALITY -> "QUALITY";
            case PARTITIONED_LEASE -> "PARTITIONED_LEASE";
            case QUALIFIED_COUNTRY -> "QUALIFIED_COUNTRY";
        };
    }

    private static ServerException invalid(String operation, @Nullable String message, @Nullable Throwable cause) {
        return new ServerException(ServerErrorCode.INVALID_POOL_REQUEST, operation, message, cause);
    }

    private record Snapshot(
            Map<String, PoolInstanceDefinition> definitions,
            Map<String, List<String>> poolsByGroup,
            Map<String, Map<String, WorkerGroupBindings.WindowPool>> windowViewsByGroup,
            Map<String, Map<String, WorkerGroupBindings.TargetPoolView>> targetViewsByGroup
    ) {}

    public record PoolInstanceView(
            String poolName,
            String type,
            String functionName,
            List<String> workerGroupIds,
            Map<String, Object> spec,
            String source,
            boolean deletable
    ) {
        public PoolInstanceView {
            workerGroupIds = List.copyOf(workerGroupIds);
            spec = Map.copyOf(spec);
        }
    }

    public record PoolDirectoryResponse(
            List<String> supportedTypes,
            int maxDynamicPools,
            boolean writable,
            List<PoolInstanceView> pools
    ) {
        public PoolDirectoryResponse {
            supportedTypes = List.copyOf(supportedTypes);
            pools = List.copyOf(pools);
        }
    }

    @Schema(description = "Request to register a declarative Pool Instance (ANY, WINDOW, TARGET, or QUALITY)")
    public static final class CreatePoolRequest {
        private @Nullable String poolName;
        private @Nullable String type;
        private @Nullable String functionName;
        private @Nullable List<String> workerGroupIds;
        private @Nullable Map<String, Object> spec;

        public CreatePoolRequest() {}

        public CreatePoolRequest(
                @Nullable String poolName,
                @Nullable String type,
                @Nullable String functionName,
                @Nullable List<String> workerGroupIds,
                @Nullable Map<String, Object> spec
        ) {
            this.poolName = poolName;
            this.type = type;
            this.functionName = functionName;
            this.workerGroupIds = workerGroupIds;
            this.spec = spec;
        }

        public @Nullable String poolName() { return poolName; }
        public void setPoolName(@Nullable String poolName) { this.poolName = poolName; }
        public @Nullable String type() { return type; }
        public void setType(@Nullable String type) { this.type = type; }
        public @Nullable String functionName() { return functionName; }
        public void setFunctionName(@Nullable String functionName) { this.functionName = functionName; }
        public @Nullable List<String> workerGroupIds() { return workerGroupIds; }
        public void setWorkerGroupIds(@Nullable List<String> workerGroupIds) { this.workerGroupIds = workerGroupIds; }
        public @Nullable Map<String, Object> spec() { return spec; }
        public void setSpec(@Nullable Map<String, Object> spec) { this.spec = spec; }

        @JsonAnySetter
        void rejectUnknown(String name, Object value) {
            throw new IllegalArgumentException("Unknown CreatePoolRequest field: " + name);
        }
    }
}
