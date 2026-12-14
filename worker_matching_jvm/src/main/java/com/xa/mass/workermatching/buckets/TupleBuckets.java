package com.xa.mass.workermatching.buckets;

import com.xa.mass.workermatching.RuleInputs;
import com.xa.mass.workermatching.WorkerProperties.WorkerFacts;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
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

    public record Dimension(String name, Source source, String propertyKey, boolean required, boolean multiValue) {
        public Dimension(String name, Source source, String propertyKey, boolean required) {
            this(name, source, propertyKey, required, false);
        }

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
        Object[] tuple = new Object[dimensions.size()];
        for (int i = 0; i < dimensions.size(); i++) {
            Dimension dim = dimensions.get(i);
            Map<String, Object> props = dim.source() == Source.WORKER
                    ? facts.workerProperties()
                    : facts.platformProperties();
            Object raw = props.get(dim.propertyKey());
            if (dim.multiValue() && props.containsKey(dim.propertyKey())) {
                if (!(raw instanceof String text)) return null;
                try {
                    // A malformed present collection is never an omitted optional dimension.
                    tuple[i] = RuleInputs.strings(JSON.readerFor(Object.class)
                            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(text));
                } catch (JacksonException | IllegalArgumentException invalid) {
                    return null;
                }
            } else if (raw instanceof String text && !text.isBlank()) {
                tuple[i] = text;
            } else if (dim.required()) {
                return null;
            }
        }
        return JSON.writeValueAsString(tuple);
    }

    /** One immutable directory per call. Each position is empty, a singleton, or a set of members. */
    public Map<String, List<Set<String>>> decodeKeys(Collection<String> keys) {
        var result = new LinkedHashMap<String, List<Set<String>>>(keys.size());
        for (String key : keys) {
            if (dimensions.isEmpty()) {
                if (SINGLE_BUCKET.equals(key)) result.put(key, List.of());
                continue;
            }
            Object[] values = decode(key);
            var tuple = new ArrayList<Set<String>>(values.length);
            for (Object value : values) {
                if (value == null) tuple.add(Set.of());
                else if (value instanceof String text) tuple.add(Set.of(text));
                else tuple.add(Set.copyOf(RuleInputs.strings(value)));
            }
            result.put(key, List.copyOf(tuple));
        }
        return Collections.unmodifiableMap(result);
    }

    private Object[] decode(String key) {
        Object[] values = JSON.readValue(key, Object[].class);
        if (values.length != dimensions.size()) throw new IllegalArgumentException("invalid TargetPool bucket key");
        return values;
    }

    /** Evaluates multi-dimension IN conditions against decoded directory keys. */
    public Set<String> matchingKeys(Map<String, List<String>> query, Map<String, List<Set<String>>> directory) {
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
                if (Collections.disjoint(entry.getValue().get(idx), condition.getValue())) {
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
            Object[] values = decode(bucketKey);
            var result = new LinkedHashMap<String, String>();
            for (int i = 0; i < dimensions.size(); i++) {
                if (values[i] != null) {
                    result.put(dimensions.get(i).name(), values[i] instanceof String text
                            ? text : JSON.writeValueAsString(values[i]));
                }
            }
            return Collections.unmodifiableMap(result);
        } catch (RuntimeException ignored) {
            return Map.of();
        }
    }
}
