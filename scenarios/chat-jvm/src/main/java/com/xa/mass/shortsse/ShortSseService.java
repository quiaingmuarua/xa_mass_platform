package com.xa.mass.shortsse;

import com.xa.mass.kernel.assignment.WorkerQuery;
import com.xa.mass.server.api.v1.contract.task.TaskItemRequest;
import com.xa.mass.server.api.v1.contract.task.TaskItemResultStatus;
import com.xa.mass.server.task.TaskDataService;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.task.call.TaskCallSubmissionService;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

/** Single-instance Server application service for the explicitly assembled proof. */
final class ShortSseService {
    static final String EVENT = "extension.worker.sse.proxy";
    private final ShortSseSessions sessions;
    private final TaskCallSubmissionService submissions;
    private final TaskDataService taskData;
    private final ObjectMapper mapper;

    ShortSseService(ShortSseSessions sessions, TaskCallSubmissionService submissions,
            TaskDataService taskData, ObjectMapper mapper) {
        this.sessions = sessions;
        this.submissions = submissions;
        this.taskData = taskData;
        this.mapper = mapper;
    }

    ShortSseSessions.Session open(TaskCaller caller, UUID callId, String taskId, String source,
            Consumer<String> admittedMessageId) {
        if (taskId == null || taskId.isBlank() || source == null || !source.matches("[A-Za-z0-9_-]{1,96}"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return submit(caller, TaskCaller.RAW_INPUT, caller.identityKey(), callId, taskId, EVENT,
                new WorkerQuery("worker.any", Map.of()), Map.of("source", source), null, admittedMessageId);
    }

    ShortSseSessions.Session submit(TaskCaller executionOwner, String inputOwner, String httpOwner, UUID callId,
            String taskId, String event, WorkerQuery selector, Map<String, Object> routing, Map<String, Object> privateInput,
            Consumer<String> admittedMessageId) {
        var session = sessions.prepare(callId, httpOwner, taskId);
        var payload = new java.util.LinkedHashMap<>(routing);
        payload.put("streamId", session.token);
        var item = new TaskItemRequest(session.messageId, event, payload,
                null, 5_000L, selector);
        try {
            submissions.submitAfterAdmission(executionOwner, inputOwner, taskId, List.of(item), () -> {
                sessions.register(session, privateInput);
                admittedMessageId.accept(session.messageId);
            });
            // One bounded observer per active call. Only this observer consumes the correlated Result.
            Thread.ofVirtual().name("short-sse-result").start(() -> observe(executionOwner, inputOwner, taskId, session));
            return session;
        } catch (RuntimeException failure) {
            session.failed("submission");
            session.writerExited();
            throw failure;
        }
    }

    private void observe(TaskCaller caller, String inputOwner, String taskId, ShortSseSessions.Session session) {
        List<String> ids = List.of(session.messageId);
        try {
            while (session.active()) {
                var result = taskData.takeTaskItemResults(caller, inputOwner, taskId, ids).get(ids.getFirst());
                if (result.status() == TaskItemResultStatus.SUCCEEDED) {
                    session.receive(readReceipt(result.opaqueResultPayload()));
                    return;
                }
                if (result.status() == TaskItemResultStatus.FAILED) {
                    session.failed("execution");
                    return;
                }
                Thread.sleep(40);
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            session.failed("observation_interrupted");
        } catch (RuntimeException failure) {
            // An unconfirmed destructive read must not be retried.
            session.failed("result_unconfirmed");
        }
    }

    private ShortSseSessions.Receipt readReceipt(String payload) {
        if (payload.length() > 512) return null;
        try {
            var node = mapper.readTree(payload);
            if (!node.isObject() || node.size() != 4 || !node.path("streamId").isString()
                    || !node.path("lastSeq").isIntegralNumber() || !node.path("lastSeq").canConvertToLong()
                    || !node.path("bytes").isIntegralNumber() || !node.path("bytes").canConvertToLong()
                    || !node.path("sha256").isString()) return null;
            return mapper.treeToValue(node, ShortSseSessions.Receipt.class);
        } catch (tools.jackson.core.JacksonException invalid) {
            return null;
        }
    }
}
