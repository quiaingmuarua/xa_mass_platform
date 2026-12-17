package com.xa.mass.shortsse;

import com.xa.mass.server.task.call.TaskRpcStreamService;
import java.util.UUID;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.springframework.http.MediaType;
import tools.jackson.databind.ObjectMapper;

/** Writes each verified frame directly through the Servlet response buffer. */
final class ShortSseResponse {
    private final ShortSseWriteGate writer;
    private final ObjectMapper mapper;

    ShortSseResponse(ShortSseWriteGate writer, ObjectMapper mapper) {
        this.writer = writer;
        this.mapper = mapper;
    }

    void write(UUID callId, TaskRpcStreamService.Execution execution, HttpServletResponse response) throws IOException {
        response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Accel-Buffering", "no");
        response.getOutputStream().write(": admitted\n\n".getBytes(StandardCharsets.UTF_8));
        response.flushBuffer();
        try {
            var complete = execution.consume((seq, data) -> {
                writer.beforeData(callId, seq);
                event(response, "data", Map.of("seq", seq, "data", data));
            });
            event(response, "complete", complete);
        } catch (TaskRpcStreamService.Failure failure) {
            event(response, "error", Map.of("reason", failure.reason()));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void event(HttpServletResponse response, String name, Object value) throws IOException {
        response.getOutputStream().write(("event: " + name + "\ndata: " + mapper.writeValueAsString(value) + "\n\n")
                .getBytes(StandardCharsets.UTF_8));
        response.flushBuffer();
    }
}
