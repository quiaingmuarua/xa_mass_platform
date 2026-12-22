package com.xa.mass.worker.runtime;

import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.*;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

import com.xa.mass.transport.client.TextMessageClient;
import com.xa.mass.worker.execution.WorkerStreamDefinition;
import com.xa.mass.worker.execution.WorkerStreamExecution;
import com.xa.mass.workerdelivery.json.Jsons;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryCodec;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class WorkerStreamsTest {
    private final java.util.concurrent.ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private final ArrayDeque<Runnable> pending = new ArrayDeque<>();
    private final AtomicInteger aborts = new AtomicInteger();
    private final Connection connection = new Connection();
    private final List<DeliveryReport> frames = connection.frames;
    private WorkerStreams<TextMessageClient.Connection> streams;

    @AfterEach void close() { timer.shutdownNow(); }

    private static final class Connection implements TextMessageClient.Connection {
        final List<DeliveryReport> frames = new ArrayList<>();
        boolean rejectData;
        boolean rejectTrace;
        boolean rejectReceipt;
        boolean current = true;

        @Override public boolean current() { return current; }
        @Override public boolean send(String body, int limit) {
            assertTrue(current);
            var report = new WorkerDeliveryCodec().decodeDeliveryReport(body);
            if (WORKER_STREAM_TRACE.equals(report.messageType())) {
                assertEquals(128 * 1024, limit);
                if (rejectTrace) return false;
            } else assertEquals(256 * 1024, limit);
            if (rejectData && WORKER_STREAM_DATA.equals(report.messageType())) return false;
            if (rejectReceipt && WORKER_COMMAND_SUCCEEDED.equals(report.messageType())) return false;
            frames.add(report);
            return true;
        }
    }

    private static DeliveryCommand command(String id, String forward) {
        return DeliveryCommand.create(TASK, WORKER, "extension.worker.stream.sample",
                System.currentTimeMillis() + 10000, Jsons.toJson(Map.of("streamId", id)), forward);
    }

    private void start(WorkerStreamDefinition.Handler<String> producer) {
        var definition = WorkerStreamDefinition.extension("stream.sample", value -> value, producer);
        streams = new WorkerStreams<>(definition, pending::add, timer, TextMessageWorkerTransport.STREAM_OUTPUT);
        assertTrue(streams.accept(connection, "worker", command("a", "ctx")));
    }

    private void cancel(Connection origin, String id, String forward) {
        assertTrue(streams.accept(origin, "worker", DeliveryCommand.create(ADAPTER, WORKER, WORKER_STREAM_CANCEL,
                System.currentTimeMillis() + 5000, Jsons.toJson(Map.of("streamId", id)), forward)));
    }

    @Test void exactBytesSequenceDigestAndOneTerminalEvenWithLateCancel() throws Exception {
        for (List<String> data : List.of(List.<String>of(), List.of(""), List.of("中\n文", "🙂", "x"))) {
            frames.clear();
            start((ignored, execution) -> {
                assertEquals("a", execution.streamId());
                execution.onCancel(aborts::incrementAndGet);
                for (String value : data) execution.emit(value);
            });
            pending.remove().run();
            cancel(connection, "a", "ctx");
            assertTrue(pending.isEmpty());
            assertEquals(data.size() + 1, frames.size());
            for (int i = 0; i < data.size(); i++) {
                var report = frames.get(i);
                assertEquals(SERVER, report.dst());
                assertEquals("ctx", report.forward());
                assertEquals(WORKER_STREAM_DATA, report.messageType());
                assertEquals(Map.of("seq", (long) i + 1, "data", data.get(i), "streamId", "a"),
                        Jsons.parseObject(report.payload()));
            }
            var result = frames.get(data.size());
            assertEquals(TASK, result.dst());
            assertEquals("ctx", result.forward());
            assertEquals(WORKER_COMMAND_SUCCEEDED, result.messageType());
            byte[] bytes = String.join("", data).getBytes(StandardCharsets.UTF_8);
            String digest = String.format("%064x", new BigInteger(1, MessageDigest.getInstance("SHA-256").digest(bytes)));
            assertEquals(Map.of("lastSeq", (long) data.size(), "streamId", "a", "sha256", digest,
                    "bytes", (long) bytes.length), Jsons.parseObject(result.payload()));
        }
    }

    enum Stop { CANCEL, DISCONNECT, DEADLINE }

    @ParameterizedTest
    @EnumSource(Stop.class)
    void blockedOutputDoesNotPreventRevocation(Stop stop) {
        // Fire the actual deadline action from the test, without waiting for a wall-clock expiry.
        var deadlines = new ScheduledThreadPoolExecutor(1) {
            Runnable expire;
            @Override public ScheduledFuture<?> schedule(Runnable action, long delay, TimeUnit unit) {
                expire = action;
                return super.schedule(action, delay, unit);
            }
        };
        var definition = WorkerStreamDefinition.extension("stream.sample", value -> value, (value, execution) -> {
            execution.onCancel(aborts::incrementAndGet);
            execution.emit("first");
            assertTrue(execution.isCancelled());
        });
        var output = new WorkerStreams.Output<TextMessageClient.Connection>() {
            @Override public boolean current(TextMessageClient.Connection route) { return route.current(); }
            @Override public boolean send(TextMessageClient.Connection route, DeliveryReport report) {
                if (WORKER_STREAM_DATA.equals(report.messageType())) {
                    assertTimeoutPreemptively(java.time.Duration.ofSeconds(2), () -> {
                        switch (stop) {
                            case CANCEL: cancel(connection, "a", "ctx"); break;
                            case DISCONNECT: streams.disconnected(connection); break;
                            case DEADLINE: deadlines.expire.run(); break;
                        }
                        assertTrue(streams.hasActiveExecution());
                    });
                    assertTrue(frames.isEmpty());
                } else frames.add(report);
                return true;
            }
        };
        try {
            streams = new WorkerStreams<>(definition, pending::add, deadlines, output);
            streams.accept(connection, "worker", command("a", "ctx"));
            pending.remove().run();
            pending.remove().run();
            assertEquals(1, aborts.get());
            assertTrue(pending.isEmpty());
            onlyFailure();
            assertFalse(streams.hasActiveExecution());
        } finally {
            deadlines.shutdownNow();
        }
    }

    @Test void withdrawingLeavesQueuedWorkIntactAndRejectsFreshWork() {
        var drain = new WorkerStreamDefinition.Drain();
        var entered = new AtomicInteger();
        var definition = WorkerStreamDefinition.extension("stream.sample", value -> value,
                (value, execution) -> entered.incrementAndGet()).withDrain(drain);
        streams = new WorkerStreams<>(definition, pending::add, timer, TextMessageWorkerTransport.STREAM_OUTPUT);
        assertTrue(streams.accept(connection, "worker", command("first", "a")));
        drain.withdraw();
        assertFalse(definition.withdrawnAndIdle());
        pending.remove().run();
        assertTrue(definition.withdrawnAndIdle());
        assertTrue(streams.accept(connection, "worker", command("second", "b")));
        assertEquals(1, entered.get());
        assertTrue(pending.isEmpty());
        assertEquals(WORKER_COMMAND_FAILED, frames.get(1).messageType());
    }

    @Test void terminalOutputHoldsNeitherOutputLockNorSlotMonitor() {
        for (boolean success : List.of(true, false)) {
            frames.clear();
            var drain = new WorkerStreamDefinition.Drain();
            var running = new AtomicReference<WorkerStreamExecution>();
            var definition = WorkerStreamDefinition.extension("stream.sample", value -> value, (value, execution) -> {
                running.set(execution);
                execution.emit("text");
                if (!success) throw new IOException("upstream");
            });
            var output = new WorkerStreams.Output<TextMessageClient.Connection>() {
                @Override public boolean current(TextMessageClient.Connection binding) { return binding.current(); }
                @Override public boolean send(TextMessageClient.Connection binding, DeliveryReport report) {
                    if (report.dst() == TASK) {
                        assertFalse(Thread.holdsLock(streams));
                        // A different thread must be able to enter both the output and slot locks.
                        assertTimeoutPreemptively(java.time.Duration.ofSeconds(2), () -> {
                            assertEquals(1, drain.active());
                            assertFalse(running.get().tryTrace(Map.of("stage", "late")));
                            assertFalse(streams.hasActiveExecution());
                        });
                        frames.add(report);
                    }
                    return true;
                }
            };
            streams = new WorkerStreams<>(definition.withDrain(drain), pending::add, timer, output);
            assertTrue(streams.accept(connection, "worker", command("a", "ctx")));
            assertEquals(1, drain.active());
            drain.withdraw();
            pending.remove().run();
            assertEquals(0, drain.active());
            assertEquals(1, frames.size());
            assertEquals(success ? WORKER_COMMAND_SUCCEEDED : WORKER_COMMAND_FAILED, frames.get(0).messageType());
        }
    }

    @Test void abortRegisteredAfterDisconnectAndExecutorShutdownStillRunsOnce() throws Exception {
        var handlers = Executors.newSingleThreadExecutor();
        var entered = new CountDownLatch(1);
        var register = new CountDownLatch(1);
        var registered = new CountDownLatch(1);
        var exit = new CountDownLatch(1);
        var definition = WorkerStreamDefinition.extension("stream.sample", value -> value, (value, execution) -> {
            entered.countDown();
            register.await(5, SECONDS);
            execution.onCancel(() -> {
                assertFalse(Thread.holdsLock(streams));
                aborts.incrementAndGet();
            });
            registered.countDown();
            exit.await(5, SECONDS);
        });
        streams = new WorkerStreams<>(definition, handlers, timer, TextMessageWorkerTransport.STREAM_OUTPUT);
        try {
            assertTrue(streams.accept(connection, "worker", command("a", "ctx")));
            assertTrue(entered.await(5, SECONDS));
            streams.disconnected(connection);
            handlers.shutdown();
            register.countDown();
            assertTrue(registered.await(2, SECONDS));
            assertTrue(streams.hasActiveExecution());
            assertTrue(frames.isEmpty());
            cancel(connection, "a", "ctx");
        } finally {
            register.countDown();
            exit.countDown();
            handlers.shutdown();
            assertTrue(handlers.awaitTermination(5, SECONDS));
        }
        assertEquals(1, aborts.get());
        assertFalse(streams.hasActiveExecution());
        onlyFailure();
    }

    @Test void cancellationChecksAllCoordinatesAndObservesLateRegistrationOnce() {
        start((ignored, execution) -> {
            cancel(new Connection(), "a", "ctx");
            cancel(connection, "b", "ctx");
            cancel(connection, "a", "other");
            assertFalse(execution.isCancelled());
            cancel(connection, "a", "ctx");
            execution.onCancel(aborts::incrementAndGet);
            cancel(connection, "a", "ctx");
            assertTrue(execution.isCancelled());
            assertThrows(IOException.class, () -> execution.emit("late"));
            assertFalse(execution.tryTrace(Map.of("stage", "late")));
            assertTrue(frames.isEmpty(), "Cancellation is not a terminal while the Handler is running");
        });
        pending.remove().run();
        pending.remove().run();
        assertTrue(pending.isEmpty());
        assertEquals(1, aborts.get());
        onlyFailure();
    }

    @Test void cancelledBeforeStartNeverEntersTheHandlerOrReleasesTheSlotTwice() {
        start((ignored, execution) -> fail("Cancelled before Handler entry"));
        cancel(connection, "a", "ctx");
        assertTrue(frames.isEmpty());
        pending.remove().run();
        cancel(connection, "a", "ctx");
        onlyFailure();
    }

    @Test void aThrowingAbortDoesNotProduceAnExtraTerminal() {
        start((ignored, execution) -> {
            execution.onCancel(() -> { throw new IllegalStateException("private"); });
            cancel(connection, "a", "ctx");
            pending.remove().run();
            assertTrue(frames.isEmpty());
        });
        pending.remove().run();
        onlyFailure();
    }

    @Test void rejectedOutputCannotBeRecoveredByCatchingTheException() {
        for (String text : List.of("字".repeat(11000), "\uD800", "send refused")) {
            frames.clear();
            connection.rejectData = text.equals("send refused");
            start((ignored, execution) -> {
                execution.onCancel(aborts::incrementAndGet);
                assertThrows(IOException.class, () -> execution.emit(text));
                assertThrows(IOException.class, () -> execution.emit("retry"));
            });
            pending.remove().run();
            pending.remove().run();
            onlyFailure();
        }
        assertEquals(3, aborts.get());
    }

    @Test void rejectedReceiptAbortsWithoutSubmittingAnAlternateResult() {
        connection.rejectReceipt = true;
        start((ignored, execution) -> execution.onCancel(aborts::incrementAndGet));
        pending.remove().run();
        pending.remove().run();
        assertTrue(frames.isEmpty());
        assertEquals(1, aborts.get());
    }

    @Test void deadlineAbortsAnIdleProducerWithoutWaitingForAnotherEmit() throws Exception {
        var aborted = new CountDownLatch(1);
        var returned = new CountDownLatch(1);
        var handlers = Executors.newCachedThreadPool();
        try {
            var definition = WorkerStreamDefinition.extension("stream.sample", value -> value, (ignored, execution) -> {
                execution.onCancel(aborted::countDown);
                aborted.await(5, SECONDS);
                returned.countDown();
            });
            streams = new WorkerStreams<>(definition, handlers, timer, TextMessageWorkerTransport.STREAM_OUTPUT);
            var cmd = DeliveryCommand.create(TASK, WORKER, definition.eventName(),
                    System.currentTimeMillis() + 1200, "{\"streamId\":\"a\"}", "ctx");
            streams.accept(connection, "worker", cmd);
            assertTrue(aborted.await(3, SECONDS));
            assertTrue(returned.await(1, SECONDS));
            handlers.shutdown();
            assertTrue(handlers.awaitTermination(2, SECONDS));
            onlyFailure();
        } finally {
            handlers.shutdownNow();
        }
    }

    @Test void revokeBeforeStartSuppressesEffectsAndLateHandleCannotWriteToNextStream() {
        var old = new AtomicReference<WorkerStreamExecution>();
        start((ignored, execution) -> old.set(execution));
        connection.current = false;
        streams.disconnected(connection);
        pending.remove().run();
        assertNull(old.get());
        assertTrue(frames.isEmpty());
        var replacement = new Connection();
        streams.accept(replacement, "worker", command("b", "next"));
        pending.remove().run();
        streams.accept(replacement, "worker", command("c", "third"));
        assertThrows(IOException.class, () -> old.get().emit("overdue"));
        pending.remove().run();
        assertEquals(2, replacement.frames.size());
        assertEquals("third", replacement.frames.get(1).forward());
    }

    @Test void wrongOriginAndUnknownEventsStayOnOrdinaryPathAndErrorsAreRedacted() {
        start((ignored, execution) -> { throw new IOException("private"); });
        assertFalse(streams.accept(connection, "worker", DeliveryCommand.create(SERVER, WORKER,
                "extension.worker.stream.sample", Long.MAX_VALUE, "null", "ctx")));
        assertFalse(streams.accept(connection, "worker", DeliveryCommand.create(TASK, WORKER,
                "extension.worker.another", Long.MAX_VALUE, "null", "ctx")));
        pending.remove().run();
        onlyFailure();
    }

    private void onlyFailure() {
        assertEquals(1, frames.size());
        assertEquals(WORKER_COMMAND_FAILED, frames.get(0).messageType());
        assertEquals("3303", frames.get(0).diagnosticCode());
        assertEquals("null", frames.get(0).payload());
        assertEquals("ctx", frames.get(0).forward());
    }

    @Test void boundedTraceCannotForgeCorrelationOrAffectOutputAndReceipt() {
        var handle = new AtomicReference<WorkerStreamExecution>();
        start((ignored, execution) -> {
            handle.set(execution);
            assertFalse(execution.tryTrace(Map.of("streamId", "b")));
            assertFalse(execution.tryTrace(Map.of("forward", "other")));
            assertFalse(execution.tryTrace(Map.of("workerId", "other")));
            assertFalse(execution.tryTrace(Map.of("nested", List.of(1))));
            assertFalse(execution.tryTrace(Map.of("stage", "字".repeat(180))));
            assertFalse(execution.tryTrace(Map.of("numeric", Double.NaN)));
            assertTrue(execution.tryTrace(Map.of("stage", "starting", "count", 3)));
            connection.rejectTrace = true;
            assertFalse(execution.tryTrace(Map.of("stage", "retry")));
            execution.emit("text");
        });
        pending.remove().run();
        assertFalse(handle.get().tryTrace(Map.of("stage", "late")));
        assertEquals(3, frames.size());
        var trace = frames.get(0);
        assertEquals(WORKER_STREAM_TRACE, trace.messageType());
        assertEquals(SERVER, trace.dst());
        assertEquals("worker", trace.sourceId());
        assertEquals("ctx", trace.forward());
        assertEquals(Map.of("streamId", "a", "stage", "starting", "count", 3L), Jsons.parseObject(trace.payload()));
        assertEquals(1L, Jsons.parseObject(frames.get(1).payload()).get("seq"));
        var receipt = Jsons.parseObject(frames.get(2).payload());
        assertEquals(1L, receipt.get("lastSeq"));
        assertEquals(4L, receipt.get("bytes"));
        assertEquals("982d9e3eb996f559e633f4d194def3761d909f5a3b647d1a851fead67c32c9d1", receipt.get("sha256"));
    }
}
