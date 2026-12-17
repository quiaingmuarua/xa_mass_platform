package com.xa.mass.worker.runtime;

import com.xa.mass.transport.client.TextMessageClient;
import com.xa.mass.worker.execution.WorkerCommandExecutor;
import com.xa.mass.worker.execution.WorkerStreamDefinition;

import java.net.URI;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Function;

/**
 * Creates one text-message Transport for a prepared Worker run.
 */
public final class TextMessageWorkerTransportFactory {

    private final Function<URI, TextMessageClient> clientCreator;
    private final WorkerCommandExecutor commandDispatcher;
    private final WorkerPropertiesProvider propertiesProvider;
    private final WorkerStreams<TextMessageClient.Connection> streams;

    public TextMessageWorkerTransportFactory(
            Function<URI, TextMessageClient> clientCreator,
            WorkerCommandExecutor commandDispatcher,
            WorkerPropertiesProvider propertiesProvider
    ) {
        this(clientCreator, commandDispatcher, propertiesProvider, null, null, null);
    }

    public TextMessageWorkerTransportFactory(
            Function<URI, TextMessageClient> clientCreator,
            WorkerCommandExecutor commandDispatcher,
            WorkerPropertiesProvider propertiesProvider,
            WorkerStreamDefinition<?> stream, Executor handlers, ScheduledExecutorService timer
    ) {
        // One execution slot survives replacement of a Run as well as transparent reconnect.
        this.streams = stream == null ? null : new WorkerStreams<>(stream, handlers, timer, TextMessageWorkerTransport.STREAM_OUTPUT);
        this.propertiesProvider = Objects.requireNonNull(propertiesProvider, "propertiesProvider");
        this.clientCreator = Objects.requireNonNull(
                clientCreator,
                "clientCreator"
        );
        this.commandDispatcher = Objects.requireNonNull(
                commandDispatcher,
                "commandDispatcher"
        );
    }

    TextMessageWorkerTransport create(
            PreparedWorker preparedWorker,
            TextMessageWorkerTransport.Listener listener
    ) {
        Objects.requireNonNull(preparedWorker, "preparedWorker");
        TextMessageClient client = Objects.requireNonNull(
                clientCreator.apply(preparedWorker.endpointUri()),
                "clientCreator returned null"
        );
        try {
            return new TextMessageWorkerTransport(
                    client,
                    preparedWorker.workerId(),
                    commandDispatcher,
                    propertiesProvider,
                    listener, streams
            );
        } catch (RuntimeException | Error failure) {
            closeQuietly(client);
            throw failure;
        }
    }

    private static void closeQuietly(TextMessageClient client) {
        try {
            client.close();
        } catch (RuntimeException ignored) {
            // Candidate cleanup must preserve the construction failure.
        }
    }
}
