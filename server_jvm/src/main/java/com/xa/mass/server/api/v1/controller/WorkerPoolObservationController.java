package com.xa.mass.server.api.v1.controller;

import com.xa.mass.server.api.TaskCallerHttpConfiguration.Capability;
import com.xa.mass.server.api.ApiTags;
import com.xa.mass.server.api.v1.contract.ApiErrorResponse;
import com.xa.mass.server.api.v1.contract.runtimeview.WorkerPoolObserveRequest;
import com.xa.mass.server.api.v1.contract.runtimeview.WorkerPoolObserveResponse;
import com.xa.mass.server.api.v1.contract.runtimeview.WorkerPoolSummaryResponse;
import com.xa.mass.server.runtimeview.WorkerPoolObservationService;
import com.xa.mass.server.task.access.TaskCaller;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = ApiTags.RUNTIME_VIEW)
@RestController
@RequestMapping("/api/v1/runtime-view")
public class WorkerPoolObservationController {
    private final WorkerPoolObservationService observation;

    public WorkerPoolObservationController(WorkerPoolObservationService observation) {
        this.observation = observation;
    }

    @Capability("runtime.view")
    @GetMapping("/worker-pools/summary")
    @Operation(summary = "Read process-local CandidateBudget and per-(WorkerGroup, Pool) inventory summary without Redis I/O")
    @ApiResponses({
            @ApiResponse(
                    responseCode = "200",
                    description = "Process-local CandidateBudget and Pool stock summary",
                    content = @Content(schema = @Schema(implementation = WorkerPoolSummaryResponse.class))
            ),
            @ApiResponse(
                    responseCode = "403",
                    description = "Caller lacks runtime.view permission",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))
            )
    })
    public WorkerPoolSummaryResponse summarize(@Parameter(hidden = true) TaskCaller caller) {
        return observation.summarize(caller);
    }

    @Capability("runtime.view")
    @PostMapping("/worker-groups/{workerGroupId}/pools:observe")
    @Operation(summary = "Observe bounded buckets and sampled Workers for one configured (WorkerGroup, Pool) without Redis I/O")
    @ApiResponses({
            @ApiResponse(
                    responseCode = "200",
                    description = "Bounded Pool bucket summary and Worker samples",
                    content = @Content(schema = @Schema(implementation = WorkerPoolObserveResponse.class))
            ),
            @ApiResponse(
                    responseCode = "400",
                    description = "Invalid WorkerGroup, Pool name, or sample bounds",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))
            ),
            @ApiResponse(
                    responseCode = "403",
                    description = "Caller lacks runtime.view permission",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))
            )
    })
    public WorkerPoolObserveResponse observe(
            @Parameter(hidden = true) TaskCaller caller,
            @PathVariable String workerGroupId,
            @Valid @RequestBody WorkerPoolObserveRequest request
    ) {
        return observation.observe(caller, workerGroupId, request);
    }
}
