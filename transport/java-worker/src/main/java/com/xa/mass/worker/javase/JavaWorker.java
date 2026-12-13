package com.xa.mass.worker.javase;

import com.xa.mass.transport.client.WorkerTransportType;
import com.xa.mass.worker.execution.WorkerEventDefinition;
import com.xa.mass.worker.execution.WorkerStreamDefinition;
import com.xa.mass.worker.runtime.WorkerConnectionOptions;
import com.xa.mass.worker.runtime.WorkerControlPreparation;
import com.xa.mass.worker.runtime.WorkerGatewayCredential;
import com.xa.mass.worker.runtime.WorkerPreparation;
import com.xa.mass.worker.runtime.WorkerPreparationResult;
import com.xa.mass.worker.runtime.WorkerLifecycle;
import com.xa.mass.worker.runtime.WorkerPropertiesProvider;
import com.xa.mass.worker.runtime.WorkerRunController;
import java.net.URI;
import java.time.Duration;
import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import okhttp3.OkHttpClient;

public final class JavaWorker implements WorkerLifecycle {

    private final WorkerRunController worker;
    private final JavaWorkerPlatform platform;

    private JavaWorker(
            WorkerRunController worker,
            JavaWorkerPlatform platform
    ) {
        this.worker = worker;
        this.platform = platform;
    }

    /** Opens control-plane preparation for a host that owns its own delivery connection. */
    public static Preparation openPreparation(URI runtimeApiBaseUrl, String workerGroupId,
            String clientWorkerKey, Map<String, String> declaredProperties, WorkerTransportType transportType,
            Duration timeout, WorkerGatewayCredential credential) {
        URI runtime = requireRuntimeApiBaseUrl(runtimeApiBaseUrl);
        String group = requireNonBlank(workerGroupId, "workerGroupId");
        var properties = JavaWorkerProperties.complete(requireNonBlank(clientWorkerKey, "clientWorkerKey"),
                declaredProperties);
        var transport = requireTextMessageTransportType(transportType);
        validateGateway(runtime, transport, credential);
        var http = new OkHttpClient.Builder().retryOnConnectionFailure(false)
                .followRedirects(false).followSslRedirects(false).build();
        try {
            var control = new WorkerControlPreparation(group, transport, () -> properties,
                    new JavaOkHttpWorkerControlClient(http, runtime, credential), timeout);
            return new Preparation(properties, control, http);
        } catch (RuntimeException | Error failure) {
            closePreparationHttp(http);
            throw failure;
        }
    }

    /** Owns only Prepare requests. Its immutable snapshot can also be reported on the host's connection. */
    public static final class Preparation implements WorkerPreparation {
        private final Map<String, String> properties;
        private final WorkerControlPreparation control;
        private final OkHttpClient http;

        private Preparation(Map<String, String> properties, WorkerControlPreparation control, OkHttpClient http) {
            this.properties = properties;
            this.control = control;
            this.http = http;
        }

        public Map<String, String> properties() { return properties; }

        @Override public WorkerPreparationResult prepare() throws Exception { return control.prepare(); }

        @Override public void close() {
            try { control.close(); } finally { closePreparationHttp(http); }
        }
    }

    private static void closePreparationHttp(OkHttpClient http) {
        http.connectionPool().evictAll();
        http.dispatcher().executorService().shutdown();
    }

    public static JavaWorker create(
            URI runtimeApiBaseUrl,
            String workerGroupId,
            String clientWorkerKey,
            WorkerTransportType transportType,
            WorkerPropertiesProvider workerProperties
    ) {
        return create(
                runtimeApiBaseUrl,
                workerGroupId,
                clientWorkerKey,
                transportType,
                workerProperties,
                Collections.emptyList(),
                WorkerConnectionOptions.defaults()
        );
    }

    public static JavaWorker create(
            URI runtimeApiBaseUrl,
            String workerGroupId,
            String clientWorkerKey,
            WorkerTransportType transportType,
            WorkerPropertiesProvider workerProperties,
            Collection<? extends WorkerEventDefinition<?>>
                    definitionExtensions
    ) {
        return create(
                runtimeApiBaseUrl,
                workerGroupId,
                clientWorkerKey,
                transportType,
                workerProperties,
                definitionExtensions,
                WorkerConnectionOptions.defaults()
        );
    }

    public static JavaWorker create(
            URI runtimeApiBaseUrl,
            String workerGroupId,
            String clientWorkerKey,
            WorkerTransportType transportType,
            WorkerPropertiesProvider workerProperties,
            Collection<? extends WorkerEventDefinition<?>>
                    definitionExtensions,
            WorkerConnectionOptions options
    ) {
        return create(runtimeApiBaseUrl, workerGroupId, clientWorkerKey, transportType,
                workerProperties, definitionExtensions, null, options);
    }

    /** One TASK stream at a time plus standard management events on a Java WebSocket. */
    public static JavaWorker createStreaming(
            URI runtimeApiBaseUrl, String workerGroupId, String clientWorkerKey,
            WorkerPropertiesProvider workerProperties, WorkerStreamDefinition<?> definition,
            WorkerConnectionOptions options
    ) {
        return create(runtimeApiBaseUrl, workerGroupId, clientWorkerKey, WorkerTransportType.WEBSOCKET,
                workerProperties, Collections.emptyList(), Objects.requireNonNull(definition, "definition"), options);
    }

    private static JavaWorker create(
            URI runtimeApiBaseUrl, String workerGroupId, String clientWorkerKey, WorkerTransportType transportType,
            WorkerPropertiesProvider workerProperties, Collection<? extends WorkerEventDefinition<?>> definitionExtensions,
            WorkerStreamDefinition<?> stream, WorkerConnectionOptions options
    ) {
        URI resolvedRuntimeApiBaseUrl = requireRuntimeApiBaseUrl(
                runtimeApiBaseUrl
        );
        String resolvedWorkerGroupId = requireNonBlank(
                workerGroupId,
                "workerGroupId"
        );
        String resolvedClientWorkerKey = requireNonBlank(
                clientWorkerKey,
                "clientWorkerKey"
        );
        WorkerTransportType resolvedTransportType =
                requireTextMessageTransportType(transportType);
        WorkerPropertiesProvider resolvedWorkerProperties =
                Objects.requireNonNull(
                        workerProperties,
                        "workerProperties"
                );
        Collection<? extends WorkerEventDefinition<?>>
                resolvedDefinitionExtensions = Objects.requireNonNull(
                        definitionExtensions,
                        "definitionExtensions"
                );
        WorkerConnectionOptions resolvedOptions = Objects.requireNonNull(
                options,
                "options"
        );
        validateGateway(resolvedRuntimeApiBaseUrl, resolvedTransportType, resolvedOptions.gatewayCredential());

        JavaWorkerPlatform platform =
                JavaWorkerPlatform.standalone(resolvedWorkerGroupId);
        try {
            WorkerRunController worker = JavaWorkerAssembly.assemble(
                    resolvedRuntimeApiBaseUrl,
                    resolvedWorkerGroupId,
                    resolvedClientWorkerKey,
                    resolvedTransportType,
                    resolvedWorkerProperties,
                    resolvedDefinitionExtensions,
                    stream,
                    resolvedOptions,
                    platform
            );
            return new JavaWorker(worker, platform);
        } catch (RuntimeException | Error failure) {
            platform.close();
            throw failure;
        }
    }

    @Override
    public void start() {
        worker.start();
    }

    @Override
    public void stop() {
        worker.stop();
    }

    public boolean reportProperties() {
        return worker.reportProperties();
    }

    public boolean reportProperties(Map<String, String> updates) {
        return worker.reportProperties(updates);
    }

    @Override
    public Snapshot snapshot() {
        return worker.snapshot();
    }

    @Override
    public void addListener(Listener listener) {
        worker.addListener(listener);
    }

    @Override
    public void removeListener(Listener listener) {
        worker.removeListener(listener);
    }

    @Override
    public void close() {
        try {
            worker.close();
        } finally {
            platform.close();
        }
    }

    private static URI requireRuntimeApiBaseUrl(URI value) {
        if (value == null
                || !value.isAbsolute()
                || value.getHost() == null
                || (!("http".equalsIgnoreCase(value.getScheme()))
                && !("https".equalsIgnoreCase(value.getScheme())))) {
            throw new IllegalArgumentException(
                    "runtimeApiBaseUrl must be an absolute HTTP(S) URI"
            );
        }
        return value;
    }

    private static void validateGateway(URI runtime, WorkerTransportType transport, WorkerGatewayCredential credential) {
        if (credential == null) return;
        credential.validateRuntimeUri(runtime);
        if (transport != WorkerTransportType.WEBSOCKET)
            throw new IllegalArgumentException("Gateway credentials require WEBSOCKET transport");
    }

    private static WorkerTransportType requireTextMessageTransportType(
            WorkerTransportType value
    ) {
        if (value != WorkerTransportType.WEBSOCKET
                && value != WorkerTransportType.SOCKET) {
            throw new IllegalArgumentException(
                    "transportType must be WEBSOCKET or SOCKET"
            );
        }
        return value;
    }

    private static String requireNonBlank(String value, String name) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException(name + " must be non-blank");
        }
        return value;
    }
}
