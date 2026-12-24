package com.xa.mass.server.runtimeview;

import com.xa.mass.kernel.score.TaskScoreBandCore;
import com.xa.mass.kernel.score.TaskScoreBandCore.TaskScoreState;
import com.xa.mass.kernel.task.TaskResourceCatalog;
import com.xa.mass.kernel.task.TaskRuntime.TaskDescriptor;
import com.xa.mass.kernel.worker.WorkerResourceCatalog;
import com.xa.mass.kernel.worker.WorkerResourceCatalog.WorkerDescriptor;
import com.xa.mass.kernel.worker.WorkerResourceCatalog.WorkerGroupDescriptor;
import com.xa.mass.server.api.v1.contract.runtimeview.TaskPreviewEntry;
import com.xa.mass.server.api.v1.contract.runtimeview.TaskPreviewResponse;
import com.xa.mass.server.api.v1.contract.runtimeview.TaskView;
import com.xa.mass.server.api.v1.contract.runtimeview.WorkerGroupBatchGetResponse;
import com.xa.mass.server.api.v1.contract.runtimeview.WorkerGroupPreviewResponse;
import com.xa.mass.server.api.v1.contract.runtimeview.WorkerGroupView;
import com.xa.mass.server.api.v1.contract.runtimeview.WorkerPreviewResponse;
import com.xa.mass.server.api.v1.contract.runtimeview.WorkerSchedulingObserveResponse;
import com.xa.mass.server.api.v1.contract.runtimeview.WorkerView;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.project.ProjectTaskQueryService;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.task.directory.TaskUserId;
import com.xa.mass.server.worker.endpoint.WorkerEndpointDirectory;
import com.xa.mass.server.worker.identity.WorkerIdentityService;
import com.xa.mass.server.worker.scheduling.WorkerSchedulingService;
import com.xa.mass.workermatching.WorkerProperties;
import com.xa.mass.workermatching.WorkerProperties.WorkerFacts;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

@Service
public final class RuntimeViewService {

    private static final System.Logger LOGGER = System.getLogger(RuntimeViewService.class.getName());
    private static final String BATCH_GET_OPERATION = "runtimeView.batchGetWorkerGroups";
    private static final String TASK_PREVIEW_OPERATION = "runtimeView.previewTasks";
    private static final String PREVIEW_OPERATION = "runtimeView.previewWorkers";
    private static final String GROUP_PREVIEW_OPERATION = "runtimeView.previewWorkerGroups";
    private static final String SCHEDULING_OBSERVE_OPERATION = "runtimeView.observeWorkerScheduling";

    private final WorkerResourceCatalog workerCatalog;
    private final TaskResourceCatalog taskCatalog;
    private final TaskScoreBandCore taskScores;
    private final WorkerSchedulingService workerScheduling;
    private final WorkerProperties workerProperties;
    private final WorkerIdentityService identities;
    private Map<String, Set<String>> observableProperties = Map.of();

    /** Only expressly published capability fields are visible outside the platform. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void observableProperties(@org.springframework.beans.factory.annotation.Qualifier("observableWorkerProperties")
                              Map<String, Set<String>> properties) {
        observableProperties = Map.copyOf(properties);
    }

    public RuntimeViewService(
            WorkerResourceCatalog workerCatalog, TaskResourceCatalog taskCatalog,
            TaskScoreBandCore taskScores, WorkerSchedulingService workerScheduling,
            WorkerProperties workerProperties, WorkerIdentityService identities) {
        this.identities = identities;
        this.workerCatalog = workerCatalog;
        this.taskCatalog = taskCatalog;
        this.taskScores = taskScores;
        this.workerScheduling = workerScheduling;
        this.workerProperties = workerProperties;
    }

    public TaskPreviewResponse previewTasks(TaskCaller caller, int sampleLimit, String requestId) {
        caller.requirePermission("runtime.view");
        return withRuntimeView(TASK_PREVIEW_OPERATION, "tasks", requestId, true, () -> {
            List<TaskScoreState> scoreStates = taskScores.previewScoreStates(sampleLimit);
            List<String> taskIds = scoreStates.stream().map(TaskScoreState::taskId).toList();
            validatePreviewTaskIds(taskIds);
            Map<String, TaskDescriptor> tasks = taskIds.isEmpty()
                    ? Map.of()
                    : taskCatalog.loadTaskAllocationDescriptors(taskIds);
            var workerGroupIds = new LinkedHashSet<String>();
            for (String taskId : taskIds) {
                TaskDescriptor task = tasks.get(taskId);
                validateTaskIdentity(taskId, task);
                if (task != null) {
                    workerGroupIds.add(task.workerGroupId());
                }
            }
            Map<String, WorkerGroupDescriptor> groups = workerGroupIds.isEmpty()
                    ? Map.of()
                    : workerCatalog.getWorkerGroupDescriptors(List.copyOf(workerGroupIds));
            workerGroupIds.forEach(id -> validateWorkerGroupIdentity(id, groups.get(id)));

            var entries = new ArrayList<TaskPreviewEntry>(scoreStates.size());
            for (TaskScoreState scoreState : scoreStates) {
                TaskDescriptor task = tasks.get(scoreState.taskId());
                WorkerGroupDescriptor group = task == null ? null : groups.get(task.workerGroupId());
                entries.add(new TaskPreviewEntry(
                        scoreState.taskId(),
                        taskScoreView(scoreState),
                        task == null ? null : toView(task),
                        group == null ? null : toView(group, true)
                ));
            }
            return new TaskPreviewResponse(sampleLimit, Instant.now(), List.copyOf(entries));
        });
    }

    public WorkerGroupBatchGetResponse batchGetWorkerGroups(TaskCaller caller, List<String> workerGroupIds, String requestId) {
        requireUniqueIds(workerGroupIds, BATCH_GET_OPERATION);
        return withRuntimeView(BATCH_GET_OPERATION, String.join(",", workerGroupIds), requestId, true, () -> {
            Map<String, WorkerGroupDescriptor> loaded = workerCatalog.getWorkerGroupDescriptors(workerGroupIds);
            var groups = new ArrayList<WorkerGroupView>();
            var missing = new ArrayList<String>();
            for (String workerGroupId : workerGroupIds) {
                WorkerGroupDescriptor descriptor = loaded.get(workerGroupId);
                if (descriptor == null) {
                    missing.add(workerGroupId);
                } else {
                    groups.add(toView(descriptor, caller.hasPermission("platform.use")));
                }
            }
            return new WorkerGroupBatchGetResponse(List.copyOf(groups), List.copyOf(missing));
        });
    }

    public WorkerPreviewResponse previewWorkers(TaskCaller caller, String workerGroupId, int sampleLimit, String requestId) {
        // Platform callers already use the base preview for fleet readiness.
        // Registration attribution is narrower than access to Worker facts.
        boolean platform = caller.hasPermission("platform.use");
        boolean showOwners = platform && caller.hasPermission("runtime.view");
        return withRuntimeView(PREVIEW_OPERATION, workerGroupId, requestId, true, () -> {
            WorkerGroupDescriptor group = workerCatalog.getWorkerGroupDescriptors(List.of(workerGroupId)).get(workerGroupId);
            if (group == null) {
                throw new ServerException(ServerErrorCode.WORKER_GROUP_NOT_FOUND, PREVIEW_OPERATION, null, null);
            }
            Map<String, WorkerDescriptor> sampled = workerCatalog.sampleWorkerDescriptors(workerGroupId, sampleLimit);
            var sampledIds = List.copyOf(sampled.keySet());
            var remote = new ArrayList<String>();
            sampled.forEach((id, descriptor) -> {
                if (descriptor == null) return;
                if (!workerGroupId.equals(descriptor.workerGroupId()) || !id.equals(descriptor.workerId()))
                    throw new IllegalStateException("Worker sample identity mismatch");
                if (showOwners && !WorkerEndpointDirectory.BUILT_IN.equals(descriptor.endpointManagerId()))
                    remote.add(id);
            });
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
            var batches = readOwners(workerGroupId, remote, deadline);
            Map<String, WorkerFacts> facts = new LinkedHashMap<>();
            for (int offset = 0; offset < sampledIds.size(); offset += WorkerProperties.MAX_BATCH_SIZE) {
                facts.putAll(workerProperties.loadWorkerFacts(
                        workerGroupId,
                        sampledIds.subList(offset, Math.min(offset + WorkerProperties.MAX_BATCH_SIZE, sampledIds.size()))
                ));
            }
            var owners = collectOwners(batches, deadline);
            var workers = new ArrayList<WorkerView>();
            int unreadableCount = 0;
            for (var entry : sampled.entrySet()) {
                WorkerDescriptor descriptor = entry.getValue();
                if (descriptor == null) {
                    unreadableCount++;
                    continue;
                }
                WorkerFacts workerFacts = facts.get(entry.getKey());
                if (workerFacts != null) validateWorkerFacts(descriptor, workerFacts);
                var owner = !showOwners ? null : WorkerEndpointDirectory.BUILT_IN.equals(descriptor.endpointManagerId())
                        ? Owner.BUILT_IN : owners.getOrDefault(descriptor.workerId(), Owner.UNKNOWN);
                workers.add(toView(descriptor, workerFacts, platform, owner));
            }
            return new WorkerPreviewResponse(workerGroupId, sampleLimit, sampled.size(), workers.size(),
                    unreadableCount, Instant.now(), List.copyOf(workers));
        });
    }

    public WorkerGroupPreviewResponse previewWorkerGroups(TaskCaller caller, int sampleLimit, String requestId) {
        return withRuntimeView(GROUP_PREVIEW_OPERATION, "worker-groups", requestId, false, () -> {
            Map<String, WorkerGroupDescriptor> sampled = workerCatalog.sampleWorkerGroupDescriptors(sampleLimit);
            var groups = new ArrayList<WorkerGroupView>();
            int unreadableCount = 0;
            for (WorkerGroupDescriptor descriptor : sampled.values()) {
                if (descriptor == null) {
                    unreadableCount++;
                } else {
                    groups.add(toView(descriptor, caller.hasPermission("platform.use")));
                }
            }
            return new WorkerGroupPreviewResponse(sampleLimit, sampled.size(), groups.size(), unreadableCount,
                    Instant.now(), List.copyOf(groups));
        });
    }

    public WorkerSchedulingObserveResponse observeWorkerScheduling(
            String workerGroupId, List<String> workerIds, String requestId) {
        requireUniqueIds(workerIds, SCHEDULING_OBSERVE_OPERATION);
        return withRuntimeView(SCHEDULING_OBSERVE_OPERATION, workerGroupId, requestId, false, () -> {
            var observation = workerScheduling.observe(workerGroupId, workerIds);
            var states = new LinkedHashMap<String, String>();
            workerIds.forEach(workerId -> states.put(
                    workerId,
                    switch (observation.statesByWorkerId().get(workerId)) {
                        case HOT_SCORE_OVERDUE -> "hot-score-overdue";
                        case HELD_HOT -> "held-hot";
                        case PAUSED -> "paused";
                        case RECOVERY -> "recovery";
                        case COLD -> "cold";
                        case MISSING -> "missing";
                    }
            ));
            return new WorkerSchedulingObserveResponse(
                    workerGroupId, Instant.ofEpochMilli(observation.readAtMillis()), states);
        });
    }

    private static <T> T withRuntimeView(
            String operation, String targetId, String requestId,
            boolean rethrowServerException, Supplier<T> action) {
        try {
            return action.get();
        } catch (ServerException error) {
            if (rethrowServerException) {
                throw error;
            }
            throw unavailable(operation, targetId, requestId, error);
        } catch (RuntimeException error) {
            throw unavailable(operation, targetId, requestId, error);
        }
    }

    private static void requireUniqueIds(List<String> ids, String operation) {
        if (new LinkedHashSet<>(ids).size() != ids.size()) {
            throw new ServerException(ServerErrorCode.MALFORMED_REQUEST, operation, null, null);
        }
    }

    private static String taskScoreView(TaskScoreState state) {
        return state.isInitial() ? "running-initial" : state.band().wireValue();
    }

    private static WorkerGroupView toView(WorkerGroupDescriptor descriptor, boolean platform) {
        return new WorkerGroupView(
                descriptor.workerGroupId(),
                platform ? immutableMap(descriptor.attributes()) : Map.of(),
                sorted(descriptor.eventCodes())
        );
    }

    private static TaskView toView(TaskDescriptor descriptor) {
        return ProjectTaskQueryService.toView(descriptor);
    }

    private record Owner(@Nullable String userId, String status) {
        static final Owner BUILT_IN = new Owner(null, "built-in");
        static final Owner UNASSOCIATED = new Owner(null, "unassociated");
        static final Owner UNKNOWN = new Owner(null, "unknown");

        static Owner registered(String id) {
            try {
                return TaskUserId.normalize(id).equals(id) ? new Owner(id, "registered") : UNKNOWN;
            } catch (IllegalArgumentException malformed) {
                return UNKNOWN;
            }
        }
    }

    private record OwnerBatch(List<String> ids, CompletableFuture<Map<String, String>> result) {}

    private List<OwnerBatch> readOwners(String group, List<String> remote, long deadline) {
        var batches = new ArrayList<OwnerBatch>();
        for (int i = 0; i < remote.size(); i += WorkerProperties.MAX_BATCH_SIZE) {
            var ids = List.copyOf(remote.subList(i, Math.min(i + WorkerProperties.MAX_BATCH_SIZE, remote.size())));
            batches.add(new OwnerBatch(ids, new CompletableFuture<>()));
        }
        // The registry can synchronously establish a cold connection before returning an async HMGET.
        // Dispatch all batches from one short-lived thread, overlapping the required Facts reads.
        if (!batches.isEmpty()) Thread.startVirtualThread(() -> {
            for (var batch : batches) {
                if (deadline - System.nanoTime() <= 0) break;
                try {
                    identities.providerOwners(group, batch.ids()).whenComplete((values, failure) ->
                            batch.result().complete(failure == null && deadline - System.nanoTime() > 0 ? values : null));
                } catch (RuntimeException unavailable) {
                    batch.result().complete(null);
                }
            }
        });
        return batches;
    }

    private static Map<String, Owner> collectOwners(List<OwnerBatch> batches, long deadline) {
        if (batches.isEmpty()) return Map.of();
        var owners = new LinkedHashMap<String, Owner>();
        try {
            CompletableFuture.allOf(batches.stream().map(OwnerBatch::result).toArray(CompletableFuture[]::new))
                    .get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (TimeoutException | ExecutionException unavailable) {
            // Keep completed batches. A failed read cannot establish that an owner is absent.
        }
        for (var batch : batches) {
            var values = batch.result().getNow(null);
            if (values == null) continue;
            for (var id : batch.ids()) {
                owners.put(id, values.containsKey(id) ? Owner.registered(values.get(id)) : Owner.UNASSOCIATED);
            }
        }
        return owners;
    }

    private WorkerView toView(WorkerDescriptor descriptor, @Nullable WorkerFacts facts, boolean platformAccess,
                              @Nullable Owner owner) {
        Map<String, Object> worker = Map.of(), platform = Map.of();
        if (facts != null && !platformAccess) {
            Map<String, Object> safe = new LinkedHashMap<>();
            for (String key : observableProperties.getOrDefault(descriptor.workerGroupId(), Set.of())) {
                Object value = facts.workerProperties().get(key);
                if (value instanceof String) safe.put(key, value);
            }
            worker = Map.copyOf(safe);
        } else if (facts != null) {
            worker = immutableMap(facts.workerProperties());
            platform = immutableMap(facts.platformProperties());
        }
        return new WorkerView(descriptor.workerId(), descriptor.workerGroupId(), descriptor.endpointManagerId(),
                worker, platform, owner == null ? null : owner.userId(), owner == null ? null : owner.status());
    }

    private static void validateWorkerFacts(WorkerDescriptor descriptor, WorkerFacts facts) {
        if (!descriptor.workerId().equals(facts.workerId())
                || !descriptor.workerGroupId().equals(facts.workerGroupId())) {
            throw new IllegalStateException("Worker matching facts identity mismatch");
        }
    }

    private static List<String> sorted(Set<String> values) {
        return values.stream().sorted().toList();
    }

    private static Map<String, Object> immutableMap(Map<String, Object> values) {
        return Collections.unmodifiableMap(new LinkedHashMap<>(values));
    }

    private static void validatePreviewTaskIds(List<String> taskIds) {
        if (taskIds.stream().anyMatch(taskId -> taskId == null || taskId.isBlank())
                || new LinkedHashSet<>(taskIds).size() != taskIds.size()) {
            throw new IllegalStateException("Task Score preview identities are invalid");
        }
    }

    private static void validateTaskIdentity(String taskId, TaskDescriptor task) {
        if (task != null && !taskId.equals(task.taskId())) {
            throw new IllegalStateException("Task preview identity mismatch");
        }
    }

    private static void validateWorkerGroupIdentity(String workerGroupId, WorkerGroupDescriptor group) {
        if (group != null && !workerGroupId.equals(group.workerGroupId())) {
            throw new IllegalStateException("Task preview WorkerGroup identity mismatch");
        }
    }

    static ServerException unavailable(String operation, String targetId, String requestId, Throwable cause) {
        LOGGER.log(System.Logger.Level.ERROR,
                "code=" + ServerErrorCode.RUNTIME_VIEW_UNAVAILABLE.code()
                        + " operation=" + operation
                        + " targetId=" + safeLogValue(targetId)
                        + " requestId=" + safeLogValue(requestId));
        return new ServerException(ServerErrorCode.RUNTIME_VIEW_UNAVAILABLE, operation, null, cause);
    }

    private static String safeLogValue(String value) {
        if (value == null) {
            return "-";
        }
        StringBuilder safe = new StringBuilder();
        value.codePoints().limit(256).forEach(codePoint -> safe.append(
                Character.isLetterOrDigit(codePoint) || "._:,-".indexOf(codePoint) >= 0
                        ? Character.toString(codePoint)
                        : "_"));
        return safe.toString();
    }
}
