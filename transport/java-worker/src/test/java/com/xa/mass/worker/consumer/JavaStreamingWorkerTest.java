package com.xa.mass.worker.consumer;

import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.*;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

import com.xa.mass.transport.client.TextMessageReconnectPolicy;
import com.xa.mass.worker.execution.WorkerStreamDefinition;
import com.xa.mass.worker.javase.JavaWorker;
import com.xa.mass.worker.runtime.WorkerConnectionOptions;
import com.xa.mass.worker.runtime.WorkerLifecycle;
import com.xa.mass.workerdelivery.json.Jsons;
import com.xa.mass.workerdelivery.protocol.WorkerConnectionClose;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryCodec;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import org.junit.jupiter.api.Test;

/** This consumer uses only public SDK types. The peer observes real frames on each WebSocket. */
class JavaStreamingWorkerTest {
    private final WorkerDeliveryCodec codec = new WorkerDeliveryCodec();

    private final class Peer extends WebSocketListener {
        final LinkedBlockingQueue<DeliveryReport> reports = new LinkedBlockingQueue<>();
        volatile WebSocket socket;

        @Override public void onMessage(WebSocket ws, String message) {
            socket = ws;
            reports.add(codec.decodeDeliveryReport(message));
        }

        @Override public void onClosing(WebSocket ws, int code, String reason) {
            ws.close(code, reason);
        }

        DeliveryReport expect(String event, String forward) throws Exception {
            var report = reports.poll(5, SECONDS);
            assertNotNull(report, event);
            assertEquals(event, report.messageType());
            assertEquals("stable-id", report.sourceId());
            assertEquals(forward, report.forward());
            return report;
        }

        void send(DeliveryEndpoint origin, String event, String payload, String forward) {
            assertTrue(socket.send(codec.encodeDeliveryCommand(DeliveryCommand.create(
                    origin, WORKER, event, System.currentTimeMillis() + 15_000, payload, forward))));
        }

        void submit(String id) {
            send(TASK, "extension.worker.sample", Jsons.toJson(Map.of("streamId", id)), "context-" + id);
        }

        void cancel(String id) {
            send(ADAPTER, WORKER_STREAM_CANCEL, Jsons.toJson(Map.of("streamId", id)), "context-" + id);
        }
    }

    private JavaWorker start(MockWebServer server, WorkerStreamDefinition.Handler<String> handler,
                             Peer... connections) throws Exception {
        server.start();
        String endpoint = server.url("/delivery").toString().replaceFirst("^http", "ws");
        server.enqueue(new MockResponse.Builder().body(Jsons.toJson(Map.of(
                "status", "prepared", "workerId", "stable-id", "transportType", "WEBSOCKET",
                "endpointUri", endpoint))).build());
        for (Peer peer : connections) {
            server.enqueue(new MockResponse.Builder().webSocketUpgrade(peer).build());
        }
        var options = WorkerConnectionOptions.of(Duration.ofSeconds(5),
                TextMessageReconnectPolicy.of(5, Duration.ofMillis(50), Duration.ofSeconds(30)));
        var worker = JavaWorker.createStreaming(URI.create(server.url("/").toString()), "stream", "key",
                () -> Map.of("role", "test"), WorkerStreamDefinition.extension("sample", value -> value, handler),
                options);
        worker.start();
        return worker;
    }

    @Test void transparentReconnectRevokesOldProducerEvenWhenItReturnsLate() throws Exception {
        var first = new Peer();
        var replacement = new Peer();
        var cancelled = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var refused = new CountDownLatch(1);
        var observed = new LinkedBlockingQueue<WorkerLifecycle.ConnectionState>();
        var executions = new AtomicInteger();
        try (var server = new MockWebServer();
             var worker = start(server, (request, execution) -> {
                 executions.incrementAndGet();
                 if (!Thread.currentThread().isVirtual()) throw new IOException("Not a virtual thread");
                 if ("old".equals(execution.streamId())) {
                     execution.onCancel(cancelled::countDown);
                     execution.emit("prefix");
                     if (!release.await(10, SECONDS)) return;
                     if (execution.tryTrace(Map.of("stage", "late"))) throw new IOException("Stale trace");
                     try {
                         execution.emit("late");
                     } catch (IOException expected) {
                         refused.countDown();
                     }
                 } else {
                     execution.emit("new");
                 }
             }, first, replacement)) {
            first.expect(WORKER_CONNECTION_IDENTIFY_EVENT_CODE, "");
            worker.addListener(s -> observed.add(s.connectionState()));
            first.submit("old");
            first.expect(WORKER_STREAM_DATA, "context-old");
            first.socket.close(1000, "replace");
            assertTrue(cancelled.await(5, SECONDS));
            replacement.expect(WORKER_CONNECTION_IDENTIFY_EVENT_CODE, "");
            assertTrue(observed.contains(WorkerLifecycle.ConnectionState.DISCONNECTED));
            replacement.submit("busy");
            replacement.expect(WORKER_COMMAND_FAILED, "context-busy");
            release.countDown();
            assertTrue(refused.await(5, SECONDS));
            replacement.send(SERVER, "platform.worker.probe", "null", "barrier");
            replacement.expect(WORKER_COMMAND_SUCCEEDED, "barrier");
            replacement.submit("next");
            var data = replacement.expect(WORKER_STREAM_DATA, "context-next");
            assertEquals("new", Jsons.parseObject(data.payload()).get("data"));
            assertEquals(TASK, replacement.expect(WORKER_COMMAND_SUCCEEDED, "context-next").dst());
            assertEquals(2, executions.get());
            assertEquals(3, server.getRequestCount()); // One Prepare and two upgrades.
            assertEquals(WorkerLifecycle.ConnectionState.OPEN, worker.snapshot().connectionState());
            assertTrue(first.reports.isEmpty());
            assertEquals("stable-id", worker.snapshot().workerId());
        } finally {
            release.countDown();
        }
    }

    @Test void readerServicesManagementAndCancellationWhileProducerIsBlocked() throws Exception {
        var peer = new Peer();
        var aborted = new CountDownLatch(1);
        var finishHandler = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var count = new AtomicInteger();
        try (var server = new MockWebServer();
             var worker = start(server, (request, execution) -> {
                 execution.onCancel(() -> {
                     count.incrementAndGet();
                     aborted.countDown();
                     try { release.await(10, SECONDS); }
                     catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
                 });
                 execution.emit("first");
                 finishHandler.await(10, SECONDS);
             }, peer)) {
            peer.expect(WORKER_CONNECTION_IDENTIFY_EVENT_CODE, "");
            peer.submit("stream");
            peer.expect(WORKER_STREAM_DATA, "context-stream");
            peer.send(ADAPTER, "platform.worker.properties.snapshot", "null", "");
            var props = peer.expect(WORKER_PROPERTIES_REPLACED, "");
            assertEquals("test", Jsons.parseObject(props.payload()).get("role"));
            peer.cancel("stream");
            peer.cancel("stream");
            assertTrue(aborted.await(5, SECONDS));
            // The reply is a reader barrier after both cancels. The Handler is still running.
            peer.send(SERVER, "platform.worker.events.snapshot", "null", "events");
            assertTrue(peer.expect(WORKER_COMMAND_SUCCEEDED, "events").payload().contains("extension.worker.sample"));
            peer.submit("busy");
            peer.expect(WORKER_COMMAND_FAILED, "context-busy");
            finishHandler.countDown();
            assertEquals("null", peer.expect(WORKER_COMMAND_FAILED, "context-stream").payload());
            assertEquals(1, count.get());
            assertEquals(WorkerLifecycle.State.RUNNING, worker.snapshot().state());
        } finally {
            finishHandler.countDown();
            release.countDown();
        }
    }

    @Test void localStopAndCloseAbortExactlyOnceAndDoNotTransferTheOldCommand() throws Exception {
        var first = new Peer();
        var second = new Peer();
        var cancelled = new LinkedBlockingQueue<String>();
        var calls = new AtomicInteger();
        try (var server = new MockWebServer();
             var worker = start(server, (request, execution) -> {
                 calls.incrementAndGet();
                 var gate = new CountDownLatch(1);
                 execution.onCancel(() -> {
                     cancelled.add(execution.streamId());
                     gate.countDown();
                 });
                 execution.emit("open");
                 gate.await(10, SECONDS);
             }, first)) {
            first.expect(WORKER_CONNECTION_IDENTIFY_EVENT_CODE, "");
            first.submit("first");
            first.expect(WORKER_STREAM_DATA, "context-first");
            worker.stop();
            assertEquals("first", cancelled.poll(5, SECONDS));
            String endpoint = server.url("/delivery").toString().replaceFirst("^http", "ws");
            server.enqueue(new MockResponse.Builder().body(Jsons.toJson(Map.of(
                    "status", "prepared", "workerId", "stable-id", "transportType", "WEBSOCKET",
                    "endpointUri", endpoint))).build());
            server.enqueue(new MockResponse.Builder().webSocketUpgrade(second).build());
            worker.start();
            second.expect(WORKER_CONNECTION_IDENTIFY_EVENT_CODE, "");
            second.submit("second");
            second.expect(WORKER_STREAM_DATA, "context-second");
            worker.close();
            assertEquals("second", cancelled.poll(5, SECONDS));
            assertEquals(2, calls.get());
            assertTrue(cancelled.isEmpty());
            assertTrue(second.reports.isEmpty());
        }
    }

    @Test void adapterCooldownCancelsAndStopsTheOriginalRun() throws Exception {
        var peer = new Peer();
        var aborted = new CountDownLatch(1);
        var stopped = new CountDownLatch(1);
        try (var server = new MockWebServer();
             var worker = start(server, (request, execution) -> {
                 execution.onCancel(aborted::countDown);
                 execution.emit("prefix");
                 aborted.await(10, SECONDS);
             }, peer)) {
            peer.expect(WORKER_CONNECTION_IDENTIFY_EVENT_CODE, "");
            worker.addListener(state -> {
                if (state.stopReason() == WorkerLifecycle.StopReason.COOLDOWN) stopped.countDown();
            });
            peer.submit("cool");
            peer.expect(WORKER_STREAM_DATA, "context-cool");
            long until = System.currentTimeMillis() + 30_000;
            peer.send(ADAPTER, WORKER_CONNECTION_CLOSE_EVENT_CODE, WorkerConnectionClose.cooldown(until).encode(), "");
            assertTrue(aborted.await(5, SECONDS));
            assertTrue(stopped.await(5, SECONDS));
            assertEquals(until, worker.snapshot().cooldownUntilMillis());
            assertEquals("stable-id", worker.snapshot().workerId());
        }
    }
}
