package com.xa.mass.worker.javase;

import com.xa.mass.transport.client.WorkerTransportType;
import com.xa.mass.worker.error.WorkerErrorCode;
import com.xa.mass.worker.execution.WorkerManagementEventDefinitions;
import com.xa.mass.worker.runtime.WorkerControlPreparation;
import com.xa.mass.worker.runtime.WorkerGatewayCredential;
import com.xa.mass.workerdelivery.json.Jsons;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryCodec;
import com.xa.mass.workerdelivery.protocol.WorkerConnectionClose;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryCommand;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryReport;
import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.*;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.*;

/** A Worker Host on one physical socket. Restarting prepares the same client key afresh. */
final class StreamingWorker extends WebSocketListener {
    private static final System.Logger LOG = System.getLogger(StreamingWorker.class.getName());
    interface Upstream {
        String event();
        default Map<String, String> properties() { return Map.of(); }
        default String providerId() { return null; }
        default WorkerGatewayCredential gatewayCredential() { return null; }
        Request request(Map<String, Object> payload, String streamId) throws IOException;
        void read(Response response, SseDataReader.Sink sink) throws IOException;
    }
    private static final int RESULT_RESERVE_MILLIS = 250;
    private static final int MAX_SOCKET_QUEUE_BYTES = 256 * 1024;
    private final WorkerDeliveryCodec codec = new WorkerDeliveryCodec();
    private final OkHttpClient http;
    private final Upstream upstream;
    private final String workerId;
    private final Map<String, String> properties;
    interface Observer { void state(String workerId, String phase) throws IOException; }
    record End(long openedNanos, Long cooldownUntilMillis) {}
    private final Observer observer;
    private volatile long openedAt;
    private volatile Long cooldown;
    private final CountDownLatch disconnected = new CountDownLatch(1);
    private final ThreadPoolExecutor handlers = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1), Thread.ofPlatform().name("short-sse-handler").factory());
    private Attempt active;

    private StreamingWorker(OkHttpClient http, Upstream upstream, String workerId, Observer observer,
                            Map<String, String> properties) {
        this.http = http;
        this.upstream = upstream;
        this.workerId = workerId;
        this.observer = observer;
        this.properties = properties;
    }

    static void run(URI runtime, String group, String clientKey, Path readyFile, Upstream upstream) throws Exception {
        End end = runOnce(runtime, group, clientKey, upstream, (id, phase) -> {
            if ("socket_open".equals(phase)) atomicJson(readyFile, Map.of("workerId", id, "clientKey", clientKey));
        });
        if (end.cooldownUntilMillis() != null && end.openedNanos() == 0)
            throw new IllegalStateException("Worker admission in cooldown");
    }

    static void atomicJson(Path file, Map<String, ?> value) throws IOException {
        Path staged = Files.createTempFile(file.toAbsolutePath().getParent(), "worker-state-", ".tmp");
        try {
            Files.writeString(staged, Jsons.toJson(value));
            Files.move(staged, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    static End runOnce(URI runtime, String group, String clientKey, Upstream upstream, Observer observer) throws Exception {
        var declared = new LinkedHashMap<>(upstream.properties());
        declared.put("label", clientKey);
        var properties = JavaWorkerProperties.completeProvider(clientKey, () -> declared).loadProperties();
        // No HTTP replay or redirect may open a second upstream request for the same attempt.
        var http = new OkHttpClient.Builder().retryOnConnectionFailure(false)
                .followRedirects(false).followSslRedirects(false)
                .addNetworkInterceptor(chain -> {
                    // Refuse even an HTTP-status follow-up (for example 503 + Retry-After: 0).
                    var sent = chain.request().tag(AtomicBoolean.class);
                    if (sent != null && !sent.compareAndSet(false, true)) {
                        throw new IOException("Upstream request already sent");
                    }
                    return chain.proceed(chain.request());
                }).build();
        var credential = upstream.gatewayCredential();
        try (var preparation = new WorkerControlPreparation(group, WorkerTransportType.WEBSOCKET,
                () -> properties,
                new JavaOkHttpWorkerControlClient(http, runtime, credential), Duration.ofSeconds(5))) {
            var admission = preparation.prepare();
            observer.state(admission.workerId(), admission.preparedWorker() == null ? "cooldown" : "prepared");
            if (admission.preparedWorker() == null) return new End(0, admission.cooldownUntilMillis());
            var request = socketRequest(runtime, admission.preparedWorker().endpointUri(), credential);
            var worker = new StreamingWorker(http, upstream, admission.workerId(), observer, properties);
            var socket = http.newWebSocket(request, worker);
            try {
                worker.disconnected.await();
                return new End(worker.openedAt == 0 ? 0 : System.nanoTime() - worker.openedAt, worker.cooldown);
            } finally {
                socket.cancel();
                worker.stop();
                worker.handlers.shutdownNow();
                worker.handlers.awaitTermination(2, TimeUnit.SECONDS);
            }
        } finally {
            http.connectionPool().evictAll();
            http.dispatcher().executorService().shutdownNow();
        }
    }

    static Request socketRequest(URI runtime, URI endpoint, WorkerGatewayCredential credential) {
        var request = new Request.Builder().url(endpoint.toString());
        if (credential != null) {
            credential.validateEndpointUri(runtime, endpoint);
            request.header("Authorization", credential.authorizationHeader());
        }
        return request.build();
    }

    @Override
    public synchronized void onOpen(WebSocket socket, Response response) {
        try {
            if (disconnected.getCount() == 0) { socket.cancel(); return; }
            send(socket, DeliveryReport.create(WORKER, workerId, ADAPTER,
                    WORKER_CONNECTION_IDENTIFY_EVENT_CODE, "", "null", ""));
            openedAt = System.nanoTime();
            observer.state(workerId, "socket_open");
        } catch (IOException ex) {
            LOG.log(System.Logger.Level.WARNING, "Worker identity/ready publication failed ({0})",
                    ex.getClass().getSimpleName());
            socket.cancel();
            stop();
        }
    }

    @Override
    public synchronized void onMessage(WebSocket socket, String text) {
        try {
            if (disconnected.getCount() == 0) return;
            var command = codec.decodeDeliveryCommand(text);
            if (command.dst() != WORKER || command.executeBeforeMillis() <= System.currentTimeMillis()) return;
            if (command.src() == ADAPTER && command.messageType().equals("worker.stream.cancel")) {
                if (active != null && active.command.forward().equals(command.forward())
                        && active.id.equals(Jsons.parseObject(command.payload()).get("streamId"))) {
                    active.upstream.cancel();
                }
            } else if (command.src() == ADAPTER && command.messageType().equals(WORKER_CONNECTION_CLOSE_EVENT_CODE)) {
                cooldown = WorkerConnectionClose.decode(command.payload()).cooldownUntilMillis();
                socket.cancel();
                stop();
            } else if (command.src() == ADAPTER
                    && command.messageType().equals(WorkerManagementEventDefinitions.PROPERTIES_SNAPSHOT_EVENT)) {
                send(socket, DeliveryReport.create(WORKER, workerId, ADAPTER, WORKER_PROPERTIES_REPLACED,
                        "", Jsons.toJson(properties), ""));
            } else if (command.src() == TASK && command.messageType().equals(upstream.event())) {
                startAttempt(socket, command);
            }
        } catch (RuntimeException | IOException ex) {
            // A malformed command or failed control write makes this exact connection unusable.
            LOG.log(System.Logger.Level.WARNING, "Worker command rejected ({0})", ex.getClass().getSimpleName());
            socket.cancel();
            stop();
        }
    }

    private void startAttempt(WebSocket socket, DeliveryCommand command) throws IOException {
        long remaining = command.executeBeforeMillis() - System.currentTimeMillis() - RESULT_RESERVE_MILLIS;
        var payload = Jsons.parseObject(command.payload());
        if (active != null || remaining <= 0 || !(payload.get("streamId") instanceof String id)
                || id.isBlank() || id.length() > 96) {
            failed(socket, command);
            return;
        }
        var request = upstream.request(payload, id).newBuilder().tag(AtomicBoolean.class, new AtomicBoolean()).build();
        var call = http.newCall(request);
        call.timeout().deadline(remaining, TimeUnit.MILLISECONDS);
        var attempt = new Attempt(id, command, call);
        active = attempt;
        handlers.execute(() -> execute(socket, attempt));
    }

    private void execute(WebSocket socket, Attempt attempt) {
        trace(socket, attempt, "upstream_started", null, null);
        try (Response response = attempt.upstream.execute()) {
            trace(socket, attempt, "upstream_response", response.code(), null);
            MediaType type = response.body().contentType();
            if (response.code() != 200) throw new StreamFailure("http_status");
            if (type == null || !type.type().equals("text") || !type.subtype().equals("event-stream")) {
                throw new StreamFailure("invalid_sse");
            }
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            upstream.read(response, data -> {
                byte[] bytes = data.getBytes(StandardCharsets.UTF_8);
                attempt.checkDeadline();
                long seq = ++attempt.events;
                send(socket, DeliveryReport.create(WORKER, workerId, SERVER, "platform.worker.stream.data", "",
                        Jsons.toJson(Map.of("streamId", attempt.id, "seq", seq, "data", data)), attempt.command.forward()));
                digest.update(bytes);
                attempt.bytes += bytes.length;
            });
            var receipt = Map.of("streamId", attempt.id, "lastSeq", attempt.events, "bytes", attempt.bytes,
                    "sha256", HexFormat.of().formatHex(digest.digest()));
            synchronized (this) {
                attempt.checkDeadline();
                send(socket, DeliveryReport.fromCommand(attempt.command, WORKER, workerId,
                        WORKER_COMMAND_SUCCEEDED, "", Jsons.toJson(receipt)));
                active = null;
            }
        } catch (Exception ex) {
            LOG.log(System.Logger.Level.INFO, "Stream stopped after {0} events ({1})",
                    attempt.events, ex.getClass().getSimpleName());
            synchronized (this) {
                if (active == attempt) {
                    active = null;
                    try {
                        trace(socket, attempt, "worker_failure", null, traceCause(ex));
                        failed(socket, attempt.command);
                    } catch (IOException failure) {
                        socket.cancel();
                    }
                }
            }
        }
    }

    private void trace(WebSocket socket, Attempt attempt, String stage, Integer status, String cause) {
        if (!ChatWorker.EVENT.equals(upstream.event()) || socket.queueSize() >= MAX_SOCKET_QUEUE_BYTES / 2) return;
        var payload = new LinkedHashMap<String, Object>();
        payload.put("streamId", attempt.id);
        payload.put("stage", stage);
        String provider = upstream.providerId();
        if (provider != null) payload.put("provider", provider);
        if (status != null) payload.put("status", status);
        if (cause != null) payload.put("cause", cause);
        try {
            send(socket, DeliveryReport.create(WORKER, workerId, SERVER, "platform.worker.stream.trace", "",
                    Jsons.toJson(payload), attempt.command.forward()));
        } catch (IOException ignored) {
            // Losing diagnostic evidence is independent of delivery and terminal reporting.
        }
    }

    private static String traceCause(Exception failure) {
        return switch (failure) {
            case StreamFailure known -> known.cause;
            case ConnectException ignored -> "connect_failed";
            case InterruptedIOException ignored -> "upstream_timeout";
            case IOException ignored -> "upstream_io";
            default -> "worker_execution";
        };
    }

    static final class StreamFailure extends IOException {
        private final String cause;

        StreamFailure(String cause) {
            super(cause);
            this.cause = cause;
        }
    }

    private void failed(WebSocket socket, DeliveryCommand command) throws IOException {
        send(socket, DeliveryReport.fromCommand(command, WORKER, workerId, WORKER_COMMAND_FAILED,
                Integer.toString(WorkerErrorCode.EVENT_EXECUTION_FAILED.code()), "null"));
    }

    private void send(WebSocket socket, DeliveryReport report) throws IOException {
        String encoded = codec.encodeDeliveryReport(report);
        if (socket.queueSize() + encoded.getBytes(StandardCharsets.UTF_8).length > MAX_SOCKET_QUEUE_BYTES
                || !socket.send(encoded)) throw new StreamFailure("worker_delivery");
    }

    private synchronized void stop() {
        if (active != null) active.upstream.cancel();
        active = null;
        disconnected.countDown();
    }

    @Override
    public void onClosing(WebSocket socket, int code, String reason) {
        stop();
        socket.close(1000, null);
    }

    @Override
    public void onFailure(WebSocket socket, Throwable failure, Response response) {
        LOG.log(System.Logger.Level.INFO, "Physical Worker connection ended ({0})", failure.getClass().getSimpleName());
        stop();
    }

    private static final class Attempt {
        final String id;
        final DeliveryCommand command;
        final Call upstream;
        long events;
        long bytes;

        Attempt(String id, DeliveryCommand command, Call upstream) {
            this.id = id;
            this.command = command;
            this.upstream = upstream;
        }

        void checkDeadline() throws IOException {
            if (System.currentTimeMillis() >= command.executeBeforeMillis() - RESULT_RESERVE_MILLIS)
                throw new StreamFailure("execution_deadline");
            if (upstream.isCanceled()) throw new StreamFailure("worker_cancelled");
        }
    }
}
