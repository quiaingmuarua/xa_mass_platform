package com.xa.mass.server.task.call;

import java.nio.charset.StandardCharsets;
import com.xa.mass.kernel.delivery.ResultContextCodec;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import com.xa.mass.server.error.ServerException;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class StreamSessionsTest {
    private final StreamSessions sessions = new StreamSessions(new TaskRpcStreamService.Definition("extension.worker.sse.proxy", "short-sse-workers", false, 64,
            java.time.Duration.ofSeconds(10), java.time.Duration.ofSeconds(10)));

    @AfterEach void close() { sessions.close(); }

    @Test
    @org.junit.jupiter.api.Timeout(10)
    void independentWritersConsumeOnlyTheirOwnSignal() throws Exception {
        var data = bound(mock(StreamIngress.Control.class));
        var result = bound(mock(StreamIngress.Control.class));
        var cancelled = bound(mock(StreamIngress.Control.class));
        var barrier = new java.util.concurrent.CyclicBarrier(4);
        try (var writers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var frame = writers.submit(() -> { barrier.await(); return data.next(); });
            var stop = writers.submit(() -> { barrier.await(); return cancelled.next(); });
            var terminal = writers.submit(() -> { barrier.await(); return result.next(); });
            barrier.await();
            data.data(1, "own");
            var delivered = frame.get();
            assertThat(delivered.data()).isEqualTo("own");
            data.wrote(delivered, true);
            assertThat(stop.isDone()).isFalse();
            assertThat(terminal.isDone()).isFalse();
            sessions.cancel(cancelled.callId, "owner");
            assertThat(stop.get()).isNull();
            assertThat(terminal.isDone()).isFalse();
            result.onResult(() -> result.failed("execution"));
            assertThat(terminal.get()).isNull();
            assertThat(result.failure()).isEqualTo("execution");
            assertThat(cancelled.failure()).isEqualTo("cancelled");
            data.failed("closed");
            for (var stream : java.util.List.of(data, result, cancelled)) stream.close();
            assertThat(sessions.snapshot()).containsEntry("reservedSlots", 0L).containsEntry("queuedBytes", 0L);
        }
    }

    @Test void aReinstalledRouteRejectsAllEarlierSessionsBeforePrivateTransfer() {
        var before = sessions.prepare(UUID.randomUUID(), "owner", "task", "before");
        var during = sessions.prepare(UUID.randomUUID(), "owner", "task", "during");
        long start = System.nanoTime();
        var after = sessions.prepare(UUID.randomUUID(), "owner", "task", "after");
        var control = mock(StreamIngress.Control.class);
        org.mockito.Mockito.when(control.admissionStartNanos()).thenReturn(start);
        for (var session : java.util.List.of(before, during, after)) {
            sessions.register(session, null, () -> {});
            var binding = sessions.bind(session.token, "w", forward("task", session.messageId, "w"),
                    System.currentTimeMillis() + 4000, control);
            if (session == after) assertThat(binding).isSameAs(after);
            else assertThat(binding).isNull();
            session.close();
        }
    }

    @Test void onlyTheWriterDecodesTheReceiptAndCancellationDropsLateResults() throws Exception {
        var closed = new java.util.concurrent.atomic.AtomicInteger();
        var session = sessions.prepare(UUID.randomUUID(), "owner", "task", UUID.randomUUID().toString());
        sessions.register(session, null, closed::incrementAndGet);
        var control = mock(StreamIngress.Control.class);
        assertThat(sessions.bind(session.token, "w", forward("task", session.messageId, "w"),
                System.currentTimeMillis() + 4000, control)).isSameAs(session);
        String empty = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest());
        session.onResult(() -> session.receive(new StreamSessions.Receipt(session.token, 0, 0, empty)));
        assertThat(sessions.snapshot()).containsEntry("receiptsObserved", 0L);
        assertThat(session.next()).isNull();
        assertThat(session.complete()).isEqualTo(new TaskRpcStreamService.Completion(0, 0, empty, "w"));
        assertThat(sessions.snapshot()).containsEntry("receiptsObserved", 1L).containsEntry("reservedSlots", 1L);
        session.close();
        session.failed("late");
        assertThat(closed.get()).isOne();
        verify(control).detach();

        var cancelled = sessions.prepare(UUID.randomUUID(), "owner", "task", UUID.randomUUID().toString());
        sessions.register(cancelled, null, closed::incrementAndGet);
        cancelled.onResult(() -> { throw new AssertionError("discarded receipt"); });
        sessions.cancel(cancelled.callId, "owner");
        cancelled.onResult(() -> { throw new AssertionError("late receipt"); });
        assertThat(cancelled.next()).isNull();
        assertThat(cancelled.failure()).isEqualTo("cancelled");
        cancelled.close();
        assertThat(closed.get()).isEqualTo(2);
        assertThat(sessions.snapshot()).containsEntry("reservedSlots", 0L);
    }

    @Test void resultBeforeDataWaitsForTheExactPrefixToFlush() throws Exception {
        var control = mock(StreamIngress.Control.class);
        var session = bound(control);
        String content = "一\ntwo";
        byte[] encoded = content.getBytes(StandardCharsets.UTF_8);
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(encoded));
        session.receive(new StreamSessions.Receipt(session.token, 1, encoded.length, sha));
        assertThat(session.complete()).isNull();
        session.data(1, content);
        var data = (StreamSessions.Data) session.next();
        assertThat(session.complete()).isNull();
        assertThat(sessions.snapshot().get("queuedBytes")).isGreaterThanOrEqualTo((long) encoded.length);
        session.wrote(data, true);
        assertThat(session.complete()).isEqualTo(new TaskRpcStreamService.Completion(1, encoded.length, sha, "w"));
        verify(control).detach();
        verify(control, never()).run();
        assertThat(sessions.snapshot()).containsEntry("active", 0L).containsEntry("queuedBytes", 0L);
    }

    @Test void nonOwnerCannotCancelAndStaleBindingCannotReopenOrDeliver() {
        var control = mock(StreamIngress.Control.class);
        var session = bound(control);
        assertThatThrownBy(() -> sessions.cancel(session.callId, "intruder")).isInstanceOf(ServerException.class);
        assertThat(sessions.bind(session.token, "new-worker", "other", System.currentTimeMillis() + 1000, control)).isNull();
        sessions.cancel(session.callId, "owner");
        session.data(1, "late");
        assertThat(sessions.bind(session.token, "w", "opaque", System.currentTimeMillis() + 1000, control)).isNull();
        sessions.cancel(session.callId, "owner");
        verify(control, times(1)).run();
        assertThat(sessions.snapshot()).containsEntry("queuedBytes", 0L).containsEntry("bindingsRejected", 2L);
    }

    @Test void largerSharedBudgetStillBoundsEachStreamAndCountsWritesInProgress() throws Exception {
        var definition = new TaskRpcStreamService.Definition("extension.worker.sse.proxy", "short-sse-workers",
                false, 64, java.time.Duration.ofSeconds(10), null, null, 512 * 1024);
        try (var larger = new StreamSessions(definition)) {
            String half = "x".repeat(32 * 1024 - 64);
            var first = bound(larger, mock(StreamIngress.Control.class));
            first.data(1, half);
            var writing = (StreamSessions.Data) first.next();
            for (int i = 0; i < 15; i++) bound(larger, mock(StreamIngress.Control.class)).data(1, half);
            assertThat(larger.snapshot()).containsEntry("queuedBytes", 512L * 1024).containsEntry("overflows", 0L);
            bound(larger, mock(StreamIngress.Control.class)).data(1, "");
            assertThat(larger.snapshot()).containsEntry("overflows", 1L);
            first.wrote(writing, true);
            first.data(2, half);
            assertThat(larger.snapshot()).containsEntry("queuedBytes", 512L * 1024).containsEntry("overflows", 1L);
        }
        try (var larger = new StreamSessions(definition)) {
            var one = bound(larger, mock(StreamIngress.Control.class));
            for (int seq = 1; seq <= 3; seq++) one.data(seq, "x".repeat(32 * 1024 - 64));
            assertThat(larger.snapshot()).containsEntry("peakStreamBytes", 64L * 1024)
                    .containsEntry("overflows", 1L).containsEntry("queuedBytes", 0L);
        }
    }

    @Test void globalByteCapIncludesAllActiveStreams() {
        String data = "x".repeat(16000);
        for (int i = 0; i < 6; i++) {
            var session = bound(mock(StreamIngress.Control.class));
            for (long seq = 1; seq <= 4; seq++) session.data(seq, data);
        }
        assertThat(sessions.snapshot().get("overflows")).isPositive();
        assertThat(sessions.snapshot().get("peakQueuedBytes")).isLessThanOrEqualTo((long) TaskRpcStreamService.Definition.DEFAULT_QUEUED_BYTES);
        assertThat(sessions.snapshot().get("peakStreamBytes")).isLessThanOrEqualTo((long) StreamSessions.MAX_STREAM_BYTES);
    }

    @Test void copiedTokenCannotBindAnotherTaskItemOrWorker() {
        var control = mock(StreamIngress.Control.class);
        var session = sessions.prepare(UUID.randomUUID(), "owner", "task", UUID.randomUUID().toString());
        sessions.register(session, null, null);
        long deadline = System.currentTimeMillis() + 4000;
        for (String wrong : java.util.List.of(forward("other", session.messageId, "w"),
                forward("task", "other", "w"), forward("task", session.messageId, "other"),
                forward("task", session.messageId, "w").replace("short-sse-workers", "other-group"),
                forward("task", session.messageId, "w").replace("sse.proxy", "other"))) {
            assertThat(sessions.bind(session.token, "w", wrong, deadline, control)).isNull();
        }
        assertThat(sessions.bind(session.token, "w", forward("task", session.messageId, "w"), deadline, control))
                .isSameAs(session);
    }

    @Test @org.junit.jupiter.api.Timeout(10)
    void failedCallRetainsAnInFlightWriteAndSlotUntilWriterExits() throws Exception {
        var session = bound(mock(StreamIngress.Control.class));
        session.data(1, "held");
        session.data(2, "drop");
        var entered = new java.util.concurrent.CountDownLatch(1);
        var exit = new java.util.concurrent.CountDownLatch(1);
        try (var writers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var job = writers.submit(() -> session.consume((seq, value) -> {
                entered.countDown();
                try { exit.await(); } catch (InterruptedException cancelled) { exit.await(); }
            }));
            try {
                entered.await();
                session.cancel();
                session.close();
                assertThat(sessions.snapshot()).containsEntry("reservedSlots", 1L).containsEntry("queuedBytes", 68L);
            } finally {
                exit.countDown();
            }
            assertThatThrownBy(job::get).hasCauseInstanceOf(TaskRpcStreamService.Failure.class);
        }
        assertThat(sessions.snapshot()).containsEntry("reservedSlots", 0L).containsEntry("queuedBytes", 0L);
    }

    private static String forward(String task, String message, String worker) {
        return new ResultContextCodec().encode(new ResultContextCodec.ResultContext(task, message, worker, "short-sse-workers", 123, "extension.worker.sse.proxy"));
    }

    private StreamSessions.Session bound(StreamIngress.Control control) {
        return bound(sessions, control);
    }

    private StreamSessions.Session bound(StreamSessions sessions, StreamIngress.Control control) {
        var session = sessions.prepare(UUID.randomUUID(), "owner", "task", UUID.randomUUID().toString());
        sessions.register(session, null, null);
        assertThat(sessions.bind(session.token, "w", forward("task", session.messageId, "w"),
                System.currentTimeMillis() + 4000, control))
                .isSameAs(session);
        return session;
    }
}
