package com.xa.mass.shortsse;

import com.xa.mass.worker.javase.Consumption;

import com.xa.mass.server.task.call.ServiceTaskRotation;
import com.xa.mass.server.project.ProjectDefinition;
import com.xa.mass.server.task.access.TaskCaller;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.Map;

/** One logical inference channel, independent of its physical Task lifetime. */
final class ChatChannel implements org.springframework.context.SmartLifecycle {
    static final String PROJECT = "chat";
    static final String GROUP = "chat-workers";
    static final String EVENT = "extension.worker.chat.turn";
    private final ServiceTaskRotation.Channel tasks;
    ServiceTaskRotation.Channel management;
    final ChatResources resources;
    final boolean providerAffinity;
    final TaskCaller service;
    final Consumption consumption;
    final Consumption supplyAccess;

    boolean strict() { return supplyAccess != null && supplyAccess.strict(); }
    private final Map<String, ChatResources.Model> byName;
    private volatile ScheduledExecutorService maintenance;

    ChatChannel(ServiceTaskRotation.Channel tasks, ProjectDefinition definition, ChatResources resources,
                boolean providerAffinity) {
        this(tasks, definition, resources, providerAffinity, null);
    }

    ChatChannel(ServiceTaskRotation.Channel tasks, ProjectDefinition definition, ChatResources resources,
                boolean providerAffinity, Consumption consumption) {
        this.supplyAccess = consumption;
        this.consumption = consumption != null && consumption.platformOnly() ? null : consumption;
        this.providerAffinity = providerAffinity;
        var index = new java.util.LinkedHashMap<String, ChatResources.Model>();
        for (var model : resources.models()) {
            index.put(model.modelId(), model);
            for (String alias : model.aliases()) index.put(alias, model);
        }
        byName = Map.copyOf(index);
        this.tasks = tasks;
        this.resources = resources;
        service = TaskCaller.forProjectService(definition);
    }

    ChatResources.Model model(String id) {
        return byName.get(id);
    }

    ServiceTaskRotation.Lifecycle lifecycle() { return tasks.observe(); }

    ServiceTaskRotation.Use acquire() { return tasks.acquire(); }

    @Override public synchronized void start() {
        if (maintenance != null) return;
        var timer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().daemon().name("llm-task-rotation").factory());
        maintenance = timer;
        timer.scheduleWithFixedDelay(() -> {
            boolean inference = tasks.maintain();
            boolean control = management != null && management.maintain();
            if (!inference && !control) timer.shutdown();
        }, 0, 60, TimeUnit.SECONDS);
    }

    @Override public synchronized void stop() {
        var timer = maintenance;
        if (timer == null) return;
        timer.shutdown();
        try {
            if (!timer.awaitTermination(5, TimeUnit.SECONDS)) timer.shutdownNow();
        } catch (InterruptedException interrupted) {
            timer.shutdownNow();
            Thread.currentThread().interrupt();
        }
        maintenance = null;
    }

    @Override public boolean isRunning() { return maintenance != null; }
}
