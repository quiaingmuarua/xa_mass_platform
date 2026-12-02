package com.xa.mass.workermatching;

import com.xa.mass.workermatching.FixedWindowPoolDefinition.WindowLimit;
import com.xa.mass.workermatching.buckets.TupleBuckets;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/**
 * Passive startup declaration for an orthogonal TargetPool combining optional multi-attribute
 * tuple dimensions, optional fixed-window rate limits, and optional cooldown gating.
 */
public record TargetPoolDefinition(
        String poolName,
        String functionName,
        List<TupleBuckets.Dimension> dimensions,
        @Nullable FixedWindowSpec fixedWindow,
        @Nullable String cooldownUntilProperty
) {
    public record FixedWindowSpec(
            String timestampProperty,
            String countProperty,
            Map<String, WindowLimit> limitsByGroup
    ) {
        public FixedWindowSpec {
            requireNonBlank(timestampProperty, "timestampProperty");
            requireNonBlank(countProperty, "countProperty");
            if (timestampProperty.equals(countProperty)) {
                throw new IllegalArgumentException("timestampProperty and countProperty must differ");
            }
            Objects.requireNonNull(limitsByGroup, "limitsByGroup");
            var sorted = new TreeMap<String, WindowLimit>();
            limitsByGroup.forEach((group, limit) -> {
                requireNonBlank(group, "workerGroupId");
                sorted.put(group, Objects.requireNonNull(limit, "windowLimit"));
            });
            limitsByGroup = Collections.unmodifiableMap(sorted);
        }
    }

    public TargetPoolDefinition {
        requireNonBlank(poolName, "poolName");
        requireNonBlank(functionName, "functionName");
        dimensions = new TupleBuckets(Objects.requireNonNull(dimensions, "dimensions")).dimensions();
        if (cooldownUntilProperty != null) {
            requireNonBlank(cooldownUntilProperty, "cooldownUntilProperty");
            if (fixedWindow != null && (cooldownUntilProperty.equals(fixedWindow.timestampProperty())
                    || cooldownUntilProperty.equals(fixedWindow.countProperty()))) {
                throw new IllegalArgumentException("cooldownUntilProperty must differ from fixed-window properties");
            }
        }
        if (dimensions.isEmpty() && fixedWindow == null && cooldownUntilProperty == null) {
            throw new IllegalArgumentException(
                    "TargetPoolDefinition must declare at least one of dimensions, fixedWindow, or cooldownUntilProperty"
            );
        }
    }

    private static void requireNonBlank(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must be non-blank");
        }
    }
}
