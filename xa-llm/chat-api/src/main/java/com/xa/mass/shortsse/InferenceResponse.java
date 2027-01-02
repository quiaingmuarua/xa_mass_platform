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
abstract class InferenceResponse {
    static final int LIMIT = 1024 * 1024;
    final HttpServletResponse response;
    private final ObjectMapper mapper;
    final tools.jackson.databind.ObjectReader json;
    final StringBuilder buffer = new StringBuilder();
    MessageObservation observation;
    private int status;
    private ProviderAffinity.Provider provider;
    final boolean responses;
    private boolean afterCr, firstCharacter = true;

    InferenceResponse(HttpServletResponse response, ObjectMapper mapper, boolean responses) {
        this.responses = responses;
        this.response = response;
        this.mapper = mapper;
        json = reader(mapper);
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
                    if (!responses && id.matches("[a-zA-Z0-9_.:-]{1,128}")) response.setHeader("request-id", id);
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
            System.getLogger(InferenceResponse.class.getName()).log(System.Logger.Level.INFO,
                    "Inference verified messageId={0} model={1} workerId={2} upstreamStatus={3} bytes={4}",
                    execution.messageId(), model, verified.workerId(), status, verified.bytes());
            if (status != 200) {
                if (observation != null && status == 0) observation.fail(CallObserver.Outcome.execution_error, "metadata");
                error(status == 0 ? 502 : status);
            } else {
                // No protocol success or executable items may escape until consume returned a verified receipt.
                if (streaming && !buffer.isEmpty() && !commentsOnly(buffer.toString())) throw invalid("sse_incomplete");
                if (finish(streaming)) {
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
        } finally {
            release();
        }
    }

    abstract boolean finish(boolean streaming) throws IOException;
    abstract void event(String raw) throws IOException;
    void release() {}
    void charge(int bytes) {}

    private void worker(TaskRpcStreamService.Execution execution) {
        String worker = execution.boundWorker();
        if (observation != null) observation.workerId = worker;
        if (worker != null) response.setHeader("X-XA-Worker-Id", worker);
    }

    // HTTP read boundaries, worker frames and SSE records need not coincide.
    final void consume(String fragment) throws IOException {
        int bytes = 0;
        for (int i = 0; i < fragment.length(); i++) {
            char c = fragment.charAt(i);
            if (firstCharacter) {
                firstCharacter = false;
                if (c == '\ufeff') continue;
            }
            if (afterCr && c == '\n') { afterCr = false; continue; }
            afterCr = c == '\r';
            if (afterCr) c = '\n';
            if (buffer.length() >= (responses ? ResponsesOutput.PER_CALL : LIMIT)) throw invalid("sse_limit");
            if (c == '\n' && (buffer.isEmpty() || buffer.charAt(buffer.length() - 1) == '\n')) {
                if (!buffer.isEmpty()) {
                    if (responses) charge(bytes + 1);
                    event(buffer.toString());
                }
                buffer.setLength(0);
                if (buffer.capacity() > 65536) buffer.trimToSize();
                bytes = 0;
            } else {
                buffer.append(c);
                // Worker UTF-8 decoding is strict. The two UTF-16 halves together cost four bytes.
                if (responses) bytes += c < 128 ? 1 : c < 2048 || Character.isSurrogate(c) ? 2 : 3;
            }
        }
        if (bytes != 0) charge(bytes);
    }

    static boolean commentsOnly(String raw) {
        return raw.startsWith(":") && raw.lines().allMatch(line -> line.startsWith(":"));
    }

    static tools.jackson.databind.ObjectReader reader(ObjectMapper mapper) {
        return mapper.reader().with(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(tools.jackson.databind.DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    }

    final JsonNode payload(String raw) { return payload(raw, json, responses); }

    static JsonNode payload(String raw, tools.jackson.databind.ObjectReader json, boolean responses) {
        String name = null;
        StringBuilder data = null;
        // Every complete record ends in LF. Avoid allocating one String per line.
        for (int from = 0, end; from < raw.length(); from = end + 1) {
            end = raw.indexOf('\n', from);
            if (raw.startsWith("event:", from)) {
                if (responses && name != null) throw invalid("sse_type");
                name = raw.substring(from + (raw.startsWith("event: ", from) ? 7 : 6), end);
            } else if (raw.startsWith("data:", from)) {
                if (data == null) data = new StringBuilder(end - from);
                else data.append('\n');
                data.append(raw, from + (raw.startsWith("data: ", from) ? 6 : 5), end);
            }
        }
        if (data == null) {
            if (responses && !raw.isBlank() && !commentsOnly(raw)) throw invalid("sse_parse");
            return null;
        }
        var payload = json.readTree(data.toString());
        String type = payload.path("type").asString("");
        if (!payload.path("type").isString() || type.isBlank()) throw invalid("sse_parse");
        if (name != null && !type.equals(name)) throw invalid("sse_type");
        return payload;
    }

    void reject(int code) throws IOException {
        if (observation != null) observation.rejected(code);
        error(code);
    }

    void deny(String reason) throws IOException {
        String detail = switch (reason) {
            case "key_paused" -> "Resume the personal API key before use.";
            case "key_expired" -> "The personal API key has expired.";
            case "key_required" -> "Use a valid personal API key as a Bearer token.";
            case "unexpected_selector" -> "Use the personal API key without a key selector.";
            case "group_required" -> "Ask an administrator to assign your account to a model group.";
            case "group_disabled" -> "Your model group is disabled.";
            case "channel_required" -> "Select an available channel for this maker on your personal API key.";
            case "model_not_granted" -> "Check the models allowed for your personal key's selected channel.";
            case "protocol_mismatch" -> "Select a channel that supports this API protocol.";
            case "invalid_expectation" -> "Send one expected key, channel and authorization together.";
            case "key_mismatch" -> "The personal key does not match the selected key.";
            case "authorization_changed" -> "Refresh your consumption permissions before submitting.";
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
        error(413, "XA LLM " + (responses ? "Responses" : "Messages") + " input exceeds " + limit + " bytes. Shorten the conversation or reduce attachments.");
    }

    void error(int code) throws IOException {
        error(code, responses && code == 400
                ? "Supply an authorized model, text or input items, stream=true and store=false. "
                        + "Use client tools only. Stored state, media and hosted tools are unsupported."
                : (responses ? "Responses" : "Messages") + " request failed (HTTP " + code + ")");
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
        var body = Map.of("type", type, "message", detail, "code", type);
        String json = mapper.writeValueAsString(responses
                ? response.isCommitted() ? Map.of("type", "error", "code", type, "message", detail)
                    : Map.of("error", body)
                : Map.of("type", "error", "error", Map.of("type", type, "message", detail)));
        if (response.isCommitted()) send("event: error\ndata: " + json + "\n\n");
        else {
            response.setStatus(code);
            response.setContentType("application/json");
            send(json);
        }
    }

    final void send(String value) throws IOException {
        send(value.getBytes(StandardCharsets.UTF_8), true);
    }

    final void send(byte[] bytes, boolean flush) throws IOException {
        try {
            response.getOutputStream().write(bytes);
            if (flush) response.flushBuffer();
        } catch (IOException | RuntimeException failure) {
            if (observation != null) {
                observation.writeFailed = true;
                observation.fail(CallObserver.Outcome.interrupted, "delivery");
            }
            throw failure;
        }
    }

    static InvalidResponse invalid(String code) { return new InvalidResponse(code); }
    static final class InvalidResponse extends RuntimeException {
        InvalidResponse() { this("protocol"); }
        InvalidResponse(String reason) { super(reason); }
    }
}
