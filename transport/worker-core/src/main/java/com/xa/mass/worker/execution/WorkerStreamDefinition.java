package com.xa.mass.worker.execution;

import java.util.Objects;

/** One TASK capability with a synchronous producer running outside the connection reader. */
public final class WorkerStreamDefinition<P> {
    @FunctionalInterface
    public interface Handler<P> {
        void execute(P parameters, WorkerStreamExecution execution) throws Exception;
    }

    private final String eventName;
    private final WorkerEventParameterResolver<P> resolver;
    private final Handler<P> handler;

    private WorkerStreamDefinition(String capability, WorkerEventParameterResolver<P> resolver, Handler<P> handler) {
        this.eventName = "extension.worker." + WorkerEventDefinition.requireCapabilityName(capability);
        this.resolver = Objects.requireNonNull(resolver, "resolver");
        this.handler = Objects.requireNonNull(handler, "handler");
    }

    public static <P> WorkerStreamDefinition<P> extension(
            String capability, WorkerEventParameterResolver<P> resolver, Handler<P> handler) {
        return new WorkerStreamDefinition<>(capability, resolver, handler);
    }

    public String eventName() { return eventName; }

    public void execute(String payload, WorkerStreamExecution execution) throws Exception {
        P parameters = resolver.resolve(payload);
        if (!execution.isCancelled()) handler.execute(parameters, execution);
    }
}
