package com.xa.mass.worker.javase;

import com.xa.mass.transport.client.WorkerTransportType;
import com.xa.mass.worker.error.WorkerErrorCode;
import com.xa.mass.worker.runtime.WorkerControlPreparation;
import com.xa.mass.workerdelivery.json.Jsons;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryCodec;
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
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.*;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.*;

/** A source-only Host on one physical socket. Restarting prepares the same client key afresh. */
final class StreamingWorker extends WebSocketListener {
    private static final System.Logger LOG = System.getLogger(StreamingWorker.class.getName());
    interface Upstream {
        String event();
        Request request(Map<String, Object> payload, String streamId) throws IOException;
        void read(Response response, SseDataReader.Sink sink) throws IOException;
    }
    private static final int RESULT_RESERVE_MILLIS = 250;
    private static final int MAX_SOCKET_QUEUE_BYTES = 256 * 1024;
    private final WorkerDeliveryCodec codec = new WorkerDeliveryCodec();
    private final OkHttpClient http;
    private final Upstream upstream;
    private final String workerId;
    private final String clientKey;
    private final Path readyFile;
    private final CountDownLatch disconnected = new CountDownLatch(1);
    private final ThreadPoolExecutor handlers = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1), Thread.ofPlatform().name("short-sse-handler").factory());
    private Attempt active;

    private StreamingWorker(OkHttpClient http, Upstream upstream, String workerId, String clientKey, Path readyFile) {
        this.http = http;
        this.upstream = upstream;
        this.workerId = workerId;
        this.clientKey = clientKey;
        this.readyFile = readyFile;
    }

    static void run(URI runtime, String group, String clientKey, Path readyFile, Upstream upstream) throws Exception {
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
        try (var preparation = new WorkerControlPreparation(group, WorkerTransportType.WEBSOCKET,
                JavaWorkerProperties.completeProvider(clientKey, () -> Map.of("label", clientKey)),
                new JavaOkHttpWorkerControlClient(http, runtime), Duration.ofSeconds(5))) {
            var admission = preparation.prepare();
            if (admission.preparedWorker() == null) throw new IllegalStateException("Worker admission in cooldown");
            var worker = new StreamingWorker(http, upstream, admission.workerId(), clientKey, readyFile);
            var socket = http.newWebSocket(new Request.Builder()
                    .url(admission.preparedWorker().endpointUri().toString()).build(), worker);
            try {
                worker.disconnected.await();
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

    @Override
    public void onOpen(WebSocket socket, Response response) {
        try {
            send(socket, DeliveryReport.create(WORKER, workerId, ADAPTER,
                    WORKER_CONNECTION_IDENTIFY_EVENT_CODE, "", "null", ""));
            Path staged = Files.createTempFile(readyFile.toAbsolutePath().getParent(), "worker-ready-", ".tmp");
            try {
                Files.writeString(staged, Jsons.toJson(Map.of("workerId", workerId, "clientKey", clientKey)));
                Files.move(staged, readyFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(staged);
            }
        } catch (IOException ex) {
            LOG.log(System.Logger.Level.WARNING, "Worker identity/ready publication failed ({0})",
                    ex.getClass().getSimpleName());
            socket.cancel();
        }
    }

    @Override
    public synchronized void onMessage(WebSocket socket, String text) {
        try {
            var command = codec.decodeDeliveryCommand(text);
            if (command.dst() != WORKER || command.executeBeforeMillis() <= System.currentTimeMillis()) return;
            if (command.src() == ADAPTER && command.messageType().equals("worker.stream.cancel")) {
                if (active != null && active.command.forward().equals(command.forward())
                        && active.id.equals(Jsons.parseObject(command.payload()).get("streamId"))) {
                    active.upstream.cancel();
                }
            } else if (command.src() == ADAPTER && command.messageType().equals(WORKER_CONNECTION_CLOSE_EVENT_CODE)) {
                socket.cancel();
                stop();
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
        try (Response response = attempt.upstream.execute()) {
            MediaType type = response.body().contentType();
            if (response.code() != 200 || type == null || !type.type().equals("text")
                    || !type.subtype().equals("event-stream")) {
                throw new IOException("Expected upstream SSE response");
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
                        failed(socket, attempt.command);
                    } catch (IOException failure) {
                        socket.cancel();
                    }
                }
            }
        }
    }

    private void failed(WebSocket socket, DeliveryCommand command) throws IOException {
        send(socket, DeliveryReport.fromCommand(command, WORKER, workerId, WORKER_COMMAND_FAILED,
                Integer.toString(WorkerErrorCode.EVENT_EXECUTION_FAILED.code()), "null"));
    }

    private void send(WebSocket socket, DeliveryReport report) throws IOException {
        String encoded = codec.encodeDeliveryReport(report);
        if (socket.queueSize() + encoded.getBytes(StandardCharsets.UTF_8).length > MAX_SOCKET_QUEUE_BYTES
                || !socket.send(encoded)) throw new IOException("Worker socket queue unavailable");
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
            if (upstream.isCanceled() || System.currentTimeMillis() >= command.executeBeforeMillis() - RESULT_RESERVE_MILLIS) {
                throw new IOException("Short SSE attempt ended");
            }
        }
    }
}
