package com.xa.mass.server.api.v1.controller;

import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.worker.preparation.WorkerProviderAdmission;
import io.swagger.v3.oas.annotations.Hidden;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Loopback authentication subrequest used by the TLS gateway on each Provider WebSocket upgrade. */
@RestController
@Hidden
public final class WorkerProviderSessionController {
    private final WorkerProviderAdmission admission;

    public WorkerProviderSessionController(WorkerProviderAdmission admission) {
        this.admission = admission;
    }

    @GetMapping("/api/v1/worker-provider/session")
    public ResponseEntity<Void> authorize(TaskCaller caller) {
        return ResponseEntity.noContent().header("X-XA-Provider-User", admission.requireUser(caller))
                .header("Cache-Control", "no-store").build();
    }
}
