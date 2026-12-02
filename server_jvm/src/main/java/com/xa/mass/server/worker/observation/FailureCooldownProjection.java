package com.xa.mass.server.worker.observation;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure failure-streak cooldown projection driven by {@code worker.execution.failed}
 * and {@code worker.execution.succeeded}. Zero I/O, zero timers.
 */
public final class FailureCooldownProjection {
    private final int failureThreshold;
    private final long cooldownMillis;
    private final String streakProperty;
    private final String cooldownUntilProperty;

    public FailureCooldownProjection(
            int failureThreshold,
            long cooldownMillis,
            String streakProperty,
            String cooldownUntilProperty
    ) {
        if (failureThreshold <= 0 || cooldownMillis <= 0
                || streakProperty == null || streakProperty.isBlank()
                || cooldownUntilProperty == null || cooldownUntilProperty.isBlank()
                || streakProperty.equals(cooldownUntilProperty)) {
            throw new IllegalArgumentException("Invalid failure cooldown parameters");
        }
        this.failureThreshold = failureThreshold;
        this.cooldownMillis = cooldownMillis;
        this.streakProperty = streakProperty;
        this.cooldownUntilProperty = cooldownUntilProperty;
    }

    public Map<String, Object> projectFailure(Map<String, Object> properties, List<Long> observations) {
        if (observations.isEmpty()) {
            return Map.of();
        }
        long streak = properties.containsKey(streakProperty) ? nonNegativeInteger(properties.get(streakProperty)) : 0L;
        long prevCooldown = properties.containsKey(cooldownUntilProperty)
                ? nonNegativeInteger(properties.get(cooldownUntilProperty))
                : 0L;
        long cooldownUntil = prevCooldown;
        boolean cooldownTriggered = false;
        for (long observedAt : observations) {
            if (observedAt < 0) {
                throw new IllegalArgumentException("Negative observation time");
            }
            streak = Math.addExact(streak, 1L);
            if (streak >= failureThreshold) {
                long candidateUntil = Math.addExact(observedAt, cooldownMillis);
                if (candidateUntil > cooldownUntil) {
                    cooldownUntil = candidateUntil;
                    cooldownTriggered = true;
                }
            }
        }
        var patch = new LinkedHashMap<String, Object>();
        patch.put(streakProperty, streak);
        if (cooldownTriggered) {
            patch.put(cooldownUntilProperty, cooldownUntil);
        }
        return Map.copyOf(patch);
    }

    public Map<String, Object> projectSuccess(Map<String, Object> properties, List<Long> observations) {
        if (observations.isEmpty() || !properties.containsKey(streakProperty)) {
            return Map.of();
        }
        long streak = nonNegativeInteger(properties.get(streakProperty));
        if (streak == 0L) {
            return Map.of();
        }
        return Map.of(streakProperty, 0L);
    }

    private static long nonNegativeInteger(Object value) {
        long result = switch (value) {
            case Byte number -> number.longValue();
            case Short number -> number.longValue();
            case Integer number -> number.longValue();
            case Long number -> number;
            case BigInteger number -> number.longValueExact();
            case BigDecimal number -> number.longValueExact();
            default -> throw new IllegalArgumentException("Failure cooldown fields must be integers");
        };
        if (result < 0) {
            throw new IllegalArgumentException("Failure cooldown fields must be non-negative");
        }
        return result;
    }
}
