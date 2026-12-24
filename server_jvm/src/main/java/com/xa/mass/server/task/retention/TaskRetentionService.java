package com.xa.mass.server.task.retention;

import com.xa.mass.kernel.score.TaskScoreBandCore;
import com.xa.mass.kernel.score.TaskItemScoreBandCore;
import com.xa.mass.kernel.score.TaskScoreBandCore.TaskScoreState;
import com.xa.mass.kernel.task.TaskResourceCatalog;
import com.xa.mass.kernel.task.TaskRuntime;
import com.xa.mass.kernel.task.TaskRuntime.*;
import com.xa.mass.server.api.v1.contract.ActionOutcome;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.operation.OperationGuard;
import com.xa.mass.server.task.directory.TaskCreationRegistry;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.task.directory.TaskAttribution;
import com.xa.mass.server.task.directory.TaskDirectory;
import com.xa.mass.server.task.directory.TaskRpcChannelRegistry;
import com.xa.mass.server.task.history.TaskHistoryPublisher;
import com.xa.mass.server.task.history.TaskHistoryStore;
import com.xa.mass.kernel.redis.RedisKeyspace;
import java.util.List;
import java.util.concurrent.*;
import java.util.function.LongSupplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Service;
import org.jspecify.annotations.Nullable;

/** Runtime and immutable history retention policy; never participates in execution scheduling. */
@Service
public final class TaskRetentionService implements SmartLifecycle {
    public static final String PERMISSION = "tasks.retention.manage";
    private static final System.Logger LOG = System.getLogger(TaskRetentionService.class.getName());
    private final TaskRuntime runtime;
    private final TaskResourceCatalog catalog;
    private final TaskScoreBandCore scores;
    private final TaskDirectory directory;
    private final TaskCreationRegistry creations;
    private final TaskRpcChannelRegistry rpcChannels;
    private final com.xa.mass.server.task.credit.TaskCreditStartStore creditStarts;
    private final TaskHistoryPublisher history;
    private final TaskHistoryStore historyStore;
    private final String scope;
    private final OperationGuard operations;
    private final TaskRetentionProperties properties;
    private final LongSupplier clock;
    private final RpcTaskItemRetention rpcItems;
    private volatile ScheduledExecutorService executor;

    @Autowired
    public TaskRetentionService(TaskRuntime runtime, TaskResourceCatalog catalog, TaskScoreBandCore scores, TaskItemScoreBandCore itemScores,
            TaskDirectory directory, TaskCreationRegistry creations, TaskRpcChannelRegistry rpcChannels, TaskHistoryPublisher history, TaskHistoryStore historyStore, RedisKeyspace keyspace,
            OperationGuard operations, TaskRetentionProperties properties, com.xa.mass.server.task.credit.TaskCreditStartStore creditStarts) {
        this(runtime, catalog, scores, itemScores, directory, creations, rpcChannels, history, historyStore, keyspace, operations, properties, creditStarts, System::currentTimeMillis);
    }
    public TaskRetentionService(TaskRuntime runtime, TaskResourceCatalog catalog, TaskScoreBandCore scores, TaskItemScoreBandCore itemScores,
            TaskDirectory directory, TaskCreationRegistry creations, TaskRpcChannelRegistry rpcChannels, TaskHistoryPublisher history, TaskHistoryStore historyStore, RedisKeyspace keyspace,
            OperationGuard operations, TaskRetentionProperties properties, com.xa.mass.server.task.credit.TaskCreditStartStore creditStarts, LongSupplier clock) {
        this.runtime = runtime; this.catalog = catalog; this.scores = scores; this.directory = directory;
        this.creations = creations; this.rpcChannels = rpcChannels; this.history = history; this.historyStore = historyStore; this.scope = keyspace.base();
        this.operations = operations; this.properties = properties; this.creditStarts = creditStarts; this.clock = clock;
        this.rpcItems = new RpcTaskItemRetention(runtime, catalog, scores, itemScores, operations, properties);
    }

    public record Info(String phase, @Nullable Long terminatedAtMillis, @Nullable Long frozenAtMillis, @Nullable Long expiresAtMillis,
            @Nullable String historyId, @Nullable Long historyExpiresAtMillis) { }
    public record Result(ActionOutcome outcome, @Nullable Info retention) { }

    public @Nullable Info info(TaskDescriptor task, TaskScoreState score, TaskDataState data) {
        if (task.idleDisposition() != TaskIdleDisposition.CLOSE_WHEN_IDLE) return null;
        if (data == null || score == null) throw unavailable("observe", new IllegalStateException("Task resources are incomplete"));
        return info(scope, task, score, data, properties);
    }

    public static Info info(String scope, TaskDescriptor task, TaskScoreState score, TaskDataState data, TaskRetentionProperties properties) {
        Long ended = score == null ? null : score.terminatedAtMillis();
        return new Info(data.phase().name(), ended, data.frozenAtMillis(),
                ended == null ? null : Math.addExact(ended, properties.retention().toMillis()),
                data.frozenAtMillis() == null || data.phase() == TaskDataPhase.OPEN ? null : TaskHistoryStore.historyId(scope, task.taskId(), data.frozenAtMillis()),
                ended == null ? null : Math.addExact(ended, properties.historyRetention().toMillis()));
    }

    public Result run(TaskCaller caller, String taskId) {
        caller.requirePermission(PERMISSION);
        if (!properties.enabled()) throw new ServerException(ServerErrorCode.TASK_OPERATION_NOT_SUPPORTED, "taskRetention.run", "Retention is disabled on this instance", null);
        return operations.taskMutation(taskId, () -> {
            try {
            var task = catalog.loadTaskAllocationDescriptors(List.of(taskId)).get(taskId);
            if (task == null) throw new ServerException(ServerErrorCode.TASK_NOT_FOUND, "taskRetention.run", null, null);
            caller.requireTask(task);
            if (task.idleDisposition() == TaskIdleDisposition.CLOSE_WHEN_IDLE) {
                return maintain(taskId, clock.getAsLong(), false);
            }
            if (task.idleDisposition() == TaskIdleDisposition.PARK_WHEN_IDLE) {
                var score = scores.getScoreStates(List.of(taskId)).get(taskId);
                if (score == null || score.terminatedAtMillis() == null) {
                    throw new ServerException(ServerErrorCode.TASK_STATE_CONFLICT, "taskRetention.run",
                            "Active RPC Task must be closed before retention purge", null);
                }
                return maintain(taskId, clock.getAsLong(), true);
            }
            throw new ServerException(ServerErrorCode.TASK_OPERATION_NOT_SUPPORTED, "taskRetention.run", "Only finite or closed RPC Tasks support retention", null);
            } catch (ServerException known) { throw known;
            } catch (RuntimeException unavailable) { throw unavailable("run", unavailable); }
        });
    }

    public Result maintain(String taskId, long now) {
        return maintain(taskId, now, false);
    }

    private Result maintain(String taskId, long now, boolean immediateRpcPurge) {
        return operations.taskMutation(taskId, () -> {
            try {
                var task = catalog.loadTaskAllocationDescriptors(List.of(taskId)).get(taskId);
                var score = scores.getScoreStates(List.of(taskId)).get(taskId);
                if (task == null && score == null) return new Result(ActionOutcome.unchanged(), new Info("PURGED", null, null, null, null, null));
                if (task == null || score == null) throw new IllegalStateException("Task resources are incomplete");
                if (task.idleDisposition() == TaskIdleDisposition.PARK_WHEN_IDLE) {
                    return maintainClosedRpcTask(task, score, now, immediateRpcPurge);
                }
                if (task.idleDisposition() != TaskIdleDisposition.CLOSE_WHEN_IDLE) return new Result(ActionOutcome.unchanged(), null);
                var data = runtime.loadTaskDataStates(List.of(taskId)).get(taskId);
                var info = info(task, score, data);
                Long ended = score.terminatedAtMillis();
                if (ended == null) return new Result(ActionOutcome.unchanged(), info);
                if (data.phase() == TaskDataPhase.PURGING || now >= info.expiresAtMillis()) {
                    if (now < Math.addExact(ended, properties.historyRetention().toMillis())) {
                        if (data.phase() == TaskDataPhase.OPEN) {
                            runtime.freezeTaskData(taskId, score.score());
                            data = runtime.loadTaskDataStates(List.of(taskId)).get(taskId);
                        }
                        if (data.phase() == TaskDataPhase.FROZEN) history.publish(task, score, data, now);
                        else history.requirePublished(task, data, now);
                    }
                    runtime.beginTaskPurge(taskId, score.score());
                    runtime.purgeTaskData(taskId, score.score());
                    var attribution = TaskAttribution.read(task.metadata());
                    if (attribution != null) directory.remove(attribution.projectId(), taskId);
                    creditStarts.remove(taskId);
                    String association = task.metadata().get(TaskCreationRegistry.METADATA_KEY);
                    if (association != null) creations.remove(association, taskId);
                    runtime.finishTaskPurge(taskId, score.score());
                    return new Result(ActionOutcome.applied(), new Info("PURGED", ended, data.frozenAtMillis(), info.expiresAtMillis(),
                            data.frozenAtMillis() == null ? null : TaskHistoryStore.historyId(scope, taskId, data.frozenAtMillis()), info.historyExpiresAtMillis()));
                }
                if (data.phase() == TaskDataPhase.RELEASED || now < Math.addExact(ended, properties.grace().toMillis()))
                    return new Result(ActionOutcome.unchanged(), info);
                runtime.freezeTaskData(taskId, score.score());
                data = runtime.loadTaskDataStates(List.of(taskId)).get(taskId);
                history.publish(task, score, data, now);
                runtime.releaseTaskPayloads(taskId, score.score());
                return new Result(ActionOutcome.applied(), info(task, score, runtime.loadTaskDataStates(List.of(taskId)).get(taskId)));
            } catch (ServerException known) { throw known;
            } catch (Exception failure) { throw unavailable("maintain", failure); }
        });
    }

    /** Closed PARK_WHEN_IDLE Tasks undergo purge-only Redis cleanup without writing PostgreSQL history. */
    private Result maintainClosedRpcTask(TaskDescriptor task, TaskScoreState score, long now, boolean immediate) {
        Long ended = score.terminatedAtMillis();
        if (ended == null) return new Result(ActionOutcome.unchanged(), null);
        var data = runtime.loadTaskDataStates(List.of(task.taskId())).get(task.taskId());
        if (data == null) throw new IllegalStateException("Task data state is missing");
        long purgeAt = Math.addExact(ended, properties.grace().toMillis());
        if (!immediate && data.phase() != TaskDataPhase.PURGING && now < purgeAt) {
            return new Result(ActionOutcome.unchanged(), new Info(data.phase().name(), ended, null, purgeAt, null, null));
        }
        String taskId = task.taskId();
        runtime.beginTaskPurge(taskId, score.score());
        runtime.purgeTaskData(taskId, score.score());
        var attribution = TaskAttribution.read(task.metadata());
        if (attribution != null) directory.remove(attribution.projectId(), taskId);
        String channelKey = task.metadata().get(TaskRpcChannelRegistry.METADATA_KEY);
        if (channelKey != null) rpcChannels.remove(channelKey, taskId);
        runtime.finishTaskPurge(taskId, score.score());
        return new Result(ActionOutcome.applied(), new Info("PURGED", ended, null, purgeAt, null, null));
    }

    public void runOnce() {
        long now = clock.getAsLong();
        sweep(now, Math.max(0, now - properties.retention().toMillis()), false);
        sweep(now, Math.max(0, now - properties.grace().toMillis()), true);
        try {
            while (!Thread.currentThread().isInterrupted() && historyStore.deleteExpiredBatch(now) != 0) { }
        } catch (Exception failure) { LOG.log(System.Logger.Level.WARNING, "Task history expiry deferred: {0}", failure.getClass().getSimpleName()); }
        rpcItems.runPass(now);
    }
    private void sweep(long now, long cutoff, boolean archivePass) {
        String cursor = "0";
        do {
            var page = scores.scanTerminalTasks(cutoff, cursor, 100);
            for (var task : page.tasks()) {
                if (archivePass && task.terminatedAtMillis() <= now - properties.retention().toMillis()) continue;
                try { maintain(task.taskId(), clock.getAsLong()); }
                catch (RuntimeException failed) { LOG.log(System.Logger.Level.WARNING, "Task retention deferred for {0}: {1}", task.taskId(), failed.getClass().getSimpleName()); }
            }
            cursor = page.nextCursor();
        } while (!cursor.equals("0") && !Thread.currentThread().isInterrupted());
    }
    @Override public synchronized void start() {
        if (!properties.enabled() || executor != null) return;
        executor = Executors.newSingleThreadScheduledExecutor(runnable -> { var thread = new Thread(runnable, "task-retention"); thread.setDaemon(true); return thread; });
        executor.scheduleWithFixedDelay(() -> {
            try { runOnce(); }
            catch (RuntimeException failed) { LOG.log(System.Logger.Level.WARNING, "Task retention pass deferred: {0}", failed.getClass().getSimpleName()); }
        }, 0, properties.interval().toMillis(), TimeUnit.MILLISECONDS);
    }
    @Override public void stop() {
        ScheduledExecutorService running;
        synchronized (this) { running = executor; executor = null; }
        if (running == null) return;
        running.shutdown();
        try { if (!running.awaitTermination(5, TimeUnit.SECONDS)) running.shutdownNow(); }
        catch (InterruptedException interrupted) { running.shutdownNow(); Thread.currentThread().interrupt(); }
    }
    @Override public boolean isRunning() { return executor != null; }
    @Override public int getPhase() { return Integer.MAX_VALUE - 1; }
    private static ServerException unavailable(String method, Throwable failure) {
        return new ServerException(ServerErrorCode.TASK_DATA_UNAVAILABLE, "taskRetention." + method, null, failure);
    }
}
