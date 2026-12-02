package com.xa.mass.workermatching.buckets;

import com.xa.mass.workermatching.WorkerProperties.WorkerFacts;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.json.JsonMapper;

/**
 * Pure, immutable canonical tuple-bucket codec for multi-attribute TargetPools.
 * Partial queries resolve matching bucket keys in memory with zero Redis I/O.
 */
public final class TupleBuckets {
    public static final int MAX_DIMENSIONS = 6;
    public static final String SINGLE_BUCKET = "available";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    public enum Source {
        WORKER,
        PLATFORM
    }

    public record Dimension(String name, Source source, String propertyKey, boolean required) {
        public Dimension {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("dimension name must be non-blank");
            }
            Objects.requireNonNull(source, "dimension source");
            if (propertyKey == null || propertyKey.isBlank()) {
                throw new IllegalArgumentException("dimension propertyKey must be non-blank");
            }
        }
    }

    private final List<Dimension> dimensions;
    private final Map<String, Integer> indexByName;

    public TupleBuckets(List<Dimension> dimensions) {
        Objects.requireNonNull(dimensions, "dimensions");
        if (dimensions.size() > MAX_DIMENSIONS) {
            throw new IllegalArgumentException("at most " + MAX_DIMENSIONS + " dimensions supported");
        }
        var index = new LinkedHashMap<String, Integer>();
        for (int i = 0; i < dimensions.size(); i++) {
            Dimension dim = Objects.requireNonNull(dimensions.get(i), "dimension");
            if (index.putIfAbsent(dim.name(), i) != null) {
                throw new IllegalArgumentException("duplicate dimension name: " + dim.name());
            }
        }
        this.dimensions = List.copyOf(dimensions);
        this.indexByName = Collections.unmodifiableMap(index);
    }

    public List<Dimension> dimensions() {
        return dimensions;
    }

    public Set<String> dimensionNames() {
        return indexByName.keySet();
    }

    public boolean isEmpty() {
        return dimensions.isEmpty();
    }

    /** Encodes Worker+Platform Facts into a canonical bucket key, or null if a required dimension is missing. */
    public @Nullable String encode(@Nullable WorkerFacts facts) {
        if (facts == null) {
            return null;
        }
        if (dimensions.isEmpty()) {
            return SINGLE_BUCKET;
        }
        String[] tuple = new String[dimensions.size()];
        for (int i = 0; i < dimensions.size(); i++) {
            Dimension dim = dimensions.get(i);
            Map<String, Object> props = dim.source() == Source.WORKER
                    ? facts.workerProperties()
                    : facts.platformProperties();
            Object raw = props.get(dim.propertyKey());
            String value = raw instanceof String text && !text.isBlank() ? text : null;
            if (value == null && dim.required()) {
                return null;
            }
            tuple[i] = value;
        }
        return JSON.writeValueAsString(tuple);
    }

    /** Decodes all current in-memory bucket keys once per call. */
    public Map<String, List<String>> decodeKeys(Collection<String> keys) {
        var result = new LinkedHashMap<String, List<String>>(keys.size());
        if (dimensions.isEmpty()) {
            for (String key : keys) {
                if (SINGLE_BUCKET.equals(key)) {
                    result.put(key, List.of());
                }
            }
            return Collections.unmodifiableMap(result);
        }
        for (String key : keys) {
            String[] values = JSON.readValue(key, String[].class);
            if (values.length != dimensions.size()) {
                throw new IllegalArgumentException("invalid TargetPool bucket key");
            }
            result.put(key, Collections.unmodifiableList(Arrays.asList(values)));
        }
        return Collections.unmodifiableMap(result);
    }

    /** Evaluates multi-dimension IN conditions against decoded directory keys. */
    public Set<String> matchingKeys(Map<String, List<String>> query, Map<String, List<String>> directory) {
        if (query.isEmpty()) {
            return Collections.unmodifiableSet(new LinkedHashSet<>(directory.keySet()));
        }
        var matched = new LinkedHashSet<String>();
        for (var entry : directory.entrySet()) {
            boolean ok = true;
            for (var condition : query.entrySet()) {
                Integer idx = indexByName.get(condition.getKey());
                if (idx == null) {
                    throw new IllegalArgumentException("unsupported TargetPool dimension: " + condition.getKey());
                }
                String actual = entry.getValue().get(idx);
                if (actual == null || !condition.getValue().contains(actual)) {
                    ok = false;
                    break;
                }
            }
            if (ok) {
                matched.add(entry.getKey());
            }
        }
        return Collections.unmodifiableSet(matched);
    }

    /** Decodes one bucket key into a human-readable dimension map for read-only observation. */
    public Map<String, String> formatDisplay(String bucketKey) {
        if (dimensions.isEmpty() || SINGLE_BUCKET.equals(bucketKey)) {
            return Map.of();
        }
        try {
            String[] values = JSON.readValue(bucketKey, String[].class);
            if (values.length != dimensions.size()) {
                return Map.of();
            }
            var result = new LinkedHashMap<String, String>();
            for (int i = 0; i < dimensions.size(); i++) {
                if (values[i] != null) {
                    result.put(dimensions.get(i).name(), values[i]);
                }
            }
            return Collections.unmodifiableMap(result);
        } catch (RuntimeException ignored) {
            return Map.of();
        }
    }
}
