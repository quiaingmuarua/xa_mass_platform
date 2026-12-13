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

import com.xa.mass.transport.client.TextMessageClient.Connection;
import com.xa.mass.worker.error.WorkerErrorCode;
import com.xa.mass.worker.execution.WorkerStreamDefinition;
import com.xa.mass.worker.execution.WorkerStreamExecution;
import com.xa.mass.workerdelivery.json.Jsons;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryCodec;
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
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * One logical Worker's stream slot. Serializes admission, emission and terminal decisions.
 * A revoked execution keeps the slot until its Handler exits. No business code runs under
 * the monitor or on the reader/timer thread.
 */
final class WorkerStreams {
    private static final Logger LOG = Logger.getLogger(WorkerStreams.class.getName());
    private static final int MAX_DATA_BYTES = 32 * 1024;
    private static final int MAX_QUEUE_BYTES = 256 * 1024;
    private static final int MAX_TRACE_BYTES = 512;
    private static final Set<String> RESERVED = Set.of("streamId", "forward", "workerId", "sourceId",
            "src", "dst", "messageType", "diagnosticCode");
    private static final int RESULT_RESERVE_MILLIS = 250;
    private final WorkerDeliveryCodec codec = new WorkerDeliveryCodec();
    private final WorkerStreamDefinition<?> definition;
    private final Executor handlers;
    private final ScheduledExecutorService timer;
    private Execution active;

    WorkerStreams(WorkerStreamDefinition<?> definition, Executor handlers, ScheduledExecutorService timer) {
        this.definition = definition;
        this.handlers = Objects.requireNonNull(handlers);
        this.timer = Objects.requireNonNull(timer);
    }

    synchronized boolean accept(Connection connection, String workerId, DeliveryCommand command) {
        if (command.src() == ADAPTER && WORKER_STREAM_CANCEL.equals(command.messageType())) {
            if (active != null && active.connection == connection
                    && command.executeBeforeMillis() > System.currentTimeMillis()
                    && active.command.forward().equals(command.forward())
                    && active.id.equals(streamId(command))) {
                active.cancel();
            }
            return true;
        }
        if (command.src() != TASK || !definition.eventName().equals(command.messageType())) return false;
        long remaining = command.executeBeforeMillis() - System.currentTimeMillis();
        if (remaining <= 0 || !connection.current()) return true;
        String id = streamId(command);
        if (active != null && active.connection == connection
                && active.command.forward().equals(command.forward())) return true;
        if (active != null || remaining <= RESULT_RESERVE_MILLIS || id == null || command.forward().isEmpty()) {
            failed(connection, workerId, command);
            return true;
        }
        Execution execution = new Execution(connection, workerId, command, id);
        active = execution;
        try {
            execution.timeout = timer.schedule(execution::expire, remaining - RESULT_RESERVE_MILLIS, TimeUnit.MILLISECONDS);
            handlers.execute(execution);
        } catch (RuntimeException rejected) {
            execution.cancel();
            active = null;
            failed(connection, workerId, command);
        }
        return true;
    }

    synchronized void disconnected(Connection connection) {
        if (active != null && active.connection == connection) active.cancel();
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

    private boolean send(Connection connection, DeliveryReport report) {
        return connection.send(codec.encodeDeliveryReport(report), MAX_QUEUE_BYTES);
    }

    private void failed(Connection connection, String workerId, DeliveryCommand command) {
        if (connection.current() && System.currentTimeMillis() < command.executeBeforeMillis()) {
            send(connection, DeliveryReport.fromCommand(command, WORKER, workerId, WORKER_COMMAND_FAILED,
                    Integer.toString(WorkerErrorCode.EVENT_EXECUTION_FAILED.code()), "null"));
        }
    }

    private final class Execution implements WorkerStreamExecution, Runnable {
        private final Connection connection;
        private final String workerId;
        private final DeliveryCommand command;
        private final String id;
        private final MessageDigest digest;
        private ScheduledFuture<?> timeout;
        private Runnable abort;
        private boolean cancelled;
        private long sequence;
        private long bytes;

        Execution(Connection connection, String workerId, DeliveryCommand command, String id) {
            this.connection = connection;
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
            return active == this && !cancelled && connection.current()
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
                abort = Objects.requireNonNull(action);
                if (cancelled) dispatchAbort(action);
                else if (!live()) cancel();
            }
        }

        private void dispatchAbort(Runnable action) {
            handlers.execute(() -> {
                try {
                    action.run();
                } catch (RuntimeException failure) {
                    LOG.log(Level.WARNING, "errorCode={0} operation=stream.cancel failureType={1}",
                            new Object[]{WorkerErrorCode.EVENT_EXECUTION_FAILED.code(), failure.getClass().getName()});
                }
            });
        }

        private void expire() {
            synchronized (WorkerStreams.this) {
                if (active == this) cancel();
            }
        }

        private void cancel() {
            if (cancelled) return;
            if (timeout != null) timeout.cancel(false);
            revoke();
        }

        private void revoke() {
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
                String frame = codec.encodeDeliveryReport(DeliveryReport.create(
                        WORKER, workerId, SERVER, WORKER_STREAM_TRACE, "", json, command.forward()));
                synchronized (WorkerStreams.this) {
                    return live() && connection.send(frame, MAX_QUEUE_BYTES / 2);
                }
            } catch (RuntimeException ignored) {
                return false;
            }
        }

        @Override public void emit(String data) throws IOException {
            synchronized (WorkerStreams.this) {
                if (active != this) throw new IOException("Stream has ended");
                if (!live() || data == null || data.length() > MAX_DATA_BYTES
                        || !StandardCharsets.UTF_8.newEncoder().canEncode(data)) {
                    cancel();
                    throw new IOException("Stream output rejected");
                }
                byte[] encoded = data.getBytes(StandardCharsets.UTF_8);
                if (encoded.length > MAX_DATA_BYTES || !send(connection, DeliveryReport.create(
                        WORKER, workerId, SERVER, WORKER_STREAM_DATA, "",
                        Jsons.toJson(Map.of("streamId", id, "seq", sequence + 1, "data", data)), command.forward()))) {
                    cancel();
                    throw new IOException("Stream output rejected");
                }
                sequence++;
                bytes += encoded.length;
                digest.update(encoded);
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
                synchronized (WorkerStreams.this) {
                    try {
                        timeout.cancel(false);
                        if (success && live()) {
                            String hash = String.format("%064x", new BigInteger(1, digest.digest()));
                            String receipt = Jsons.toJson(Map.of("streamId", id, "lastSeq", sequence,
                                    "bytes", bytes, "sha256", hash));
                            if (!send(connection, DeliveryReport.fromCommand(command, WORKER, workerId,
                                    WORKER_COMMAND_SUCCEEDED, "", receipt))) {
                                // The terminal was attempted. Do not send a second outcome on rejection.
                                revoke();
                            }
                        } else {
                            cancel();
                            // Failure can release the scheduler's hold. Only report it after
                            // Handler exit, under the same lock as admission of the next Command.
                            failed(connection, workerId, command);
                        }
                    } finally {
                        active = null;
                        abort = null;
                    }
                }
            }
        }
    }
}
