package com.xa.mass.worker.runtime;

import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.WORKER_CONNECTION_CLOSE_EVENT_CODE;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.WORKER_CONNECTION_IDENTIFY_EVENT_CODE;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.WORKER_COMMAND_SUCCEEDED;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.WORKER_STREAM_TRACE;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.WORKER_COMMAND_FAILED;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.WORKER_PROPERTIES_UPDATED;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.WORKER_PROPERTIES_REPLACED;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.ADAPTER;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.WORKER;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.WORKER_TASK_OUTCOME_OBSERVED;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.TASK;

import com.xa.mass.transport.client.TextMessageClient;
import com.xa.mass.worker.error.WorkerErrorCode;
import com.xa.mass.worker.runtime.WorkerLifecycle.ConnectionState;
import com.xa.mass.worker.execution.WorkerCommandExecutor;
import com.xa.mass.worker.execution.WorkerOutcomeReporter;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.TaskOutcomeObservation;
import com.xa.mass.worker.execution.WorkerCommandOutcome;
import com.xa.mass.worker.execution.WorkerManagementEventDefinitions;
import com.xa.mass.workerdelivery.json.Jsons;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryCodec;
import com.xa.mass.workerdelivery.protocol.WorkerConnectionClose;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryCommand;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryReport;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Runs Worker Delivery text protocol over one prepared endpoint. */
final class TextMessageWorkerTransport
        implements AutoCloseable, TextMessageClient.Listener {

    @FunctionalInterface
    interface Listener {

        void onTerminated(
                TextMessageWorkerTransport transport,
                Throwable failure
        );

        default void onConnectionChanged(TextMessageWorkerTransport transport) {}
    }

    private static final Logger LOGGER = Logger.getLogger(
            TextMessageWorkerTransport.class.getName()
    );

    static final WorkerStreams.Output<TextMessageClient.Connection> STREAM_OUTPUT = new WorkerStreams.Output<>() {
        private final WorkerDeliveryCodec encoder = new WorkerDeliveryCodec();

        @Override public boolean current(TextMessageClient.Connection connection) { return connection.current(); }

        @Override public boolean send(TextMessageClient.Connection connection, DeliveryReport report) {
            int limit = WORKER_STREAM_TRACE.equals(report.messageType()) ? 128 * 1024 : 256 * 1024;
            return connection.send(encoder.encodeDeliveryReport(report), limit);
        }
    };

    private static final int MAX_REPORT_BYTES = 1_000_000;

    private final TextMessageClient client;
    private final WorkerPropertiesProvider propertiesProvider;
    private final String workerId;
    private final WorkerDeliveryCodec codec = new WorkerDeliveryCodec();
    private final WorkerCommandExecutor commandDispatcher;
    private final Listener listener;
    private final WorkerStreams<TextMessageClient.Connection> streams;
    private volatile boolean closed;
    private volatile ConnectionState connectionState;
    private TextMessageClient.Connection opened;
    private volatile WorkerConnectionClose adapterClose;

    TextMessageWorkerTransport(
            TextMessageClient client,
            String workerId,
            WorkerCommandExecutor commandDispatcher,
            WorkerPropertiesProvider propertiesProvider,
            Listener listener
    ) {
        this(client, workerId, commandDispatcher, propertiesProvider, listener, null);
    }

    TextMessageWorkerTransport(
            TextMessageClient client, String workerId, WorkerCommandExecutor commandDispatcher,
            WorkerPropertiesProvider propertiesProvider, Listener listener, WorkerStreams<TextMessageClient.Connection> streams
    ) {
        this.streams = streams;
        this.client = Objects.requireNonNull(client, "client");
        connectionState = client.observesConnections() ? ConnectionState.CONNECTING : ConnectionState.UNOBSERVED;
        this.workerId = requireNonBlank(workerId, "workerId");
        this.commandDispatcher = Objects.requireNonNull(
                commandDispatcher,
                "commandDispatcher"
        );
        this.propertiesProvider = Objects.requireNonNull(propertiesProvider, "propertiesProvider");
        this.listener = Objects.requireNonNull(listener, "listener");
    }

    void start() {
        client.start(this);
    }

    @Override
    public void onOpen() {
        onOpen(null);
    }

    ConnectionState connectionState() { return connectionState; }

    @Override
    public void onOpen(TextMessageClient.Connection connection) {
        Throwable failure = sendIdentity(connection);
        if (failure != null) {
            if (connection == null || connection.current()) client.closeCurrent(TextMessageClient.CloseReason.SEND_FAILURE);
            rethrowError(failure);
        } else if (connection != null) {
            synchronized (this) {
                if (closed || !connection.current()) return;
                opened = connection;
                connectionState = ConnectionState.OPEN;
            }
            listener.onConnectionChanged(this);
        }
    }

    @Override
    public void onMessage(String message) {
        onMessage(null, message);
    }

    @Override
    public void onDisconnected(TextMessageClient.Connection connection) {
        if (streams != null) streams.disconnected(connection);
        synchronized (this) {
            if (closed || (opened != null && opened != connection)) return;
            opened = null;
            if (connectionState == ConnectionState.DISCONNECTED) return;
            connectionState = ConnectionState.DISCONNECTED;
        }
        listener.onConnectionChanged(this);
    }

    @Override
    public void onMessage(TextMessageClient.Connection connection, String message) {
        try {
            if (streams != null && (closed || connection == null || !connection.current())) return;
            DeliveryCommand command = codec.decodeDeliveryCommand(message);
            if (command == null
                    || command.dst() != WORKER
                    || command.src() == WORKER) {
                log(
                        WorkerErrorCode.COMMAND_MESSAGE_INVALID,
                        "command.decode",
                        null
                );
                return;
            }
            if (isConnectionClose(command)) {
                if (System.currentTimeMillis()
                        < command.executeBeforeMillis()) {
                    terminateFromAdapter(WorkerConnectionClose.decode(command.payload()));
                }
                return;
            }

            if (streams != null && streams.accept(connection, workerId, command)) return;

            Optional<WorkerCommandOutcome> result = Objects.requireNonNull(
                    commandDispatcher.execute(command, reporter(command)),
                    "commandDispatcher returned null"
            );
            if (!result.isPresent()) {
                return;
            }

            WorkerCommandOutcome outcome = result.get();
            if (command.src() == ADAPTER
                    && WorkerManagementEventDefinitions.PROPERTIES_SNAPSHOT_EVENT
                            .equals(command.messageType())) {
                if (outcome.isSuccess()) {
                    Map<String, Object> snapshot = Jsons.parseObject(outcome.payload());
                    sendProperties(WORKER_PROPERTIES_REPLACED,
                            WorkerDeliveryCodec.copyWorkerProperties(
                                    (Map<?, ?>) snapshot.get("properties")
                            ));
                }
                return;
            }
            DeliveryReport report = DeliveryReport.fromCommand(
                    command,
                    WORKER,
                    workerId,
                    outcome.isSuccess() ? WORKER_COMMAND_SUCCEEDED : WORKER_COMMAND_FAILED,
                    outcome.diagnosticCode(),
                    outcome.payload()
            );
            String encoded = codec.encodeDeliveryReport(report);
            if (!client.send(encoded)) {
                log(
                        WorkerErrorCode.RESULT_SUBMIT_FAILED,
                        "result.send",
                        null
                );
            }
        } catch (RuntimeException unexpected) {
            log(
                    WorkerErrorCode.EVENT_EXECUTION_FAILED,
                    "command.process",
                    unexpected
            );
        }
    }

    boolean reportProperties() {
        try {
            Map<String, String> properties = WorkerDeliveryCodec.copyWorkerProperties(
                    propertiesProvider.loadProperties()
            );
            if (properties.containsKey("clientWorkerKey")) {
                throw new IllegalArgumentException(
                        "workerProperties must not expose clientWorkerKey"
                );
            }
            return sendProperties(WORKER_PROPERTIES_REPLACED, properties);
        } catch (Exception failure) {
            log(WorkerErrorCode.RESULT_SUBMIT_FAILED, "properties.report", failure);
            return false;
        }
    }

    boolean reportProperties(Map<String, String> updates) {
        return sendProperties(WORKER_PROPERTIES_UPDATED, updates);
    }

    private boolean sendProperties(String eventName, Map<String, String> properties) {
        try {
            String encoded = codec.encodeDeliveryReport(DeliveryReport.create(
                    WORKER, workerId, ADAPTER, eventName,
                    "", Jsons.toJson(properties), ""
            ));
            if (encoded.getBytes(StandardCharsets.UTF_8).length > MAX_REPORT_BYTES) {
                log(WorkerErrorCode.RESULT_SUBMIT_FAILED, "properties.size", null);
                return false;
            }
            return client.send(encoded);
        } catch (RuntimeException failure) {
            log(WorkerErrorCode.RESULT_SUBMIT_FAILED, "properties.send", failure);
            return false;
        }
    }

    @Override
    public void onEndpointTerminated() {
        synchronized (this) {
            closed = true;
            if (client.observesConnections()) connectionState = ConnectionState.EXHAUSTED;
        }
        notifyTerminated();
    }

    private void terminateFromAdapter(WorkerConnectionClose reason) {
        adapterClose = reason;
        closed = true;
        // Revoke the run before Client teardown; a synchronous terminal callback
        // must observe the same structured reason, never replace it with a fault.
        notifyTerminated();
        closeClientQuietly();
    }

    WorkerConnectionClose adapterClose() { return adapterClose; }

    private WorkerOutcomeReporter reporter(DeliveryCommand command) {
        if (command.src() != TASK) {
            return WorkerOutcomeReporter.UNAVAILABLE;
        }
        String forward = command.forward();
        return (tag, time, payload) -> {
            if (closed) {
                return false;
            }
            try {
                String encoded = codec.encodeDeliveryReport(DeliveryReport.create(
                        WORKER, workerId, TASK, WORKER_TASK_OUTCOME_OBSERVED, "",
                        codec.encodeTaskOutcomeObservation(new TaskOutcomeObservation(tag, time, payload)),
                        forward));
                if (encoded.getBytes(StandardCharsets.UTF_8).length > 1_000_000) {
                    return false;
                }
                return client.send(encoded);
            } catch (RuntimeException failure) {
                log(WorkerErrorCode.RESULT_SUBMIT_FAILED, "outcome.send", failure);
                return false;
            }
        };
    }

    @Override
    public void close() {
        closeClientQuietly();
    }

    private Throwable sendIdentity(TextMessageClient.Connection connection) {
        try {
            DeliveryReport identity = DeliveryReport.create(
                    WORKER,
                    workerId,
                    ADAPTER,
                    WORKER_CONNECTION_IDENTIFY_EVENT_CODE,
                    "",
                    "null",
                    ""
            );
            String frame = codec.encodeDeliveryReport(identity);
            return (connection == null ? client.send(frame) : connection.send(frame, MAX_REPORT_BYTES))
                    ? null
                    : new IllegalStateException(
                            "Worker connection identity was not accepted"
                    );
        } catch (Throwable failure) {
            return failure;
        }
    }

    private void notifyTerminated() {
        try {
            listener.onTerminated(this, null);
        } catch (RuntimeException ignored) {
            // The controller owns current-run callback suppression.
        }
    }

    private void log(
            WorkerErrorCode errorCode,
            String operation,
            Exception failure
    ) {
        LOGGER.log(
                Level.WARNING,
                "errorCode={0} operation={1} workerId={2} failureType={3}",
                new Object[]{
                        errorCode.code(),
                        operation,
                        workerId,
                        failure == null
                                ? "none"
                                : failure.getClass().getSimpleName()
                }
        );
    }

    private void closeClientQuietly() {
        closed = true;
        try {
            client.close();
        } catch (RuntimeException ignored) {
            // Current-run revocation does not depend on network teardown.
        }
    }

    private static boolean isConnectionClose(DeliveryCommand command) {
        return command.src() == ADAPTER
                && WORKER_CONNECTION_CLOSE_EVENT_CODE.equals(
                command.messageType()
        );
    }

    private static String requireNonBlank(String value, String name) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException(name + " must be non-blank");
        }
        return value;
    }

    private static void rethrowError(Throwable failure) {
        if (failure instanceof Error) {
            throw (Error) failure;
        }
    }
}
