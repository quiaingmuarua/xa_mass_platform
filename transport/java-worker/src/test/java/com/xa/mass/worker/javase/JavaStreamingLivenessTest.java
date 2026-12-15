package com.xa.mass.worker.javase;

import static com.xa.mass.transport.client.WorkerTransportType.WEBSOCKET;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.*;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

import com.xa.mass.transport.client.TextMessageClient;
import com.xa.mass.transport.client.TextMessageReconnectPolicy;
import com.xa.mass.worker.execution.WorkerCommandDispatcher;
import com.xa.mass.worker.execution.WorkerStreamDefinition;
import com.xa.mass.worker.runtime.PreparedWorker;
import com.xa.mass.worker.runtime.TextMessageWorkerTransportFactory;
import com.xa.mass.worker.runtime.WorkerConnectionOptions;
import com.xa.mass.worker.runtime.WorkerPreparation;
import com.xa.mass.worker.runtime.WorkerPreparationResult;
import com.xa.mass.worker.runtime.WorkerRunController;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryCodec;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okhttp3.internal.ws.RealWebSocket;
import org.junit.jupiter.api.Test;

class JavaStreamingLivenessTest {
    private static final int TEST_PING_MS = 400;

    @Test void managedStreamsShareABatchButNotExecutionOrLifetime() throws Exception {
        var stream = WorkerStreamDefinition.extension("sample", value -> value,
                (request, execution) -> execution.emit(execution.streamId()));
        try (var server = new MockWebServer()) {
            server.start();
            URI base = server.url("/").uri();
            assertThrows(IllegalArgumentException.class, () -> JavaWorkerManager.builder(base, "g",
                    com.xa.mass.transport.client.WorkerTransportType.SOCKET)
                    .streamingReplica("one", Map::of, stream));
            var builder = JavaWorkerManager.builder(base, "g", WEBSOCKET).batchWorkerKind("CLIENT_KEY")
                    .streamingReplica("one", Map::of, stream)
                    .streamingReplica("two", () -> Map.of("label", "peer"), stream);
            assertThrows(IllegalArgumentException.class, () -> builder.replica("one", Map::of));
            String endpoint = server.url("/").toString().replaceFirst("^http", "ws");
            String item = "{\"status\":\"prepared\",\"workerId\":\"%s\",\"transportType\":\"WEBSOCKET\","
                    + "\"endpointUri\":\"" + endpoint + "%s\"}";
            server.enqueue(new MockResponse.Builder().body("[" + item.formatted("w1", "first")
                    + "," + item.formatted("w2", "second") + "]").build());
            var codec = new WorkerDeliveryCodec();
            var finished = new LinkedBlockingQueue<String>();
            var sockets = new java.util.concurrent.ConcurrentHashMap<String, WebSocket>();
            for (int i = 0; i < 2; ++i) {
                server.enqueue(new MockResponse.Builder().webSocketUpgrade(new WebSocketListener() {
                    @Override public void onMessage(WebSocket socket, String text) {
                        var report = codec.decodeDeliveryReport(text);
                        if (WORKER_CONNECTION_IDENTIFY_EVENT_CODE.equals(report.messageType())) {
                            sockets.put(report.sourceId(), socket);
                            socket.send(command(report.sourceId()));
                        }
                        if (WORKER_COMMAND_SUCCEEDED.equals(report.messageType())) finished.add(report.forward());
                    }
                    @Override public void onClosing(WebSocket socket, int code, String reason) { socket.close(code, reason); }
                }).build());
            }
            try (var manager = builder.build()) {
                manager.start();
                var prepare = server.takeRequest(3, SECONDS);
                assertTrue(prepare.getTarget().endsWith("/workers:prepare-batch"));
                var body = prepare.getBody().utf8();
                for (var key : List.of("one", "two")) assertTrue(body.contains("\"clientWorkerKey\":\"" + key + "\""));
                var both = java.util.Arrays.asList(finished.poll(5, SECONDS), finished.poll(5, SECONDS));
                assertTrue(both.containsAll(List.of("w1", "w2")), both::toString);
                manager.stop("one");
                assertEquals("w2", manager.snapshot("two").workerId());
                assertTrue(sockets.get("w2").send(command("again")));
                assertEquals("again", finished.poll(5, SECONDS));
                assertEquals(3, server.getRequestCount());
            }
        }
    }

    /** The server holds an established socket open, but its reader cannot answer a Ping. */
    private static class SilentPeer extends WebSocketListener {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        @Override public void onMessage(WebSocket socket, String text) {
            entered.countDown();
            try { release.await(15, SECONDS); }
            catch (InterruptedException stop) { Thread.currentThread().interrupt(); }
        }

        @Override public void onClosing(WebSocket socket, int code, String reason) {
            socket.close(code, reason);
        }
    }

    @Test void tcpAloneAndPingUseTheSameSilentPeer() throws Exception {
        try (var platform = JavaWorkerPlatform.create(2, "ping-comparison", true);
             var server = new MockWebServer()) {
            server.start();
            var url = URI.create(server.url("/socket").toString().replaceFirst("^http", "ws"));
            var original = platform.textClient(WEBSOCKET, url, Duration.ofSeconds(3),
                    TextMessageReconnectPolicy.defaults());
            var base = JavaWorkerTcpKeepAliveTest.socketHttp(original);
            original.close();
            assertEquals(0, base.pingIntervalMillis());
            for (int interval : new int[]{0, TEST_PING_MS}) {
                var peer = new SilentPeer();
                server.enqueue(new MockResponse.Builder().webSocketUpgrade(peer).build());
                var failures = new LinkedBlockingQueue<Throwable>();
                var http = base.newBuilder().pingInterval(interval, MILLISECONDS).build();
                assertSame(base.socketFactory(), http.socketFactory());
                var socket = (RealWebSocket) http.newWebSocket(new Request.Builder().url(url.toString()).build(),
                        new WebSocketListener() {
                            @Override public void onOpen(WebSocket ws, Response response) { ws.send("hold"); }
                            @Override public void onFailure(WebSocket ws, Throwable error, Response response) {
                                failures.add(error);
                            }
                        });
                try {
                    assertTrue(peer.entered.await(5, SECONDS));
                    if (interval == 0) {
                        assertNull(failures.poll(3 * TEST_PING_MS, MILLISECONDS));
                        assertEquals(0, socket.sentPingCount());
                        assertTrue(socket.send("still locally writable"));
                    } else {
                        var error = assertInstanceOf(SocketTimeoutException.class, failures.poll(5, SECONDS));
                        assertTrue(error.getMessage().contains("pong"));
                        assertTrue(socket.sentPingCount() > socket.receivedPongCount());
                    }
                } finally {
                    peer.release.countDown();
                    socket.cancel();
                }
            }
        }
    }

    private static final Duration REQUEST = Duration.ofSeconds(5);
    private static final TextMessageReconnectPolicy POLICY = TextMessageReconnectPolicy.of(
            3, Duration.ofMillis(75), Duration.ofSeconds(10));

    @SuppressWarnings("unchecked")
    @Test void onlyTheStreamingFactoryEnablesProductionPing() throws Exception {
        var runtime = URI.create("https://localhost");
        var endpoint = URI.create("wss://localhost/ws");
        var options = WorkerConnectionOptions.defaults().withProviderAccessKey("xak_test_worker_key");
        for (boolean streaming : List.of(false, true)) {
            try (var worker = streaming
                    ? JavaWorker.createStreaming(runtime, "group", "one", Map::of,
                            WorkerStreamDefinition.extension("sample", value -> value, (request, execution) -> {}), options)
                    : JavaWorker.create(runtime, "group", "one", WEBSOCKET, Map::of, List.of(), options)) {
                Object controller = JavaWorkerTcpKeepAliveTest.field(worker, "worker");
                Object factory = JavaWorkerTcpKeepAliveTest.field(controller, "transportFactory");
                var creator = (Function<URI, TextMessageClient>) JavaWorkerTcpKeepAliveTest.field(factory, "clientCreator");
                try (var client = creator.apply(endpoint)) {
                    var http = JavaWorkerTcpKeepAliveTest.socketHttp(client);
                    assertEquals(streaming ? 20_000 : 0, http.pingIntervalMillis());
                    assertEquals(0, http.readTimeoutMillis());
                    assertEquals(0, http.callTimeoutMillis());
                }
                var platform = JavaWorkerTcpKeepAliveTest.field(worker, "platform");
                assertEquals(0, ((okhttp3.OkHttpClient) JavaWorkerTcpKeepAliveTest.field(platform, "httpClient"))
                        .pingIntervalMillis());
            }
        }
    }

    private static URI endpoint(MockWebServer server) {
        return URI.create(server.url("/delivery").toString().replaceFirst("^http", "ws"));
    }

    @Test void lostPongCancelsOnlyTheBoundStreamAndRecoversWithoutAnotherPrepare() throws Exception {
        var codec = new WorkerDeliveryCodec();
        var cancelled = new CountDownLatch(1);
        var releaseHandler = new CountDownLatch(1);
        var producer = new AtomicReference<Thread>();
        var lateOutputRejected = new AtomicBoolean();
        var aborts = new AtomicInteger();
        var executions = new AtomicInteger();
        var replacement = new LinkedBlockingQueue<WebSocket>();
        var received = new LinkedBlockingQueue<DeliveryReport>();
        var liveCancellation = new CountDownLatch(1);
        var first = new SilentPeer() {
            @Override public void onMessage(WebSocket socket, String text) {
                var report = codec.decodeDeliveryReport(text);
                if (WORKER_CONNECTION_IDENTIFY_EVENT_CODE.equals(report.messageType())) {
                    socket.send(command("old"));
                } else if (WORKER_STREAM_DATA.equals(report.messageType())) {
                    super.onMessage(socket, text);
                }
            }
        };
        try (var platform = JavaWorkerPlatform.create(1, "ping-handler", true); var server = new MockWebServer()) {
            server.start();
            server.enqueue(new MockResponse.Builder().webSocketUpgrade(first).build());
            server.enqueue(new MockResponse.Builder().webSocketUpgrade(new WebSocketListener() {
                @Override public void onMessage(WebSocket socket, String text) {
                    var report = codec.decodeDeliveryReport(text);
                    if (WORKER_CONNECTION_IDENTIFY_EVENT_CODE.equals(report.messageType())) replacement.add(socket);
                    else received.add(report);
                }
                @Override public void onClosing(WebSocket socket, int code, String reason) { socket.close(code, reason); }
            }).build());
            var stream = WorkerStreamDefinition.extension("sample", value -> value, (request, execution) -> {
                executions.incrementAndGet();
                if (execution.streamId().equals("old")) {
                    producer.set(Thread.currentThread());
                    execution.onCancel(() -> { aborts.incrementAndGet(); cancelled.countDown(); });
                    execution.emit("first");
                    if (!releaseHandler.await(10, SECONDS)) return;
                    try { execution.emit("stale"); }
                    catch (IOException rejected) { lateOutputRejected.set(true); }
                } else if (execution.streamId().equals("cancel")) {
                    execution.onCancel(liveCancellation::countDown);
                    execution.emit("held");
                    liveCancellation.await(10, SECONDS);
                } else {
                    execution.emit("recovered");
                }
            });
            var factory = new TextMessageWorkerTransportFactory(
                    url -> platform.textClient(WEBSOCKET, url, REQUEST, POLICY, null, null,
                            Duration.ofMillis(TEST_PING_MS)),
                    WorkerCommandDispatcher.forWorker(), Map::of, stream,
                    Thread::startVirtualThread, platform.networkScheduler());
            var preparation = new WorkerPreparation() {
                @Override public WorkerPreparationResult prepare() { throw new AssertionError("Unexpected Prepare"); }
                @Override public void close() {}
            };
            try (var worker = new WorkerRunController(preparation, factory, platform.controlExecutor())) {
                worker.start(WorkerPreparationResult.prepared(new PreparedWorker("worker", endpoint(server))));
                assertTrue(first.entered.await(5, SECONDS));
                assertTrue(cancelled.await(5, SECONDS));
                var next = replacement.poll(5, SECONDS);
                assertNotNull(next);
                releaseHandler.countDown();
                assertTrue(producer.get().join(Duration.ofSeconds(3)));
                assertTrue(lateOutputRejected.get());
                assertTrue(next.send(command("next")));
                var data = received.poll(4, SECONDS);
                assertNotNull(data);
                assertEquals("next", data.forward());
                assertEquals(WORKER_STREAM_DATA, data.messageType());
                var receipt = received.poll(4, SECONDS);
                assertNotNull(receipt);
                assertEquals("next", receipt.forward());
                assertEquals(WORKER_COMMAND_SUCCEEDED, receipt.messageType());
                assertEquals(1, aborts.get());
                assertEquals(2, executions.get());
                // A healthy reader answers control frames and handles Cancel even while the Handler blocks.
                var healthy = (RealWebSocket) next;
                assertTrue(next.send(command("cancel")));
                var prefix = received.poll(4, SECONDS);
                assertNotNull(prefix);
                assertEquals(WORKER_STREAM_DATA, prefix.messageType());
                int pings = healthy.receivedPingCount();
                long until = System.nanoTime() + SECONDS.toNanos(4);
                while (healthy.receivedPingCount() < pings + 2 && System.nanoTime() < until) {
                    Thread.sleep(20);
                }
                assertTrue(healthy.receivedPingCount() >= pings + 2);
                assertTrue(next.send(codec.encodeDeliveryCommand(DeliveryCommand.create(
                        DeliveryEndpoint.ADAPTER, DeliveryEndpoint.WORKER, WORKER_STREAM_CANCEL,
                        System.currentTimeMillis() + 5000, "{\"streamId\":\"cancel\"}", "cancel"))));
                assertTrue(liveCancellation.await(3, SECONDS));
                var failed = received.poll(3, SECONDS);
                assertNotNull(failed);
                assertEquals(WORKER_COMMAND_FAILED, failed.messageType());
                assertEquals("cancel", failed.forward());
                assertEquals(2, server.getRequestCount());
            } finally {
                first.release.countDown();
                releaseHandler.countDown();
            }
        }
    }

    private static String command(String id) {
        return new WorkerDeliveryCodec().encodeDeliveryCommand(DeliveryCommand.create(
                DeliveryEndpoint.TASK, DeliveryEndpoint.WORKER, "extension.worker.sample",
                System.currentTimeMillis() + 30_000, "{\"streamId\":\"" + id + "\"}", id));
    }

    @Test void aSilentPeerDoesNotRecycleTheOther127Readers() throws Exception {
        int count = 128;
        var peers = new CopyOnWriteArrayList<RealWebSocket>();
        var disconnected = new AtomicInteger();
        var recovered = new CountDownLatch(1);
        var clients = new ArrayList<TextMessageClient>();
        var held = new SilentPeer();
        try (var platform = JavaWorkerPlatform.create(count, "ping-fleet", true);
             var server = new MockWebServer()) {
            server.start();
            for (int i = 0; i <= count; i++) {
                server.enqueue(new MockResponse.Builder().webSocketUpgrade(new WebSocketListener() {
                    @Override public void onOpen(WebSocket ws, Response response) {
                        peers.add((RealWebSocket) ws);
                    }
                    @Override public void onMessage(WebSocket ws, String text) {
                        if (text.equals("hold")) held.onMessage(ws, text);
                    }
                    @Override public void onClosing(WebSocket ws, int code, String reason) { ws.close(code, reason); }
                }).build());
            }
            try {
                for (int i = 0; i < count; i++) {
                    // Keep the loopback listen backlog out of the fault window.
                    var ready = new CountDownLatch(1);
                    boolean selected = i == 0;
                    var client = platform.textClient(WEBSOCKET, endpoint(server), REQUEST, POLICY,
                            null, null, Duration.ofMillis(1500));
                    clients.add(client);
                    client.start(new TextMessageClient.Listener() {
                        private volatile boolean seen;
                        @Override public void onOpen() {
                            if (seen && selected) recovered.countDown();
                            seen = true;
                            ready.countDown();
                        }
                        @Override public void onDisconnected(TextMessageClient.Connection connection) {
                            disconnected.incrementAndGet();
                        }
                        @Override public void onMessage(String text) {}
                        @Override public void onEndpointTerminated() {}
                    });
                    assertTrue(ready.await(5, SECONDS));
                }
                assertEquals(0, disconnected.get(), "Initial connections failed before fault injection");
                assertEquals(count, server.getRequestCount());
                assertTrue(clients.getFirst().send("hold"));
                assertTrue(held.entered.await(3, SECONDS));
                assertTrue(recovered.await(8, SECONDS));
                assertEquals(1, disconnected.get());
                assertEquals(count + 1, server.getRequestCount());
                assertTrue(peers.stream().filter(peer -> peer.receivedPingCount() > 0).count() >= count - 1);
                for (var client : clients) assertTrue(client.send("healthy"));
            } finally {
                held.release.countDown();
                clients.forEach(TextMessageClient::close);
            }
        }
    }
}
