package com.xa.mass.server.task.call;

import com.xa.mass.server.task.access.TaskCaller;

import com.xa.mass.server.task.call.TaskCallSubmissionService;
import com.xa.mass.server.task.call.TaskRpcStageEvent;

import com.xa.mass.kernel.task.TaskRuntime.TaskItemResult;
import com.xa.mass.server.api.v1.contract.task.TaskItemRequest;
import com.xa.mass.server.api.v1.contract.task.TaskItemResultResponse;
import com.xa.mass.server.api.v1.contract.task.TaskRpcCallRequest;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.async.DeferredResult;

@Service
public final class TaskRpcCallService {
    private final TaskCallSubmissionService submissions;
    private final TaskRpcWaitRegistry registry;
    private final long defaultWaitTimeoutMillis;
    private final long maxWaitTimeoutMillis;

    public TaskRpcCallService(TaskCallSubmissionService submissions,
            TaskRpcWaitRegistry registry, TaskRpcProperties properties) {
        this.submissions = submissions;
        this.registry = registry;
        this.defaultWaitTimeoutMillis = properties.defaultWaitTimeoutMillis();
        this.maxWaitTimeoutMillis = properties.maxWaitTimeoutMillis();
    }

    public DeferredResult<Map<String, TaskItemResultResponse>> call(TaskCaller caller, String inputOwner, String taskId, TaskRpcCallRequest request) {
        return call(caller, inputOwner, taskId, request, java.util.function.Function.identity());
    }

    /** One servlet waiter; application mapping may retain bounded local state, but must not block on remote I/O. */
    public <T> DeferredResult<T> call(TaskCaller caller, String inputOwner, String taskId, TaskRpcCallRequest request,
            java.util.function.Function<Map<String, TaskItemResultResponse>, T> mapping) {
        long timeoutMillis = resolveTimeout(request.waitTimeoutMillis());
        TaskCallSubmissionService.SubmittedCall submitted = submissions.submitCall(caller, inputOwner, taskId, request.items());
        List<String> messageIds = submitted.messageIds();
        Map<String, TaskItemResult> observed = submitted.observed();
        long immediateStarted = submitted.observationStarted();
        DeferredResult<T> deferred =
                new DeferredResult<>(timeoutMillis);
        if (allObserved(messageIds, observed)) {
            TaskRpcStageEvent.items(immediateStarted, "OBSERVED", taskId, observed.keySet(), observed.size(), false);
            deferred.setResult(mapping.apply(TaskItemResultResponse.fromObservedResults(
                    messageIds,
                    observed
            )));
            return deferred;
        }

        if (!registry.tryRegister(
                taskId,
                messageIds,
                observed,
                deferred, mapping
        )) {
            deferred.setResult(mapping.apply(TaskItemResultResponse.fromObservedResults(
                    messageIds,
                    observed
            )));
        }
        return deferred;
    }

    /** A single, caller-bounded registration. Closing never waits for a Redis round trip. */
    @FunctionalInterface
    public interface Observation extends AutoCloseable {
        @Override void close();
    }

    /**
     * Submit one fresh Item for a bounded in-process consumer. Admission installs the
     * handle before execution. Only a confirmed submission may start consuming Results.
     * The receiver must only hand off the response and signal its local reader.
     * NOT_OBSERVED is final for this consumer (shutdown or uncertain take).
     */
    public void submitObservedItem(TaskCaller caller, String inputOwner, String taskId, TaskItemRequest item,
            Consumer<Observation> admit, Consumer<TaskItemResultResponse> receiver) {
        var observation = registry.new LocalObservation(taskId, item.messageId(), receiver);
        try {
            submissions.submitAfterAdmission(caller, inputOwner, taskId, List.of(item),
                    () -> admit.accept(observation));
            observation.activate();
        } catch (RuntimeException failure) {
            observation.close();
            throw failure;
        }
    }

    private long resolveTimeout(Long requested) {
        long timeout = requested == null
                ? defaultWaitTimeoutMillis
                : requested;
        if (timeout <= 0 || timeout > maxWaitTimeoutMillis) {
            throw new ServerException(
                    ServerErrorCode.INVALID_TASK_DATA_REQUEST,
                    "taskRpc.resolveTimeout",
                    "waitTimeoutMillis is outside the configured bound",
                    null
            );
        }
        return timeout;
    }

    private static boolean allObserved(
            List<String> messageIds,
            Map<String, TaskItemResult> observed
    ) {
        return messageIds.stream().allMatch(messageId ->
                observed.get(messageId) != null);
    }

}
