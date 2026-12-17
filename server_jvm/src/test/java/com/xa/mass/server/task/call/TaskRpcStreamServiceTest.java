package com.xa.mass.server.task.call;

import com.xa.mass.kernel.assignment.WorkerQuery;
import com.xa.mass.kernel.delivery.ResultContextCodec;
import com.xa.mass.server.api.v1.contract.task.TaskItemRequest;
import com.xa.mass.server.api.v1.contract.task.TaskItemResultResponse;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.workerdelivery.json.Jsons;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@Timeout(10)
class TaskRpcStreamServiceTest {
    private final TaskCaller caller = mock(TaskCaller.class);
    private final TaskRpcCallService calls = mock(TaskRpcCallService.class);
    private final StreamSessions sessions = new StreamSessions(new TaskRpcStreamService.Definition(
            "extension.worker.example", "group", false, 1, Duration.ofSeconds(2), null));
    private final TaskRpcStreamService streams = new TaskRpcStreamService(sessions, calls);
    private final StreamIngress.Control route = mock(StreamIngress.Control.class);
    private final AtomicInteger closes = new AtomicInteger();
    private StreamIngress.Binding binding;
    private Consumer<TaskItemResultResponse> reply;
    private String token;

    @AfterEach void stop() { sessions.close(); }

    private TaskItemRequest item(Map<String, Object> fields) {
        return new TaskItemRequest("msg", sessions.definition.event(), fields, 2, 9876L,
                new WorkerQuery("worker.any", Map.of()));
    }

    private TaskRpcStreamService.Execution open() {
        when(caller.identityKey()).thenReturn("owner");
        doAnswer(inv -> {
            var input = inv.getArgument(3, TaskItemRequest.class);
            assertThat(input.ttlMillis()).isEqualTo(9876L);
            assertThat(input.priority()).isEqualTo(2);
            assertThat(input.payload()).containsEntry("field", "ok");
            token = (String) input.payload().get("streamId");
            inv.<Consumer<TaskRpcCallService.Observation>>getArgument(4).accept(closes::incrementAndGet);
            reply = inv.getArgument(5);
            String forward = new ResultContextCodec().encode(
                    new ResultContextCodec.ResultContext("task", input.messageId(), "worker", "group", 1, input.eventCode()));
            binding = sessions.bind(token, "worker", forward, System.currentTimeMillis() + 5_000, route);
            return null;
        }).when(calls).submitObservedItem(eq(caller), eq("raw"), eq("task"), any(), any(), any());
        return streams.submit(caller, "raw", caller, UUID.randomUUID(), "task", item(Map.of("field", "ok")),
                null, id -> assertThat(id).isEqualTo("msg"));
    }

    private void receipt(int count, String text) throws Exception {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        reply.accept(TaskItemResultResponse.succeeded(Jsons.toJson(Map.of("streamId", token, "lastSeq", count,
                "bytes", bytes.length, "sha256", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))))));
    }

    @Test void consumesOnCallingThreadAndHoldsSlotThroughApplicationFinish() throws Exception {
        var reader = Thread.currentThread();
        var values = new ArrayList<String>();
        try (var execution = open()) {
            assertThat(execution.boundWorker()).isEqualTo("worker");
            binding.data(1, "你");
            binding.data(2, "好");
            receipt(2, "你好");
            var result = execution.consume((seq, value) -> {
                assertThat(Thread.currentThread()).isSameAs(reader);
                assertThat(streams.snapshot().get("queuedBytes")).isPositive();
                assertThat(seq).isEqualTo(values.size() + 1L);
                values.add(value);
            });
            assertThat(result.workerId()).isEqualTo("worker");
            assertThat(result.bytes()).isEqualTo(6);
            assertThat(values).containsExactly("你", "好");
            assertThatThrownBy(() -> execution.consume((n, v) -> {})).isInstanceOf(IllegalStateException.class);
            assertThat(streams.snapshot()).containsEntry("active", 0L).containsEntry("reservedSlots", 1L)
                    .containsEntry("queuedBytes", 0L);
        }
        assertThat(closes).hasValue(1);
        verify(route).detach();
        verify(route, never()).run();
        assertThat(streams.snapshot()).containsEntry("reservedSlots", 0L);
    }

    @Test void emptyExecutionCanComplete() throws Exception {
        try (var execution = open()) {
            receipt(0, "");
            assertThat(execution.consume((n, v) -> fail("unexpected data")).lastSeq()).isZero();
        }
    }

    @Test void exceptionStopsDeliveryAndClosesOnlyOnce() {
        try (var execution = open()) {
            binding.data(1, "one");
            binding.data(2, "two");
            assertThatThrownBy(() -> execution.consume((n, v) -> { throw new IOException(v); }))
                    .isInstanceOf(IOException.class).hasMessage("one");
            execution.cancel();
        }
        verify(route).run();
        assertThat(closes).hasValue(1);
        assertThat(streams.snapshot()).containsEntry("queuedBytes", 0L).containsEntry("reservedSlots", 0L);
    }

    @Test void unknownTakeDoesNotBecomeSuccess() {
        try (var execution = open()) {
            reply.accept(TaskItemResultResponse.notObserved());
            assertThatThrownBy(() -> execution.consume((n, v) -> {}))
                    .isInstanceOf(TaskRpcStreamService.Failure.class).hasMessage("result_unconfirmed");
        }
    }

    @Test void callerCannotSupplyTokenOrChangeInputMode() {
        assertThatThrownBy(() -> streams.submit(caller, "raw", caller, UUID.randomUUID(), "task",
                item(Map.of("streamId", "fake")), null, id -> {})).isInstanceOf(ServerException.class);
        assertThatThrownBy(() -> streams.submit(caller, "raw", caller, UUID.randomUUID(), "task",
                item(Map.of()), () -> null, id -> {})).isInstanceOf(ServerException.class);
        verifyNoInteractions(calls);
    }

    @Test void closeWithoutReadingDetachesAndDropsAnyLateResult() {
        var execution = open();
        binding.data(1, "pending");
        execution.close();
        execution.close();
        reply.accept(TaskItemResultResponse.failed());
        assertThat(streams.snapshot()).containsEntry("reservedSlots", 0L).containsEntry("active", 0L)
                .containsEntry("queuedBytes", 0L);
        assertThat(closes).hasValue(1);
        verify(route).run();
    }

    @Test void privateDeclarationRejectsDurableContentAndMissingInput() {
        try (var privateSessions = new StreamSessions(new TaskRpcStreamService.Definition(
                sessions.definition.event(), "group", true, 2, Duration.ofSeconds(2), null))) {
            var service = new TaskRpcStreamService(privateSessions, calls);
            assertThatThrownBy(() -> service.submit(caller, "raw", caller, UUID.randomUUID(), "task",
                    item(Map.of("body", "secret")), () -> null, id -> {})).isInstanceOf(ServerException.class);
            assertThatThrownBy(() -> service.submit(caller, "raw", caller, UUID.randomUUID(), "task",
                    item(Map.of()), null, id -> {})).isInstanceOf(ServerException.class);
            verifyNoInteractions(calls);
        }
    }

    @Test void oversizedDataAndDuplicateSequencesFailOnlyTheirCall() {
        try (var execution = open()) {
            binding.data(1, "你".repeat(12000));
            assertThatThrownBy(() -> execution.consume((n, v) -> fail("oversize")))
                    .isInstanceOf(TaskRpcStreamService.Failure.class).hasMessage("buffer_limit");
        }
        try (var execution = open()) {
            binding.data(1, "");
            binding.data(1, "duplicate");
            assertThatThrownBy(() -> execution.consume((n, v) -> fail("duplicate")))
                    .isInstanceOf(TaskRpcStreamService.Failure.class).hasMessage("sequence");
        }
        assertThat(closes).hasValue(2);
    }

    @Test void submissionFailureReleasesUnclaimedInputAndObservation() {
        var released = new AtomicInteger();
        try (var privateSessions = new StreamSessions(new TaskRpcStreamService.Definition(
                sessions.definition.event(), "group", true, 1, Duration.ofSeconds(3), Duration.ofSeconds(4)))) {
            var service = new TaskRpcStreamService(privateSessions, calls);
            doAnswer(inv -> {
                inv.<Consumer<TaskRpcCallService.Observation>>getArgument(4).accept(closes::incrementAndGet);
                throw new IllegalStateException("uncertain");
            }).when(calls).submitObservedItem(any(), any(), any(), any(), any(), any());
            assertThatThrownBy(() -> service.submit(caller, "raw", caller, UUID.randomUUID(), "task", item(Map.of()),
                    () -> new TaskRpcStreamService.PrivateInput(Map.of(), released::incrementAndGet), id -> {}))
                    .hasMessage("uncertain");
            assertThat(service.snapshot()).containsEntry("reservedSlots", 0L).containsEntry("active", 0L);
            assertThat(released).hasValue(1);
            assertThat(closes).hasValue(1);
        }
    }
}
