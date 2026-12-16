package com.xa.mass.shortsse;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** One HTTP consumer. Only the first DATA frame is private HTTP metadata. */
final class MessagesResponse {
    private static final int LIMIT = 1024 * 1024;
    private final HttpServletResponse response;
    private final ObjectMapper mapper;
    private final StringBuilder buffer = new StringBuilder();
    private int status;
    private boolean started, delta, stopped, failed, afterCr;
    private boolean nativeStart, reason;
    private String lastEvent;

    MessagesResponse(HttpServletResponse response, ObjectMapper mapper) {
        this.response = response;
        this.mapper = mapper;
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Accel-Buffering", "no");
    }

    void write(ShortSseSessions.Session session, boolean streaming, ProviderAffinity.Selection selection,
               boolean runtimeView) throws IOException {
        String model = selection.model().modelId();
        ProviderAffinity.Provider provider = null;
        session.writerStarted();
        try {
            boolean first = true;
            while (true) {
                var data = session.next();
                if (first) {
                    String worker = session.boundWorker();
                    if (worker != null) response.setHeader("X-XA-Worker-Id", worker);
                    first = false;
                }
                if (data == null) break;
                if (data.seq() == 1) {
                    var meta = mapper.readTree(data.data());
                    if (selection.enabled()) {
                        if (!meta.path("hostKey").isString() || !meta.path("providerId").isString())
                            throw new InvalidResponse();
                        String host = meta.path("hostKey").asString();
                        String id = meta.path("providerId").asString();
                        if (host.isBlank() || host.contains("/") || host.chars().anyMatch(Character::isISOControl)
                                || !id.matches("[a-zA-Z0-9_-]{1,64}")) throw new InvalidResponse();
                        provider = new ProviderAffinity.Provider(host, id);
                        if (runtimeView) {
                            response.setHeader("X-XA-Provider", provider.header());
                            if (selection.preferred() != null)
                                response.setHeader("X-XA-Preferred-Provider", selection.preferred().header());
                        }
                    }
                    response.setHeader("X-XA-Selection", selection.classification(provider));
                    status = meta.path("status").asInt();
                    if (status != 200 && (status < 400 || status > 599)) throw new InvalidResponse();
                    var id = meta.path("requestId").asString("");
                    if (id.matches("[a-zA-Z0-9_.:-]{1,128}")) response.setHeader("request-id", id);
                } else if (status != 200) {
                    throw new InvalidResponse();
                } else if (streaming) {
                    consume(data.data());
                } else {
                    if (buffer.length() + data.data().length() > LIMIT) throw new InvalidResponse();
                    buffer.append(data.data());
                }
                // Acknowledge consumption into the bounded HTTP writer. Success is still withheld.
                session.wrote(data, true);
            }
            var verified = session.complete();
            if (verified == null) {
                error("deadline".equals(session.failure()) ? 504 : 502);
                return;
            }
            System.getLogger(MessagesResponse.class.getName()).log(System.Logger.Level.INFO,
                    "Messages verified messageId={0} model={1} workerId={2} upstreamStatus={3} bytes={4}",
                    session.messageId, model, verified.workerId(), status, verified.bytes());
            if (status != 200) {
                error(status == 0 ? 502 : status);
            } else if (streaming) {
                if (buffer.length() != 0 || !stopped) throw new InvalidResponse();
                if (failed) error(502);
                else {
                    send(lastEvent);
                    if (nativeStart && reason) selection.delivered(provider);
                }
            } else {
                String json = buffer.toString();
                JsonNode message = mapper.reader().with(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                        .readTree(json);
                if (!"message".equals(message.path("type").asString("")) || !message.path("content").isArray())
                    throw new InvalidResponse();
                response.setContentType("application/json");
                send(json);
                if (hasStopReason(message)) selection.delivered(provider);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (InvalidResponse | tools.jackson.core.JacksonException malformed) {
            error(502);
        } finally {
            session.writerExited();
            session.failed("writer_closed");
        }
    }

    // Keep forwarding compatible Messages, but never learn a preference from a bare terminal record.
    private static boolean hasStopReason(JsonNode node) {
        var stop = node.path("stop_reason");
        return stop.isString() && !stop.asString().isBlank();
    }

    // HTTP read boundaries, worker frames and SSE records need not coincide.
    private void consume(String fragment) throws IOException {
        for (int i = 0; i < fragment.length(); i++) {
            char c = fragment.charAt(i);
            if (afterCr && c == '\n') { afterCr = false; continue; }
            afterCr = c == '\r';
            if (afterCr) c = '\n';
            if (buffer.length() >= LIMIT) throw new InvalidResponse();
            if (c == '\n' && (buffer.isEmpty() || buffer.charAt(buffer.length() - 1) == '\n')) {
                if (!buffer.isEmpty()) event(buffer.toString());
                buffer.setLength(0);
            } else buffer.append(c);
        }
    }

    private void event(String raw) throws IOException {
        if (stopped) throw new InvalidResponse();
        String name = null;
        var data = new StringBuilder();
        for (String line : raw.split("\n")) {
            if (line.startsWith("event:")) name = line.substring(6).strip();
            if (line.startsWith("data:")) data.append(line.substring(5)).append('\n');
        }
        if (data.isEmpty()) return; // SSE comment
        var payload = mapper.readTree(data.toString());
        String type = payload.path("type").asString("");
        if (type.isBlank() || name != null && !type.equals(name)) throw new InvalidResponse();
        if ("error".equals(type)) {
            stopped = failed = true;
            return;
        }
        if ("message_start".equals(type)) {
            if (started) throw new InvalidResponse();
            started = true;
            var message = payload.path("message");
            nativeStart = "message".equals(message.path("type").asString("")) && message.path("content").isArray();
        } else if (!started && !"ping".equals(type)) throw new InvalidResponse();
        if ("message_delta".equals(type)) {
            delta = true;
            reason |= hasStopReason(payload.path("delta"));
        }
        if ("message_stop".equals(type)) {
            if (!delta) throw new InvalidResponse();
            stopped = true;
            lastEvent = raw + "\n";
            return;
        }
        if (!response.isCommitted()) response.setContentType("text/event-stream");
        send(raw + "\n");
    }

    void error(int code) throws IOException {
        String type = switch (code) {
            case 400 -> "invalid_request_error";
            case 401 -> "authentication_error";
            case 403 -> "permission_error";
            case 404 -> "not_found_error";
            case 413 -> "request_too_large";
            case 429 -> "rate_limit_error";
            case 529 -> "overloaded_error";
            default -> "api_error";
        };
        String json = mapper.writeValueAsString(Map.of("type", "error",
                "error", Map.of("type", type, "message", "Messages request failed (HTTP " + code + ")")));
        if (response.isCommitted()) send("event: error\ndata: " + json + "\n\n");
        else {
            response.setStatus(code);
            response.setContentType("application/json");
            send(json);
        }
    }

    private void send(String value) throws IOException {
        response.getOutputStream().write(value.getBytes(StandardCharsets.UTF_8));
        response.flushBuffer();
    }

    private static final class InvalidResponse extends RuntimeException {}
}
