package com.xa.mass.server.api.v1.contract.runtimeview;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.jspecify.annotations.Nullable;

public record WorkerPoolObserveRequest(
        @NotBlank @Size(max = 128) String poolName,
        @Nullable @Min(1) @Max(50) Integer bucketLimit,
        @Nullable @Min(1) @Max(50) Integer sampleLimit,
        @Nullable @Size(max = 128) String bucketKey
) {
}
