package com.xa.mass.shortsse;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Anthropic Messages JSON and SSE termination rules. */
final class MessagesResponse extends InferenceResponse {
    private boolean started, delta, stopped, failed, nativeStart, reason, doneMarker;
    private String lastEvent;

    MessagesResponse(HttpServletResponse response, ObjectMapper mapper) {
        super(response, mapper, false);
    }

    @Override boolean finish(boolean streaming) throws IOException {
        if (streaming) {
            if (!stopped) throw invalid("sse_missing_stop");
            if (failed) { error(502); return false; }
            if (!nativeStart || !reason) throw invalid("sse_incomplete");
            send(lastEvent);
            return true;
        }
        String raw = buffer.toString();
        JsonNode message = json.readTree(raw);
        if (!"message".equals(message.path("type").asString("")) || !message.path("content").isArray())
            throw invalid("protocol");
        response.setContentType("application/json");
        if (observation != null) observation.message(message, false);
        send(raw);
        return hasStopReason(message);
    }

    // Keep forwarding compatible Messages, but never learn a preference from a bare terminal record.
    private static boolean hasStopReason(JsonNode node) {
        var stop = node.path("stop_reason");
        return stop.isString() && !stop.asString().isBlank();
    }

    @Override void event(String raw) throws IOException {
        if (stopped) {
            if (commentsOnly(raw)) return;
            // Some gateways append this standalone transport marker to a
            // complete Messages stream. It neither ends a message nor verifies it.
            if (lastEvent != null && nativeStart && reason && !doneMarker && "data: [DONE]\n".equals(raw)) {
                doneMarker = true;
                return;
            }
            throw invalid("sse_after_stop");
        }
        var payload = payload(raw);
        if (payload == null) return;
        String type = payload.path("type").asString();
        if ("error".equals(type)) {
            if (observation != null) observation.fail(CallObserver.Outcome.upstream_error, "upstream_event");
            stopped = failed = true;
            return;
        }
        if ("message_start".equals(type)) {
            if (started) throw invalid("sse_order");
            started = true;
            var message = payload.path("message");
            if (observation != null) observation.message(message, false);
            nativeStart = "message".equals(message.path("type").asString("")) && message.path("content").isArray();
        } else if (!started && !"ping".equals(type)) throw invalid("sse_order");
        if ("message_delta".equals(type)) {
            if (observation != null) observation.message(payload, true);
            delta = true;
            reason |= hasStopReason(payload.path("delta"));
        }
        if ("message_stop".equals(type)) {
            if (observation != null) observation.nativeStop = true;
            if (!delta) throw invalid("sse_order");
            stopped = true;
            lastEvent = raw + "\n";
            return;
        }
        if (!response.isCommitted()) response.setContentType("text/event-stream");
        send(raw + "\n");
        if (observation != null && "content_block_delta".equals(type)) observation.flushedDelta(payload.path("delta"));
    }
}
