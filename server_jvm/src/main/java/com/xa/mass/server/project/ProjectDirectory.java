package com.xa.mass.server.project;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.xa.mass.server.assembly.controlplane.ControlPlaneDatabase;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.pool.PoolInstanceDirectory;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.task.directory.TaskDirectory;
import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.workermatching.WorkerMatchingCatalog;
import io.swagger.v3.oas.annotations.media.Schema;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * Project resource directory served from an immutable volatile in-memory snapshot.
 *
 * <p>Resolves Pool-first bindings ({@code poolBindings}) and unpooled Targeted scheduling bindings
 * ({@code targetedBindings}) against the current {@link WorkerMatchingCatalog} with zero Redis
 * or SQLite I/O on request hot paths. When {@code xa.mass.control-plane.database-path} is enabled,
 * non-exclusive host Projects are bootstrapped once into {@code control-plane.sqlite} and can be
 * created, updated, or deleted by administrators at runtime; module-contributed Scenario Beans
 * remain read-only on HTTP APIs.</p>
 */
@Service
public final class ProjectDirectory {
    private static final String PREFIX = "xa.mass.project-assembly.";
    private static final Pattern PROJECT_ID_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,63}$");
    private static final Pattern ALLOWED_PROPERTY_KEY = Pattern.compile(
            "^xa\\.mass\\.project-assembly\\.projects(?:\\[\\d+\\]\\.(?:"
                    + "project-id|projectId|exclusive-input-owner|exclusiveInputOwner"
                    + "|pool-bindings(?:\\[\\d+\\]\\.(?:pool-name|poolName|all-pool-groups|allPoolGroups|worker-group-ids(?:\\[\\d+\\])?|workerGroupIds(?:\\[\\d+\\])?))?"
                    + "|poolBindings(?:\\[\\d+\\]\\.(?:pool-name|poolName|all-pool-groups|allPoolGroups|worker-group-ids(?:\\[\\d+\\])?|workerGroupIds(?:\\[\\d+\\])?))?"
                    + "|targeted-bindings(?:\\[\\d+\\]\\.(?:worker-group-ids(?:\\[\\d+\\])?|workerGroupIds(?:\\[\\d+\\])?|functions(?:\\[\\d+\\])?))?"
                    + "|targetedBindings(?:\\[\\d+\\]\\.(?:worker-group-ids(?:\\[\\d+\\])?|workerGroupIds(?:\\[\\d+\\])?|functions(?:\\[\\d+\\])?))?"
                    + "))?$");

    /** Reserved application groups have a single input owner, including after directory edits. */
    public record ServiceGroup(String projectId, String group, String event) {}
    private List<ServiceGroup> dedicated = List.of();

    @Autowired(required = false)
    void reserveGroups(List<ServiceGroup> declarations) {
        dedicated = List.copyOf(declarations);
        snapshot.projects.values().forEach(this::checkGroups);
    }

    private ProjectView checkGroups(ProjectView view) {
        for (var binding : dedicated) {
            if (view.allowsWorkerGroup(binding.group()) && (!binding.projectId().equals(view.projectId())
                    || !binding.projectId().equals(snapshot.inputOwners.get(view.projectId()))))
                throw new IllegalArgumentException("Reserved service WorkerGroup");
        }
        return view;
    }

    private volatile Snapshot snapshot;
    private final @Nullable WorkerMatchingCatalog matching;
    private final ProjectDirectoryStore store;
    private final DeleteGuard deleteGuard;

    @FunctionalInterface
    public interface DeleteGuard {
        void verifyUnused(String projectId);
    }

    @Autowired
    public ProjectDirectory(
            ProjectAssemblyProperties properties,
            List<ProjectDefinition> declarations,
            ObjectProvider<WorkerMatchingCatalog> matchingProvider,
            ObjectProvider<PoolInstanceDirectory> poolDirectoryProvider,
            ObjectProvider<ConfigurableEnvironment> environmentProvider,
            ObjectProvider<ControlPlaneDatabase> controlPlaneProvider,
            ObjectProvider<ObjectMapper> mapperProvider,
            ObjectProvider<UserDirectory> usersProvider,
            ObjectProvider<TaskDirectory> tasksProvider) {
        this(properties, declarations, matchingAfterPoolReplay(matchingProvider, poolDirectoryProvider),
                validateKeysAndSelectStore(
                        environmentProvider.getIfAvailable(),
                        controlPlaneProvider.getIfAvailable(),
                        mapperProvider.getIfAvailable()),
                defaultDeleteGuard(usersProvider, tasksProvider));
    }

    private static @Nullable WorkerMatchingCatalog matchingAfterPoolReplay(
            ObjectProvider<WorkerMatchingCatalog> matchingProvider,
            ObjectProvider<PoolInstanceDirectory> poolDirectoryProvider) {
        // Ensure persisted control-plane Pools are registered in Matching before resolving Project poolBindings.
        poolDirectoryProvider.getIfAvailable();
        return matchingProvider.getIfAvailable();
    }

    public ProjectDirectory(ProjectAssemblyProperties properties, List<ProjectDefinition> declarations) {
        this(properties, declarations, (WorkerMatchingCatalog) null, ProjectDirectoryStore.readOnly(), id -> {});
    }

    public ProjectDirectory(
            ProjectAssemblyProperties properties,
            List<ProjectDefinition> declarations,
            @Nullable WorkerMatchingCatalog matching) {
        this(properties, declarations, matching, ProjectDirectoryStore.readOnly(), id -> {});
    }

    /** Control-plane SQLite persisted directory, bootstrapping once from host declarations. */
    public ProjectDirectory(
            ProjectAssemblyProperties properties,
            List<ProjectDefinition> declarations,
            @Nullable WorkerMatchingCatalog matching,
            ControlPlaneDatabase controlPlane,
            ObjectMapper mapper) {
        this(properties, declarations, matching, sqliteStore(controlPlane, mapper), id -> {});
    }

    /** Control-plane SQLite persisted directory with explicit pre-delete verification guard. */
    public ProjectDirectory(
            ProjectAssemblyProperties properties,
            List<ProjectDefinition> declarations,
            @Nullable WorkerMatchingCatalog matching,
            ControlPlaneDatabase controlPlane,
            ObjectMapper mapper,
            DeleteGuard deleteGuard) {
        this(properties, declarations, matching, sqliteStore(controlPlane, mapper), deleteGuard);
    }

    /** Package-local primary constructor used by public factories and persistence fault proofs. */
    ProjectDirectory(
            ProjectAssemblyProperties properties,
            List<ProjectDefinition> declarations,
            @Nullable WorkerMatchingCatalog matching,
            ProjectDirectoryStore store) {
        this(properties, declarations, matching, store, id -> {});
    }

    ProjectDirectory(
            ProjectAssemblyProperties properties,
            List<ProjectDefinition> declarations,
            @Nullable WorkerMatchingCatalog matching,
            ProjectDirectoryStore store,
            DeleteGuard deleteGuard) {
        this.matching = matching;
        this.store = Objects.requireNonNull(store, "store");
        this.deleteGuard = Objects.requireNonNull(deleteGuard, "deleteGuard");
        var moduleDeclarations = declarations.stream()
                .sorted(Comparator.comparing(ProjectDefinition::projectId))
                .toList();
        var hostSource = store.isWritable() ? ProjectSource.CONTROL_PLANE : ProjectSource.CONFIG;
        var built = new Snapshot[1];
        try {
            store.load(properties.projects(), hostDefinitions -> {
                built[0] = buildSnapshot(hostDefinitions, hostSource, moduleDeclarations, matching);
                return hostDefinitions;
            });
        } catch (IOException failure) {
            throw new UncheckedIOException("Failed to initialize Project directory", failure);
        }
        this.snapshot = Objects.requireNonNull(built[0], "Project directory store did not build a snapshot");
    }

    public Map<String, ProjectView> projects() {
        return snapshot.projects();
    }

    public boolean isWritable() {
        return store.isWritable();
    }

    public @Nullable String sourceOf(String projectId) {
        ProjectSource source = snapshot.sources().get(projectId);
        return source == null ? null : source.wireValue();
    }

    public boolean isEditable(String projectId) {
        Snapshot current = snapshot;
        return store.isWritable()
                && current.sources().get(projectId) == ProjectSource.CONTROL_PLANE
                && !current.inputOwners().containsKey(projectId);
    }

    public @Nullable String exclusiveInputOwner(String projectId) {
        return snapshot.inputOwners().get(projectId);
    }

    public void requireInputOwner(String projectId, String inputOwner) {
        require(projectId);
        Snapshot current = snapshot;
        if (current.inputOwners().containsKey(projectId) && !current.inputOwners().get(projectId).equals(inputOwner)) {
            throw new ServerException(ServerErrorCode.TASK_ACCESS_DENIED,
                    "project.inputOwner", "Project requires its business input entry", null);
        }
    }

    public ProjectView require(String projectId) {
        var project = snapshot.projects().get(projectId);
        if (project == null) {
            throw new ServerException(ServerErrorCode.INVALID_TASK_DATA_REQUEST,
                    "project.require", "Project is not configured", null);
        }
        return project;
    }

    public void requireWorkerGroup(String projectId, String workerGroupId) {
        if (workerGroupId == null || workerGroupId.isBlank() || !require(projectId).allowsWorkerGroup(workerGroupId)) {
            throw new ServerException(ServerErrorCode.INVALID_TASK_DATA_REQUEST,
                    "project.requireWorkerGroup", "WorkerGroup is not declared by Project", null);
        }
    }

    public void requirePool(String projectId, String workerGroupId, String poolName) {
        requireWorkerGroup(projectId, workerGroupId);
        if (poolName == null || poolName.isBlank() || !require(projectId).allowsPool(workerGroupId, poolName)) {
            throw new ServerException(ServerErrorCode.INVALID_TASK_DATA_REQUEST,
                    "project.requirePool",
                    "Pool " + poolName + " on WorkerGroup " + workerGroupId + " is not authorized by Project " + projectId,
                    null);
        }
    }

    public void requireTargetedAccess(String projectId, String workerGroupId) {
        requireWorkerGroup(projectId, workerGroupId);
        if (!require(projectId).allowsTargetedAccess(workerGroupId)) {
            throw new ServerException(ServerErrorCode.INVALID_TASK_DATA_REQUEST,
                    "project.requireTargetedAccess",
                    "Unpooled targeted scheduling on WorkerGroup " + workerGroupId + " is not authorized by Project " + projectId,
                    null);
        }
    }

    public void requireTargetedFunction(String projectId, String workerGroupId, String functionName) {
        requireWorkerGroup(projectId, workerGroupId);
        if (functionName == null || functionName.isBlank()
                || !require(projectId).allowsTargetedFunction(workerGroupId, functionName)) {
            throw new ServerException(ServerErrorCode.INVALID_TASK_DATA_REQUEST,
                    "project.requireTargetedFunction",
                    "Targeted function " + functionName + " on WorkerGroup " + workerGroupId
                            + " is not authorized by Project " + projectId,
                    null);
        }
    }

    /** Creates a new non-exclusive control-plane Project (admin only, SQLite-backed). */
    public synchronized ProjectView create(TaskCaller caller, @Nullable CreateProjectRequest request) {
        Objects.requireNonNull(caller, "caller").requireAdmin();
        if (!store.isWritable()) {
            throw new ServerException(ServerErrorCode.PROJECT_DIRECTORY_CONFLICT,
                    "project.create", "Project directory is read-only; enable control-plane.sqlite to manage Projects", null);
        }
        if (request == null) {
            throw invalidProject("project.create", "Project creation request is required", null);
        }
        String projectId = validateProjectId(request.projectId(), "project.create");
        Snapshot current = snapshot;
        if (current.projects().containsKey(projectId)) {
            throw new ServerException(ServerErrorCode.PROJECT_DIRECTORY_CONFLICT,
                    "project.create", "Project already exists: " + projectId, null);
        }
        ProjectDefinition definition = toDefinition(projectId, request.poolBindings(), request.targetedBindings(), "project.create");
        ProjectView resolved = resolveForMutation(definition, "project.create");
        try {
            store.createProject(definition);
        } catch (IOException failure) {
            throw new ServerException(ServerErrorCode.PROJECT_DIRECTORY_UNAVAILABLE,
                    "project.create", "Failed to persist Project in control-plane SQLite", failure);
        }
        var nextProjects = new LinkedHashMap<>(current.projects());
        nextProjects.put(projectId, resolved);
        var nextSources = new LinkedHashMap<>(current.sources());
        nextSources.put(projectId, ProjectSource.CONTROL_PLANE);
        snapshot = new Snapshot(
                Collections.unmodifiableMap(nextProjects),
                Collections.unmodifiableMap(nextSources),
                current.inputOwners());
        return resolved;
    }

    /** Replaces Pool and Targeted bindings for an editable control-plane Project (admin only). */
    public synchronized ProjectView update(TaskCaller caller, String projectId, @Nullable UpdateProjectRequest request) {
        Objects.requireNonNull(caller, "caller").requireAdmin();
        if (!store.isWritable()) {
            throw new ServerException(ServerErrorCode.PROJECT_DIRECTORY_CONFLICT,
                    "project.update", "Project directory is read-only; enable control-plane.sqlite to manage Projects", null);
        }
        if (projectId == null || projectId.isBlank() || request == null) {
            throw invalidProject("project.update", "Project ID and binding update request are required", null);
        }
        Snapshot current = snapshot;
        if (!current.projects().containsKey(projectId)) {
            throw invalidProject("project.update", "Project was not found: " + projectId, null);
        }
        if (!isEditable(projectId)) {
            throw new ServerException(ServerErrorCode.PROJECT_DIRECTORY_CONFLICT,
                    "project.update", "Project is managed by a Scenario module or exclusive owner and cannot be edited here", null);
        }
        ProjectDefinition definition = toDefinition(projectId, request.poolBindings(), request.targetedBindings(), "project.update");
        ProjectView resolved = resolveForMutation(definition, "project.update");
        try {
            store.updateProject(definition);
        } catch (IOException failure) {
            throw new ServerException(ServerErrorCode.PROJECT_DIRECTORY_UNAVAILABLE,
                    "project.update", "Failed to update Project in control-plane SQLite", failure);
        }
        var nextProjects = new LinkedHashMap<>(current.projects());
        nextProjects.put(projectId, resolved);
        snapshot = new Snapshot(
                Collections.unmodifiableMap(nextProjects),
                current.sources(),
                current.inputOwners());
        return resolved;
    }

    /** Deletes an unused editable control-plane Project (admin only, idempotent when absent). */
    public synchronized void delete(TaskCaller caller, String projectId) {
        Objects.requireNonNull(caller, "caller").requireAdmin();
        if (!store.isWritable()) {
            throw new ServerException(ServerErrorCode.PROJECT_DIRECTORY_CONFLICT,
                    "project.delete", "Project directory is read-only; enable control-plane.sqlite to manage Projects", null);
        }
        if (projectId == null || projectId.isBlank()) {
            throw invalidProject("project.delete", "Project ID is required", null);
        }
        Snapshot current = snapshot;
        if (!current.projects().containsKey(projectId)) {
            return;
        }
        if (!isEditable(projectId)) {
            throw new ServerException(ServerErrorCode.PROJECT_DIRECTORY_CONFLICT,
                    "project.delete", "Project is managed by a Scenario module or exclusive owner and cannot be deleted", null);
        }
        deleteGuard.verifyUnused(projectId);
        try {
            store.deleteProject(projectId);
        } catch (IOException failure) {
            throw new ServerException(ServerErrorCode.PROJECT_DIRECTORY_UNAVAILABLE,
                    "project.delete", "Failed to delete Project from control-plane SQLite", failure);
        }
        var nextProjects = new LinkedHashMap<>(current.projects());
        nextProjects.remove(projectId);
        var nextSources = new LinkedHashMap<>(current.sources());
        nextSources.remove(projectId);
        snapshot = new Snapshot(
                Collections.unmodifiableMap(nextProjects),
                Collections.unmodifiableMap(nextSources),
                current.inputOwners());
    }

    private static DeleteGuard defaultDeleteGuard(
            ObjectProvider<UserDirectory> usersProvider,
            ObjectProvider<TaskDirectory> tasksProvider) {
        return projectId -> {
            UserDirectory users = usersProvider.getIfAvailable();
            if (users != null && users.hasExplicitProjectGrant(projectId)) {
                throw new ServerException(ServerErrorCode.PROJECT_HAS_GRANTS, "project.delete", null, null);
            }
            TaskDirectory tasks = tasksProvider.getIfAvailable();
            if (tasks != null && tasks.hasTasks(projectId)) {
                throw new ServerException(ServerErrorCode.PROJECT_HAS_TASKS, "project.delete", null, null);
            }
        };
    }

    /** Atomically replaces resolved Pool and Targeted bindings for an exclusive-owner Scenario Project. */
    public synchronized void replaceProjectBindings(
            String projectId,
            String expectedInputOwner,
            List<ProjectDefinition.PoolBinding> poolBindings,
            List<ProjectDefinition.TargetedBinding> targetedBindings) {
        require(projectId);
        Snapshot current = snapshot;
        if (expectedInputOwner == null || !expectedInputOwner.equals(current.inputOwners().get(projectId))) {
            throw new ServerException(ServerErrorCode.TASK_ACCESS_DENIED,
                    "project.replaceBindings", "Caller does not own Project declarations", null);
        }
        var validated = new ProjectDefinition(projectId, poolBindings, targetedBindings, expectedInputOwner);
        var resolved = resolve(validated, matching);
        var updated = new LinkedHashMap<>(current.projects());
        updated.put(projectId, resolved);
        snapshot = new Snapshot(
                Collections.unmodifiableMap(updated),
                current.sources(),
                current.inputOwners());
    }

    private static ProjectDirectoryStore validateKeysAndSelectStore(
            @Nullable ConfigurableEnvironment environment,
            @Nullable ControlPlaneDatabase controlPlane,
            @Nullable ObjectMapper mapper) {
        validatePropertyKeys(environment);
        if (controlPlane != null && controlPlane.isEnabled()) {
            return new SqliteProjectDirectoryStore(controlPlane, mapper != null ? mapper : new ObjectMapper());
        }
        return ProjectDirectoryStore.readOnly();
    }

    private static ProjectDirectoryStore sqliteStore(ControlPlaneDatabase controlPlane, ObjectMapper mapper) {
        Objects.requireNonNull(controlPlane, "controlPlane");
        if (!controlPlane.isEnabled()) {
            throw new IllegalArgumentException("Control-plane database must be enabled for SQLite ProjectDirectory");
        }
        return new SqliteProjectDirectoryStore(controlPlane, Objects.requireNonNull(mapper, "mapper"));
    }

    private static Snapshot buildSnapshot(
            List<ProjectDefinition> hostDefinitions,
            ProjectSource hostSource,
            List<ProjectDefinition> moduleDeclarations,
            @Nullable WorkerMatchingCatalog matching) {
        var result = new LinkedHashMap<String, ProjectView>();
        var sources = new LinkedHashMap<String, ProjectSource>();
        var owners = new LinkedHashMap<String, String>();
        addDeclarations(hostDefinitions, hostSource, matching, result, sources, owners);
        addDeclarations(moduleDeclarations, ProjectSource.MODULE, matching, result, sources, owners);
        return new Snapshot(
                Collections.unmodifiableMap(result),
                Collections.unmodifiableMap(sources),
                Map.copyOf(owners));
    }

    private static void addDeclarations(
            List<ProjectDefinition> definitions,
            ProjectSource source,
            @Nullable WorkerMatchingCatalog matching,
            Map<String, ProjectView> result,
            Map<String, ProjectSource> sources,
            Map<String, String> owners) {
        for (var project : definitions) {
            if (project.exclusiveInputOwner() != null) {
                owners.put(project.projectId(), project.exclusiveInputOwner());
            }
            if (result.putIfAbsent(project.projectId(), resolve(project, matching)) != null) {
                throw new IllegalArgumentException("Duplicate Project ID across startup declarations: " + project.projectId());
            }
            sources.put(project.projectId(), source);
        }
    }

    private static String validateProjectId(@Nullable String projectId, String operation) {
        if (projectId == null || !PROJECT_ID_PATTERN.matcher(projectId).matches()) {
            throw invalidProject(operation,
                    "projectId must match ^[a-z0-9][a-z0-9_-]{0,63}$ without leading/trailing whitespace", null);
        }
        if ("default".equals(projectId)) {
            throw invalidProject(operation, "Project ID 'default' is retired", null);
        }
        return projectId;
    }

    private static ProjectDefinition toDefinition(
            String projectId,
            @Nullable List<PoolBindingInput> poolInputs,
            @Nullable List<TargetedBindingInput> targetedInputs,
            String operation) {
        try {
            var pools = new ArrayList<ProjectDefinition.PoolBinding>();
            if (poolInputs != null) {
                for (PoolBindingInput input : poolInputs) {
                    if (input == null) {
                        throw new IllegalArgumentException("PoolBinding entry must not be null");
                    }
                    pools.add(new ProjectDefinition.PoolBinding(
                            input.poolName(),
                            input.workerGroupIds() == null ? List.of() : input.workerGroupIds(),
                            input.allPoolGroups()));
                }
            }
            var targeted = new ArrayList<ProjectDefinition.TargetedBinding>();
            if (targetedInputs != null) {
                for (TargetedBindingInput input : targetedInputs) {
                    if (input == null) {
                        throw new IllegalArgumentException("TargetedBinding entry must not be null");
                    }
                    targeted.add(new ProjectDefinition.TargetedBinding(
                            input.workerGroupIds() == null ? List.of() : input.workerGroupIds(),
                            input.functions() == null ? List.of() : input.functions()));
                }
            }
            return new ProjectDefinition(projectId, pools, targeted, null);
        } catch (IllegalArgumentException invalid) {
            throw invalidProject(operation, invalid.getMessage(), invalid);
        }
    }

    private ProjectView resolveForMutation(ProjectDefinition definition, String operation) {
        try {
            return checkGroups(resolve(definition, matching));
        } catch (IllegalArgumentException | IllegalStateException invalid) {
            throw invalidProject(operation, invalid.getMessage(), invalid);
        }
    }

    private static ServerException invalidProject(String operation, @Nullable String message, @Nullable Throwable cause) {
        return new ServerException(ServerErrorCode.INVALID_PROJECT_REQUEST, operation, message, cause);
    }

    private static ProjectView resolve(ProjectDefinition definition, @Nullable WorkerMatchingCatalog matching) {
        var resolvedPools = new ArrayList<PoolBindingView>();
        var allGroups = new LinkedHashSet<String>();
        for (var binding : definition.poolBindings()) {
            List<String> groups;
            if (binding.allPoolGroups()) {
                if (matching == null) {
                    throw new IllegalStateException("Project " + definition.projectId()
                            + " PoolBinding " + binding.poolName() + " with allPoolGroups=true requires WorkerMatchingCatalog");
                }
                Set<String> matched = matching.groupsForPool(binding.poolName());
                if (matched.isEmpty()) {
                    throw new IllegalArgumentException("Project " + definition.projectId()
                            + " PoolBinding " + binding.poolName() + " with allPoolGroups=true matches no configured WorkerGroup");
                }
                groups = List.copyOf(matched);
            } else {
                groups = binding.workerGroupIds();
                if (matching != null) {
                    for (String groupId : groups) {
                        var capabilities = matching.capabilities(groupId);
                        if (capabilities == null || !capabilities.pools().contains(binding.poolName())) {
                            throw new IllegalArgumentException("Project " + definition.projectId()
                                    + " binds Pool " + binding.poolName() + " on WorkerGroup " + groupId
                                    + ", but Matching does not enable that Pool on this Group"
                                    + " (project=" + definition.projectId() + " group=" + groupId + ")");
                        }
                    }
                }
            }
            resolvedPools.add(new PoolBindingView(binding.poolName(), binding.allPoolGroups(), groups));
            allGroups.addAll(groups);
        }

        var resolvedTargeted = new ArrayList<TargetedBindingView>();
        for (var binding : definition.targetedBindings()) {
            if (matching != null && !binding.functions().isEmpty()) {
                for (String groupId : binding.workerGroupIds()) {
                    var capabilities = matching.capabilities(groupId);
                    for (String fnName : binding.functions()) {
                        var capability = capabilities == null ? null : capabilities.functions().stream()
                                .filter(item -> item.name().equals(fnName))
                                .findFirst()
                                .orElse(null);
                        if (capability == null) {
                            throw new IllegalArgumentException("Project " + definition.projectId()
                                    + " binds unknown targeted function " + fnName + " on WorkerGroup " + groupId
                                    + " (project=" + definition.projectId() + " group=" + groupId + ")");
                        }
                        if (capability.poolName() != null) {
                            throw new IllegalArgumentException("Project " + definition.projectId()
                                    + " cannot bind Pool function " + fnName + " (Pool " + capability.poolName()
                                    + ") inside targetedBindings on WorkerGroup " + groupId
                                    + " (project=" + definition.projectId() + " group=" + groupId + ")");
                        }
                    }
                }
            }
            resolvedTargeted.add(new TargetedBindingView(binding.workerGroupIds(), binding.functions()));
            allGroups.addAll(binding.workerGroupIds());
        }

        return new ProjectView(
                definition.projectId(),
                List.copyOf(allGroups),
                List.copyOf(resolvedPools),
                List.copyOf(resolvedTargeted));
    }

    private static void validatePropertyKeys(@Nullable ConfigurableEnvironment environment) {
        if (environment == null) {
            return;
        }
        for (PropertySource<?> source : environment.getPropertySources()) {
            if (!(source instanceof EnumerablePropertySource<?> enumerable)) {
                continue;
            }
            for (String key : enumerable.getPropertyNames()) {
                if (key.startsWith(PREFIX) && !ALLOWED_PROPERTY_KEY.matcher(key).matches()) {
                    throw new IllegalArgumentException(
                            "Unknown or retired xa.mass.project-assembly property: " + key
                                    + " (declare pool-bindings and/or targeted-bindings)");
                }
            }
        }
    }

    enum ProjectSource {
        CONTROL_PLANE("control-plane"),
        CONFIG("config"),
        MODULE("module");

        private final String wireValue;

        ProjectSource(String wireValue) {
            this.wireValue = wireValue;
        }

        String wireValue() {
            return wireValue;
        }
    }

    private record Snapshot(
            Map<String, ProjectView> projects,
            Map<String, ProjectSource> sources,
            Map<String, String> inputOwners
    ) {}

    @Schema(name = "ProjectPoolBindingInput")
    public record PoolBindingInput(
            @Schema(description = "Name of a Pool enabled in the current Matching catalog")
            String poolName,
            @Schema(description = "Explicit WorkerGroup IDs when allPoolGroups is false")
            @Nullable List<String> workerGroupIds,
            @Schema(description = "When true, resolves all WorkerGroups that enable this Pool when the Project bindings are resolved")
            boolean allPoolGroups
    ) {
        @JsonAnySetter
        public void rejectUnknown(String field, Object value) {
            throw new IllegalArgumentException("Unsupported PoolBinding field: " + field);
        }
    }

    @Schema(name = "ProjectTargetedBindingInput")
    public record TargetedBindingInput(
            @Schema(description = "WorkerGroup IDs authorized for unpooled targeted scheduling")
            @Nullable List<String> workerGroupIds,
            @Schema(description = "Optional allowlist of non-pool functions (empty allows all non-pool targeted functions on the Group)")
            @Nullable List<String> functions
    ) {
        @JsonAnySetter
        public void rejectUnknown(String field, Object value) {
            throw new IllegalArgumentException("Unsupported TargetedBinding field: " + field);
        }
    }

    @Schema(name = "CreateProjectRequest")
    public record CreateProjectRequest(
            @Schema(description = "Lowercase Project identifier matching ^[a-z0-9][a-z0-9_-]{0,63}$ (excluding 'default')")
            String projectId,
            @Schema(description = "Pool-first strategy bindings")
            @Nullable List<PoolBindingInput> poolBindings,
            @Schema(description = "Unpooled targeted scheduling bindings")
            @Nullable List<TargetedBindingInput> targetedBindings
    ) {
        @JsonAnySetter
        public void rejectUnknown(String field, Object value) {
            throw new IllegalArgumentException("Unsupported CreateProjectRequest field: " + field);
        }
    }

    @Schema(name = "UpdateProjectRequest")
    public record UpdateProjectRequest(
            @Schema(description = "Replacement Pool-first strategy bindings")
            @Nullable List<PoolBindingInput> poolBindings,
            @Schema(description = "Replacement unpooled targeted scheduling bindings")
            @Nullable List<TargetedBindingInput> targetedBindings
    ) {
        @JsonAnySetter
        public void rejectUnknown(String field, Object value) {
            throw new IllegalArgumentException("Unsupported UpdateProjectRequest field: " + field);
        }
    }

    public record PoolBindingView(
            String poolName,
            boolean allPoolGroups,
            List<String> workerGroupIds
    ) {
        public PoolBindingView {
            workerGroupIds = workerGroupIds == null ? List.of() : List.copyOf(workerGroupIds);
        }
    }

    public record TargetedBindingView(
            List<String> workerGroupIds,
            List<String> functions
    ) {
        public TargetedBindingView {
            workerGroupIds = workerGroupIds == null ? List.of() : List.copyOf(workerGroupIds);
            functions = functions == null ? List.of() : List.copyOf(functions);
        }
    }

    public record ProjectView(
            String projectId,
            List<String> workerGroupIds,
            List<PoolBindingView> poolBindings,
            List<TargetedBindingView> targetedBindings
    ) {
        public ProjectView {
            workerGroupIds = workerGroupIds == null ? List.of() : List.copyOf(workerGroupIds);
            poolBindings = poolBindings == null ? List.of() : List.copyOf(poolBindings);
            targetedBindings = targetedBindings == null ? List.of() : List.copyOf(targetedBindings);
        }

        /** Scope only; the operation must still point-read registration before writes. */
        public boolean allowsWorkerGroup(String group) {
            return workerGroupIds.contains(group);
        }

        public boolean allowsPool(String group, String poolName) {
            if (group == null || poolName == null) {
                return false;
            }
            for (PoolBindingView binding : poolBindings) {
                if (binding.poolName().equals(poolName) && binding.workerGroupIds().contains(group)) {
                    return true;
                }
            }
            return false;
        }

        public boolean allowsTargetedAccess(String group) {
            if (group == null) {
                return false;
            }
            for (TargetedBindingView binding : targetedBindings) {
                if (binding.workerGroupIds().contains(group)) {
                    return true;
                }
            }
            return false;
        }

        public boolean allowsTargetedFunction(String group, String functionName) {
            if (group == null || functionName == null) {
                return false;
            }
            for (TargetedBindingView binding : targetedBindings) {
                if (binding.workerGroupIds().contains(group)) {
                    return binding.functions().isEmpty() || binding.functions().contains(functionName);
                }
            }
            return false;
        }
    }
}
