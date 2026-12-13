package com.xa.mass.server.assembly.pacer;

import com.xa.mass.kernel.pacer.KernelPacerRuntime;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(
        prefix = "xa.mass.kernel-pacer",
        ignoreUnknownFields = false
)
public record KernelPacerProperties(
        boolean enabled,
        KernelPacerRuntime.PolicyPreset preset,
        Duration shutdownTimeout,
        @DefaultValue("100") int assignmentBatchLimit,
        Map<String, Duration> executionLeaseByGroup
) {
    public KernelPacerProperties {
        Objects.requireNonNull(preset, "preset");
        requirePositive(shutdownTimeout, "shutdownTimeout");
        executionLeaseByGroup = executionLeaseByGroup == null ? Map.of() : Map.copyOf(executionLeaseByGroup);
    }

    private static void requirePositive(Duration value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
    }
}
