package com.xa.mass.shortsse;

import com.xa.mass.kernel.assignment.WorkerQuery;
import com.xa.mass.server.api.v1.contract.task.TaskItemRequest;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.task.call.TaskRpcStreamService;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

/** The Scenario owns the HTTP event representation; execution and binding stay with the Server. */
@RestController
@RequestMapping("/api/v1/internal/short-sse")
final class ShortSseController {
    record Request(String taskId, String source) {}
    private final TaskRpcStreamService service;
    private final ShortSseWriteGate writer;
    private final ObjectMapper mapper;

    ShortSseController(TaskRpcStreamService service, ShortSseWriteGate writer, ObjectMapper mapper) {
        this.service = service;
        this.writer = writer;
        this.mapper = mapper;
    }

    @PostMapping(value = "/{id}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    void open(TaskCaller caller, @PathVariable("id") UUID id, @RequestBody Request input,
            HttpServletResponse response) throws IOException {
        if (input.taskId() == null || input.taskId().isBlank() || input.source() == null
                || !input.source().matches("[A-Za-z0-9_-]{1,96}"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var item = new TaskItemRequest(UUID.randomUUID().toString(), ShortSseConfiguration.EVENT,
                Map.of("source", input.source()), null, 5_000L, new WorkerQuery("worker.any", Map.of()));
        try (var execution = service.submit(caller, TaskCaller.RAW_INPUT, caller, id, input.taskId(), item,
                null, messageId -> response.setHeader("X-XA-Message-Id", messageId))) {
            new ShortSseResponse(writer, mapper).write(id, execution, response);
        }
    }

    @DeleteMapping("/{id}")
    ResponseEntity<Void> cancel(TaskCaller caller, @PathVariable("id") UUID id) {
        service.cancel(id, caller);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/metrics")
    Map<String, Long> metrics(TaskCaller caller) {
        caller.requirePlatformManagement();
        return service.snapshot();
    }

}
