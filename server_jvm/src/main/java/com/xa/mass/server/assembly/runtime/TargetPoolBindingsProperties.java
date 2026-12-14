package com.xa.mass.server.assembly.runtime;

import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/** Host startup input for decoupled read-side multi-attribute TargetPools. */
public record TargetPoolBindingsProperties(Map<String, Pool> pools, Map<String, Group> groups) {
    public TargetPoolBindingsProperties {
        pools = copyMap(pools, "pools");
        groups = copyMap(groups, "groups");
    }

    public record Dimension(String name, String source, String propertyKey, @Nullable Boolean required, @Nullable Boolean multiValue) {
        public Dimension {
            requireName(name, "dimension.name");
            requireName(source, "dimension.source");
            String normalizedSource = source.toLowerCase(Locale.ROOT);
            if (!"worker".equals(normalizedSource) && !"platform".equals(normalizedSource)) {
                throw invalid("dimension.source must be 'worker' or 'platform'");
            }
            source = normalizedSource;
            requireName(propertyKey, "dimension.property-key");
            required = required == null ? Boolean.TRUE : required;
            multiValue = Boolean.TRUE.equals(multiValue);
        }
    }

    public record FixedWindow(String timestampProperty, String countProperty, long windowMillis, long maxCount) {
        public FixedWindow {
            requireName(timestampProperty, "fixed-window.timestamp-property");
            requireName(countProperty, "fixed-window.count-property");
            if (timestampProperty.equals(countProperty)) {
                throw invalid("fixed-window property fields must differ");
            }
            positive(windowMillis, "fixed-window.window-millis");
            positive(maxCount, "fixed-window.max-count");
        }
    }

    public record Pool(
            String functionName,
            @Nullable List<Dimension> dimensions,
            @Nullable FixedWindow fixedWindow,
            @Nullable String cooldownUntilProperty
    ) {
        public Pool {
            requireName(functionName, "function-name");
            dimensions = dimensions == null ? List.of() : List.copyOf(dimensions);
            if (cooldownUntilProperty != null) {
                requireName(cooldownUntilProperty, "cooldown-until-property");
            }
            if (dimensions.isEmpty() && fixedWindow == null && cooldownUntilProperty == null) {
                throw invalid("target-pool must declare at least one of dimensions, fixed-window, or cooldown-until-property");
            }
        }
    }

    public record Limits(@Nullable Long windowMillis, @Nullable Long maxCount) {
        public Limits {
            if (windowMillis != null) positive(windowMillis, "window-millis");
            if (maxCount != null) positive(maxCount, "max-count");
        }
    }

    public record Group(@Nullable Map<String, Limits> pools) {
        public Group {
            var values = new TreeMap<String, Limits>();
            if (pools != null) {
                pools.forEach((key, value) -> {
                    requireName(key, "group.pools");
                    values.put(key, value == null ? new Limits(null, null) : value);
                });
            }
            pools = Collections.unmodifiableMap(values);
        }
    }

    private static <T> Map<String, T> copyMap(@Nullable Map<String, T> input, String field) {
        var values = new TreeMap<String, T>();
        if (input != null) {
            input.forEach((key, value) -> {
                requireName(key, field);
                if (value == null) throw invalid(field + "." + key + " must be an object");
                values.put(key, value);
            });
        }
        return Collections.unmodifiableMap(values);
    }

    private static void requireName(@Nullable String value, String field) {
        if (value == null || value.isBlank()) throw invalid(field + " must be nonblank");
    }

    private static void positive(long value, String field) {
        if (value <= 0) throw invalid(field + " must be positive");
    }

    private static IllegalArgumentException invalid(String message) {
        return new IllegalArgumentException(
                "operation=workerBindings.assemble xa.mass.worker-assembly.target-pools." + message
        );
    }
}
