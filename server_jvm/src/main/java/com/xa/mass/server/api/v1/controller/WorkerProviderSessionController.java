package com.xa.mass.server.api.v1.controller;

import com.xa.mass.server.api.ApiTags;
import com.xa.mass.server.api.TaskCallerHttpConfiguration.Capability;
import com.xa.mass.server.api.v1.contract.ApiErrorResponse;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.worker.preparation.WorkerProviderAdmission;
import com.xa.mass.server.worker.resource.ServiceWorkers;
import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = ApiTags.WORKER_RESOURCES)
public final class WorkerProviderSessionController {
    private final WorkerProviderAdmission admission;
    private final ServiceWorkers workers;

    public WorkerProviderSessionController(WorkerProviderAdmission admission, ServiceWorkers workers) {
        this.admission = admission;
        this.workers = workers;
    }

    @GetMapping("/api/v1/me/worker-groups/{workerGroupId}")
    @Capability("workers.provide")
    @Operation(summary = "Sample scheduling states for my own registered Workers in a granted Group",
            description = "Up to 100 Group descriptors are checked. An empty sample is not proof of absence or disconnection.")
    @ApiResponse(responseCode = "200", description = "Observed states by owned Worker ID")
    @ApiResponse(responseCode = "400", description = "Invalid request",
            content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
    @ApiResponse(responseCode = "403", description = "Group not granted for supply",
            content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
    @ApiResponse(responseCode = "503", description = "Observation unavailable",
            content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
    public ResponseEntity<Map<String,String>> own(@Parameter(hidden = true) TaskCaller caller,
                                                  @PathVariable String workerGroupId) {
        String user = admission.requireUser(caller, workerGroupId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(workers.ownScheduling(workerGroupId, user));
    }

    /** Internal gateway subrequest. Registration grants are checked at Prepare, not reconnect. */
    @Hidden
    @Capability("workers.provide")
    @GetMapping("/api/v1/worker-provider/session")
    public ResponseEntity<Void> authorize(TaskCaller caller) {
        return ResponseEntity.noContent().header("X-XA-Provider-User", admission.requireUser(caller))
                .header("Cache-Control", "no-store").build();
    }
}
