package com.xa.mass.worker.javase;

import com.xa.mass.transport.client.TextMessageClient;
import com.xa.mass.transport.client.TextMessageReconnectPolicy;
import com.xa.mass.transport.client.WorkerControlClient;
import com.xa.mass.transport.client.WorkerTransportType;
import com.xa.mass.worker.runtime.WorkerGatewayCredential;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.time.Duration;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.SocketFactory;
import jdk.net.ExtendedSocketOptions;

import okhttp3.Dispatcher;
import okhttp3.OkHttpClient;
import okhttp3.internal.concurrent.TaskRunner;

/** Owns network and control resources for one Java Worker assembly. */
final class JavaWorkerPlatform implements AutoCloseable {

    private static final long HTTP_SHUTDOWN_TIMEOUT_MILLIS = 5_000;

    private final OkHttpClient httpClient;
    private final SocketFactory webSocketSocketFactory;
    private final ExecutorService controlExecutor;
    private final Executor starts;
    private final ScheduledExecutorService networkScheduler;
    private final ExecutorService socketExecutor;
    private final TaskRunner.RealBackend httpTaskBackend;
    // OkHttp scans the ready queues of a TaskRunner when scheduling writers and periodic pings.
    // Partition only managed streaming connections. All partitions use the same backend and dispatcher.
    private static final int STREAMS_PER_RUNNER = 512;
    private final TaskRunner[] runners;
    private final AtomicInteger nextStream = new AtomicInteger();
    private final AtomicBoolean closed = new AtomicBoolean();

    private JavaWorkerPlatform(
            OkHttpClient httpClient,
            ExecutorService controlExecutor,
            ScheduledExecutorService networkScheduler,
            ExecutorService socketExecutor,
            TaskRunner.RealBackend httpTaskBackend,
            int streamingReplicas,
            int virtualStartLimit
    ) {
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.webSocketSocketFactory = new WebSocketSocketFactory(httpClient.socketFactory());
        this.controlExecutor = Objects.requireNonNull(
                controlExecutor,
                "controlExecutor"
        );
        this.starts = virtualStartLimit == 0 ? controlExecutor : boundedStarts(controlExecutor, virtualStartLimit);
        this.networkScheduler = Objects.requireNonNull(
                networkScheduler,
                "networkScheduler"
        );
        this.socketExecutor = Objects.requireNonNull(
                socketExecutor,
                "socketExecutor"
        );
        this.httpTaskBackend = Objects.requireNonNull(
                httpTaskBackend,
                "httpTaskBackend"
        );
        runners = new TaskRunner[Math.max(1, Math.ceilDiv(streamingReplicas, STREAMS_PER_RUNNER))];
        runners[0] = httpClient.getTaskRunner$okhttp();
        for (int i = 1; i < runners.length; i++) {
            runners[i] = new TaskRunner(httpTaskBackend, TaskRunner.Companion.getLogger());
        }
    }

    static JavaWorkerPlatform standalone(String workerGroupId) {
        return create(
                1,
                "xa-java-worker-" + threadSegment(workerGroupId),
                false
        );
    }

    static JavaWorkerPlatform managed(
            String workerGroupId,
            int replicaCount,
            int streamingReplicas
    ) {
        return create(
                replicaCount,
                "xa-java-worker-manager-" + threadSegment(workerGroupId),
                true,
                streamingReplicas
        );
    }

    static JavaWorkerPlatform create(
            int workerCapacity,
            String threadNamePrefix,
            boolean daemonThreads
    ) {
        return create(workerCapacity, threadNamePrefix, daemonThreads, 0);
    }

    private static JavaWorkerPlatform create(int workerCapacity, String threadNamePrefix,
                                             boolean daemonThreads, int streamingReplicas) {
        requirePositive(workerCapacity, "workerCapacity");
        String prefix = requireNonBlank(
                threadNamePrefix,
                "threadNamePrefix"
        ).trim();
        int controlThreads = Math.min(workerCapacity, 4);
        boolean streamingOnly = streamingReplicas == workerCapacity;

        ExecutorService control = null;
        ScheduledExecutorService network = null;
        ExecutorService sockets = null;
        ExecutorService webSockets = null;
        TaskRunner taskRunner = null;
        TaskRunner.RealBackend httpTasks = null;
        OkHttpClient http = null;
        try {
            control = streamingOnly
                    ? Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name(prefix + "-control-", 1).factory())
                    : Executors.newFixedThreadPool(controlThreads, namedThreadFactory(prefix + "-control", daemonThreads));
            var scheduler = new ScheduledThreadPoolExecutor(1, namedThreadFactory(prefix + "-network", daemonThreads));
            // A completed stream must not retain its cancelled deadline until the original due time.
            scheduler.setRemoveOnCancelPolicy(true);
            network = scheduler;
            sockets = Executors.newFixedThreadPool(
                    workerCapacity,
                    namedThreadFactory(
                            prefix + "-socket",
                            daemonThreads
                    )
            );
            webSockets = Executors.newThreadPerTaskExecutor(
                    Thread.ofVirtual()
                            .name(prefix + "-websocket-", 1)
                            .factory()
            );
            Dispatcher dispatcher = new Dispatcher(webSockets);
            dispatcher.setMaxRequests(workerCapacity);
            // WebSocket writer/close work uses TaskRunner, not Dispatcher.
            httpTasks = new TaskRunner.RealBackend(
                    Thread.ofVirtual()
                            .name(prefix + "-okhttp-task-", 1)
                            .factory()
            );
            taskRunner = new TaskRunner(
                    httpTasks,
                    TaskRunner.Companion.getLogger()
            );
            OkHttpClient.Builder httpBuilder = new OkHttpClient.Builder()
                    .dispatcher(dispatcher)
                    .taskRunner$okhttp(taskRunner);
            http = httpBuilder.build();
            return new JavaWorkerPlatform(
                    http,
                    control,
                    network,
                    sockets,
                    httpTasks,
                    streamingReplicas,
                    streamingOnly ? controlThreads : 0
            );
        } catch (RuntimeException | Error failure) {
            closeHttp(http);
            closeTaskBackend(httpTasks, taskRunner);
            if (http == null) {
                shutdown(webSockets);
            }
            shutdown(sockets);
            shutdown(network);
            shutdown(control);
            throw failure;
        }
    }

    Executor controlExecutor() {
        requireOpen();
        return starts;
    }

    // Only the per-replica start waits here. Batch Prepare and the caller never wait for a permit.
    private static Executor boundedStarts(ExecutorService executor, int limit) {
        var permits = new Semaphore(limit);
        return start -> executor.execute(() -> {
            try {
                permits.acquire();
            } catch (InterruptedException closed) {
                // The Manager closes every replica before interrupting pending starts.
                Thread.currentThread().interrupt();
                return;
            }
            try {
                if (!executor.isShutdown()) start.run();
            } finally {
                permits.release();
            }
        });
    }

    WorkerControlClient controlClient(
            URI runtimeApiBaseUrl
    ) {
        return controlClient(runtimeApiBaseUrl, null);
    }

    WorkerControlClient controlClient(URI runtimeApiBaseUrl, WorkerGatewayCredential credential) {
        return workerControlClient(runtimeApiBaseUrl, credential);
    }

    JavaOkHttpWorkerControlClient batchControlClient(
            URI runtimeApiBaseUrl
    ) {
        return batchControlClient(runtimeApiBaseUrl, null);
    }

    JavaOkHttpWorkerControlClient batchControlClient(URI runtimeApiBaseUrl, WorkerGatewayCredential credential) {
        return workerControlClient(runtimeApiBaseUrl, credential);
    }

    private JavaOkHttpWorkerControlClient workerControlClient(
            URI runtimeApiBaseUrl,
            WorkerGatewayCredential credential
    ) {
        requireOpen();
        return new JavaOkHttpWorkerControlClient(
                httpClient,
                runtimeApiBaseUrl,
                credential
        );
    }

    TextMessageClient textClient(
            WorkerTransportType transportType,
            URI endpointUri,
            Duration requestTimeout,
            TextMessageReconnectPolicy reconnectPolicy
    ) {
        return textClient(transportType, endpointUri, requestTimeout, reconnectPolicy, null, null);
    }

    TextMessageClient textClient(WorkerTransportType transportType, URI endpointUri,
                                 Duration requestTimeout, TextMessageReconnectPolicy reconnectPolicy,
                                 URI runtimeApiBaseUrl, WorkerGatewayCredential credential) {
        return textClient(transportType, endpointUri, requestTimeout, reconnectPolicy,
                runtimeApiBaseUrl, credential, Duration.ZERO);
    }

    TextMessageClient textClient(WorkerTransportType transportType, URI endpointUri,
                                 Duration requestTimeout, TextMessageReconnectPolicy reconnectPolicy,
                                 URI runtimeApiBaseUrl, WorkerGatewayCredential credential,
                                 Duration webSocketPingInterval) {
        requireOpen();
        Objects.requireNonNull(transportType, "transportType");
        Objects.requireNonNull(endpointUri, "endpointUri");
        requirePositive(requestTimeout, "requestTimeout");
        Objects.requireNonNull(reconnectPolicy, "reconnectPolicy");
        if (credential != null && transportType != WorkerTransportType.WEBSOCKET) {
            throw new IllegalArgumentException("Gateway credentials require WEBSOCKET transport");
        }
        if (transportType == WorkerTransportType.POLLING) {
            throw new IllegalArgumentException(
                    "transportType must be WEBSOCKET or SOCKET"
            );
        }
        if (transportType == WorkerTransportType.WEBSOCKET) {
            long timeoutMillis = requirePositive(
                    requestTimeout,
                    "requestTimeout"
            ).toMillis();
            int index = webSocketPingInterval.isZero() || runners.length == 1 ? 0
                    : Math.floorMod(nextStream.getAndIncrement(), runners.length);
            OkHttpClient socketHttp = httpClient.newBuilder()
                    .taskRunner$okhttp(runners[index])
                    .socketFactory(webSocketSocketFactory)
                    .pingInterval(webSocketPingInterval.toMillis(), TimeUnit.MILLISECONDS)
                    .connectTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
                    .readTimeout(0, TimeUnit.MILLISECONDS)
                    .writeTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
                    .callTimeout(0, TimeUnit.MILLISECONDS)
                    .build();
            return new JavaOkHttpTextWebSocketClient(
                    socketHttp,
                    networkScheduler,
                    endpointUri,
                    reconnectPolicy,
                    runtimeApiBaseUrl,
                    credential
            );
        }
        if (transportType == WorkerTransportType.SOCKET) {
            return new JavaLineSocketClient(
                    socketExecutor,
                    endpointUri,
                    requestTimeout,
                    reconnectPolicy
            );
        }
        throw new IllegalArgumentException(
                "transportType must be WEBSOCKET or SOCKET"
        );
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        socketExecutor.shutdownNow();
        networkScheduler.shutdownNow();
        controlExecutor.shutdownNow();
        closeHttp(httpClient);
        closeTaskBackend(httpTaskBackend, runners);
    }

    ScheduledExecutorService networkScheduler() {
        return networkScheduler;
    }

    private void requireOpen() {
        if (closed.get()) {
            throw new IllegalStateException("Java Worker platform is closed");
        }
    }

    /** TCP probes do not require the WebSocket reader to leave a synchronous Handler. */
    private static final class WebSocketSocketFactory extends SocketFactory {
        private final SocketFactory delegate;

        private WebSocketSocketFactory(SocketFactory delegate) {
            this.delegate = Objects.requireNonNull(delegate, "delegate");
        }

        @Override
        public Socket createSocket() throws IOException {
            return configure(delegate.createSocket());
        }

        @Override
        public Socket createSocket(String host, int port) throws IOException {
            return configure(delegate.createSocket(host, port));
        }

        @Override
        public Socket createSocket(String host, int port, InetAddress local, int localPort) throws IOException {
            return configure(delegate.createSocket(host, port, local, localPort));
        }

        @Override
        public Socket createSocket(InetAddress host, int port) throws IOException {
            return configure(delegate.createSocket(host, port));
        }

        @Override
        public Socket createSocket(InetAddress host, int port, InetAddress local, int localPort) throws IOException {
            return configure(delegate.createSocket(host, port, local, localPort));
        }

        private static Socket configure(Socket socket) throws IOException {
            Objects.requireNonNull(socket, "socket");
            try {
                socket.setKeepAlive(true);
                if (socket.supportedOptions().containsAll(Set.of(
                        ExtendedSocketOptions.TCP_KEEPIDLE,
                        ExtendedSocketOptions.TCP_KEEPINTERVAL,
                        ExtendedSocketOptions.TCP_KEEPCOUNT))) {
                    socket.setOption(ExtendedSocketOptions.TCP_KEEPIDLE, 60);
                    socket.setOption(ExtendedSocketOptions.TCP_KEEPINTERVAL, 10);
                    socket.setOption(ExtendedSocketOptions.TCP_KEEPCOUNT, 3);
                }
                return socket;
            } catch (IOException | RuntimeException | Error failure) {
                try {
                    socket.close();
                } catch (IOException | RuntimeException | Error closeFailure) {
                    if (closeFailure != failure) failure.addSuppressed(closeFailure);
                }
                throw failure;
            }
        }
    }

    private static ThreadFactory namedThreadFactory(
            String prefix,
            boolean daemon
    ) {
        AtomicInteger sequence = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(
                    runnable,
                    prefix + "-" + sequence.incrementAndGet()
            );
            thread.setDaemon(daemon);
            return thread;
        };
    }

    private static String threadSegment(String value) {
        String source = requireNonBlank(value, "workerGroupId").trim();
        return source.replaceAll("[^A-Za-z0-9._-]", "-");
    }

    private static void closeHttp(OkHttpClient client) {
        if (client == null) {
            return;
        }
        client.dispatcher().cancelAll();
        client.connectionPool().evictAll();
        ExecutorService executor = client.dispatcher().executorService();
        executor.shutdownNow();
        awaitTermination(executor);
    }

    private static void shutdown(ExecutorService executor) {
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    private static void closeTaskBackend(TaskRunner.RealBackend backend, TaskRunner... runners) {
        if (backend == null) return;
        for (var runner : runners) {
            if (runner == null) continue;
            synchronized (runner) {
                runner.cancelAll();
            }
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(HTTP_SHUTDOWN_TIMEOUT_MILLIS);
        while (System.nanoTime() < deadline && java.util.Arrays.stream(runners)
                .anyMatch(runner -> runner != null && !runner.activeQueues().isEmpty())) {
            try {
                Thread.sleep(1);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        backend.shutdown();
        awaitTermination(backend.getExecutor());
    }

    private static void awaitTermination(ExecutorService executor) {
        try {
            executor.awaitTermination(
                    HTTP_SHUTDOWN_TIMEOUT_MILLIS,
                    TimeUnit.MILLISECONDS
            );
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static int requirePositive(int value, String name) {
        if (value <= 0) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return value;
    }

    private static Duration requirePositive(Duration value, String name) {
        if (value == null
                || value.isZero()
                || value.isNegative()
                || value.toMillis() <= 0) {
            throw new IllegalArgumentException(name + " must be positive");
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
