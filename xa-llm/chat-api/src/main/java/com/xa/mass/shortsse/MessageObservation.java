package com.xa.mass.shortsse;

import com.xa.mass.worker.javase.ApiProviderConfig;
import java.util.concurrent.atomic.AtomicLong;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost;
import tools.jackson.databind.JsonNode;
import static com.xa.mass.shortsse.CallObserver.Outcome;

/** Request-thread facts only. No request, response, selection slot or execution object escapes. */
final class MessageObservation {
    private static final AtomicLong FAILURES = new AtomicLong();
    private final long start = System.nanoTime();
    private final long startedAt = System.currentTimeMillis();
    private final String userId;
    private final String callId = java.util.UUID.randomUUID().toString();
    private UsagePricing.Price price = UsagePricing.NONE;
    com.xa.mass.worker.javase.Consumption.Terms terms;

    void resolved(String maker, String actual) {
        model = actual;
        try { price = observer.price(maker, actual); }
        catch (RuntimeException ignored) { warn(); }
    }
    private final CallObserver observer;
    private Settlement.Ticket ticket;
    private boolean finalOutput;

    void admit() {
        boolean paid = terms.chargeCredits() && terms.multiplierUnits()!=0 && !UsagePricing.free(price);
        if (paid && price.rates()==null) throw new ManagedBuiltInChatHost.Failure(503,"model_price_unavailable");
        assignment.admit(terms, paid, () -> {
            if (terms.chargeCredits()) ticket=observer.admit(userId, model, assignment.channel, Boolean.TRUE.equals(streaming), price, terms);
        });
    }
    Integer inputBytes, upstreamStatus;
    Boolean streaming;
    String requestedModel, model, messageId, taskId, workerId, selection;
    ProviderAffinity.Provider provider, preferred;
    boolean submitted, nativeStop, receiptVerified, terminalWritten, writeFailed;
    private String upstreamRequestModel, upstreamModel, apiProvider, usageType, stopReason, reason;
    private Outcome outcome;
    private Long firstText, input, output, read, creation;

    MessageObservation(CallObserver observer, String userId) {
        this.observer = observer;
        this.userId = userId;
        try {
            observer.onStarted(userId, startedAt);
        } catch (RuntimeException ignored) {
            warn();
        }
    }

    private static void warn() {
        long count = FAILURES.incrementAndGet();
        if ((count & (count - 1)) == 0)
            System.getLogger(MessageObservation.class.getName()).log(System.Logger.Level.WARNING,
                    "XA LLM observation failures: " + count);
    }

    void fail(Outcome value, String code) {
        if (outcome == null) {
            outcome = value;
            reason = code;
        }
    }

    void rejected(int status) {
        switch (status) {
            case 400 -> fail(Outcome.rejected, "input");
            case 403 -> fail(Outcome.rejected, "model_access");
            case 413 -> fail(Outcome.rejected, "input_limit");
            default -> fail(Outcome.unknown, "submission");
        }
    }

    void failure(String code) {
        switch (code == null ? "" : code) {
            case "deadline" -> fail(Outcome.timeout, workerId == null ? "binding" : "execution");
            case "cancelled", "shutdown", "worker-disconnected" -> fail(Outcome.interrupted, code);
            case "result_unconfirmed" -> fail(Outcome.unknown, code);
            case "receipt", "execution", "buffer_limit", "sequence", "invalid-worker-receipt",
                    "invalid-stream-frame", "command-not-delivered", "upstream_failed" -> fail(Outcome.execution_error, code);
            default -> fail(Outcome.unknown, "result");
        }
    }

    private static ProviderAffinity.Provider bounded(ProviderAffinity.Provider p) {
        return p != null && p.hostKey().length() <= 128 && p.providerId().length() <= 64 ? p : null;
    }

    void metadata(int status, String choice, ProviderAffinity.Provider actual, ProviderAffinity.Provider prior) {
        upstreamStatus = status;
        selection = choice;
        provider = bounded(actual);
        preferred = bounded(prior);
        if (status >= 400) fail(Outcome.upstream_error, "upstream_http");
    }

    void upstream(JsonNode metadata) {
        var request = metadata.path("upstreamRequestModel");
        var channel = metadata.path("apiProvider");
        var usage = metadata.path("usageType");
        if (request.isString() && ChatResources.validName(request.asString())) upstreamRequestModel = request.asString();
        if (channel.isString() && ApiProviderConfig.validId(channel.asString())) apiProvider = channel.asString();
        if (usage.isString() && ApiProviderConfig.validUsageType(usage.asString())) usageType = usage.asString();
    }

    private static Long token(JsonNode value, Long previous) {
        if (!value.isIntegralNumber() || !value.canConvertToLong()) return previous;
        long n = value.asLong();
        return n >= 0 && n <= 9_007_199_254_740_991L ? Long.valueOf(n) : previous;
    }

    void message(JsonNode message, boolean delta) {
        if (!delta) {
            var id = message.path("model");
            if (id.isString() && ChatResources.validName(id.asString())) upstreamModel = id.asString();
        }
        var stop = (delta ? message.path("delta") : message).path("stop_reason");
        if (stop.isString()) {
            stopReason = switch (stop.asString()) {
                case "end_turn", "max_tokens", "stop_sequence", "tool_use", "pause_turn",
                        "refusal", "model_context_window_exceeded" -> stop.asString();
                default -> null;
            };
        }
        var usage = message.path("usage");
        if (!usage.isObject()) return;
        input = token(usage.path("input_tokens"), input);
        var reported = token(usage.path("output_tokens"), null);
        if (reported != null) {
            output = reported;
            if (delta || !Boolean.TRUE.equals(streaming)) finalOutput=true;
        }
        read = token(usage.path("cache_read_input_tokens"), read);
        creation = token(usage.path("cache_creation_input_tokens"), creation);
    }

    // Responses input includes both cache reads and separately reported writes.
    // Reasoning is already counted in output. Only the terminal response supplies the final meter.
    void responses(JsonNode response, boolean success) {
        nativeStop = success;
        stopReason = success ? "completed" : null;
        var modelId = response.path("model");
        if (modelId.isString() && ChatResources.validName(modelId.asString())) upstreamModel = modelId.asString();
        var usage = response.path("usage");
        if (!usage.isObject()) return;
        var details = usage.path("input_tokens_details");
        var generated = usage.path("output_tokens_details");
        Long totalIn = measured(usage, "input_tokens");
        output = measured(usage, "output_tokens");
        read = measured(details, "cached_tokens");
        creation = measured(details, "cache_write_tokens");
        Long reasoning = measured(generated, "reasoning_tokens");
        Long total = measured(usage, "total_tokens");
        long cached = (read == null ? 0 : read) + (creation == null ? 0 : creation);
        if (totalIn != null && totalIn >= cached) input = totalIn - cached;
        finalOutput = success && output != null;
        if (totalIn != null && totalIn < cached || reasoning != null && output != null && reasoning > output
                || total != null && totalIn != null && output != null && total != totalIn + output
                || usage.hasNonNull("input_tokens_details") && !details.isObject()
                || usage.hasNonNull("output_tokens_details") && !generated.isObject()) {
            reason = "invalid_usage";
        } else if (details.hasNonNull("cache_write_tokens_details") && reason == null) {
            // A single cache write rate cannot price tiered writes. Do not trust a zero
            // aggregate if the detailed counters are nonzero or invalid.
            var tiers = details.get("cache_write_tokens_details");
            if (!tiers.isObject()) reason = "invalid_usage";
            else if (creation == null || creation > 0) reason = "unsupported_cache_tariff";
            else for (var tier : tiers) {
                if (!Long.valueOf(0).equals(token(tier, null))) {
                    reason = "invalid_usage";
                    break;
                }
            }
        }
    }

    private Long measured(JsonNode node, String name) {
        var value = token(node.path(name), null);
        if (value == null && node.hasNonNull(name)) reason = "invalid_usage";
        return value;
    }

    void flushedText() {
        if (firstText == null) firstText = System.nanoTime() - start;
    }

    void flushedDelta(JsonNode delta) {
        if (firstText == null && "text_delta".equals(delta.path("type").asString(""))
                && delta.path("text").isString() && !delta.path("text").asString().isEmpty())
            firstText = System.nanoTime() - start;
    }

    String entrypoint;
    String keyId, keyName;
    String desktopModelProvider;
    com.xa.mass.worker.javase.Consumption.Selection assignment;

    void finish(int status) {
        try {
            if (outcome == null && receiptVerified && terminalWritten) outcome = Outcome.completed;
            if (outcome == null) fail(Outcome.unknown, submitted ? "result" : "submission");
            var fact = new CallObserver.Finished(userId, startedAt, System.currentTimeMillis(),
                    System.nanoTime() - start, firstText, requestedModel, model, streaming, inputBytes,
                    messageId, taskId, submitted, workerId, selection, provider, preferred, upstreamStatus,
                    upstreamRequestModel, upstreamModel, apiProvider, usageType,
                    stopReason, status, nativeStop, receiptVerified, terminalWritten, writeFailed, outcome, reason,
                    new CallObserver.Tokens(input, output, read, creation), finalOutput,
                    assignment == null ? keyId : assignment.key.keyId(), assignment == null ? keyName : assignment.key.name(),
                    assignment == null ? null : assignment.maker, assignment == null ? null : assignment.channel,
                    assignment == null ? null : assignment.channelName,
                    assignment == null ? null : assignment.actualChannel(),
                    assignment == null ? null : assignment.appliedRevision(), entrypoint, desktopModelProvider);
            if (ticket == null) observer.finished(callId, fact, price, terms);
            else {
                var recorded = ticket.complete(callId, fact, price, terms, assignment);
                if (recorded != null) observer.onFinished(recorded);
            }
        } catch (RuntimeException ignored) {
            warn();
        } finally {
            if (assignment != null) assignment.release();
        }
    }
}
