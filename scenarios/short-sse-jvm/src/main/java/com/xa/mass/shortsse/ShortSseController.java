package com.xa.mass.shortsse;

import com.xa.mass.server.task.access.TaskCaller;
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
    private final ShortSseService service;
    private final ShortSseSessions sessions;
    private final ShortSseWriteGate writer;
    private final ObjectMapper mapper;

    ShortSseController(ShortSseService service, ShortSseSessions sessions, ShortSseWriteGate writer, ObjectMapper mapper) {
        this.service = service;
        this.sessions = sessions;
        this.writer = writer;
        this.mapper = mapper;
    }

    @PostMapping(value = "/{id}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    void open(TaskCaller caller, @PathVariable("id") UUID id, @RequestBody Request input,
            HttpServletResponse response) throws IOException {
        var session = service.open(caller, id, input.taskId(), input.source(),
                messageId -> response.setHeader("X-XA-Message-Id", messageId));
        new ShortSseResponse(writer, mapper).write(session, response);
    }

    @DeleteMapping("/{id}")
    ResponseEntity<Void> cancel(TaskCaller caller, @PathVariable("id") UUID id) {
        sessions.cancel(id, caller.identityKey());
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/metrics")
    Map<String, Long> metrics(TaskCaller caller) {
        caller.requireAdmin();
        return sessions.snapshot();
    }

}
