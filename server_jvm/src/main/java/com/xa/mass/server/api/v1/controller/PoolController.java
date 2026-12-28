package com.xa.mass.server.api.v1.controller;

import com.xa.mass.server.api.ApiTags;
import com.xa.mass.server.api.v1.contract.ApiErrorResponse;
import com.xa.mass.server.pool.PoolInstanceDirectory;
import com.xa.mass.server.task.access.TaskCaller;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = ApiTags.WORKER_RESOURCES)
@RequestMapping("/api/v1/pools")
@ApiResponses({
        @ApiResponse(responseCode = "400", description = "Pool request or spec is invalid",
                content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
        @ApiResponse(responseCode = "503", description = "Pool directory storage or dependency is unavailable",
                content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
})
public final class PoolController {
    private final PoolInstanceDirectory pools;

    public PoolController(PoolInstanceDirectory pools) {
        this.pools = pools;
    }

    @GetMapping
    @Operation(summary = "List startup and control-plane Pool Instances from in-memory snapshots without PostgreSQL or Redis I/O")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Current Pool directory",
                    content = @Content(schema = @Schema(implementation = PoolInstanceDirectory.PoolDirectoryResponse.class))),
            @ApiResponse(responseCode = "403", description = "Caller lacks runtime.view permission",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
    })
    public PoolInstanceDirectory.PoolDirectoryResponse list(@Parameter(hidden = true) TaskCaller caller) {
        return pools.list(caller);
    }

    @PostMapping
    @Operation(summary = "Register a declarative control-plane Pool Instance (ANY, WINDOW, or TARGET; administrator only)")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Registered Pool Instance",
                    content = @Content(schema = @Schema(implementation = PoolInstanceDirectory.PoolInstanceView.class))),
            @ApiResponse(responseCode = "403", description = "Platform management permission and platform-wide scope required",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "409", description = "Pool directory is read-only, limit reached, or Pool/function name conflicts",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
    })
    public PoolInstanceDirectory.PoolInstanceView create(
            @Parameter(hidden = true) TaskCaller caller,
            @RequestBody PoolInstanceDirectory.CreatePoolRequest request
    ) {
        return pools.create(caller, request);
    }

    @DeleteMapping("/{poolName}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Delete an unused control-plane Pool Instance (administrator only, idempotent when absent)")
    @ApiResponses({
            @ApiResponse(responseCode = "204", description = "Pool deleted or already absent"),
            @ApiResponse(responseCode = "403", description = "Platform management permission and platform-wide scope required",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "409", description = "Pool directory is read-only, Pool is startup-configured, or still bound by Projects/Tasks",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
    })
    public void delete(
            @Parameter(hidden = true) TaskCaller caller,
            @PathVariable String poolName
    ) {
        pools.delete(caller, poolName);
    }
}
