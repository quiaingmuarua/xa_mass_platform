package com.xa.mass.server.task.call;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.xa.mass.kernel.task.TaskRuntime;
import com.xa.mass.kernel.task.TaskRuntime.TaskItemResult;
import com.xa.mass.server.api.v1.contract.task.TaskItemResultResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.web.context.request.async.DeferredResult;

@Timeout(10)
class TaskRpcLocalObservationTest {
    // A missed wake cannot pass by waiting for the fallback.
    private final TaskRpcProperties properties = new TaskRpcProperties(
            Duration.ofDays(7), 1000, 1000, 1, 1, 256, 60000, 60000, 60000, Map.of());
    private final TaskRpcWaitRegistry registry = new TaskRpcWaitRegistry(properties);
    private final TaskRuntime runtime = mock(TaskRuntime.class);
    private final TaskRpcResultProbe probe = new TaskRpcResultProbe(runtime, registry, properties);
    private final List<TaskItemResultResponse> received = new ArrayList<>();

    private TaskRpcCallService.Observation observe(String task, String id) {
        var local = registry.new LocalObservation(task, id, received::add);
        local.activate();
        return local;
    }

    @Test
    void localOnlyWakeAndReceiverFailureDoNotLoseOtherResults() throws Exception {
        registry.new LocalObservation("task", "bad", result -> {
            throw new IllegalStateException("receiver failure");
        }).activate();
        observe("task", "good");
        observe("other", "failed");
        when(runtime.takeTaskItemResults("task", List.of("bad", "good"))).thenReturn(Map.of())
                .thenReturn(Map.of("bad", TaskItemResult.failed(), "good", TaskItemResult.succeeded("ok")));
        when(runtime.takeTaskItemResults("other", List.of("failed")))
                .thenReturn(Map.of("failed", TaskItemResult.failed()));
        probe.probe(registry.takeDueBatch(256));
        registry.wake("task", List.of("bad", "good"));
        probe.probe(registry.takeDueBatch(256));
        assertThat(received).containsExactly(TaskItemResultResponse.failed(), TaskItemResultResponse.succeeded("ok"));
        verify(runtime, times(2)).takeTaskItemResults("task", List.of("bad", "good"));
        verify(runtime).takeTaskItemResults("other", List.of("failed"));
        registry.shutdown();
        assertThat(received).hasSize(2);
    }

    @Test
    void lostNoticeFallsBackAndAnInFlightWakeMakesTheNextTakeDue() throws Exception {
        var fast = new TaskRpcProperties(Duration.ofDays(7), 1000, 1000, 1, 1, 256, 5, 10, 25, Map.of());
        var waits = new TaskRpcWaitRegistry(fast);
        var reader = new TaskRpcResultProbe(runtime, waits, fast);
        waits.new LocalObservation("task", "id", received::add).activate();
        when(runtime.takeTaskItemResults("task", List.of("id"))).thenReturn(Map.of())
                .thenReturn(Map.of("id", TaskItemResult.succeeded("fallback")))
                .thenAnswer(call -> {
                    registry.wake("task", List.of("id"));
                    return Map.of();
                })
                .thenReturn(Map.of("id", TaskItemResult.succeeded("notified")));
        reader.probe(waits.takeDueBatch(256));
        reader.probe(waits.takeDueBatch(256));
        waits.shutdown();
        observe("task", "id");
        probe.probe(registry.takeDueBatch(256));
        probe.probe(registry.takeDueBatch(256));
        assertThat(received).containsExactly(TaskItemResultResponse.succeeded("fallback"),
                TaskItemResultResponse.succeeded("notified"));
    }

    @Test
    void mixedBatchPreservesHttpCapacityAndOnlyHttpRetriesAnUncertainTake() throws Exception {
        observe("task", "local");
        var http = new DeferredResult<Map<String, TaskItemResultResponse>>();
        assertThat(registry.tryRegister("task", List.of("http"), Map.of(), http)).isTrue();
        assertThat(registry.tryRegister("task", List.of("extra"), Map.of(), new DeferredResult<>())).isFalse();
        observe("task", "last");
        assertThat(registry.activeWaiterCount()).isOne();
        assertThat(registry.pendingObservationCountSnapshot()).isOne();
        when(runtime.takeTaskItemResults("task", List.of("local", "http", "last")))
                .thenThrow(new IllegalStateException("lost after take"));
        when(runtime.takeTaskItemResults("task", List.of("http")))
                .thenReturn(Map.of("http", TaskItemResult.succeeded("ok")));
        probe.probe(registry.takeDueBatch(256));
        assertThat(received).containsExactly(TaskItemResultResponse.notObserved(), TaskItemResultResponse.notObserved());
        registry.wake("task", List.of("local", "http", "last"));
        var due = registry.takeDueBatch(256);
        assertThat(due).containsExactly(new TaskRpcWaitRegistry.ProbeRequest("task", "http"));
        probe.probe(due);
        assertThat(http.getResult()).isEqualTo(Map.of("http", TaskItemResultResponse.succeeded("ok")));
        assertThat(registry.activeWaiterCount()).isZero();
    }

    @Test
    void cancellationBeforeTakeExcludesOnlyThatItemAndShutdownFinishesTheRest() throws Exception {
        var cancelled = observe("task", "cancelled");
        observe("task", "live");
        var due = registry.takeDueBatch(256);
        cancelled.close();
        cancelled.close();
        probe.probe(due);
        verify(runtime, only()).takeTaskItemResults("task", List.of("live"));
        registry.shutdown();
        registry.shutdown();
        assertThat(received).containsExactly(TaskItemResultResponse.notObserved());
    }

    @Test
    void closeDuringTakeDoesNotBlockOrPassConsumedContentToReplacement() throws Exception {
        var old = observe("task", "id");
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(runtime.takeTaskItemResults("task", List.of("id"))).thenAnswer(call -> {
            entered.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return Map.of("id", TaskItemResult.succeeded("old"));
        }).thenReturn(Map.of("id", TaskItemResult.succeeded("new")));
        var due = registry.takeDueBatch(256);
        var running = CompletableFuture.runAsync(() -> probe.probe(due));
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            old.close();
            observe("task", "id");
        } finally {
            release.countDown();
        }
        running.join();
        assertThat(received).isEmpty();
        probe.probe(registry.takeDueBatch(256));
        assertThat(received).containsExactly(TaskItemResultResponse.succeeded("new"));
    }
}
