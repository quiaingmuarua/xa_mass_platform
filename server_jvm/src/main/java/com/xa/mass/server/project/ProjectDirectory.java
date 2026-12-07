package com.xa.mass.server.project;

import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.workermatching.WorkerMatchingCatalog;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.stereotype.Service;

/**
 * Startup Project resource directory with controlled snapshot refresh for exclusive-owner Scenarios.
 *
 * <p>Resolves Pool-first bindings ({@code poolBindings}) and unpooled Targeted scheduling bindings
 * ({@code targetedBindings}) against startup {@link WorkerMatchingCatalog} metadata without Redis I/O.</p>
 */
@Service
public final class ProjectDirectory {
    private static final String PREFIX = "xa.mass.project-assembly.";
    private static final Pattern ALLOWED_PROPERTY_KEY = Pattern.compile(
            "^xa\\.mass\\.project-assembly\\.projects(?:\\[\\d+\\]\\.(?:"
                    + "project-id|projectId|exclusive-input-owner|exclusiveInputOwner"
                    + "|pool-bindings(?:\\[\\d+\\]\\.(?:pool-name|poolName|all-pool-groups|allPoolGroups|worker-group-ids(?:\\[\\d+\\])?|workerGroupIds(?:\\[\\d+\\])?))?"
                    + "|poolBindings(?:\\[\\d+\\]\\.(?:pool-name|poolName|all-pool-groups|allPoolGroups|worker-group-ids(?:\\[\\d+\\])?|workerGroupIds(?:\\[\\d+\\])?))?"
                    + "|targeted-bindings(?:\\[\\d+\\]\\.(?:worker-group-ids(?:\\[\\d+\\])?|workerGroupIds(?:\\[\\d+\\])?|functions(?:\\[\\d+\\])?))?"
                    + "|targetedBindings(?:\\[\\d+\\]\\.(?:worker-group-ids(?:\\[\\d+\\])?|workerGroupIds(?:\\[\\d+\\])?|functions(?:\\[\\d+\\])?))?"
                    + "))?$");

    private volatile Map<String, ProjectView> projects;
    private final Map<String, String> inputOwners;
    private final @Nullable WorkerMatchingCatalog matching;

    @Autowired
    public ProjectDirectory(
            ProjectAssemblyProperties properties,
            List<ProjectDefinition> declarations,
            ObjectProvider<WorkerMatchingCatalog> matchingProvider,
            ObjectProvider<ConfigurableEnvironment> environmentProvider) {
        this(properties, declarations, matchingProvider.getIfAvailable());
        validatePropertyKeys(environmentProvider.getIfAvailable());
    }

    public ProjectDirectory(ProjectAssemblyProperties properties, List<ProjectDefinition> declarations) {
        this(properties, declarations, (WorkerMatchingCatalog) null);
    }

    public ProjectDirectory(
            ProjectAssemblyProperties properties,
            List<ProjectDefinition> declarations,
            @Nullable WorkerMatchingCatalog matching) {
        this.matching = matching;
        var definitions = new ArrayList<>(properties.projects());
        definitions.addAll(declarations.stream().sorted(Comparator.comparing(ProjectDefinition::projectId)).toList());
        var result = new LinkedHashMap<String, ProjectView>();
        var owners = new LinkedHashMap<String, String>();
        for (var project : definitions) {
            if (project.exclusiveInputOwner() != null) {
                owners.put(project.projectId(), project.exclusiveInputOwner());
            }
            if (result.putIfAbsent(project.projectId(), resolve(project, matching)) != null) {
                throw new IllegalArgumentException("Duplicate Project ID across startup declarations: " + project.projectId());
            }
        }
        projects = Collections.unmodifiableMap(result);
        inputOwners = Map.copyOf(owners);
    }

    public Map<String, ProjectView> projects() {
        return projects;
    }

    public @Nullable String exclusiveInputOwner(String projectId) {
        return inputOwners.get(projectId);
    }

    public void requireInputOwner(String projectId, String inputOwner) {
        require(projectId);
        if (inputOwners.containsKey(projectId) && !inputOwners.get(projectId).equals(inputOwner)) {
            throw new ServerException(ServerErrorCode.TASK_ACCESS_DENIED,
                    "project.inputOwner", "Project requires its business input entry", null);
        }
    }

    public ProjectView require(String projectId) {
        var project = projects.get(projectId);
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

    /** Atomically replaces resolved Pool and Targeted bindings for an exclusive-owner Scenario Project. */
    public synchronized void replaceProjectBindings(
            String projectId,
            String expectedInputOwner,
            List<ProjectDefinition.PoolBinding> poolBindings,
            List<ProjectDefinition.TargetedBinding> targetedBindings) {
        require(projectId);
        if (expectedInputOwner == null || !expectedInputOwner.equals(inputOwners.get(projectId))) {
            throw new ServerException(ServerErrorCode.TASK_ACCESS_DENIED,
                    "project.replaceBindings", "Caller does not own Project declarations", null);
        }
        var validated = new ProjectDefinition(projectId, poolBindings, targetedBindings, expectedInputOwner);
        var resolved = resolve(validated, matching);
        var updated = new LinkedHashMap<>(projects);
        updated.put(projectId, resolved);
        projects = Collections.unmodifiableMap(updated);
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
