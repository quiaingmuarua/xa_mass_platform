package com.xa.mass.shortsse;

import com.xa.mass.server.task.call.TaskRpcStreamService;
import com.xa.mass.worker.javase.ApiProviderConfig;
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
    private final tools.jackson.databind.ObjectReader json;
    private final StringBuilder buffer = new StringBuilder();
    MessageObservation observation;
    private int status;
    private ProviderAffinity.Provider provider;
    private boolean started, delta, stopped, failed, afterCr;
    private boolean nativeStart, reason, doneMarker, firstCharacter = true;
    private String lastEvent;

    MessagesResponse(HttpServletResponse response, ObjectMapper mapper) {
        this.response = response;
        this.mapper = mapper;
        json = mapper.reader().with(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(tools.jackson.databind.DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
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
                    var meta = json.readTree(data);
                    var code = meta.path("status");
                    if (!code.isIntegralNumber() || !code.canConvertToInt()) throw new InvalidResponse();
                    int httpStatus = code.asInt();
                    if (httpStatus != 200 && (httpStatus < 400 || httpStatus > 599)) throw new InvalidResponse();
                    // Independent selections can still identify the executing account.
                    if (selection.enabled() || meta.has("hostKey") || meta.has("providerId")) {
                        if (!meta.path("hostKey").isString() || !meta.path("providerId").isString())
                            throw new InvalidResponse();
                        String host = meta.path("hostKey").asString();
                        String id = meta.path("providerId").asString();
                        if (host.isBlank() || host.length() > 128 || host.contains("/")
                                || host.chars().anyMatch(Character::isISOControl)
                                || !ApiProviderConfig.validId(id)) throw new InvalidResponse();
                        provider = new ProviderAffinity.Provider(host, id);
                        if (selection.enabled() && runtimeView) {
                            response.setHeader("X-XA-Provider", provider.header());
                            if (selection.preferred() != null)
                                response.setHeader("X-XA-Preferred-Provider", selection.preferred().header());
                        }
                    }
                    String choice = selection.classification(provider);
                    response.setHeader("X-XA-Selection", choice);
                    status = httpStatus;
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
                // A comment may end at EOF. Data, including a final event without
                // its dispatching blank line, must never be promoted to a stop.
                if (!buffer.isEmpty() && !commentsOnly(buffer.toString())) throw invalid("sse_incomplete");
                if (!stopped) throw invalid("sse_missing_stop");
                if (failed) error(502);
                else {
                    if (!nativeStart || !reason) throw invalid("sse_incomplete");
                    send(lastEvent);
                    if (observation != null) observation.terminalWritten = true;
                    selection.delivered(provider);
                }
            } else {
                String json = buffer.toString();
                JsonNode message = this.json.readTree(json);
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
            String code = status == 0 ? "metadata" : !streaming ? "protocol"
                    : malformed instanceof InvalidResponse invalid ? invalid.getMessage() : "sse_parse";
            if (observation != null) observation.fail(CallObserver.Outcome.execution_error, code);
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
            if (firstCharacter) {
                firstCharacter = false;
                if (c == '\ufeff') continue;
            }
            if (afterCr && c == '\n') { afterCr = false; continue; }
            afterCr = c == '\r';
            if (afterCr) c = '\n';
            if (buffer.length() >= LIMIT) throw invalid("sse_limit");
            if (c == '\n' && (buffer.isEmpty() || buffer.charAt(buffer.length() - 1) == '\n')) {
                if (!buffer.isEmpty()) event(buffer.toString());
                buffer.setLength(0);
            } else buffer.append(c);
        }
    }

    private static boolean commentsOnly(String raw) {
        return raw.startsWith(":") && raw.lines().allMatch(line -> line.startsWith(":"));
    }

    private void event(String raw) throws IOException {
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
        String name = null;
        StringBuilder data = null;
        // Every complete record ends in LF. Avoid allocating one String per line.
        for (int from = 0, end; from < raw.length(); from = end + 1) {
            end = raw.indexOf('\n', from);
            if (raw.startsWith("event:", from)) {
                name = raw.substring(from + (raw.startsWith("event: ", from) ? 7 : 6), end);
            } else if (raw.startsWith("data:", from)) {
                if (data == null) data = new StringBuilder(end - from);
                else data.append('\n');
                data.append(raw, from + (raw.startsWith("data: ", from) ? 6 : 5), end);
            }
        }
        if (data == null) return;
        var payload = json.readTree(data.toString());
        String type = payload.path("type").asString("");
        if (!payload.path("type").isString() || type.isBlank()) throw invalid("sse_parse");
        if (name != null && !type.equals(name)) throw invalid("sse_type");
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

    void reject(int code) throws IOException {
        if (observation != null) observation.rejected(code);
        error(code);
    }

    void deny(String reason) throws IOException {
        String detail = switch (reason) {
            case "key_paused" -> "Resume the personal API key before use.";
            case "key_expired" -> "The personal API key has expired.";
            case "key_required" -> "Use a valid personal API key as a Bearer token, or select one in Playground.";
            case "unexpected_selector" -> "Use the personal API key without a Playground key selector.";
            case "group_required" -> "Ask an administrator to assign your account to a model group.";
            case "group_disabled" -> "Your model group is disabled.";
            case "channel_required" -> "Select an available channel for this maker on your personal API key.";
            case "model_not_granted" -> "Check the models allowed for your personal key's selected channel.";
            case "coding_only" -> "This model requires a supported coding client.";
            case "channel_changed" -> "Refresh the selected key and channel before submitting.";
            case "channel_denied" -> "Your key or channel access changed. Check your current assignments.";
            default -> null;
        };
        if (detail == null) {
            reject(403);
            return;
        }
        if (observation != null) observation.fail(CallObserver.Outcome.rejected, reason);
        response.setHeader("X-XA-Access-Reason", reason);
        error(403, detail);
    }

    void refuse(int status, String reason) throws IOException {
        if (observation != null) observation.fail(CallObserver.Outcome.rejected,reason);
        String external = Settlement.UNAVAILABLE.contains(reason) ? "settlement_unavailable" : reason;
        response.setHeader("X-XA-Access-Reason",external);
        error(status,external);
    }

    void oversize(int limit) throws IOException {
        if (observation != null) observation.rejected(413);
        response.setHeader("X-XA-Access-Reason","input_limit");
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

    private static InvalidResponse invalid(String code) { return new InvalidResponse(code); }
    private static final class InvalidResponse extends RuntimeException {
        InvalidResponse() { this("protocol"); }
        InvalidResponse(String reason) { super(reason); }
    }
}
