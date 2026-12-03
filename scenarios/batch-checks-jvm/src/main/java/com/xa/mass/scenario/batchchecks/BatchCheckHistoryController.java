package com.xa.mass.scenario.batchchecks;

import com.xa.mass.kernel.task.TaskRuntime.TaskDescriptor;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.task.history.TaskHistoryService;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

@RestController
@RequestMapping("/api/v1/storage/batch-checks/tasks")
public final class BatchCheckHistoryController {
    private final TaskHistoryService history;
    private final BatchCheckContracts contracts;
    public BatchCheckHistoryController(TaskHistoryService history, BatchCheckContracts contracts) {
        this.history = history; this.contracts = contracts;
    }
    @GetMapping("/{historyId}/results")
    public Map<String, Object> results(TaskCaller caller, @PathVariable String historyId) {
        var task = require(caller, historyId);
        return BatchCheckResultViews.preview(task.taskId(), snapshot(task), history.preview(caller, historyId));
    }
    @PostMapping("/{historyId}/results:export")
    public ResponseEntity<StreamingResponseBody> export(TaskCaller caller, @PathVariable String historyId,
            @RequestParam(defaultValue = "all") String filter) {
        var task = require(caller, historyId);
        var file = BatchCheckResultViews.export(task.taskId(), snapshot(task), filter, consumer -> history.forEachResult(caller, historyId, consumer));
        return ResponseEntity.ok().contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(file.fileName()).build().toString())
                .header("X-Export-Count", Long.toString(file.count()))
                .body(output -> history.transferAndDelete(file.file(), output));
    }
    private TaskDescriptor require(TaskCaller caller, String id) {
        var task = history.requireInput(caller, id, "batch-checks", "batch-checks");
        if (!"batch-checks".equals(task.metadata().get("scenario")))
            throw new ServerException(ServerErrorCode.TASK_OPERATION_NOT_SUPPORTED, "batchChecks.history", null, null);
        return task;
    }
    private BatchCheckTaskSnapshot snapshot(TaskDescriptor task) {
        try { return BatchCheckTaskSnapshot.read(task.workerGroupId(), task.metadata(), contracts); }
        catch (IllegalArgumentException invalid) {
            throw new ServerException(ServerErrorCode.TASK_OPERATION_NOT_SUPPORTED, "batchChecks.historyContract", "Saved check contract is unavailable", invalid);
        }
    }
    @ExceptionHandler(BatchCheckTaskService.RequestFailure.class)
    ResponseEntity<?> failure(BatchCheckTaskService.RequestFailure failure) {
        return ResponseEntity.status(failure.status).body(Map.of("message", failure.getMessage()));
    }
}
