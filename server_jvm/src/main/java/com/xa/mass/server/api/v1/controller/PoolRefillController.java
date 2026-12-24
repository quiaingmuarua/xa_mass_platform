package com.xa.mass.server.api.v1.controller;

import com.xa.mass.server.api.ApiTags;
import com.xa.mass.server.api.v1.contract.ApiErrorResponse;
import com.xa.mass.server.pool.PoolRefillDirectory;
import com.xa.mass.server.task.access.TaskCaller;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = ApiTags.WORKER_RESOURCES)
@RequestMapping("/api/v1/pools/{poolName}/worker-groups/{workerGroupId}/refill-policy")
@ApiResponses({
        @ApiResponse(responseCode = "400", description = "Invalid service scope, target or count",
                content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
        @ApiResponse(responseCode = "403", description = "Insufficient platform or Project access",
                content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
        @ApiResponse(responseCode = "503", description = "Pool directory unavailable",
                content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
})
public final class PoolRefillController {
    private final PoolRefillDirectory policies;

    public PoolRefillController(PoolRefillDirectory policies) {
        this.policies = policies;
    }

    @GetMapping
    @ApiResponse(responseCode = "200", description = "Current policy and process-local target counts",
            content = @Content(schema = @Schema(implementation = PoolRefillDirectory.View.class)))
    @Operation(summary = "Observe managed refill declarations, last selection and full local target coverage")
    public PoolRefillDirectory.View getRefillPolicy(@Parameter(hidden = true) TaskCaller caller,
            @PathVariable String poolName, @PathVariable String workerGroupId) {
        return policies.get(caller, workerGroupId, poolName);
    }

    @PutMapping
    @Operation(summary = "Replace one opted-in service refill policy without changing resident stock")
    @ApiResponse(responseCode = "409", description = "Stale revision or read-only directory",
            content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
    @ApiResponse(responseCode = "200", description = "Saved policy, adoption observed independently",
            content = @Content(schema = @Schema(implementation = PoolRefillDirectory.View.class)))
    public PoolRefillDirectory.View putRefillPolicy(@Parameter(hidden = true) TaskCaller caller,
            @PathVariable String poolName, @PathVariable String workerGroupId,
            @RequestBody PoolRefillDirectory.Policy policy) {
        return policies.put(caller, workerGroupId, poolName, policy);
    }
}
