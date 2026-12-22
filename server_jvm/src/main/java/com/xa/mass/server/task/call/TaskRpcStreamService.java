package com.xa.mass.server.task.call;

import com.xa.mass.server.api.v1.contract.task.TaskItemRequest;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.task.access.TaskCaller;
import java.io.IOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Local, single-reader streaming over an already prepared RPC Task. */
public final class TaskRpcStreamService {
    /** Private delivery requires a dedicated verified group. A null overall limit follows the bound Command. */
    public record Definition(String event, String group, boolean privateDelivery, int maxActive,
                             Duration bindingWait, Duration overallLimit, RoutePolicy policy, int maxQueuedBytes) {
        public static final int DEFAULT_QUEUED_BYTES = 256 * 1024;

        public Definition(String event, String group, boolean privateDelivery, int maxActive,
                          Duration bindingWait, Duration overallLimit, RoutePolicy policy) {
            this(event, group, privateDelivery, maxActive, bindingWait, overallLimit, policy, DEFAULT_QUEUED_BYTES);
        }

        public Definition(String event, String group, boolean privateDelivery, int maxActive,
                          Duration bindingWait, Duration overallLimit) {
            this(event, group, privateDelivery, maxActive, bindingWait, overallLimit, null);
        }

        public Definition {
            if (policy != null && !privateDelivery) throw new IllegalArgumentException("Expected private delivery");
            if (event == null || !event.startsWith("extension.worker.") || group == null || group.isBlank())
                throw new IllegalArgumentException("Streaming requires a Worker extension event and group");
            validateCapacity(maxActive);
            validateQueueBudget(maxQueuedBytes);
            if (bindingWait == null || bindingWait.toNanos() <= 0
                    || overallLimit != null && overallLimit.toNanos() < bindingWait.toNanos())
                throw new IllegalArgumentException("Invalid streaming wait limits");
        }

        public static void validateQueueBudget(int bytes) {
            if (bytes < DEFAULT_QUEUED_BYTES || bytes > 8 * 1024 * 1024)
                throw new IllegalArgumentException("max-queued-output-bytes requires 262144..8388608");
        }

        public static void validateCapacity(int limit) {
            if (limit < 1 || limit > 4096) throw new IllegalArgumentException("max-active-sessions requires 1..4096");
        }
    }

    /** Produce a qualified property only from evidence on the verified route. No remote I/O. */
    public interface RoutePolicy {
        String property();
        Grant qualify(boolean local, String providerUser, Map<String, String> observed);
    }
    public interface Grant { String value(); }
    public interface Guard {
        boolean accepts(Grant grant);
        void delivered(Grant grant);
    }

    /** Ownership transfers at admission. Release must be non-blocking. Never serialize this into an Item. */
    public record PrivateInput(Map<String, Object> fields, Runnable release, Guard guard) implements AutoCloseable {
        public PrivateInput(Map<String, Object> fields, Runnable release) { this(fields, release, null); }
        public PrivateInput {
            Objects.requireNonNull(fields);
            Objects.requireNonNull(release);
        }
        @Override public void close() {
            try {
                release.run();
            } catch (RuntimeException failure) {
                // One broken release cannot stop the shared deadline task or expose private data.
                System.getLogger(PrivateInput.class.getName()).log(System.Logger.Level.WARNING,
                        "operation=taskRpcStream.release private input release failed");
            }
        }
        @Override public String toString() { return "PrivateInput[redacted]"; }
    }

    @FunctionalInterface
    public interface ConsumerAction {
        /** Return after accepting this fragment into bounded application storage or writing it. */
        void accept(long sequence, String value) throws IOException, InterruptedException;
    }

    public record Completion(long lastSeq, long bytes, String sha256, String workerId) {}

    public interface Execution extends AutoCloseable {
        String messageId();
        String boundWorker();
        /** Synchronous and single-use. Returns only after the ordinary TASK receipt and all fragments agree. */
        Completion consume(ConsumerAction action) throws IOException, InterruptedException;
        void cancel();
        /** Hold through the application's final output, even after consume returns. */
        @Override void close();
    }

    public static final class Failure extends ServerException {
        public Failure(String reason) {
            super(ServerErrorCode.TASK_DATA_UNAVAILABLE, "taskRpcStream.consume", reason, null);
        }
        public String reason() { return getMessage(); }
    }

    private final StreamSessions sessions;
    private final TaskRpcCallService calls;

    TaskRpcStreamService(StreamSessions sessions, TaskRpcCallService calls) {
        this.sessions = sessions;
        this.calls = calls;
    }

    /**
     * Use a fresh Item ID. The admission callback precedes commit so callers can reconcile uncertain submissions.
     * Only the fixed declaration may select private delivery. No part of the private body enters task storage.
     */
    public Execution submit(TaskCaller executionOwner, String inputOwner, TaskCaller consumer, UUID callId,
            String taskId, TaskItemRequest item, Supplier<PrivateInput> privateInput, Consumer<String> admitted) {
        Definition definition = sessions.definition;
        if (!definition.event().equals(item.eventCode()) || item.payload() == null || item.payload().containsKey("streamId")
                || definition.privateDelivery() != (privateInput != null)
                || definition.privateDelivery() && !item.payload().isEmpty()) {
            throw new ServerException(ServerErrorCode.INVALID_TASK_DATA_REQUEST, "taskRpcStream.submit", null, null);
        }
        var session = sessions.prepare(Objects.requireNonNull(callId), consumer.identityKey(), taskId, item.messageId());
        var payload = new LinkedHashMap<>(item.payload());
        payload.put("streamId", session.token);
        var routed = new TaskItemRequest(item.messageId(), item.eventCode(), payload, item.priority(),
                item.ttlMillis(), item.workerSelector());
        try {
            calls.submitObservedItem(executionOwner, inputOwner, taskId, routed, observation -> {
                sessions.register(session, privateInput, observation);
                admitted.accept(session.messageId);
            }, result -> {
                // The shared probe only hands off bounded evidence. Parse it on the consumer thread.
                switch (result.status()) {
                    case SUCCEEDED -> {
                        String payloadText = result.opaqueResultPayload();
                        if (payloadText == null || payloadText.length() > 512)
                            session.onResult(() -> session.failed("receipt"));
                        else session.onResult(() -> session.receive(StreamSessions.Receipt.parse(payloadText)));
                    }
                    case FAILED -> session.onResult(() -> session.failed("execution"));
                    case NOT_OBSERVED -> session.onResult(() -> session.failed("result_unconfirmed"));
                }
            });
            return session;
        } catch (RuntimeException | Error failure) {
            session.close();
            throw failure;
        }
    }

    public void cancel(UUID callId, TaskCaller caller) { sessions.cancel(callId, caller.identityKey()); }

    public Map<String, Long> snapshot() { return sessions.snapshot(); }

    /** Optional local measurement. Samples and resets only the interval peak. */
    public Map<String, Long> sample() { return sessions.sample(); }
}
