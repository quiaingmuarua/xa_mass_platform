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
    private final Drain drain;

    /**
     * One-way intake control for a set of streaming replicas. A new installation
     * uses a new Drain. The count includes queued executions and terminal sends.
     */
    public static final class Drain {
        private boolean withdrawn;
        private int active;

        public synchronized void withdraw() { withdrawn = true; }
        public synchronized int active() { return active; }

        public synchronized boolean withdrawn() { return withdrawn; }
    }

    public WorkerStreamDefinition<P> withDrain(Drain drain) {
        return new WorkerStreamDefinition<>(eventName,
                resolver, handler, Objects.requireNonNull(drain));
    }

    /** Called only by the stream slot, with exit paired even on scheduler rejection. */
    public boolean enterExecution() {
        if (drain == null) return true;
        synchronized (drain) {
            if (drain.withdrawn) return false;
            drain.active++;
            inFlight++;
            return true;
        }
    }

    private int inFlight;
    public void exitExecution() {
        if (drain != null) synchronized (drain) {
            inFlight--;
            drain.active--;
        }
    }

    /** Stable after withdrawal. The owner can close this replica while its peers drain. */
    public boolean withdrawnAndIdle() {
        if (drain == null) return false;
        synchronized (drain) { return drain.withdrawn && inFlight == 0; }
    }

    private WorkerStreamDefinition(String name, WorkerEventParameterResolver<P> resolver, Handler<P> handler, Drain drain) {
        this.drain = drain;
        this.eventName = name;
        this.resolver = Objects.requireNonNull(resolver, "resolver");
        this.handler = Objects.requireNonNull(handler, "handler");
    }

    public static <P> WorkerStreamDefinition<P> extension(
            String capability, WorkerEventParameterResolver<P> resolver, Handler<P> handler) {
        return new WorkerStreamDefinition<>("extension.worker." + WorkerEventDefinition.requireCapabilityName(capability),
                resolver, handler, null);
    }

    public String eventName() { return eventName; }

    public void execute(String payload, WorkerStreamExecution execution) throws Exception {
        P parameters = resolver.resolve(payload);
        if (!execution.isCancelled()) handler.execute(parameters, execution);
    }
}
