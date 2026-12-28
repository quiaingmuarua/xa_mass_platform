package com.xa.mass.scenario.batchchecks;

import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.api.TaskCallerHttpConfiguration.Capability;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.io.InputStream;
import org.springframework.http.MediaType;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ContentDisposition;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import com.xa.mass.server.operation.OperationAlreadyRunningException;

@RestController
@RequestMapping("/api/v1/batch-checks")
public final class BatchCheckController {
    private final BatchCheckTaskService tasks;
    private final BatchCheckConfigurationStore configurations;
    private final BatchCheckCredits credits;
    private final BatchCheckScenarioConfiguration.BatchCheckConfigurationActivator activator;
    public BatchCheckController(BatchCheckTaskService tasks, BatchCheckConfigurationStore configurations,
            BatchCheckCredits credits, BatchCheckScenarioConfiguration.BatchCheckConfigurationActivator activator) {
        this.tasks = tasks; this.configurations = configurations; this.credits = credits; this.activator = activator;
    }
    @Capability("batch-checks.configuration")
    @GetMapping("/configuration") public Object configuration(TaskCaller caller) { caller.requirePermission("batch-checks.configuration"); caller.requireProject("batch-checks"); return configurations.view(); }
    @Capability("batch-checks.configuration")
    @PutMapping("/configuration") public Object saveConfiguration(TaskCaller caller, @RequestBody Map<String, Object> input) {
        caller.requirePermission("batch-checks.configuration"); caller.requireProject("batch-checks");
        final String fingerprint;
        try {
            BatchCheckSettings.object(input, java.util.Set.of("expectedFingerprint", "configuration"), java.util.Set.of(), "request");
            fingerprint = BatchCheckSpecification.text(input.get("expectedFingerprint"), 64);
        } catch (IllegalArgumentException invalid) {
            throw new BatchCheckConfigurationException(400, BatchCheckConfigurationException.Code.INVALID_CONFIGURATION,
                    "save", invalid.getMessage(), invalid);
        }
        return configurations.save(fingerprint, input.get("configuration"));
    }
    @Capability("batch-checks.configuration")
    @PostMapping("/configuration:activate") public Object activateConfiguration(TaskCaller caller, @RequestBody Map<String, Object> input) {
        caller.requirePermission("batch-checks.configuration"); caller.requireProject("batch-checks");
        final String fingerprint;
        try {
            BatchCheckSettings.object(input, java.util.Set.of("expectedFingerprint"), java.util.Set.of(), "request");
            fingerprint = BatchCheckSpecification.text(input.get("expectedFingerprint"), 64);
        } catch (IllegalArgumentException invalid) {
            throw new BatchCheckConfigurationException(400, BatchCheckConfigurationException.Code.INVALID_CONFIGURATION,
                    "activate", invalid.getMessage(), invalid);
        }
        return activator.activate(fingerprint);
    }
    @ExceptionHandler(BatchCheckConfigurationException.class)
    ResponseEntity<?> configurationFailure(BatchCheckConfigurationException failure) {
        return ResponseEntity.status(failure.status).body(Map.of("errorCode", failure.code.name(), "message", failure.getMessage()));
    }
    @Capability("batch-checks.tasks")
    @GetMapping("/catalog") public Object catalog(TaskCaller caller) { caller.require("batch-checks.tasks","batch-checks"); return tasks.catalog(); }
    @Capability("batch-checks.tasks")
    @PostMapping("/tasks") public ResponseEntity<?> create(TaskCaller caller, @RequestBody Map<String, Object> input) {
        return ResponseEntity.status(201).body(tasks.create(caller, input));
    }
    @Capability("batch-checks.tasks")
    @GetMapping("/tasks/{taskId}/credits")
    public BatchCheckCredits.View credits(TaskCaller caller, @PathVariable String taskId, @RequestParam(required = false) String requestId) {
        return credits.view(caller, taskId, requestId);
    }
    @Capability("batch-checks.tasks")
    @GetMapping("/tasks/{taskId}/results")
    public Object results(TaskCaller caller,
            @PathVariable String taskId) { return tasks.results(caller, taskId); }
    @Capability("batch-checks.tasks")
    @PostMapping(value = "/tasks/{taskId}/seeds:import", consumes = "text/plain")
    public Object importSeeds(TaskCaller caller, @PathVariable String taskId, InputStream input) { return tasks.importSeeds(caller, taskId, input); }
    @Capability("batch-checks.tasks")
    @PostMapping("/tasks/{taskId}/results:export")
    public ResponseEntity<StreamingResponseBody> export(TaskCaller caller, @PathVariable String taskId, @RequestParam(defaultValue = "all") String filter) {
        var file = tasks.export(caller, taskId, filter);
        return ResponseEntity.ok().contentType(new MediaType("text", "csv", java.nio.charset.StandardCharsets.UTF_8))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(file.fileName()).build().toString())
                .header("X-Export-Count", Long.toString(file.count()))
                .body(output -> tasks.transferExport(file, output));
    }
    @ExceptionHandler(OperationAlreadyRunningException.class)
    ResponseEntity<?> busy() { return ResponseEntity.status(409).body(Map.of("message", "任务导出正在进行，请稍后重试")); }
    @ExceptionHandler(BatchCheckTaskService.RequestFailure.class)
    ResponseEntity<?> failure(BatchCheckTaskService.RequestFailure failure) {
        var body = new LinkedHashMap<String, Object>();
        body.put("message", failure.getMessage());
        if (failure.taskId != null) body.put("taskId", failure.taskId);
        if (failure.confirmedAdded != null) body.put("confirmedAddedCount", failure.confirmedAdded);
        if (failure.existing != null) body.put("existingCount", failure.existing);
        return ResponseEntity.status(failure.status).body(body);
    }
}
