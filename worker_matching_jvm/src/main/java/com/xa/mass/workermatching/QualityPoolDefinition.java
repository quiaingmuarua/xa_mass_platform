package com.xa.mass.workermatching;

import java.util.Objects;

/** Passive immutable declaration for a {@code QUALITY} threshold Pool over PlatformProperties. */
public record QualityPoolDefinition(
        String poolName,
        String functionName,
        QualityThreshold threshold
) {
    public QualityPoolDefinition {
        requireNonBlank(poolName, "poolName");
        requireNonBlank(functionName, "functionName");
        Objects.requireNonNull(threshold, "threshold");
    }

    private static void requireNonBlank(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must be non-blank");
        }
    }
}
