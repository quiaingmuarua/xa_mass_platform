package com.xa.mass.server.pool;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Immutable persisted specification of one control-plane Pool Instance.
 * Compiles into a {@link com.xa.mass.workermatching.PoolRegistration} via {@link DynamicPoolType}.
 */
public record PoolInstanceDefinition(
        String poolName,
        DynamicPoolType type,
        String functionName,
        List<String> workerGroupIds,
        Map<String, Object> spec
) {
    public static final Pattern POOL_NAME_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,63}$");
    public static final Pattern FUNCTION_NAME_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9._-]{0,95}$");

    public PoolInstanceDefinition {
        if (poolName == null || !POOL_NAME_PATTERN.matcher(poolName).matches()) {
            throw new IllegalArgumentException(
                    "poolName must match ^[a-z0-9][a-z0-9_-]{0,63}$ without leading/trailing whitespace");
        }
        Objects.requireNonNull(type, "type");
        if (functionName == null || functionName.isBlank()) {
            functionName = "pool." + poolName;
        }
        if (!FUNCTION_NAME_PATTERN.matcher(functionName).matches()) {
            throw new IllegalArgumentException(
                    "functionName must match ^[a-z0-9][a-z0-9._-]{0,95}$ without leading/trailing whitespace");
        }
        Objects.requireNonNull(workerGroupIds, "workerGroupIds");
        var uniqueGroups = new LinkedHashSet<String>();
        for (String group : workerGroupIds) {
            if (group == null || group.isBlank()) {
                throw new IllegalArgumentException("workerGroupIds must contain non-blank strings");
            }
            if (!uniqueGroups.add(group.trim())) {
                throw new IllegalArgumentException("Duplicate workerGroupId: " + group.trim());
            }
        }
        if (uniqueGroups.isEmpty()) {
            throw new IllegalArgumentException("workerGroupIds must contain at least one WorkerGroup");
        }
        workerGroupIds = List.copyOf(uniqueGroups);
        spec = Collections.unmodifiableMap(type.canonicalizeSpec(spec, workerGroupIds));
    }

    public static PoolInstanceDefinition create(
            @Nullable String poolName,
            @Nullable String rawType,
            @Nullable String functionName,
            @Nullable List<String> workerGroupIds,
            @Nullable Map<String, Object> spec
    ) {
        DynamicPoolType parsedType = DynamicPoolType.parse(rawType);
        String resolvedFunction = (functionName == null || functionName.isBlank())
                ? (poolName == null ? null : "pool." + poolName)
                : functionName;
        return new PoolInstanceDefinition(
                poolName,
                parsedType,
                resolvedFunction,
                workerGroupIds == null ? List.of() : workerGroupIds,
                spec == null ? Map.of() : spec
        );
    }
}
