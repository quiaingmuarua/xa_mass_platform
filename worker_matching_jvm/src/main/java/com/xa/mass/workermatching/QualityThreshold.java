package com.xa.mass.workermatching;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Immutable numeric threshold predicate over a literal top-level {@code PlatformProperties} key.
 * Evaluates strictly against platform/external state—never Worker-reported {@code WorkerFacts}.
 */
public record QualityThreshold(
        String scoreProperty,
        BigDecimal minScore,
        @Nullable BigDecimal maxScore
) {
    public enum Outcome {
        QUALIFIED,
        OUT_OF_RANGE,
        MISSING,
        MALFORMED
    }

    public QualityThreshold {
        if (scoreProperty == null || scoreProperty.isBlank()) {
            throw new IllegalArgumentException("scoreProperty must be non-blank");
        }
        Objects.requireNonNull(minScore, "minScore");
        if (maxScore != null && maxScore.compareTo(minScore) < 0) {
            throw new IllegalArgumentException("maxScore must be greater than or equal to minScore");
        }
    }

    public QualityThreshold(String scoreProperty, BigDecimal minScore) {
        this(scoreProperty, minScore, null);
    }

    /** Evaluates one Worker's PlatformProperties map against inclusive {@code [minScore, maxScore]}. */
    public Outcome evaluate(@Nullable Map<String, Object> platformProperties) {
        if (platformProperties == null || !platformProperties.containsKey(scoreProperty)) {
            return Outcome.MISSING;
        }
        Object raw = platformProperties.get(scoreProperty);
        if (raw == null) {
            return Outcome.MISSING;
        }
        BigDecimal value = parseNumber(raw);
        if (value == null) {
            return Outcome.MALFORMED;
        }
        if (value.compareTo(minScore) < 0) {
            return Outcome.OUT_OF_RANGE;
        }
        if (maxScore != null && value.compareTo(maxScore) > 0) {
            return Outcome.OUT_OF_RANGE;
        }
        return Outcome.QUALIFIED;
    }

    /** Parses a JSON numeric value strictly without string coercion or non-finite values. */
    public static @Nullable BigDecimal parseNumber(@Nullable Object raw) {
        return switch (raw) {
            case Byte n -> BigDecimal.valueOf(n.longValue());
            case Short n -> BigDecimal.valueOf(n.longValue());
            case Integer n -> BigDecimal.valueOf(n.longValue());
            case Long n -> BigDecimal.valueOf(n);
            case BigInteger n -> new BigDecimal(n);
            case BigDecimal n -> n;
            case Float n -> Float.isFinite(n) ? BigDecimal.valueOf(n.doubleValue()) : null;
            case Double n -> Double.isFinite(n) ? BigDecimal.valueOf(n) : null;
            case null -> null;
            default -> null;
        };
    }
}
