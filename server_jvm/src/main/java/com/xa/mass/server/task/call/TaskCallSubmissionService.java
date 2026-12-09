package com.xa.mass.server.task.call;

import com.xa.mass.kernel.assignment.RefillTarget;
import com.xa.mass.kernel.assignment.WorkerQuery;
import com.xa.mass.kernel.task.TaskCallItemSubmission;
import com.xa.mass.kernel.task.TaskCallItemSubmission.TaskCallSubmissionResult;
import com.xa.mass.kernel.task.TaskCallItemSubmission.TaskCallSubmissionStatus;
import com.xa.mass.kernel.task.TaskResourceCatalog;
import com.xa.mass.kernel.task.TaskRuntime;
import com.xa.mass.kernel.task.TaskRuntime.TaskDescriptor;
import com.xa.mass.kernel.task.TaskRuntime.TaskIdleDisposition;
import com.xa.mass.kernel.task.TaskRuntime.TaskItem;
import com.xa.mass.kernel.task.TaskRuntime.TaskItemAppendResult;
import com.xa.mass.kernel.task.TaskRuntime.TaskItemResult;
import com.xa.mass.server.api.v1.contract.task.TaskItemRequest;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.project.ProjectDirectory;
import com.xa.mass.server.task.TaskItemMapper;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.task.directory.TaskAttribution;
import com.xa.mass.workermatching.WorkerMatchingCatalog;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/**
 * Shared bounded admission for HTTP Call and in-process product callers.
 *
 * <p>Each call is validated and normalized on its own. Concurrent calls to one Task
 * then share one Kernel submission and one immediate Result read through the
 * per-Task {@link TaskCallSubmissionBatcher}; a call alone submits directly.</p>
 */
@Service
public final class TaskCallSubmissionService {

    /** Bound of the immutable Task descriptor cache; reaching it resets the cache. */
    static final int DESCRIPTOR_CACHE_CAPACITY = 1024;

    private final TaskCallItemSubmission taskCallSubmission;
    private final TaskResourceCatalog taskCatalog;
    private final TaskItemMapper taskItems;
    private final WorkerMatchingCatalog matching;
    private final TaskRuntime taskRuntime;
    private final ProjectDirectory projects;
    /** Descriptors are immutable; a removed Task still fails at Kernel submission. */
    private final ConcurrentHashMap<String, TaskDescriptor> descriptors = new ConcurrentHashMap<>();
    private final TaskCallSubmissionBatcher batcher = new TaskCallSubmissionBatcher(this::submitBatch);

    public TaskCallSubmissionService(
            TaskCallItemSubmission taskCallSubmission, TaskResourceCatalog taskCatalog,
            TaskItemMapper taskItems, WorkerMatchingCatalog matching, TaskRuntime taskRuntime,
            ProjectDirectory projects) {
        this.taskCallSubmission = taskCallSubmission;
        this.taskCatalog = taskCatalog;
        this.taskItems = taskItems;
        this.matching = matching;
        this.taskRuntime = taskRuntime;
        this.projects = projects;
    }

    /** One submitted call: its message IDs, Results already observed and their read start. */
    record SubmittedCall(List<String> messageIds, Map<String, TaskItemResult> observed, long observationStarted) {}

    public List<String> submit(TaskCaller caller, String inputOwner, String taskId, List<TaskItemRequest> items) {
        return submit(caller, inputOwner, taskId, items, false, () -> {}).messageIds();
    }

    /** Register a bounded in-process consumer after authorization, before any Item can execute. */
    public void submitAfterAdmission(TaskCaller caller, String inputOwner, String taskId,
            List<TaskItemRequest> items, Runnable beforeSubmission) {
        submit(caller, inputOwner, taskId, items, false, beforeSubmission);
    }

    /** Submits a synchronous Item Call and consumes its already stored Results once. */
    SubmittedCall submitCall(TaskCaller caller, String inputOwner, String taskId, List<TaskItemRequest> items) {
        return submit(caller, inputOwner, taskId, items, true, () -> {});
    }

    /** Evicts a cached immutable descriptor when a raw RPC channel is closed or retired. */
    public void evictDescriptor(String taskId) {
        if (taskId != null) {
            descriptors.remove(taskId);
        }
    }

    private SubmittedCall submit(
            TaskCaller caller, String inputOwner, String taskId, List<TaskItemRequest> items, boolean observe,
            Runnable beforeSubmission) {
        if (taskId == null || taskId.isBlank()) {
            throw invalid("taskId must be non-blank");
        }
        // Capture every input, including duplicates, before any Owner call.
        List<WorkerQuery> selectors = captureSelectors(items);
        TaskDescriptor descriptor = requireCallableTask(caller, inputOwner, taskId);
        long createdAtMillis = taskItems.nowMillis();
        var latest = new LinkedHashMap<String, TaskItem>();
        try {
            for (int i = 0; i < items.size(); i++) {
                WorkerQuery selector = matching.normalizeQuery(descriptor.workerGroupId(), selectors.get(i));
                requireChannelSelectorCompatibility(descriptor, selector);
                TaskItemRequest item = items.get(i);
                latest.put(item.messageId(), taskItems.callItem(item, createdAtMillis, selector));
            }
        } catch (ServerException known) {
            throw known;
        } catch (IllegalArgumentException error) {
            throw invalid(error.getMessage());
        } catch (RuntimeException error) {
            throw unavailable("taskRpc.prepareQuery", null, error);
        }
        // No mutation until every original input has passed Matching admission.
        List<String> messageIds = List.copyOf(latest.keySet());
        beforeSubmission.run();
        TaskCallSubmissionBatcher.BatchOutcome outcome;
        try {
            outcome = batcher.submit(taskId, List.copyOf(latest.values()), observe);
        } catch (RuntimeException error) {
            throw unavailable("taskRpc.submitItems", null, error);
        }
        TaskCallSubmissionResult submission = outcome.submission();
        if (submission == null) {
            throw unavailable("taskRpc.submitItems", null, null);
        }
        requireAcceptedSubmission(submission, messageIds);

        var observed = new LinkedHashMap<String, TaskItemResult>();
        messageIds.forEach(messageId -> {
            TaskItemResult result = outcome.observed().get(messageId);
            if (result != null) {
                observed.put(messageId, result);
            }
        });
        return new SubmittedCall(messageIds, observed, outcome.observationStarted());
    }

    /** One Kernel submission and, when requested, one Result read for a whole batch. */
    private TaskCallSubmissionBatcher.BatchOutcome submitBatch(
            String taskId, List<TaskItem> items, List<String> resultMessageIds) {
        List<String> messageIds = items.stream().map(TaskItem::messageId).toList();
        TaskCallSubmissionResult submission = null;
        long submissionStarted = TaskRpcStageEvent.start();
        boolean submitted = false;
        try {
            submission = taskCallSubmission.submit(taskId, items);
            submitted = submission != null && submission.status() == TaskCallSubmissionStatus.SUBMITTED;
        } finally {
            TaskRpcStageEvent.items(submissionStarted, "SUBMISSION", taskId, messageIds,
                    submitted ? messageIds.size() : 0, !submitted);
        }
        long observationStarted = TaskRpcStageEvent.start();
        if (resultMessageIds.isEmpty() || !submitted) {
            return new TaskCallSubmissionBatcher.BatchOutcome(submission, Map.of(), observationStarted);
        }
        Map<String, TaskItemResult> observed;
        try {
            observed = taskRuntime.takeTaskItemResults(taskId, resultMessageIds);
        } catch (RuntimeException ignored) {
            observed = Map.of();
        }
        TaskRpcStageEvent.batch(observationStarted, "IMMEDIATE_PROBE", resultMessageIds.size(), observed.size(), false);
        return new TaskCallSubmissionBatcher.BatchOutcome(submission, observed, observationStarted);
    }

    private TaskDescriptor requireCallableTask(TaskCaller caller, String inputOwner, String taskId) {
        TaskDescriptor descriptor = descriptors.get(taskId);
        if (descriptor == null) {
            descriptor = loadDescriptor(taskId);
        }
        caller.requireInput(descriptor, inputOwner);
        if (descriptor.idleDisposition() != TaskIdleDisposition.PARK_WHEN_IDLE) {
            throw failure(ServerErrorCode.TASK_OPERATION_NOT_SUPPORTED, "taskRpc.validateTask",
                    "Task does not support synchronous Item Call");
        }
        return descriptor;
    }

    private TaskDescriptor loadDescriptor(String taskId) {
        TaskDescriptor descriptor;
        try {
            descriptor = taskCatalog.loadTaskAllocationDescriptors(List.of(taskId)).get(taskId);
        } catch (RuntimeException error) {
            throw unavailable("taskRpc.loadDescriptor", null, error);
        }
        if (descriptor == null) {
            throw failure(ServerErrorCode.TASK_NOT_FOUND, "taskRpc.loadDescriptor", null);
        }
        if (descriptors.size() >= DESCRIPTOR_CACHE_CAPACITY) {
            descriptors.clear();
        }
        descriptors.put(taskId, descriptor);
        return descriptor;
    }

    private void requireChannelSelectorCompatibility(TaskDescriptor descriptor, WorkerQuery selector) {
        var capabilities = matching.capabilities(descriptor.workerGroupId());
        if (capabilities == null) {
            return;
        }
        var fn = capabilities.functions().stream()
                .filter(item -> item.name().equals(selector.executorName()))
                .findFirst()
                .orElse(null);
        if (fn == null) {
            return;
        }
        String selectorPool = fn.poolName();
        String projectId = TaskAttribution.require(descriptor.metadata()).projectId();
        if (selectorPool != null) {
            projects.requirePool(projectId, descriptor.workerGroupId(), selectorPool);
        } else {
            projects.requireTargetedFunction(projectId, descriptor.workerGroupId(), fn.name());
        }
        List<RefillTarget> refill = descriptor.refill();
        if (refill.isEmpty()) {
            if (selectorPool != null) {
                throw invalid("RPC channel with empty refill only accepts non-pool selectors (e.g. workerId)");
            }
            return;
        }
        var channelPools = refill.stream().map(RefillTarget::poolName).distinct().toList();
        if (channelPools.size() != 1) {
            return;
        }
        String channelPool = channelPools.getFirst();
        boolean isTargetPool = matching.targetPoolMeta(channelPool) != null;
        if (selectorPool == null) {
            if (isTargetPool) {
                throw invalid("Restricted TargetPool RPC channel (" + channelPool
                        + ") does not allow direct non-pool selector: " + selector.executorName());
            }
            return;
        }
        if (!channelPool.equals(selectorPool)) {
            throw invalid("Item selector " + selector.executorName() + " consumes Pool " + selectorPool
                    + ", but RPC channel is bound to Pool " + channelPool);
        }
        if (isTargetPool && !isCoveredByTargetPoolRefill(selector.input(), refill)) {
            throw invalid("Item TargetPool selector is not covered by this RPC channel's refill targets");
        }
    }

    private static boolean isCoveredByTargetPoolRefill(Object selectorInput, List<RefillTarget> refill) {
        if (!(selectorInput instanceof Map<?, ?> queryRaw)) {
            return false;
        }
        for (RefillTarget target : refill) {
            Map<String, List<String>> supply = target.target().query();
            if (supply.isEmpty()) {
                return true;
            }
            boolean matched = true;
            for (var entry : supply.entrySet()) {
                Object rawValues = queryRaw.get(entry.getKey());
                if (!(rawValues instanceof List<?> requested) || requested.isEmpty()) {
                    matched = false;
                    break;
                }
                Set<String> allowed = Set.copyOf(entry.getValue());
                for (Object val : requested) {
                    if (!(val instanceof String text) || !allowed.contains(text)) {
                        matched = false;
                        break;
                    }
                }
                if (!matched) {
                    break;
                }
            }
            if (matched) {
                return true;
            }
        }
        return false;
    }

    private static List<WorkerQuery> captureSelectors(List<TaskItemRequest> items) {
        if (items == null || items.isEmpty() || items.size() > 100) {
            throw invalid("items must contain 1..100 entries");
        }
        var selectors = new ArrayList<WorkerQuery>(items.size());
        for (TaskItemRequest item : items) {
            if (item == null) {
                throw invalid("TaskItem must be present");
            }
            if (item.messageId() == null || item.messageId().isBlank()
                    || item.eventCode() == null || item.eventCode().isBlank()
                    || item.payload() == null || item.priority() < 0 || item.priority() > 10
                    || (item.ttlMillis() != null && item.ttlMillis() <= 0)) {
                throw invalid("Invalid TaskItem fields");
            }
            if (item.workerSelector() == null) {
                throw invalid("WorkerGroup Task Call requires workerSelector");
            }
            selectors.add(item.workerSelector());
        }
        return List.copyOf(selectors);
    }

    private static void requireAcceptedSubmission(TaskCallSubmissionResult submission, List<String> messageIds) {
        switch (submission.status()) {
            case SUBMITTED -> {
                // Item-level results remain the canonical append outcomes.
            }
            case NOT_FOUND -> throw failure(ServerErrorCode.TASK_NOT_FOUND, "taskRpc.submitItems", submission.reason());
            case CLOSED, STALE -> throw failure(ServerErrorCode.TASK_STATE_CONFLICT, "taskRpc.submitItems", null);
            case INVALID -> throw failure(ServerErrorCode.INVALID_TASK_DATA_REQUEST, "taskRpc.submitItems", null);
            case RETRYABLE -> throw unavailable("taskRpc.submitItems", null, null);
        }
        for (String messageId : messageIds) {
            TaskItemAppendResult appended = submission.itemResults().get(messageId);
            if (appended == null) {
                throw unavailable("taskRpc.submitItems", "Kernel omitted a TaskItem submission result", null);
            }
            switch (appended.status()) {
                case APPENDED -> {
                    // Continue validating the bounded submission.
                }
                case NOT_FOUND -> throw failure(ServerErrorCode.TASK_NOT_FOUND, "taskRpc.appendItems", null);
                case INVALID -> throw failure(ServerErrorCode.INVALID_TASK_DATA_REQUEST, "taskRpc.appendItems", null);
                case RETRYABLE -> throw unavailable("taskRpc.appendItems", null, null);
            }
        }
    }

    private static ServerException invalid(String message) {
        return failure(ServerErrorCode.INVALID_TASK_DATA_REQUEST, "taskRpc.mapItems", message);
    }

    private static ServerException failure(ServerErrorCode code, String operation, @Nullable String message) {
        return new ServerException(code, operation, message, null);
    }

    private static ServerException unavailable(String operation, @Nullable String message, @Nullable Throwable cause) {
        return new ServerException(ServerErrorCode.TASK_DATA_UNAVAILABLE, operation, message, cause);
    }
}
