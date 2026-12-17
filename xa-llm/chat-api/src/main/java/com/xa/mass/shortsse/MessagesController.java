package com.xa.mass.shortsse;

import com.xa.mass.server.api.TaskCallerHttpConfiguration.Capability;
import com.xa.mass.server.task.call.TaskRpcStreamService;
import com.xa.mass.server.api.v1.contract.task.TaskItemRequest;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.task.access.TaskCaller;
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

    // Called only for an admitted alias, after strict JSON validation. Character offsets are
    // relative to the decoded String. A JSON spelling of an ASCII name is itself ASCII.
    String resolveBody(String raw, int bytes, String target, MessageInputs.Admission admission) {
        try (var parser = mapper.createParser(raw)) {
            parser.nextToken();
            String field;
            while ((field = parser.nextName()) != null) {
                parser.nextToken();
                if ("model".equals(field)) {
                    int start = Math.toIntExact(parser.currentTokenLocation().getCharOffset());
                    parser.getString(); // finish a lazily decoded string, including the closing quote
                    int end = Math.toIntExact(parser.currentLocation().getCharOffset());
                    int delta = target.length() + 2 - (end - start);
                    admission.resize(bytes + delta);
                    return new StringBuilder(raw.length() + delta).append(raw, 0, start)
                            .append('"').append(target).append('"').append(raw, end, raw.length()).toString();
                }
                parser.skipChildren();
            }
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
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
                    @ApiResponse(responseCode = "413", description = "Input exceeds maxRequestBytes"),
                    @ApiResponse(responseCode = "429", description = "Session or input budget exhausted, or upstream rate limit"),
                    @ApiResponse(responseCode = "default", description = "Request or upstream error")
            })
    @Capability("chat.use")
    @PostMapping(value = "/api/v1/llm/v1/messages", consumes = MediaType.APPLICATION_JSON_VALUE)
    public void messages(TaskCaller caller, HttpServletRequest request, HttpServletResponse response) throws IOException {
        var output = new MessagesResponse(response, mapper);
        try {
            caller.requirePermission("chat.use");
            caller.requireProject(ChatChannel.PROJECT);
        } catch (ServerException denied) {
            output.reject(403);
            return;
        }
        var call = observer == CallObserver.NOOP ? null : new MessageObservation(observer, caller.userId());
        try {
            execute(caller, request, response, output, call);
        } catch (IOException failure) {
            if (call != null) call.fail(CallObserver.Outcome.interrupted, "input_read");
            throw failure;
        } finally {
            if (call != null) call.finish(response.getStatus());
        }
    }

    private void execute(TaskCaller caller, HttpServletRequest request, HttpServletResponse response,
                         MessagesResponse output, MessageObservation call) throws IOException {
        output.observation = call;
        TaskRpcStreamService.Execution execution;
        ProviderAffinity.Selection selection;
        boolean stream;
        try (var admission = inputs.new Admission()) {
            var bytes = admission.read(request);
            if (call != null) call.inputBytes = bytes.length;
            String raw;
            var headers = new LinkedHashMap<String, String>();
            try {
                raw = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
                var body = mapper.reader().with(tools.jackson.databind.DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                        .with(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(raw);
                if (!body.path("model").isString()) {
                    output.reject(400);
                    return;
                }
                String model = body.path("model").asString("");
                var resource = channel.model(model);
                if (resource == null || !body.path("messages").isArray()
                        || !body.path("max_tokens").isIntegralNumber() || body.path("max_tokens").asLong() < 1
                        || body.has("stream") && !body.path("stream").isBoolean()) {
                    output.reject(400);
                    return;
                }
                if (!resource.allows(caller.userId()) || (resource.codingOnly() && !codingClient(request))) {
                    output.reject(403);
                    return;
                }
                if (!model.equals(resource.modelId())) {
                    raw = resolveBody(raw, bytes.length, resource.modelId(), admission);
                    response.setHeader("X-XA-Requested-Model", model);
                    response.setHeader("X-XA-Resolved-Model", resource.modelId());
                }
                selection = preferences.select(resource, caller.identityKey(), request);
                stream = body.path("stream").asBoolean(false);
                if (call != null) {
                    call.requestedModel = model;
                    call.model = resource.modelId();
                    call.streaming = stream;
                }
                for (String name : List.of("anthropic-version", "anthropic-beta", "x-claude-code-session-id",
                        "x-opencode-session", "user-agent")) {
                    var values = Collections.list(request.getHeaders(name));
                    if (!values.isEmpty()) headers.put(name, String.join(",", values));
                }
            } catch (java.nio.charset.CharacterCodingException | tools.jackson.core.JacksonException invalid) {
                output.reject(400);
                return;
            }
            var input = Map.<String, Object>of("messagesBody", raw, "headers", headers,
                    "beta", "true".equals(request.getParameter("beta")));
            var item = new TaskItemRequest(UUID.randomUUID().toString(), ChatChannel.EVENT, Map.of(),
                    null, 5_000L, selection.model().selector(selection.preferred()));
            execution = executions.submit(channel.service, ChatChannel.PROJECT, caller, UUID.randomUUID(),
                    channel.taskId(), item, () -> admission.transfer(input),
                    id -> {
                        if (call != null) call.messageId = id;
                        response.setHeader("X-XA-Message-Id", id);
                    });
            if (call != null) call.submitted = true;
        } catch (ResponseStatusException error) {
            output.reject(error.getStatusCode().value());
            return;
        } catch (ServerException unavailable) {
            output.reject(unavailable.errorCode() == ServerErrorCode.STREAM_CAPACITY_EXCEEDED ? 429 : 503);
            return;
        }
        output.write(execution, stream, selection, caller.hasPermission("runtime.view"));
    }
}
