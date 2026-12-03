package com.xa.mass.server.assembly.pacer;

import com.xa.mass.kernel.pacer.KernelPacerRuntime.WorkerObservation;
import com.xa.mass.server.worker.observation.WorkerPropertyProjection;
import com.xa.mass.server.worker.resource.WorkerResourceCommandService;
import com.xa.mass.workermatching.WorkerProperties;
import com.xa.mass.workermatching.WorkerProperties.WorkerFacts;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;

/** Serial read/project/patch consumer supporting multiple projections per tracepoint; owns no queue or thread. */
final class PlatformPropertiesHandler implements FunctionHandler {
    private record Selection(String group, EventKey event) {}
    private record Projection(Selection selection,
            BiFunction<Map<String, Object>, List<Long>, Map<String, Object>> project) {}
    private record ProjectionRun(Projection projection, List<Long> observedAtMillis) {}

    private final Map<Selection, List<Projection>> projections;
    private final WorkerProperties properties;
    private final WorkerResourceCommandService commands;
    private final BooleanSupplier running;
    private final LongConsumer failures;

    PlatformPropertiesHandler(List<WorkerPropertyProjection> projections, WorkerProperties properties,
                              WorkerResourceCommandService commands, BooleanSupplier running,
                              LongConsumer failures) {
        var selected = new LinkedHashMap<Selection, List<Projection>>();
        for (var projection : projections) {
            projection.projectionsByGroup().forEach((group, projects) -> projects.forEach(project -> {
                var key = new Selection(group,
                        new EventKey(project.messageEventName(), projection.observationEventName()));
                var list = selected.computeIfAbsent(key, ignored -> new ArrayList<>());
                var candidate = new Projection(key, project.project());
                if (list.contains(candidate)) {
                    throw new IllegalArgumentException(
                            "Duplicate worker property projection for " + key);
                }
                list.add(candidate);
            }));
        }
        var immutable = new LinkedHashMap<Selection, List<Projection>>(selected.size());
        selected.forEach((k, v) -> immutable.put(k, List.copyOf(v)));
        this.projections = Collections.unmodifiableMap(immutable);
        this.properties = properties;
        this.commands = commands;
        this.running = running;
        this.failures = failures;
    }

    private List<Projection> matchProjections(WorkerObservation observation) {
        var exact = projections.getOrDefault(
                new Selection(observation.workerGroupId(),
                        new EventKey(observation.messageEventName(), observation.observationEventName())),
                List.of());
        var wildcard = "*".equals(observation.messageEventName())
                ? List.<Projection>of()
                : projections.getOrDefault(
                        new Selection(observation.workerGroupId(),
                                new EventKey("*", observation.observationEventName())),
                        List.of());
        if (wildcard.isEmpty()) return exact;
        if (exact.isEmpty()) return wildcard;
        var merged = new ArrayList<Projection>(exact.size() + wildcard.size());
        merged.addAll(exact);
        merged.addAll(wildcard);
        return merged;
    }

    @Override public void handle(List<WorkerObservation> observations) {
        var byGroup = new LinkedHashMap<String, Map<String, List<ProjectionRun>>>();
        for (var observation : observations) {
            var matched = matchProjections(observation);
            if (matched.isEmpty()) continue;
            var workers = byGroup.computeIfAbsent(observation.workerGroupId(), ignored -> new LinkedHashMap<>());
            for (String worker : observation.workerIds()) {
                var runs = workers.computeIfAbsent(worker, ignored -> new ArrayList<>());
                for (Projection projection : matched) {
                    if (!runs.isEmpty() && runs.getLast().projection().equals(projection)) {
                        runs.getLast().observedAtMillis().add(observation.observedAtMillis());
                    } else {
                        var times = new ArrayList<Long>();
                        times.add(observation.observedAtMillis());
                        runs.add(new ProjectionRun(projection, times));
                    }
                }
            }
        }
        for (var group : byGroup.entrySet()) {
            var ids = List.copyOf(group.getValue().keySet());
            for (int start = 0; start < ids.size() && running.getAsBoolean(); start += WorkerProperties.MAX_BATCH_SIZE) {
                var page = ids.subList(start, Math.min(start + WorkerProperties.MAX_BATCH_SIZE, ids.size()));
                Map<String, WorkerFacts> facts;
                try { facts = properties.loadWorkerFacts(group.getKey(), page); }
                catch (RuntimeException ignored) { failures.accept(page.size()); continue; }
                for (String worker : page) {
                    if (!running.getAsBoolean()) return;
                    var fact = facts.get(worker);
                    if (fact == null) continue;
                    try {
                        var current = new LinkedHashMap<>(fact.platformProperties());
                        var patch = new LinkedHashMap<String, Object>();
                        for (var run : group.getValue().get(worker)) {
                            var update = run.projection().project().apply(
                                    Collections.unmodifiableMap(new LinkedHashMap<>(current)),
                                    List.copyOf(run.observedAtMillis()));
                            update.forEach((key, value) -> {
                                patch.put(key, value);
                                if (value == null) current.remove(key); else current.put(key, value);
                            });
                        }
                        if (running.getAsBoolean() && !patch.isEmpty()) {
                            commands.patchPlatformProperties(group.getKey(), worker, patch);
                        }
                    } catch (RuntimeException ignored) { failures.accept(1); }
                }
            }
        }
    }
}
