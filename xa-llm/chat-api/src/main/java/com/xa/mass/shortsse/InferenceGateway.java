package com.xa.mass.shortsse;

import com.xa.mass.server.task.call.TaskRpcStreamService;
import com.xa.mass.server.api.v1.contract.task.TaskItemRequest;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.worker.javase.ApiProviderConfig;
import com.xa.mass.worker.javase.Consumption;
import com.xa.mass.worker.javase.MessagesModelToken;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

/** One admission budget, affinity table, delivery guard and settlement lifecycle for both wire protocols. */
final class InferenceGateway {
    private final MessageInputs inputs;
    private final ProviderAffinity preferences;
    private final ChatChannel channel;
    private final TaskRpcStreamService executions;
    final ObjectMapper mapper;

    private final CallObserver observer;

    InferenceGateway(ChatChannel channel, TaskRpcStreamService executions, ObjectMapper mapper, CallObserver observer) {
        this.observer = observer;
        this.channel = channel;
        this.preferences = new ProviderAffinity(channel.providerAffinity, System::nanoTime);
        this.inputs = new MessageInputs(channel.resources.maxRequestBytes(), channel.resources.maxInflightInputBytes());
        this.executions = executions;
        this.mapper = mapper;
    }

    String resolveBody(MessagesModelToken token, String raw, int bytes, String target, MessageInputs.Admission admission) {
        admission.resize(bytes + token.byteDelta(target));
        return token.replace(raw, target);
    }

    // Optional fail-closed preconditions. Never use caller-supplied IDs to select a credential.
    record Expected(String channel, String authorization) {
        private static String single(HttpServletRequest request, String name) {
            var values = request.getHeaders(name);
            if (!values.hasMoreElements()) return null;
            String value = values.nextElement();
            if (value.isBlank() || value.contains(",") || values.hasMoreElements())
                throw new Failure(403, "invalid_expectation");
            return value;
        }

        static Expected read(HttpServletRequest request, String authenticatedKey) {
            String id = single(request, "X-XA-Expected-Key-Id");
            String channel = single(request, "X-XA-Expected-Channel");
            String authorization = single(request, "X-XA-Expected-Authorization");
            if (id == null && channel == null && authorization == null) return null;
            if (id == null || channel == null || authorization == null) throw new Failure(403, "invalid_expectation");
            if (!id.equals(authenticatedKey)) throw new Failure(403, "key_mismatch");
            return new Expected(channel, authorization);
        }
    }

    void handle(TaskCaller caller, HttpServletRequest request, InferenceResponse output, String maker)
            throws IOException {
        var response = output.response;
        try {
            caller.requirePermission("chat.use");
            caller.requireProject(ChatChannel.PROJECT);
        } catch (ServerException denied) {
            output.reject(403);
            return;
        }
        var call = observer == CallObserver.NOOP ? null : new MessageObservation(observer, caller.userId());
        if (call != null) {
            call.entrypoint = output.responses ? "responses" : maker == null ? "native" : "desktop";
            call.desktopModelProvider = maker;
            output.observation = call;
        }
        try {
            var scope = ConsumptionController.resolve(channel.consumption, caller, request, false, call);
            var expected = Expected.read(request, scope.key().keyId());
            var desktop = maker == null ? null : ClientModels.desktop(scope, maker);
            execute(caller, request, response, output, call, scope, desktop, expected);
        } catch (Metering.Paused paused) {
            response.setHeader("X-XA-Metering-Retry-After",Long.toString(paused.seconds));
            output.refuse(503,"metering_unavailable");
        } catch (com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure denied) {
            if (denied.status == 403) output.deny(denied.reason);
            else if (Settlement.REASONS.contains(denied.reason) || Settlement.UNAVAILABLE.contains(denied.reason))
                output.refuse(denied.status, denied.reason);
            else output.reject(denied.status);
        } catch (IOException failure) {
            if (call != null) call.fail(CallObserver.Outcome.interrupted, "input_read");
            throw failure;
        } finally {
            if (call != null) call.finish(response.getStatus());
        }
    }

    private void execute(TaskCaller caller, HttpServletRequest request, HttpServletResponse response,
                         InferenceResponse output, MessageObservation call, Consumption.Scope scope,
                         Map<String, String> desktop, Expected expected) throws IOException {
        ChatResources.Model resource;
        Consumption.Selection assignment;
        boolean stream;
        try (var admission = inputs.new Admission()) {
            var bytes = admission.read(request);
            if (call != null) call.inputBytes = bytes.length;
            String raw;
            try {
                raw = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
                var token = output.responses ? MessagesModelToken.responses(raw) : MessagesModelToken.readRequest(raw);
                String model = token.model();
                resource = ClientModels.resolve(scope, desktop, model);
                if (resource == null) {
                    output.reject(400);
                    return;
                }
                // Only retain names that resolved in the request catalog, never arbitrary input.
                if (call != null) call.requestedModel = model;
                String protocol = output.responses ? ApiProviderConfig.RESPONSES : ApiProviderConfig.MESSAGES;
                String denial = ClientModels.denial(resource, scope, protocol);
                if (denial != null) {
                    output.deny(denial);
                    return;
                }
                assignment = channel.consumption.new Selection(caller.userId(), scope, resource.modelId(), true, protocol,
                        expected == null ? null : expected.authorization());
                if (expected != null && !expected.channel().equals(assignment.channel))
                    throw new Failure(403, "channel_changed");
                if (call != null) {
                    call.assignment = assignment;
                    call.model = resource.modelId();
                }
                if (!model.equals(resource.modelId()))
                    raw = resolveBody(token, raw, bytes.length, resource.modelId(), admission);
                if (desktop != null || !model.equals(resource.modelId())) {
                    response.setHeader("X-XA-Requested-Model", model);
                    response.setHeader("X-XA-Resolved-Model", resource.modelId());
                }
                stream = token.streaming();
                if (call != null) {
                    call.streaming = stream;
                }
            } catch (java.nio.charset.CharacterCodingException | IllegalArgumentException invalid) {
                output.reject(400);
                return;
            }
            var input = output.responses ? Map.<String, Object>of("protocol", ApiProviderConfig.RESPONSES,
                    "responsesBody", raw) : MessagesController.command(request, raw);
            var terms = assignment.requireActive();
            if (call != null) {
                call.terms = terms;
                call.resolved(assignment.maker, call.model);
                call.admit();
            } else if (terms.chargeCredits()) {
                output.refuse(503,"usage_disabled");
                return;
            }
            if (call == null) assignment.admit(terms, false, () -> {});
            try {
                String affinity = caller.identityKey() + "|" + assignment.key.keyId() + "|" + assignment.channel;
                var selection = preferences.select(resource, affinity, request, output.responses);
                var item = new TaskItemRequest(UUID.randomUUID().toString(), ChatChannel.EVENT, Map.of(),
                    null, 5_000L, resource.selector(selection.preferred(), assignment.channel, assignment.shared ? assignment.protocol : null));
                try (var use = channel.acquire()) {
                    var execution = executions.submit(channel.service, ChatChannel.PROJECT, caller, UUID.randomUUID(),
                            use.taskId(), item, () -> admission.transfer(input, assignment),
                            id -> {
                                if (call != null) {
                                    call.messageId = id;
                                    call.taskId = use.taskId();
                                }
                                response.setHeader("X-XA-Message-Id", id);
                            });
                    if (call != null) call.submitted = true;
                    output.write(execution, stream, selection, caller.hasPermission("runtime.view"));
                }
            } finally {
                if (call == null) assignment.release();
            }
        } catch (ResponseStatusException error) {
            if (error.getStatusCode().value() == 413) output.oversize(channel.resources.maxRequestBytes());
            else if (error.getStatusCode().value() == 429 && "input_budget".equals(error.getReason()))
                output.refuse(429,"input_budget");
            else output.reject(error.getStatusCode().value());
        } catch (ServerException unavailable) {
            if (unavailable.errorCode() == ServerErrorCode.STREAM_CAPACITY_EXCEEDED) output.refuse(429,"session_limit");
            else output.reject(503);
        }
    }
}
