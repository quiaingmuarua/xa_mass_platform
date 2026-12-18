package com.xa.mass.server.delivery.adapter.builtin;

import com.xa.mass.worker.execution.WorkerCommandDispatcher;
import com.xa.mass.worker.execution.WorkerEventDefinition;
import com.xa.mass.worker.execution.WorkerStreamDefinition;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.IntFunction;

/**
 * A Spring declaration of stable, one-based replicas. The Handler is shared and must be thread-safe.
 * The properties function runs once per replica when installed. Only publish non-sensitive capability values.
 */
public final class BuiltInWorkers {
    final String name;
    final String group;
    final int count;
    final IntFunction<? extends Map<String, String>> properties;
    final List<String> events;
    final WorkerCommandDispatcher dispatcher;
    final WorkerStreamDefinition<?> stream;

    public static BuiltInWorkers of(String name, String group, int count,
            IntFunction<? extends Map<String, String>> properties, WorkerEventDefinition<?>... events) {
        return new BuiltInWorkers(name, group, count, properties, List.of(events), null);
    }

    public static BuiltInWorkers streaming(String name, String group, int count,
            IntFunction<? extends Map<String, String>> properties, WorkerStreamDefinition<?> stream) {
        return new BuiltInWorkers(name, group, count, properties, List.of(), Objects.requireNonNull(stream));
    }

    private BuiltInWorkers(String name, String group, int count, IntFunction<? extends Map<String, String>> properties,
                           List<WorkerEventDefinition<?>> ordinary, WorkerStreamDefinition<?> stream) {
        if (name == null || name.isBlank() || group == null || group.isBlank() || count < 1
                || ordinary.isEmpty() && stream == null)
            throw new IllegalArgumentException("Expected a stable name, Worker Group, positive count and Handler");
        this.name = name;
        this.group = group;
        this.count = count;
        this.properties = Objects.requireNonNull(properties);
        this.stream = stream;
        this.events = stream == null ? ordinary.stream().map(WorkerEventDefinition::eventName).toList()
                : List.of(stream.eventName());
        // A streaming declaration has no ordinary events. PASS still needs the standard unknown-event reply.
        this.dispatcher = WorkerCommandDispatcher.forWorker(ordinary);
    }

    public boolean streams(String workerGroupId, String event) {
        return stream != null && group.equals(workerGroupId) && stream.eventName().equals(event);
    }
}
