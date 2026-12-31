package com.xa.mass.shortsse;

import com.xa.mass.worker.javase.Consumption;

import com.xa.mass.server.api.TaskCallerHttpConfiguration.Capability;
import com.xa.mass.server.task.call.TaskRpcStreamService;
import com.xa.mass.server.api.v1.contract.task.TaskItemRequest;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.worker.javase.MessagesModelToken;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

/** Native Messages remains private until a verified assignment takes the input. */
@RestController
public final class MessagesController {
    private final MessageInputs inputs;
    private final ProviderAffinity preferences;
    private final ChatChannel channel;
    private final TaskRpcStreamService executions;
    private final ObjectMapper mapper;

    private final CallObserver observer;

    MessagesController(ChatChannel channel, TaskRpcStreamService executions, ObjectMapper mapper, CallObserver observer) {
        this.observer = observer;
        this.channel = channel;
        this.preferences = new ProviderAffinity(channel.providerAffinity, System::nanoTime);
        this.inputs = new MessageInputs(channel.resources.maxRequestBytes(), channel.resources.maxInflightInputBytes());
        this.executions = executions;
        this.mapper = mapper;
    }

    // A workload check only. Neither header confers access to a model.
    static boolean codingClient(HttpServletRequest request) {
        String sessionHeader = ProviderAffinity.sessionHeader(request);
        if (sessionHeader.equals("X-XA-Session-Id")) return false;
        var sessions = Collections.list(request.getHeaders(sessionHeader));
        return sessions.size() == 1 && !sessions.getFirst().isBlank();
    }

    String resolveBody(MessagesModelToken token, String raw, int bytes, String target, MessageInputs.Admission admission) {
        admission.resize(bytes + token.byteDelta(target));
        return token.replace(raw, target);
    }

    @Operation(summary = "Execute native Anthropic Messages on a configured model",
            description = "Requires chat.use and the chat Project. Replies with JSON or the original Messages event stream.",
            parameters = @Parameter(in = ParameterIn.HEADER, name = "X-XA-Session-Id",
                    description = "Optional client conversation ID scoped to this caller and model. Does not grant access."),
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
                    content = @Content(mediaType = "application/json", schema = @Schema(type = "object"))),
            responses = {
                    @ApiResponse(responseCode = "200", description = "Messages JSON or SSE",
                            headers = {
                                @Header(name = "X-XA-Requested-Model", description = "Admitted client alias, when used"),
                                @Header(name = "X-XA-Resolved-Model", description = "Execution model for this alias"),
                                @Header(name = "X-XA-Provider", description = "Percent-encoded hostKey/providerId for runtime.view callers"),
                                @Header(name = "X-XA-Preferred-Provider", description = "Prior hostKey/providerId for runtime.view callers"),
                                @Header(name = "X-XA-Selection", description = "Selection only, before final receipt",
                                        schema = @Schema(type = "string", allowableValues = {"initial", "reused", "borrowed", "independent"}))
                            },
                            content = {@Content(mediaType = "application/json", schema = @Schema(type = "object")),
                                    @Content(mediaType = "text/event-stream", schema = @Schema(type = "string"))}),
                    @ApiResponse(responseCode = "413", description = "Messages input exceeds maxRequestBytes before or after alias resolution, or upstream rejected size"),
                    @ApiResponse(responseCode = "402", description = "Insufficient service points or personal Key daily or total debit limit reached"),
                    @ApiResponse(responseCode = "403", description = "Access denied, Key paused or expired"),
                    @ApiResponse(responseCode = "503", description = "Unavailable settlement, metering, model price or execution. X-XA-Metering-Retry-After gives seconds remaining only for metering_unavailable."),
                    @ApiResponse(responseCode = "429", description = "Key or user concurrency, session, input or upstream rate limit"),
                    @ApiResponse(responseCode = "default", description = "Request or upstream error")
            })
    @Capability("chat.use")
    @PostMapping(value = "/api/v1/llm/v1/messages", consumes = MediaType.APPLICATION_JSON_VALUE)
    public void messages(TaskCaller caller, HttpServletRequest request, HttpServletResponse response) throws IOException {
        handle(caller, request, response, false, null);
    }

    @Operation(summary = "Execute Messages through an experimental Desktop name",
            description = "Requires an assigned personal Bearer key, enabled maker mapping, chat.use and the chat Project. Replies with JSON or the original Messages event stream.",
            parameters = @Parameter(in = ParameterIn.HEADER, name = "X-XA-Session-Id",
                    description = "Optional client conversation ID scoped to this caller and model. Does not grant access."),
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
                    content = @Content(mediaType = "application/json", schema = @Schema(type = "object"))),
            responses = {
                    @ApiResponse(responseCode = "200", description = "Messages JSON or SSE",
                            headers = {
                                @Header(name = "X-XA-Requested-Model", description = "Admitted client alias, when used"),
                                @Header(name = "X-XA-Resolved-Model", description = "Execution model for this alias"),
                                @Header(name = "X-XA-Provider", description = "Percent-encoded hostKey/providerId for runtime.view callers"),
                                @Header(name = "X-XA-Preferred-Provider", description = "Prior hostKey/providerId for runtime.view callers"),
                                @Header(name = "X-XA-Selection", description = "Selection only, before final receipt",
                                        schema = @Schema(type = "string", allowableValues = {"initial", "reused", "borrowed", "independent"}))
                            },
                            content = {@Content(mediaType = "application/json", schema = @Schema(type = "object")),
                                    @Content(mediaType = "text/event-stream", schema = @Schema(type = "string"))}),
                    @ApiResponse(responseCode = "413", description = "Messages input exceeds maxRequestBytes before or after alias resolution, or upstream rejected size"),
                    @ApiResponse(responseCode = "402", description = "Insufficient service points or personal Key daily or total debit limit reached"),
                    @ApiResponse(responseCode = "403", description = "Access denied, Key paused or expired"),
                    @ApiResponse(responseCode = "503", description = "Unavailable settlement, metering, model price or execution. X-XA-Metering-Retry-After gives seconds remaining only for metering_unavailable."),
                    @ApiResponse(responseCode = "429", description = "Key or user concurrency, session, input or upstream rate limit"),
                    @ApiResponse(responseCode = "default", description = "Request or upstream error")
            })
    @Capability("chat.use")
    @PostMapping(value = "/api/v1/llm/desktop/{modelProvider:[a-zA-Z0-9_-]{1,64}}/v1/messages", consumes = MediaType.APPLICATION_JSON_VALUE)
    public void desktop(@org.springframework.web.bind.annotation.PathVariable String modelProvider, TaskCaller caller, HttpServletRequest request, HttpServletResponse response) throws IOException {
        handle(caller, request, response, false, modelProvider);
    }

    @Capability("chat.use")
    @Operation(summary = "Run Playground with an owned personal key ID and platform login",
            parameters = {@Parameter(in = ParameterIn.HEADER, name = ConsumptionController.SELECTOR, required = true),
                    @Parameter(in = ParameterIn.HEADER, name = "X-XA-Expected-Channel", required = true)},
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
                    content = @Content(mediaType = "application/json", schema = @Schema(type = "object"))),
            responses = {@ApiResponse(responseCode = "200", description = "Messages JSON or SSE",
                    content = {@Content(mediaType = "application/json", schema = @Schema(type = "object")),
                            @Content(mediaType = "text/event-stream", schema = @Schema(type = "string"))}),
                    @ApiResponse(responseCode = "402", description = "Insufficient service points or personal Key daily or total debit limit reached"),
                    @ApiResponse(responseCode = "403", description = "Access denied, Key paused or expired"),
                    @ApiResponse(responseCode = "429", description = "Key or user concurrency, session, input or upstream rate limit"),
                    @ApiResponse(responseCode = "503", description = "Unavailable settlement, metering, model price or execution. X-XA-Metering-Retry-After gives seconds remaining only for metering_unavailable."),
                    @ApiResponse(responseCode = "default", description = "Request or upstream error")})
    @PostMapping(value = "/api/v1/llm/playground/messages", consumes = MediaType.APPLICATION_JSON_VALUE)
    public void playground(TaskCaller caller, HttpServletRequest request, HttpServletResponse response) throws IOException {
        handle(caller, request, response, true, null);
    }

    private void handle(TaskCaller caller, HttpServletRequest request, HttpServletResponse response, boolean playground, String maker)
            throws IOException {
        var output = new MessagesResponse(response, mapper);
        try {
            caller.requirePermission("chat.use");
            caller.requireProject(ChatChannel.PROJECT);
        } catch (ServerException denied) {
            output.reject(403);
            return;
        }
        var call = observer == CallObserver.NOOP ? null : new MessageObservation(observer, caller.userId());
        if (call != null) {
            call.entrypoint = playground ? "playground" : maker == null ? "native" : "desktop";
            call.desktopModelProvider = maker;
            output.observation = call;
        }
        try {
            var scope = ConsumptionController.resolve(channel.consumption, caller, request, playground, call);
            var desktop = maker == null ? null : ClientModels.desktop(scope, maker);
            execute(caller, request, response, output, call, scope, desktop, playground);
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
                         MessagesResponse output, MessageObservation call, Consumption.Scope scope,
                         Map<String, String> desktop, boolean playground) throws IOException {
        ProviderAffinity.Selection selection;
        Consumption.Selection assignment;
        boolean stream;
        try (var admission = inputs.new Admission()) {
            var bytes = admission.read(request);
            if (call != null) call.inputBytes = bytes.length;
            String raw;
            var headers = new LinkedHashMap<String, String>();
            try {
                raw = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
                var token = MessagesModelToken.readRequest(raw);
                String model = token.model();
                var resource = ClientModels.resolve(scope, desktop, model);
                if (resource == null) {
                    output.reject(400);
                    return;
                }
                // Only retain names that resolved in the request catalog, never arbitrary input.
                if (call != null) call.requestedModel = model;
                String denial = ClientModels.denial(resource, !playground && codingClient(request), scope);
                if (denial != null) {
                    output.deny(denial);
                    return;
                }
                assignment = channel.consumption.new Selection(caller.userId(), scope, resource.modelId(), !playground);
                if (playground &&
                        !java.util.Collections.list(request.getHeaders("X-XA-Expected-Channel")).equals(java.util.List.of(assignment.channel))) {
                    output.deny("channel_changed");
                    return;
                }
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
                String affinity = caller.identityKey();
                affinity += "|" + assignment.key.keyId() + "|" + assignment.channel;
                selection = preferences.select(resource, affinity, request);
                stream = token.streaming();
                if (call != null) {
                    call.streaming = stream;
                }
                for (String name : List.of("anthropic-version", "anthropic-beta", "x-claude-code-session-id",
                        "x-opencode-session", "user-agent")) {
                    var values = Collections.list(request.getHeaders(name));
                    if (!values.isEmpty()) headers.put(name, String.join(",", values));
                }
            } catch (java.nio.charset.CharacterCodingException | IllegalArgumentException invalid) {
                output.reject(400);
                return;
            }
            var input = Map.<String, Object>of("messagesBody", raw, "headers", headers,
                    "beta", "true".equals(request.getParameter("beta")));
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
                var item = new TaskItemRequest(UUID.randomUUID().toString(), ChatChannel.EVENT, Map.of(),
                    null, 5_000L, selection.model().selector(selection.preferred(), assignment.channel));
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
            return;
        } catch (ServerException unavailable) {
            if (unavailable.errorCode() == ServerErrorCode.STREAM_CAPACITY_EXCEEDED) output.refuse(429,"session_limit");
            else output.reject(503);
            return;
        }
    }
}
