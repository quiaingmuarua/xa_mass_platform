package com.xa.mass.server.pool;

import com.xa.mass.workermatching.FixedWindowPoolDefinition;
import com.xa.mass.workermatching.FixedWindowPoolDefinition.WindowLimit;
import com.xa.mass.workermatching.PoolRegistration;
import com.xa.mass.workermatching.PoolRegistrations;
import com.xa.mass.workermatching.QualityPoolDefinition;
import com.xa.mass.workermatching.QualityThreshold;
import com.xa.mass.workermatching.TargetPoolDefinition;
import com.xa.mass.workermatching.buckets.TupleBuckets;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/**
 * Supported Pool Types for declarative control-plane Pool Instance registration.
 * Compiles passive instance specs into pure in-memory {@link PoolRegistration} units
 * reusing existing Matching algorithms without adding new scheduling mechanisms.
 */
public enum DynamicPoolType {
    ANY,
    WINDOW,
    TARGET,
    QUALITY;

    private static final Set<String> WINDOW_KEYS = Set.of(
            "timestampProperty", "countProperty", "windowMillis", "maxCount", "limitsByGroup");
    private static final Set<String> LIMIT_KEYS = Set.of("windowMillis", "maxCount");
    private static final Set<String> QUALITY_KEYS = Set.of("scoreProperty", "minScore", "maxScore");
    private static final Set<String> TARGET_KEYS = Set.of(
            "dimensions", "fixedWindow", "cooldownUntilProperty", "quality");
    private static final Set<String> DIMENSION_KEYS = Set.of(
            "name", "source", "propertyKey", "required", "multiValue");

    public static DynamicPoolType parse(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Pool type is required (supported: ANY, WINDOW, TARGET, QUALITY)");
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        for (DynamicPoolType type : values()) {
            if (type.name().equals(normalized)) {
                return type;
            }
        }
        throw new IllegalArgumentException("Unsupported Pool type: " + raw + " (supported: ANY, WINDOW, TARGET, QUALITY)");
    }

    public static List<String> supportedNames() {
        return List.of(ANY.name(), WINDOW.name(), TARGET.name(), QUALITY.name());
    }

    /** Compiles one validated {@link PoolInstanceDefinition} into a {@link PoolRegistration}. */
    public PoolRegistration compile(PoolInstanceDefinition definition) {
        Objects.requireNonNull(definition, "definition");
        return switch (this) {
            case ANY -> compileAny(definition);
            case WINDOW -> compileWindow(definition);
            case TARGET -> compileTarget(definition);
            case QUALITY -> compileQuality(definition);
        };
    }

    /** Validates and canonicalizes a raw spec map for this Pool Type. */
    public Map<String, Object> canonicalizeSpec(@Nullable Map<String, Object> rawSpec, List<String> workerGroupIds) {
        Map<String, Object> spec = rawSpec == null ? Map.of() : rawSpec;
        return switch (this) {
            case ANY -> {
                if (!spec.isEmpty()) {
                    throw new IllegalArgumentException("ANY Pool does not accept spec fields: " + spec.keySet());
                }
                yield Map.of();
            }
            case WINDOW -> canonicalizeWindowSpec(spec, workerGroupIds);
            case TARGET -> canonicalizeTargetSpec(spec, workerGroupIds);
            case QUALITY -> canonicalizeQualitySpec(spec, "QUALITY spec");
        };
    }

    private static PoolRegistration compileAny(PoolInstanceDefinition definition) {
        if (!definition.spec().isEmpty()) {
            throw new IllegalArgumentException("ANY Pool does not accept spec fields");
        }
        return PoolRegistrations.any(definition.poolName(), definition.functionName());
    }

    private static PoolRegistration compileWindow(PoolInstanceDefinition definition) {
        WindowConfig cfg = parseWindowConfig(definition.spec(), definition.workerGroupIds());
        var fixedWindow = new FixedWindowPoolDefinition(
                definition.poolName(),
                definition.functionName(),
                cfg.timestampProperty(),
                cfg.countProperty(),
                cfg.limitsByGroup()
        );
        return PoolRegistrations.fixedWindow(fixedWindow);
    }

    private static PoolRegistration compileTarget(PoolInstanceDefinition definition) {
        TargetConfig cfg = parseTargetConfig(definition.spec(), definition.workerGroupIds());
        var target = new TargetPoolDefinition(
                definition.poolName(),
                definition.functionName(),
                cfg.dimensions(),
                cfg.fixedWindow(),
                cfg.cooldownUntilProperty(),
                cfg.quality()
        );
        return PoolRegistrations.targetPool(target);
    }

    private static PoolRegistration compileQuality(PoolInstanceDefinition definition) {
        QualityThreshold threshold = parseQualityThreshold(definition.spec(), "QUALITY spec");
        var quality = new QualityPoolDefinition(definition.poolName(), definition.functionName(), threshold);
        return PoolRegistrations.quality(quality);
    }

    record WindowConfig(
            String timestampProperty,
            String countProperty,
            long windowMillis,
            long maxCount,
            Map<String, WindowLimit> limitsByGroup
    ) {}

    record TargetConfig(
            List<TupleBuckets.Dimension> dimensions,
            TargetPoolDefinition.@Nullable FixedWindowSpec fixedWindow,
            @Nullable WindowConfig windowConfig,
            @Nullable String cooldownUntilProperty,
            @Nullable QualityThreshold quality
    ) {}

    static WindowConfig parseWindowConfig(Map<String, Object> spec, List<String> workerGroupIds) {
        rejectUnknownKeys(spec, WINDOW_KEYS, "WINDOW spec");
        String timestampProperty = requireString(spec, "timestampProperty", "WINDOW spec");
        String countProperty = requireString(spec, "countProperty", "WINDOW spec");
        if (timestampProperty.equals(countProperty)) {
            throw new IllegalArgumentException("timestampProperty and countProperty must differ");
        }
        long windowMillis = requirePositiveLong(spec, "windowMillis", "WINDOW spec");
        long maxCount = requirePositiveLong(spec, "maxCount", "WINDOW spec");

        var limits = new TreeMap<String, WindowLimit>();
        for (String group : workerGroupIds) {
            limits.put(group, new WindowLimit(windowMillis, maxCount));
        }
        Object rawOverrides = spec.get("limitsByGroup");
        if (rawOverrides != null) {
            Map<String, Object> overrides = asStringMap(rawOverrides, "limitsByGroup");
            for (var entry : overrides.entrySet()) {
                String group = entry.getKey();
                if (!limits.containsKey(group)) {
                    throw new IllegalArgumentException("limitsByGroup references unbound WorkerGroup: " + group);
                }
                Map<String, Object> overrideMap = asStringMap(entry.getValue(), "limitsByGroup." + group);
                rejectUnknownKeys(overrideMap, LIMIT_KEYS, "limitsByGroup." + group);
                long groupWindow = overrideMap.containsKey("windowMillis")
                        ? requirePositiveLong(overrideMap, "windowMillis", "limitsByGroup." + group)
                        : windowMillis;
                long groupMax = overrideMap.containsKey("maxCount")
                        ? requirePositiveLong(overrideMap, "maxCount", "limitsByGroup." + group)
                        : maxCount;
                limits.put(group, new WindowLimit(groupWindow, groupMax));
            }
        }
        return new WindowConfig(timestampProperty, countProperty, windowMillis, maxCount,
                Collections.unmodifiableMap(limits));
    }

    static TargetConfig parseTargetConfig(Map<String, Object> spec, List<String> workerGroupIds) {
        rejectUnknownKeys(spec, TARGET_KEYS, "TARGET spec");
        var dimensions = new ArrayList<TupleBuckets.Dimension>();
        Object rawDimensions = spec.get("dimensions");
        if (rawDimensions != null) {
            if (!(rawDimensions instanceof List<?> list)) {
                throw new IllegalArgumentException("TARGET spec.dimensions must be an array");
            }
            for (int i = 0; i < list.size(); i++) {
                Map<String, Object> dimMap = asStringMap(list.get(i), "dimensions[" + i + "]");
                rejectUnknownKeys(dimMap, DIMENSION_KEYS, "dimensions[" + i + "]");
                String name = requireString(dimMap, "name", "dimensions[" + i + "]");
                String rawSource = requireString(dimMap, "source", "dimensions[" + i + "]");
                TupleBuckets.Source source = switch (rawSource.trim().toLowerCase(Locale.ROOT)) {
                    case "worker" -> TupleBuckets.Source.WORKER;
                    case "platform" -> TupleBuckets.Source.PLATFORM;
                    default -> throw new IllegalArgumentException(
                            "dimensions[" + i + "].source must be 'worker' or 'platform'");
                };
                String propertyKey = requireString(dimMap, "propertyKey", "dimensions[" + i + "]");
                boolean required = false;
                if (dimMap.containsKey("required") && dimMap.get("required") != null) {
                    if (!(dimMap.get("required") instanceof Boolean b)) {
                        throw new IllegalArgumentException("dimensions[" + i + "].required must be a boolean");
                    }
                    required = b;
                }
                if (!(dimMap.getOrDefault("multiValue", false) instanceof Boolean multiValue)) {
                    throw new IllegalArgumentException("dimensions[" + i + "].multiValue must be a boolean");
                }
                dimensions.add(new TupleBuckets.Dimension(name, source, propertyKey, required, multiValue));
            }
        }
        // Validate dimension uniqueness and ceiling via TupleBuckets.
        var validatedDimensions = new TupleBuckets(dimensions).dimensions();

        WindowConfig windowCfg = null;
        TargetPoolDefinition.FixedWindowSpec fixedWindowSpec = null;
        Object rawWindow = spec.get("fixedWindow");
        if (rawWindow != null) {
            windowCfg = parseWindowConfig(asStringMap(rawWindow, "fixedWindow"), workerGroupIds);
            fixedWindowSpec = new TargetPoolDefinition.FixedWindowSpec(
                    windowCfg.timestampProperty(),
                    windowCfg.countProperty(),
                    windowCfg.limitsByGroup()
            );
        }

        String cooldownUntil = null;
        if (spec.containsKey("cooldownUntilProperty") && spec.get("cooldownUntilProperty") != null) {
            cooldownUntil = requireString(spec, "cooldownUntilProperty", "TARGET spec");
        }

        QualityThreshold quality = null;
        if (spec.containsKey("quality") && spec.get("quality") != null) {
            quality = parseQualityThreshold(asStringMap(spec.get("quality"), "quality"), "TARGET spec.quality");
        }

        if (validatedDimensions.isEmpty() && fixedWindowSpec == null && cooldownUntil == null && quality == null) {
            throw new IllegalArgumentException(
                    "TARGET spec must declare at least one of dimensions, fixedWindow, cooldownUntilProperty, or quality");
        }
        if (cooldownUntil != null && fixedWindowSpec != null
                && (cooldownUntil.equals(fixedWindowSpec.timestampProperty())
                || cooldownUntil.equals(fixedWindowSpec.countProperty()))) {
            throw new IllegalArgumentException("cooldownUntilProperty must differ from fixedWindow properties");
        }
        if (quality != null) {
            String scoreProp = quality.scoreProperty();
            if (fixedWindowSpec != null && (scoreProp.equals(fixedWindowSpec.timestampProperty())
                    || scoreProp.equals(fixedWindowSpec.countProperty()))) {
                throw new IllegalArgumentException("quality.scoreProperty must differ from fixedWindow properties");
            }
            if (cooldownUntil != null && scoreProp.equals(cooldownUntil)) {
                throw new IllegalArgumentException("quality.scoreProperty must differ from cooldownUntilProperty");
            }
        }
        return new TargetConfig(validatedDimensions, fixedWindowSpec, windowCfg, cooldownUntil, quality);
    }

    static QualityThreshold parseQualityThreshold(Map<String, Object> spec, String context) {
        rejectUnknownKeys(spec, QUALITY_KEYS, context);
        String scoreProperty = requireString(spec, "scoreProperty", context);
        BigDecimal minScore = requireFiniteNumber(spec, "minScore", context);
        BigDecimal maxScore = null;
        if (spec.containsKey("maxScore") && spec.get("maxScore") != null) {
            maxScore = requireFiniteNumber(spec, "maxScore", context);
        }
        return new QualityThreshold(scoreProperty, minScore, maxScore);
    }

    private static Map<String, Object> canonicalizeQualitySpec(Map<String, Object> spec, String context) {
        QualityThreshold threshold = parseQualityThreshold(spec, context);
        var result = new LinkedHashMap<String, Object>();
        result.put("scoreProperty", threshold.scoreProperty());
        result.put("minScore", canonicalJsonNumber(threshold.minScore()));
        if (threshold.maxScore() != null) {
            result.put("maxScore", canonicalJsonNumber(threshold.maxScore()));
        }
        return Collections.unmodifiableMap(result);
    }

    private static Number canonicalJsonNumber(BigDecimal value) {
        BigDecimal stripped = value.stripTrailingZeros();
        if (stripped.scale() <= 0) {
            try {
                return stripped.longValueExact();
            } catch (ArithmeticException ignored) {
                return stripped;
            }
        }
        return stripped;
    }

    private static Map<String, Object> canonicalizeWindowSpec(Map<String, Object> spec, List<String> workerGroupIds) {
        WindowConfig cfg = parseWindowConfig(spec, workerGroupIds);
        var result = new LinkedHashMap<String, Object>();
        result.put("timestampProperty", cfg.timestampProperty());
        result.put("countProperty", cfg.countProperty());
        result.put("windowMillis", cfg.windowMillis());
        result.put("maxCount", cfg.maxCount());
        var overrides = new TreeMap<String, Map<String, Long>>();
        cfg.limitsByGroup().forEach((group, limit) -> {
            if (limit.windowMillis() != cfg.windowMillis() || limit.maxCount() != cfg.maxCount()) {
                overrides.put(group, Map.of("windowMillis", limit.windowMillis(), "maxCount", limit.maxCount()));
            }
        });
        if (!overrides.isEmpty()) {
            result.put("limitsByGroup", Collections.unmodifiableMap(overrides));
        }
        return Collections.unmodifiableMap(result);
    }

    private static Map<String, Object> canonicalizeTargetSpec(Map<String, Object> spec, List<String> workerGroupIds) {
        TargetConfig cfg = parseTargetConfig(spec, workerGroupIds);
        var result = new LinkedHashMap<String, Object>();
        if (!cfg.dimensions().isEmpty()) {
            var dims = new ArrayList<Map<String, Object>>(cfg.dimensions().size());
            for (var d : cfg.dimensions()) {
                var dm = new LinkedHashMap<String, Object>();
                dm.put("name", d.name());
                dm.put("source", d.source().name().toLowerCase(Locale.ROOT));
                dm.put("propertyKey", d.propertyKey());
                dm.put("required", d.required());
                if (d.multiValue()) dm.put("multiValue", true);
                dims.add(Collections.unmodifiableMap(dm));
            }
            result.put("dimensions", List.copyOf(dims));
        }
        if (cfg.windowConfig() != null) {
            result.put("fixedWindow", canonicalizeWindowSpec(asStringMap(spec.get("fixedWindow"), "fixedWindow"), workerGroupIds));
        }
        if (cfg.cooldownUntilProperty() != null) {
            result.put("cooldownUntilProperty", cfg.cooldownUntilProperty());
        }
        if (cfg.quality() != null) {
            result.put("quality", canonicalizeQualitySpec(asStringMap(spec.get("quality"), "quality"), "TARGET spec.quality"));
        }
        return Collections.unmodifiableMap(result);
    }

    private static void rejectUnknownKeys(Map<String, Object> map, Set<String> allowed, String context) {
        for (String key : map.keySet()) {
            if (!allowed.contains(key)) {
                throw new IllegalArgumentException("Unknown field '" + key + "' in " + context);
            }
        }
    }

    private static Map<String, Object> asStringMap(Object raw, String context) {
        if (!(raw instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException(context + " must be a JSON object");
        }
        var result = new LinkedHashMap<String, Object>();
        map.forEach((k, v) -> {
            if (!(k instanceof String key) || key.isBlank()) {
                throw new IllegalArgumentException(context + " keys must be non-blank strings");
            }
            result.put(key, v);
        });
        return result;
    }

    private static String requireString(Map<String, Object> map, String key, String context) {
        Object raw = map.get(key);
        if (!(raw instanceof String s) || s.isBlank()) {
            throw new IllegalArgumentException(context + "." + key + " must be a non-blank string");
        }
        return s.trim();
    }

    private static BigDecimal requireFiniteNumber(Map<String, Object> map, String key, String context) {
        BigDecimal parsed = QualityThreshold.parseNumber(map.get(key));
        if (parsed == null) {
            throw new IllegalArgumentException(context + "." + key + " must be a finite number");
        }
        return parsed;
    }

    private static long requirePositiveLong(Map<String, Object> map, String key, String context) {
        Object raw = map.get(key);
        if (!(raw instanceof Integer || raw instanceof Long)) {
            throw new IllegalArgumentException(context + "." + key + " must be a positive integer");
        }
        long value = ((Number) raw).longValue();
        if (value <= 0L) {
            throw new IllegalArgumentException(context + "." + key + " must be positive");
        }
        return value;
    }
}
