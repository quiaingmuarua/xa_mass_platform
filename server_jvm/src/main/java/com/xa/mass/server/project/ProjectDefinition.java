package com.xa.mass.server.project;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Immutable Project resource topology shared by host YAML declarations and module-contributed Beans.
 *
 * <p>A Project declares access through two explicit dimensions:
 * <ul>
 *   <li>{@link PoolBinding}: Pool-first scheduling strategies scoped to explicit WorkerGroups or
 *       opt-in {@code allPoolGroups=true} (all Groups enabling that Pool when Matching is queried during binding resolution);</li>
 *   <li>{@link TargetedBinding}: unpooled scheduled execution (e.g. {@code workerId}, {@code worker.phone},
 *       or future identity/index selectors that still go through Kernel scheduling and leases, distinct from
 *       bypass-scheduling {@code /direct-calls}).</li>
 * </ul>
 */
public record ProjectDefinition(
        String projectId,
        @DefaultValue List<PoolBinding> poolBindings,
        @DefaultValue List<TargetedBinding> targetedBindings,
        @Nullable String exclusiveInputOwner
) {
    public ProjectDefinition {
        if (projectId == null || projectId.isBlank()) {
            throw new IllegalArgumentException("projectId must be non-blank");
        }
        if ("default".equals(projectId)) {
            throw new IllegalArgumentException("Project ID 'default' is retired; declare an explicit domain Project");
        }
        poolBindings = poolBindings == null ? List.of() : List.copyOf(poolBindings);
        targetedBindings = targetedBindings == null ? List.of() : List.copyOf(targetedBindings);
        if (poolBindings.isEmpty() && targetedBindings.isEmpty()) {
            throw new IllegalArgumentException("Project must declare at least one PoolBinding or TargetedBinding");
        }
        var seenPools = new HashSet<String>();
        for (PoolBinding binding : poolBindings) {
            if (binding == null) {
                throw new IllegalArgumentException("Project PoolBinding must not be null");
            }
            if (!seenPools.add(binding.poolName())) {
                throw new IllegalArgumentException("Duplicate PoolBinding in Project " + projectId + ": " + binding.poolName());
            }
        }
        var seenTargetedGroups = new HashSet<String>();
        for (TargetedBinding binding : targetedBindings) {
            if (binding == null) {
                throw new IllegalArgumentException("Project TargetedBinding must not be null");
            }
            for (String group : binding.workerGroupIds()) {
                if (!seenTargetedGroups.add(group)) {
                    throw new IllegalArgumentException("Duplicate TargetedBinding WorkerGroup in Project " + projectId + ": " + group);
                }
            }
        }
        if (exclusiveInputOwner != null && exclusiveInputOwner.isBlank()) {
            throw new IllegalArgumentException("exclusiveInputOwner must be non-blank");
        }
    }

    /** Convenience factory for Projects declaring only Pool-first bindings. */
    public static ProjectDefinition pooled(
            String projectId, List<PoolBinding> poolBindings, @Nullable String exclusiveInputOwner) {
        return new ProjectDefinition(projectId, poolBindings, List.of(), exclusiveInputOwner);
    }

    /** Convenience factory for Projects declaring only unpooled Targeted scheduling bindings. */
    public static ProjectDefinition targeted(
            String projectId, List<String> workerGroupIds, @Nullable String exclusiveInputOwner) {
        return new ProjectDefinition(projectId, List.of(),
                List.of(TargetedBinding.allFunctions(workerGroupIds)), exclusiveInputOwner);
    }

    /** Explicit declared WorkerGroups across non-wildcard bindings (before Matching wildcard expansion). */
    public List<String> declaredWorkerGroupIds() {
        var groups = new LinkedHashSet<String>();
        for (PoolBinding binding : poolBindings) {
            groups.addAll(binding.workerGroupIds());
        }
        for (TargetedBinding binding : targetedBindings) {
            groups.addAll(binding.workerGroupIds());
        }
        return List.copyOf(groups);
    }

    /** Pool-first binding narrowing a named Pool strategy to explicit Groups or all Groups enabling that Pool. */
    public record PoolBinding(
            String poolName,
            @DefaultValue List<String> workerGroupIds,
            @DefaultValue("false") boolean allPoolGroups
    ) {
        public PoolBinding {
            if (poolName == null || poolName.isBlank()) {
                throw new IllegalArgumentException("PoolBinding poolName must be non-blank");
            }
            workerGroupIds = validateUniqueGroups(workerGroupIds, "PoolBinding workerGroupIds");
            if (allPoolGroups && !workerGroupIds.isEmpty()) {
                throw new IllegalArgumentException("PoolBinding cannot set both allPoolGroups=true and explicit workerGroupIds: " + poolName);
            }
            if (!allPoolGroups && workerGroupIds.isEmpty()) {
                throw new IllegalArgumentException("PoolBinding must declare workerGroupIds or set allPoolGroups=true: " + poolName);
            }
        }

        public static PoolBinding forGroups(String poolName, List<String> workerGroupIds) {
            return new PoolBinding(poolName, workerGroupIds, false);
        }

        public static PoolBinding allGroups(String poolName) {
            return new PoolBinding(poolName, List.of(), true);
        }
    }

    /** Explicit unpooled Targeted scheduling binding (e.g. workerId, worker.phone, account index selectors). */
    public record TargetedBinding(
            List<String> workerGroupIds,
            @DefaultValue List<String> functions
    ) {
        public TargetedBinding {
            workerGroupIds = validateUniqueGroups(workerGroupIds, "TargetedBinding workerGroupIds");
            if (workerGroupIds.isEmpty()) {
                throw new IllegalArgumentException("TargetedBinding must declare at least one WorkerGroup");
            }
            functions = validateUniqueNonBlank(functions, "TargetedBinding functions");
        }

        public static TargetedBinding allFunctions(List<String> workerGroupIds) {
            return new TargetedBinding(workerGroupIds, List.of());
        }

        public static TargetedBinding of(List<String> workerGroupIds, List<String> functions) {
            return new TargetedBinding(workerGroupIds, functions);
        }
    }

    private static List<String> validateUniqueGroups(@Nullable List<String> raw, String label) {
        return validateUniqueNonBlank(raw, label);
    }

    private static List<String> validateUniqueNonBlank(@Nullable List<String> raw, String label) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        var seen = new HashSet<String>();
        for (String value : raw) {
            if (value == null || value.isBlank() || !seen.add(value)) {
                throw new IllegalArgumentException(label + " must be non-blank and unique");
            }
        }
        return List.copyOf(raw);
    }
}
