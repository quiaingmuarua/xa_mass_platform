package com.xa.mass.shortsse;

import com.xa.mass.kernel.assignment.WorkerQuery;
import com.xa.mass.server.api.v1.contract.task.TaskItemRequest;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.task.call.TaskRpcCallService;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

/** Binds one private stream to one authorized submission and its ordinary final Result. */
final class ShortSseService {
    static final String EVENT = "extension.worker.sse.proxy";
    private final ShortSseSessions sessions;
    private final TaskRpcCallService calls;
    private final ObjectMapper mapper;

    ShortSseService(ShortSseSessions sessions, TaskRpcCallService calls, ObjectMapper mapper) {
        this.sessions = sessions;
        this.calls = calls;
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
            String taskId, String event, WorkerQuery selector, Map<String, Object> routing,
            java.util.function.Supplier<ExecutionStreamIngress.Input> privateInput,
            Consumer<String> admittedMessageId) {
        var session = sessions.prepare(callId, httpOwner, taskId);
        var payload = new java.util.LinkedHashMap<>(routing);
        payload.put("streamId", session.token);
        var item = new TaskItemRequest(session.messageId, event, payload,
                null, 5_000L, selector);
        try {
            calls.submitObservedItem(executionOwner, inputOwner, taskId, item, observation -> {
                sessions.register(session, privateInput, observation);
                admittedMessageId.accept(session.messageId);
            }, result -> {
                // Only hand off a bounded value. The HTTP writer decodes it outside the session lock.
                switch (result.status()) {
                    case SUCCEEDED -> {
                        String receipt = result.opaqueResultPayload();
                        if (receipt.length() > 512) session.onResult(() -> session.failed("receipt"));
                        else session.onResult(() -> session.receive(readReceipt(receipt)));
                    }
                    case FAILED -> session.onResult(() -> session.failed("execution"));
                    case NOT_OBSERVED -> session.onResult(() -> session.failed("result_unconfirmed"));
                }
            });
            return session;
        } catch (RuntimeException failure) {
            session.failed("submission");
            session.writerExited();
            throw failure;
        }
    }

    private ShortSseSessions.Receipt readReceipt(String payload) {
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
