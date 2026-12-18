package com.xa.mass.shortsse;

import com.xa.mass.server.task.call.TaskRpcStreamService;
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
    MessageObservation observation;
    private int status;
    private ProviderAffinity.Provider provider;
    private boolean started, delta, stopped, failed, afterCr;
    private boolean nativeStart, reason;
    private String lastEvent;

    MessagesResponse(HttpServletResponse response, ObjectMapper mapper) {
        this.response = response;
        this.mapper = mapper;
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Accel-Buffering", "no");
    }

    void write(TaskRpcStreamService.Execution execution, boolean streaming, ProviderAffinity.Selection selection,
               boolean runtimeView) throws IOException {
        String model = selection.model().modelId();
        try (execution) {
            var verified = execution.consume((seq, data) -> {
                if (seq == 1) {
                    worker(execution);
                    var meta = mapper.readTree(data);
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
                    String choice = selection.classification(provider);
                    response.setHeader("X-XA-Selection", choice);
                    status = meta.path("status").asInt();
                    if (status != 200 && (status < 400 || status > 599)) throw new InvalidResponse();
                    if (observation != null) {
                        observation.metadata(status, choice, provider, selection.preferred());
                        observation.upstream(meta);
                    }
                    var id = meta.path("requestId").asString("");
                    if (id.matches("[a-zA-Z0-9_.:-]{1,128}")) response.setHeader("request-id", id);
                } else if (status != 200) {
                    throw new InvalidResponse();
                } else if (streaming) {
                    consume(data);
                } else {
                    if (buffer.length() + data.length() > LIMIT) throw new InvalidResponse();
                    buffer.append(data);
                }
            });
            if (verified.lastSeq() == 0) worker(execution);
            if (observation != null) observation.receiptVerified = true;
            System.getLogger(MessagesResponse.class.getName()).log(System.Logger.Level.INFO,
                    "Messages verified messageId={0} model={1} workerId={2} upstreamStatus={3} bytes={4}",
                    execution.messageId(), model, verified.workerId(), status, verified.bytes());
            if (status != 200) {
                if (observation != null && status == 0) observation.fail(CallObserver.Outcome.execution_error, "metadata");
                error(status == 0 ? 502 : status);
            } else if (streaming) {
                if (buffer.length() != 0 || !stopped) throw new InvalidResponse();
                if (failed) error(502);
                else {
                    send(lastEvent);
                    if (observation != null) observation.terminalWritten = nativeStart && reason;
                    if (nativeStart && reason) selection.delivered(provider);
                }
            } else {
                String json = buffer.toString();
                JsonNode message = mapper.reader().with(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                        .readTree(json);
                if (!"message".equals(message.path("type").asString("")) || !message.path("content").isArray())
                    throw new InvalidResponse();
                response.setContentType("application/json");
                if (observation != null) observation.message(message, false);
                send(json);
                if (hasStopReason(message)) {
                    if (observation != null) observation.terminalWritten = true;
                    selection.delivered(provider);
                }
            }
        } catch (TaskRpcStreamService.Failure failure) {
            if (status == 0) worker(execution);
            if (observation != null) observation.failure(failure.reason());
            error("deadline".equals(failure.reason()) ? 504 : 502);
        } catch (InterruptedException interrupted) {
            if (observation != null) observation.fail(CallObserver.Outcome.interrupted, "interrupted");
            Thread.currentThread().interrupt();
        } catch (InvalidResponse | tools.jackson.core.JacksonException malformed) {
            if (observation != null) observation.fail(CallObserver.Outcome.execution_error, "protocol");
            error(502);
        }
    }

    private void worker(TaskRpcStreamService.Execution execution) {
        String worker = execution.boundWorker();
        if (observation != null) observation.workerId = worker;
        if (worker != null) response.setHeader("X-XA-Worker-Id", worker);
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
            if (observation != null) observation.fail(CallObserver.Outcome.upstream_error, "upstream_event");
            stopped = failed = true;
            return;
        }
        if ("message_start".equals(type)) {
            if (started) throw new InvalidResponse();
            started = true;
            var message = payload.path("message");
            if (observation != null) observation.message(message, false);
            nativeStart = "message".equals(message.path("type").asString("")) && message.path("content").isArray();
        } else if (!started && !"ping".equals(type)) throw new InvalidResponse();
        if ("message_delta".equals(type)) {
            if (observation != null) observation.message(payload, true);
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
        if (observation != null && "content_block_delta".equals(type)) observation.flushedDelta(payload.path("delta"));
    }

    void reject(int code) throws IOException {
        if (observation != null) observation.rejected(code);
        error(code);
    }

    void oversize(int limit) throws IOException {
        if (observation != null) observation.rejected(413);
        error(413, "XA LLM Messages input exceeds " + limit + " bytes. Shorten the conversation or reduce attachments.");
    }

    void error(int code) throws IOException {
        error(code, "Messages request failed (HTTP " + code + ")");
    }

    private void error(int code, String detail) throws IOException {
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
                "error", Map.of("type", type, "message", detail)));
        if (response.isCommitted()) send("event: error\ndata: " + json + "\n\n");
        else {
            response.setStatus(code);
            response.setContentType("application/json");
            send(json);
        }
    }

    private void send(String value) throws IOException {
        try {
            response.getOutputStream().write(value.getBytes(StandardCharsets.UTF_8));
            response.flushBuffer();
        } catch (IOException | RuntimeException failure) {
            if (observation != null) {
                observation.writeFailed = true;
                observation.fail(CallObserver.Outcome.interrupted, "delivery");
            }
            throw failure;
        }
    }

    private static final class InvalidResponse extends RuntimeException {}
}
