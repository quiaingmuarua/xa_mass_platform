package com.xa.mass.shortsse;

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

    void write(ShortSseSessions.Session session, HttpServletResponse response) throws IOException {
        session.writerStarted();
        try {
            response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
            response.setHeader("Cache-Control", "no-store");
            response.setHeader("X-Accel-Buffering", "no");
            stream(session, response);
        } finally {
            session.writerExited();
            session.failed("writer_closed");
        }
    }

    private void stream(ShortSseSessions.Session session, HttpServletResponse response) throws IOException {
        response.getOutputStream().write(": admitted\n\n".getBytes(StandardCharsets.UTF_8));
        response.flushBuffer();
        while (true) {
            try {
                switch (session.next()) {
                    case ShortSseSessions.Trace trace -> event(response, "trace", trace);
                    case ShortSseSessions.Data data -> {
                        boolean flushed = false;
                        try {
                            writer.beforeData(session.callId, data.seq());
                            if (session.active()) {
                                event(response, "data", Map.of("seq", data.seq(), "data", data.data()));
                                flushed = true;
                            }
                        } finally {
                            session.wrote(data, flushed);
                        }
                    }
                    case null -> {
                        var complete = session.complete();
                        if (complete != null) event(response, "complete", complete);
                        else event(response, "error", Map.of("reason", session.failure()));
                        return;
                    }
                }
            } catch (InterruptedException cancelled) {
                session.failed("writer_interrupted");
            }
        }
    }

    private void event(HttpServletResponse response, String name, Object value) throws IOException {
        response.getOutputStream().write(("event: " + name + "\ndata: " + mapper.writeValueAsString(value) + "\n\n")
                .getBytes(StandardCharsets.UTF_8));
        response.flushBuffer();
    }
}
