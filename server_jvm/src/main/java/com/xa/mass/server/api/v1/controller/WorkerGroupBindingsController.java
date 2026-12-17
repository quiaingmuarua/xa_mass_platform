package com.xa.mass.server.api.v1.controller;

import com.xa.mass.server.api.TaskCallerHttpConfiguration.Capability;
import com.xa.mass.server.api.ApiTags;
import com.xa.mass.server.api.RequestIdFilter;
import com.xa.mass.server.api.v1.contract.runtimeview.WorkerGroupBindingsResponse;
import com.xa.mass.server.api.v1.contract.runtimeview.WorkerGroupBindingsDirectoryResponse;
import com.xa.mass.server.api.v1.contract.ApiErrorResponse;
import com.xa.mass.server.runtimeview.WorkerGroupBindingsQueryService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

@Tag(name = ApiTags.RUNTIME_VIEW)
@RestController
@RequestMapping("/api/v1/runtime-view/worker-groups")
public class WorkerGroupBindingsController {
    private final WorkerGroupBindingsQueryService bindings;
    public WorkerGroupBindingsController(WorkerGroupBindingsQueryService bindings) { this.bindings = bindings; }

    @Capability("runtime.view")
    @GetMapping("/bindings")
    @Operation(summary = "List Groups from startup Matching configuration and current Project bindings",
            description = "Returns Project topology, Pool options from startup Matching configuration, "
                    + "and current non-pool Matching functions for the listed Groups.")
    public WorkerGroupBindingsDirectoryResponse directory() { return bindings.directory(); }

    @Capability("runtime.view")
    @GetMapping("/{workerGroupId}/bindings")
    @Operation(summary = "Read a Group's Matching capabilities, host-configured bindings and current Projects")
    @ApiResponses({
        @ApiResponse(responseCode = "200", description = "Current Matching capabilities and Project references, host-configured window, "
                + "target and feedback bindings, and the Group descriptor if registered",
                content = @Content(schema = @Schema(implementation = WorkerGroupBindingsResponse.class))),
        @ApiResponse(responseCode = "400", description = "Invalid Group identity",
                content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
        @ApiResponse(responseCode = "503", description = "Group Owner read unavailable",
                content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
    })
    public WorkerGroupBindingsResponse load(@io.swagger.v3.oas.annotations.Parameter(hidden = true)
            com.xa.mass.server.task.access.TaskCaller caller, @PathVariable String workerGroupId, HttpServletRequest request) {
        return bindings.load(caller.hasPermission("platform.use"), workerGroupId, (String) request.getAttribute(RequestIdFilter.ATTRIBUTE_NAME));
    }
}
