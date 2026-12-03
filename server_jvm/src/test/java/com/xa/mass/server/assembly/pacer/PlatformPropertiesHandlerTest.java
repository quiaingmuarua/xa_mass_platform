package com.xa.mass.server.assembly.pacer;

import com.xa.mass.kernel.pacer.KernelPacerRuntime.WorkerObservation;
import com.xa.mass.server.worker.observation.WorkerPropertyProjection;
import com.xa.mass.server.worker.resource.WorkerResourceCommandService;
import com.xa.mass.server.worker.scheduling.WorkerSchedulingService;
import com.xa.mass.workermatching.WorkerProperties;
import com.xa.mass.workermatching.WorkerProperties.WorkerFacts;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PlatformPropertiesHandlerTest {
    final WorkerProperties properties = mock(WorkerProperties.class);
    final WorkerSchedulingService scheduling = mock(WorkerSchedulingService.class);
    final WorkerResourceCommandService commands = new WorkerResourceCommandService(properties, scheduling);
    final AtomicBoolean running = new AtomicBoolean(true);
    final AtomicLong failures = new AtomicLong();

    @Test void oneDeclarationExpandsIntoIsolatedGroupsWithoutChangingBatching() {
        var functions = new LinkedHashMap<String, java.util.function.BiFunction<Map<String, Object>, List<Long>, Map<String, Object>>>();
        functions.put("a", (current, times) -> Map.of("window", times.getFirst() / 10));
        functions.put("b", (current, times) -> Map.of("window", times.getFirst() / 20));
        var declaration = new WorkerPropertyProjection("worker.assigned", functions.entrySet().stream().collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, entry -> List.of(new WorkerPropertyProjection.Projection("event-" + entry.getKey(), entry.getValue())))));
        functions.clear();
        for (String group : List.of("a", "b")) {
            when(properties.loadWorkerFacts(group, List.of("w")))
                    .thenReturn(Map.of("w", new WorkerFacts("w", group, Map.of(), Map.of())));
            when(properties.patchWorkerPlatformProperties(eq(group), eq("w"), anyMap()))
                    .thenReturn(new WorkerProperties.MutationResult(WorkerProperties.MutationStatus.UNCHANGED));
        }
        handler(List.of(declaration)).handle(List.of(
                new WorkerObservation("a", List.of("w"), 35, "event-a", "worker.assigned"),
                new WorkerObservation("b", List.of("w"), 35, "event-b", "worker.assigned")));
        verify(properties).loadWorkerFacts("a", List.of("w"));
        verify(properties).loadWorkerFacts("b", List.of("w"));
        verify(properties).patchWorkerPlatformProperties("a", "w", Map.of("window", 3L));
        verify(properties).patchWorkerPlatformProperties("b", "w", Map.of("window", 1L));
        verifyNoMoreInteractions(properties);
        assertThatThrownBy(() -> handler(List.of(declaration, declaration))).isInstanceOf(IllegalArgumentException.class);
        assertThat(failures.get()).isZero();
    }

    @Test void allProjectionsShareOneReadAndWriteWithDeletionAndLocalPatchVisibility() {
        when(properties.loadWorkerFacts("g", List.of("w")))
                .thenReturn(Map.of("w", new WorkerFacts("w", "g", Map.of(), Map.of("keep", 7, "remove", 1))));
        when(properties.patchWorkerPlatformProperties(eq("g"), eq("w"), anyMap()))
                .thenReturn(new WorkerProperties.MutationResult(WorkerProperties.MutationStatus.APPLIED));
        var calls = new ArrayList<String>();
        var a = new WorkerPropertyProjection("worker.assigned", Map.of("g", List.of(new WorkerPropertyProjection.Projection("a", (current, times) -> {
            assertThat(current).containsEntry("keep", 7).containsEntry("remove", 1);
            calls.add("a:" + times);
            var patch = new LinkedHashMap<String, Object>(); patch.put("remove", null); patch.put("count", times.size());
            return patch;
        }))));
        var b = new WorkerPropertyProjection("worker.assigned", Map.of("g", List.of(new WorkerPropertyProjection.Projection("b", (current, times) -> {
            assertThat(current).containsEntry("keep", 7).containsEntry("count", 2).doesNotContainKey("remove");
            calls.add("b:" + times); return Map.of("count", 3);
        }))));
        handler(List.of(new WorkerPropertyProjection("worker.assigned", Map.of("g", List.of(
                b.projectionsByGroup().get("g").getFirst(), a.projectionsByGroup().get("g").getFirst()))))).handle(List.of(notice("a", 10), notice("a", 30), notice("b", 20)));
        var patch = new LinkedHashMap<String, Object>(); patch.put("remove", null); patch.put("count", 3);
        assertThat(calls).containsExactly("a:[10, 30]", "b:[20]");
        verify(properties).loadWorkerFacts("g", List.of("w"));
        verify(properties).patchWorkerPlatformProperties("g", "w", patch);
        verifyNoMoreInteractions(properties);
        verify(scheduling).invalidateCandidates("g", List.of("w"));
        assertThat(failures.get()).isZero();
    }

    @Test void stoppingDuringProjectionPreventsTheWriteAndNextWorker() {
        when(properties.loadWorkerFacts("g", List.of("w", "next")))
                .thenReturn(Map.of("w", new WorkerFacts("w", "g", Map.of(), Map.of()),
                        "next", new WorkerFacts("next", "g", Map.of(), Map.of())));
        var computed = new AtomicLong();
        var projection = new WorkerPropertyProjection("worker.assigned", Map.of("g", List.of(new WorkerPropertyProjection.Projection("a", (current, times) -> {
            computed.incrementAndGet(); running.set(false); return Map.of("count", 1);
        }))));
        handler(List.of(projection)).handle(List.of(new WorkerObservation("g", List.of("w", "next"),
                10, "a", "worker.assigned")));
        assertThat(computed.get()).isEqualTo(1);
        verify(properties).loadWorkerFacts("g", List.of("w", "next")); verifyNoMoreInteractions(properties);
        verifyNoInteractions(scheduling);
    }

    @Test void aProjectionFailureAbandonsThatWorkersWholePatchButDoesNotStopOtherWorkers() {
        when(properties.loadWorkerFacts("g", List.of("w", "next")))
                .thenReturn(Map.of("w", new WorkerFacts("w", "g", Map.of(), Map.of("invalid", true)),
                        "next", new WorkerFacts("next", "g", Map.of(), Map.of())));
        when(properties.patchWorkerPlatformProperties("g", "next", Map.of("a", 1, "b", 2)))
                .thenReturn(new WorkerProperties.MutationResult(WorkerProperties.MutationStatus.UNCHANGED));
        var a = new WorkerPropertyProjection("worker.assigned", Map.of("g", List.of(new WorkerPropertyProjection.Projection("a", (current, times) -> Map.of("a", 1)))));
        var b = new WorkerPropertyProjection("worker.assigned", Map.of("g", List.of(new WorkerPropertyProjection.Projection("b", (current, times) -> {
            if (current.containsKey("invalid")) throw new IllegalStateException("invalid properties");
            return Map.of("b", 2);
        }))));
        handler(List.of(a, b)).handle(List.of(
                new WorkerObservation("g", List.of("w", "next"), 10, "a", "worker.assigned"),
                new WorkerObservation("g", List.of("w", "next"), 20, "b", "worker.assigned")));
        verify(properties, never()).patchWorkerPlatformProperties(eq("g"), eq("w"), anyMap());
        verify(properties).patchWorkerPlatformProperties("g", "next", Map.of("a", 1, "b", 2));
        assertThat(failures.get()).isEqualTo(1);
        verifyNoInteractions(scheduling);
    }

    @Test void theHandlerOnlyReadsLifecycleAndHasNoIndependentRuntimeResources() {
        running.set(false);
        var projection = new WorkerPropertyProjection("worker.assigned", Map.of("g", List.of(new WorkerPropertyProjection.Projection("a", (current, times) -> Map.of()))));
        handler(List.of(projection)).handle(List.of(notice("a", 10)));
        verifyNoInteractions(properties, scheduling);
        assertThat(running.get()).isFalse();
    }

    @Test void chainsMultipleDistinctProjectionsAndWildcardIntoOnePatchPerWorker() {
        when(properties.loadWorkerFacts("g", List.of("w")))
                .thenReturn(Map.of("w", new WorkerFacts("w", "g", Map.of(), Map.of())));
        when(properties.patchWorkerPlatformProperties(eq("g"), eq("w"), anyMap()))
                .thenReturn(new WorkerProperties.MutationResult(WorkerProperties.MutationStatus.APPLIED));
        var exactOne = new WorkerPropertyProjection("worker.execution.failed", Map.of("g", List.of(
                new WorkerPropertyProjection.Projection("app.check", (current, times) -> Map.of("failCount", times.size()))
        )));
        var exactTwo = new WorkerPropertyProjection("worker.execution.failed", Map.of("g", List.of(
                new WorkerPropertyProjection.Projection("app.check", (current, times) -> Map.of("cooldownUntil", times.getLast() + 5_000L))
        )));
        var wildcard = new WorkerPropertyProjection("worker.execution.failed", Map.of("g", List.of(
                new WorkerPropertyProjection.Projection("*", (current, times) -> Map.of("anyFailSeen", true))
        )));

        handler(List.of(exactOne, exactTwo, wildcard)).handle(List.of(
                new WorkerObservation("g", List.of("w"), 10_000L, "app.check", "worker.execution.failed")
        ));

        verify(properties).loadWorkerFacts("g", List.of("w"));
        verify(properties).patchWorkerPlatformProperties("g", "w", Map.of(
                "failCount", 1,
                "cooldownUntil", 15_000L,
                "anyFailSeen", true
        ));
        verifyNoMoreInteractions(properties);
        verify(scheduling).invalidateCandidates("g", List.of("w"));
        assertThat(failures.get()).isZero();
    }

    @Test void preservesChronologicalOrderForInterleavedFailureAndSuccessProjections() {
        when(properties.loadWorkerFacts("g", List.of("w")))
                .thenReturn(Map.of("w", new WorkerFacts("w", "g", Map.of(), Map.of())));
        when(properties.patchWorkerPlatformProperties(eq("g"), eq("w"), anyMap()))
                .thenReturn(new WorkerProperties.MutationResult(WorkerProperties.MutationStatus.APPLIED));
        var cooldown = new com.xa.mass.server.worker.observation.FailureCooldownProjection(
                2, 30_000L, "failStreak", "cooldownUntil");
        var onFailed = new WorkerPropertyProjection("worker.execution.failed", Map.of("g", List.of(
                new WorkerPropertyProjection.Projection("app.check", cooldown::projectFailure)
        )));
        var onSucceeded = new WorkerPropertyProjection("worker.execution.succeeded", Map.of("g", List.of(
                new WorkerPropertyProjection.Projection("app.check", cooldown::projectSuccess)
        )));

        // Interleaved fail(1000) -> succeed(2000) -> fail(3000) must end with streak=1 and NO cooldownUntil!
        handler(List.of(onFailed, onSucceeded)).handle(List.of(
                new WorkerObservation("g", List.of("w"), 1_000L, "app.check", "worker.execution.failed"),
                new WorkerObservation("g", List.of("w"), 2_000L, "app.check", "worker.execution.succeeded"),
                new WorkerObservation("g", List.of("w"), 3_000L, "app.check", "worker.execution.failed")
        ));

        verify(properties).loadWorkerFacts("g", List.of("w"));
        verify(properties).patchWorkerPlatformProperties("g", "w", Map.of("failStreak", 1L));
        verifyNoMoreInteractions(properties);
        assertThat(failures.get()).isZero();
    }

    PlatformPropertiesHandler handler(List<WorkerPropertyProjection> projections) {
        return new PlatformPropertiesHandler(projections, properties, commands, running::get, failures::addAndGet);
    }

    static WorkerObservation notice(String event, long time) {
        return new WorkerObservation("g", List.of("w"), time, event, "worker.assigned");
    }
}
