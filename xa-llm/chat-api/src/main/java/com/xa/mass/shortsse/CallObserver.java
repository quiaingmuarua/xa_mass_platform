package com.xa.mass.shortsse;

/** Passive XA LLM callbacks. Implementations must stay local and non-blocking. */
interface CallObserver {
    CallObserver NOOP = new CallObserver() {};

    enum Outcome { completed, rejected, timeout, upstream_error, execution_error, interrupted, unknown }

    record Tokens(Long input, Long output, Long cacheRead, Long cacheCreation) {}

    record Finished(String userId, long startedAt, long finishedAt, long durationNanos, Long firstTextNanos,
                    String requestedModel, String model, Boolean streaming, Integer inputBytes,
                    String messageId, String taskId, boolean submitted, String workerId, String selection,
                    ProviderAffinity.Provider provider, ProviderAffinity.Provider preferred,
                    Integer upstreamStatus, String upstreamRequestModel, String upstreamModel,
                    String apiProvider, String usageType, String stopReason, int gatewayStatus,
                    boolean nativeStop, boolean receiptVerified, boolean terminalWritten, boolean writeFailed,
                    Outcome outcome, String reason, Tokens tokens, Boolean finalOutput,
                    String consumptionKeyId, String consumptionKeyName, String modelProvider,
                    String requestedApiProvider, String requestedApiProviderName, String actualApiProvider, Long appliedDefinitionRevision,
                    String entrypoint, String desktopModelProvider) {
        // Only incomplete paid deliveries need a new projection. Keep the actual execution outcome.
        Finished unbillable(String cause) {
            return new Finished(userId,startedAt,finishedAt,durationNanos,firstTextNanos,requestedModel,model,
                    streaming,inputBytes,messageId,taskId,submitted,workerId,selection,provider,preferred,upstreamStatus,
                    upstreamRequestModel,upstreamModel,apiProvider,usageType,stopReason,gatewayStatus,nativeStop,
                    receiptVerified,terminalWritten,writeFailed,outcome,cause,tokens,finalOutput,consumptionKeyId,consumptionKeyName,
                    modelProvider,requestedApiProvider,requestedApiProviderName,actualApiProvider,appliedDefinitionRevision,
                    entrypoint,desktopModelProvider);
        }
    }

    default Settlement.Ticket admit(String user, String model, String channel, boolean streaming, UsagePricing.Price price,
            com.xa.mass.worker.javase.Consumption.Terms terms) {
        throw new com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure(503, "usage_disabled");
    }
    default UsagePricing.Price price(String maker, String model) { return UsagePricing.NONE; }
    default void finished(String id, Finished call, UsagePricing.Price price,
                          com.xa.mass.worker.javase.Consumption.Terms terms) { onFinished(call); }
    default void onStarted(String userId, long startedAt) {}
    default void onFinished(Finished call) {}
}
