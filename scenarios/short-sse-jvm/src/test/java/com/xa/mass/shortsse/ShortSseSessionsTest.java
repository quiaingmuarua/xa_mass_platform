package com.xa.mass.shortsse;

import java.nio.charset.StandardCharsets;
import com.xa.mass.kernel.delivery.ResultContextCodec;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class ShortSseSessionsTest {
    private final ShortSseSessions sessions = new ShortSseSessions();

    @AfterEach void close() { sessions.close(); }

    @Test
    @org.junit.jupiter.api.Timeout(10)
    void independentWritersConsumeOnlyTheirOwnSignal() throws Exception {
        var data = bound(mock(ExecutionStreamIngress.Control.class));
        var result = bound(mock(ExecutionStreamIngress.Control.class));
        var cancelled = bound(mock(ExecutionStreamIngress.Control.class));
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
            for (var stream : java.util.List.of(data, result, cancelled)) stream.writerExited();
            assertThat(sessions.snapshot()).containsEntry("reservedSlots", 0L).containsEntry("queuedBytes", 0L);
        }
    }

    @Test void onlyTheWriterDecodesTheReceiptAndCancellationDropsLateResults() throws Exception {
        var closed = new java.util.concurrent.atomic.AtomicInteger();
        var session = sessions.prepare(UUID.randomUUID(), "owner", "task");
        sessions.register(session, null, closed::incrementAndGet);
        var control = mock(ExecutionStreamIngress.Control.class);
        assertThat(sessions.bind(session.token, "w", forward("task", session.messageId, "w"),
                System.currentTimeMillis() + 4000, control)).isSameAs(session);
        String empty = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest());
        session.onResult(() -> session.receive(new ShortSseSessions.Receipt(session.token, 0, 0, empty)));
        assertThat(sessions.snapshot()).containsEntry("receiptsObserved", 0L);
        session.writerStarted();
        assertThat(session.next()).isNull();
        assertThat(session.complete()).isEqualTo(new ShortSseSessions.Completion(0, 0, empty, "w"));
        assertThat(sessions.snapshot()).containsEntry("receiptsObserved", 1L).containsEntry("reservedSlots", 1L);
        session.writerExited();
        session.failed("late");
        assertThat(closed.get()).isOne();
        verify(control).detach();

        var cancelled = sessions.prepare(UUID.randomUUID(), "owner", "task");
        sessions.register(cancelled, null, closed::incrementAndGet);
        cancelled.onResult(() -> { throw new AssertionError("discarded receipt"); });
        sessions.cancel(cancelled.callId, "owner");
        cancelled.onResult(() -> { throw new AssertionError("late receipt"); });
        assertThat(cancelled.next()).isNull();
        assertThat(cancelled.failure()).isEqualTo("cancelled");
        cancelled.writerExited();
        assertThat(closed.get()).isEqualTo(2);
        assertThat(sessions.snapshot()).containsEntry("reservedSlots", 0L);
    }

    @Test void resultBeforeDataWaitsForTheExactPrefixToFlush() throws Exception {
        var control = mock(ExecutionStreamIngress.Control.class);
        var session = bound(control);
        String content = "一\ntwo";
        byte[] encoded = content.getBytes(StandardCharsets.UTF_8);
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(encoded));
        session.receive(new ShortSseSessions.Receipt(session.token, 1, encoded.length, sha));
        assertThat(session.complete()).isNull();
        session.data(1, content);
        var data = (ShortSseSessions.Data) session.next();
        assertThat(session.complete()).isNull();
        assertThat(sessions.snapshot().get("queuedBytes")).isGreaterThanOrEqualTo((long) encoded.length);
        session.wrote(data, true);
        assertThat(session.complete()).isEqualTo(new ShortSseSessions.Completion(1, encoded.length, sha, "w"));
        verify(control).detach();
        verify(control, never()).run();
        assertThat(sessions.snapshot()).containsEntry("active", 0L).containsEntry("queuedBytes", 0L);
    }

    @Test void nonOwnerCannotCancelAndStaleBindingCannotReopenOrDeliver() {
        var control = mock(ExecutionStreamIngress.Control.class);
        var session = bound(control);
        assertThatThrownBy(() -> sessions.cancel(session.callId, "intruder")).isInstanceOf(ResponseStatusException.class);
        assertThat(sessions.bind(session.token, "new-worker", "other", System.currentTimeMillis() + 1000, control)).isNull();
        sessions.cancel(session.callId, "owner");
        session.data(1, "late");
        assertThat(sessions.bind(session.token, "w", "opaque", System.currentTimeMillis() + 1000, control)).isNull();
        sessions.cancel(session.callId, "owner");
        verify(control, times(1)).run();
        assertThat(sessions.snapshot()).containsEntry("queuedBytes", 0L).containsEntry("bindingsRejected", 2L);
    }

    @Test void globalByteCapIncludesAllActiveStreams() {
        String data = "x".repeat(16000);
        for (int i = 0; i < 6; i++) {
            var session = bound(mock(ExecutionStreamIngress.Control.class));
            for (long seq = 1; seq <= 4; seq++) session.data(seq, data);
        }
        assertThat(sessions.snapshot().get("overflows")).isPositive();
        assertThat(sessions.snapshot().get("peakQueuedBytes")).isLessThanOrEqualTo((long) ShortSseSessions.MAX_TOTAL_BYTES);
        assertThat(sessions.snapshot().get("peakStreamBytes")).isLessThanOrEqualTo((long) ShortSseSessions.MAX_STREAM_BYTES);
    }

    @Test void copiedTokenCannotBindAnotherTaskItemOrWorker() {
        var control = mock(ExecutionStreamIngress.Control.class);
        var session = sessions.prepare(UUID.randomUUID(), "owner", "task");
        sessions.register(session);
        long deadline = System.currentTimeMillis() + 4000;
        for (String wrong : java.util.List.of(forward("other", session.messageId, "w"),
                forward("task", "other", "w"), forward("task", session.messageId, "other"))) {
            assertThat(sessions.bind(session.token, "w", wrong, deadline, control)).isNull();
        }
        assertThat(sessions.bind(session.token, "w", forward("task", session.messageId, "w"), deadline, control))
                .isSameAs(session);
    }

    @Test void failedCallRetainsAnInFlightWriteAndSlotUntilWriterExits() throws Exception {
        var session = bound(mock(ExecutionStreamIngress.Control.class));
        session.writerStarted();
        session.data(1, "held");
        session.next();
        session.data(2, "drop");
        session.failed("cancelled");
        assertThat(sessions.snapshot()).containsEntry("reservedSlots", 1L).containsEntry("queuedBytes", 68L);
        session.writerExited();
        assertThat(sessions.snapshot()).containsEntry("reservedSlots", 0L).containsEntry("queuedBytes", 0L);
    }

    private static String forward(String task, String message, String worker) {
        return new ResultContextCodec().encode(new ResultContextCodec.ResultContext(task, message, worker, "group", 123));
    }

    private ShortSseSessions.Session bound(ExecutionStreamIngress.Control control) {
        var session = sessions.prepare(UUID.randomUUID(), "owner", "task");
        sessions.register(session);
        assertThat(sessions.bind(session.token, "w", forward("task", session.messageId, "w"),
                System.currentTimeMillis() + 4000, control))
                .isSameAs(session);
        return session;
    }
}
