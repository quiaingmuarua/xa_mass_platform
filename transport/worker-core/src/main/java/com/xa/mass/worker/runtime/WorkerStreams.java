package com.xa.mass.worker.runtime;

import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.ADAPTER;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.SERVER;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.TASK;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.WORKER;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.WORKER_COMMAND_FAILED;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.WORKER_COMMAND_SUCCEEDED;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.WORKER_STREAM_CANCEL;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.WORKER_STREAM_DATA;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.WORKER_STREAM_TRACE;

import com.xa.mass.worker.error.WorkerErrorCode;
import com.xa.mass.worker.execution.WorkerStreamDefinition;
import com.xa.mass.worker.execution.WorkerStreamExecution;
import com.xa.mass.workerdelivery.json.Jsons;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryCommand;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryReport;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * One logical Worker's stream slot. Serializes admission, emission and terminal decisions.
 * A revoked execution keeps the slot until its Handler exits. No business code runs under
 * the monitor or on the reader/timer thread.
 */
public final class WorkerStreams<C> {
    /** A binding is identified by object identity. Its output is never shared with a replacement. */
    public interface Output<C> {
        boolean current(C binding);
        boolean send(C binding, DeliveryReport report);
    }

    private static final Logger LOG = Logger.getLogger(WorkerStreams.class.getName());
    private static final int MAX_DATA_BYTES = 32 * 1024;
    private static final int MAX_TRACE_BYTES = 512;
    private static final Set<String> RESERVED = Set.of("streamId", "forward", "workerId", "sourceId",
            "src", "dst", "messageType", "diagnosticCode");
    private static final int RESULT_RESERVE_MILLIS = 250;
    private final Output<C> output;
    private final WorkerStreamDefinition<?> definition;
    private final Executor handlers;
    private final ScheduledExecutorService timer;
    private Execution active;

    /** Supply an asynchronous executor for Handler entry and aborts. During shutdown the Handler
     * can run its own rejected abort outside both locks. */
    public WorkerStreams(WorkerStreamDefinition<?> definition, Executor handlers, ScheduledExecutorService timer,
                         Output<C> output) {
        this.output = Objects.requireNonNull(output);
        this.definition = Objects.requireNonNull(definition);
        this.handlers = Objects.requireNonNull(handlers);
        this.timer = Objects.requireNonNull(timer);
    }

    public boolean accept(C binding, String workerId, DeliveryCommand command) {
        synchronized (this) {
            if (command.src() == ADAPTER && WORKER_STREAM_CANCEL.equals(command.messageType())) {
                if (active != null && active.binding == binding
                        && command.executeBeforeMillis() > System.currentTimeMillis()
                        && active.command.forward().equals(command.forward())
                        && active.id.equals(streamId(command))) active.cancel();
                return true;
            }
            if (command.src() != TASK || !definition.eventName().equals(command.messageType())) return false;
            long remaining = command.executeBeforeMillis() - System.currentTimeMillis();
            if (remaining <= 0 || !output.current(binding)) return true;
            if (active != null && active.binding == binding
                    && active.command.forward().equals(command.forward())) return true;
            String id = streamId(command);
            if (active == null && remaining > RESULT_RESERVE_MILLIS && id != null && !command.forward().isEmpty()
                    && definition.enterExecution()) {
                Execution execution = new Execution(binding, workerId, command, id);
                active = execution;
                try {
                    execution.timeout = timer.schedule(execution::expire, remaining - RESULT_RESERVE_MILLIS, TimeUnit.MILLISECONDS);
                    handlers.execute(execution);
                    return true;
                } catch (RuntimeException rejected) {
                    // Rejected admission has no Handler to remove its timer on exit.
                    if (execution.timeout != null) execution.timeout.cancel(false);
                    execution.cancel();
                    active = null;
                    definition.exitExecution();
                }
            }
        }
        failed(binding, workerId, command);
        return true;
    }

    /** Includes cancelled invocations until Handler exit. Used only to fence an unclean stop. */
    public synchronized boolean hasActiveExecution() { return active != null; }

    public synchronized void disconnected(C binding) {
        if (active != null && active.binding == binding) active.cancel();
    }

    private static String streamId(DeliveryCommand command) {
        try {
            Object value = Jsons.parseObject(command.payload()).get("streamId");
            if (value instanceof String) {
                String id = (String) value;
                if (!id.isBlank() && id.length() <= 96) return id;
            }
        } catch (IllegalArgumentException invalid) {
            // Never log the input or a parser error containing it.
        }
        return null;
    }

    private void failed(C binding, String workerId, DeliveryCommand command) {
        if (output.current(binding) && System.currentTimeMillis() < command.executeBeforeMillis()) {
            output.send(binding, DeliveryReport.fromCommand(command, WORKER, workerId, WORKER_COMMAND_FAILED,
                    Integer.toString(WorkerErrorCode.EVENT_EXECUTION_FAILED.code()), "null"));
        }
    }

    private final class Execution implements WorkerStreamExecution, Runnable {
        private final C binding;
        private final String workerId;
        private final DeliveryCommand command;
        private final String id;
        // Local delivery can park in Server. Serialize output without pinning its virtual
        // thread or holding the slot monitor needed by a concurrent cancellation.
        private final ReentrantLock outputLock = new ReentrantLock();
        private final MessageDigest digest;
        private ScheduledFuture<?> timeout;
        private Runnable abort;
        private boolean cancelled;
        private long sequence;
        private long bytes;

        Execution(C binding, String workerId, DeliveryCommand command, String id) {
            this.binding = binding;
            this.workerId = workerId;
            this.command = command;
            this.id = id;
            try {
                digest = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException unavailable) {
                throw new IllegalStateException(unavailable);
            }
        }

        @Override public String streamId() { return id; }
        @Override public long deadlineMillis() { return command.executeBeforeMillis(); }

        private boolean live() {
            return active == this && !cancelled && output.current(binding)
                    && System.currentTimeMillis() < deadlineMillis() - RESULT_RESERVE_MILLIS;
        }

        @Override public boolean isCancelled() {
            synchronized (WorkerStreams.this) {
                return !live();
            }
        }

        @Override public void onCancel(Runnable action) {
            synchronized (WorkerStreams.this) {
                if (active != this || abort != null) throw new IllegalStateException("Invalid cancel registration");
                Objects.requireNonNull(action);
                if (!live()) cancel();
                abort = action;
                if (!cancelled) return;
            }
            abortFromHandler(action);
        }

        private void abortFromHandler(Runnable action) {
            try {
                dispatchAbort(action);
            } catch (RejectedExecutionException shutdown) {
                // A draining executor may reject a late registration. We are already on the Handler thread.
                runAbort(action);
            }
        }

        private void dispatchAbort(Runnable action) {
            handlers.execute(() -> runAbort(action));
        }

        private void runAbort(Runnable action) {
            try {
                action.run();
            } catch (RuntimeException failure) {
                LOG.log(Level.WARNING, "errorCode={0} operation=stream.cancel failureType={1}",
                        new Object[]{WorkerErrorCode.EVENT_EXECUTION_FAILED.code(), failure.getClass().getName()});
            }
        }

        private void expire() {
            synchronized (WorkerStreams.this) {
                if (active == this) cancel();
            }
        }

        private void cancel() {
            if (cancelled) return;
            cancelled = true;
            if (abort != null) dispatchAbort(abort);
        }

        @Override public boolean tryTrace(Map<String, ?> fields) {
            // Copy caller-owned fields before locking. No application code runs under the slot lock.
            try {
                if (fields == null || fields.isEmpty()) return false;
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("streamId", id);
                int budget = MAX_TRACE_BYTES;
                for (Map.Entry<String, ?> field : fields.entrySet()) {
                    String key = field.getKey();
                    Object value = field.getValue();
                    if (key == null || key.length() > budget || key.isBlank() || RESERVED.contains(key)
                            || !StandardCharsets.UTF_8.newEncoder().canEncode(key)) return false;
                    budget -= key.length() + 4;
                    if (value instanceof String) {
                        String text = (String) value;
                        if (text.length() > budget || !StandardCharsets.UTF_8.newEncoder().canEncode(text)) return false;
                        budget -= text.length();
                    } else if (!(value instanceof Boolean || value instanceof Integer || value instanceof Long
                            || value instanceof Short || value instanceof Byte
                            || (value instanceof Double && Double.isFinite((Double) value))
                            || (value instanceof Float && Float.isFinite((Float) value)))) return false;
                    payload.put(key, value);
                }
                String json = Jsons.toJson(payload);
                if (json.getBytes(StandardCharsets.UTF_8).length > MAX_TRACE_BYTES) return false;
                outputLock.lock();
                try {
                    return !isCancelled() && output.send(binding, DeliveryReport.create(
                            WORKER, workerId, SERVER, WORKER_STREAM_TRACE, "", json, command.forward()));
                } finally {
                    outputLock.unlock();
                }
            } catch (RuntimeException ignored) {
                return false;
            }
        }

        // Serialize output for this execution only. A local send may synchronously request cancel.
        @Override public void emit(String data) throws IOException {
            outputLock.lock();
            try {
                if (isCancelled() || data == null || data.length() > MAX_DATA_BYTES
                        || !StandardCharsets.UTF_8.newEncoder().canEncode(data)) {
                    expire();
                    throw new IOException("Stream output rejected");
                }
                byte[] encoded = data.getBytes(StandardCharsets.UTF_8);
                if (encoded.length > MAX_DATA_BYTES || !output.send(binding, DeliveryReport.create(
                        WORKER, workerId, SERVER, WORKER_STREAM_DATA, "",
                        Jsons.toJson(Map.of("streamId", id, "seq", sequence + 1, "data", data)), command.forward()))) {
                    expire();
                    throw new IOException("Stream output rejected");
                }
                sequence++;
                bytes += encoded.length;
                digest.update(encoded);
            } finally {
                outputLock.unlock();
            }
        }

        @Override public void run() {
            boolean success = false;
            try {
                if (!isCancelled()) {
                    definition.execute(command.payload(), this);
                    success = true;
                }
            } catch (Exception failure) {
                LOG.log(Level.FINE, "errorCode={0} operation=stream.execute failureType={1}",
                        new Object[]{WorkerErrorCode.EVENT_EXECUTION_FAILED.code(), failure.getClass().getName()});
            } finally {
                try { finish(success); }
                finally { definition.exitExecution(); }
            }
        }

        // Wait for the last emit. Detaching the slot freezes the counters and digest.
        private boolean seal(boolean success) {
            outputLock.lock();
            try {
                synchronized (WorkerStreams.this) {
                    success = success && live();
                    if (!success) cancel();
                    active = null;
                    return success;
                }
            } finally {
                outputLock.unlock();
            }
        }

        private void finish(boolean success) {
            try {
                boolean sealed = seal(success);
                // Removal can wait for the shared scheduler queue. The detached execution's
                // timer is already harmless: expire() checks active by identity.
                timeout.cancel(false);
                if (!sealed) {
                    failed(binding, workerId, command);
                    return;
                }
                String hash = String.format("%064x", new BigInteger(1, digest.digest()));
                String receipt = Jsons.toJson(Map.of("streamId", id, "lastSeq", sequence,
                        "bytes", bytes, "sha256", hash));
                if (!output.send(binding, DeliveryReport.fromCommand(command, WORKER, workerId,
                        WORKER_COMMAND_SUCCEEDED, "", receipt))) {
                    // The slot is sealed. Abort the original producer without replaying the terminal.
                    if (abort != null) abortFromHandler(abort);
                }
            } finally {
                abort = null;
            }
        }
    }
}
