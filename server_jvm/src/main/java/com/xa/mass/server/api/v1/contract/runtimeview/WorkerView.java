package com.xa.mass.server.api.v1.contract.runtimeview;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.Map;
import org.jspecify.annotations.Nullable;

public record WorkerView(
        String workerId,
        String workerGroupId,
        String endpointManagerId,
        Map<String, Object> workerProperties,
        Map<String, Object> platformProperties,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(description = "Registered supplier, only for authorized platform observations with status registered")
        @Nullable String providerUserId,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(description = "Registration evidence, independent of current connection and eligibility",
                allowableValues = {"registered", "built-in", "unassociated", "unknown"})
        @Nullable String providerOwnerStatus
) {
}
