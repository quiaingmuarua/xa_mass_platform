package com.xa.mass.shortsse;

import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.task.access.TaskCaller;
import io.swagger.v3.oas.annotations.Operation;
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
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

/** Native Messages remains private until a verified assignment takes the input. */
@RestController
public final class MessagesController {
    private static final int MAX_INPUT = 256 * 1024;
    private final ChatChannel channel;
    private final ShortSseService executions;
    private final ObjectMapper mapper;

    MessagesController(ChatChannel channel, ShortSseService executions, ObjectMapper mapper) {
        this.channel = channel;
        this.executions = executions;
        this.mapper = mapper;
    }

    // A workload check only. Neither header confers access to a model.
    private static boolean codingClient(HttpServletRequest request) {
        String agent = request.getHeader("User-Agent");
        if (agent == null || Collections.list(request.getHeaders("User-Agent")).size() != 1) return false;
        String sessionHeader;
        if (agent.startsWith("claude-cli/")) sessionHeader = "x-claude-code-session-id";
        else if (agent.toLowerCase(java.util.Locale.ROOT).startsWith("opencode/")) sessionHeader = "x-opencode-session";
        else return false;
        var sessions = Collections.list(request.getHeaders(sessionHeader));
        return sessions.size() == 1 && !sessions.getFirst().isBlank();
    }

    @Operation(summary = "Execute native Anthropic Messages on a configured model",
            description = "Requires chat.use and the chat Project. Replies with JSON or the original Messages event stream.",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
                    content = @Content(mediaType = "application/json", schema = @Schema(type = "object"))),
            responses = {
                    @ApiResponse(responseCode = "200", description = "Messages JSON or SSE",
                            content = {@Content(mediaType = "application/json", schema = @Schema(type = "object")),
                                    @Content(mediaType = "text/event-stream", schema = @Schema(type = "string"))}),
                    @ApiResponse(responseCode = "default", description = "Request or upstream error")
            })
    @PostMapping(value = "/api/v1/llm/v1/messages", consumes = MediaType.APPLICATION_JSON_VALUE)
    public void messages(TaskCaller caller, HttpServletRequest request, HttpServletResponse response) throws IOException {
        var output = new MessagesResponse(response, mapper);
        try {
            caller.requirePermission("chat.use");
            caller.requireProject(ChatChannel.PROJECT);
        } catch (ServerException denied) {
            output.error(403);
            return;
        }
        var bytes = request.getInputStream().readNBytes(MAX_INPUT + 1);
        if (bytes.length > MAX_INPUT) { output.error(413); return; }
        String raw;
        String model;
        boolean stream;
        var headers = new LinkedHashMap<String, String>();
        try {
            raw = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            var body = mapper.reader().with(tools.jackson.databind.DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .with(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(raw);
            model = body.path("model").asString("");
            var resource = channel.model(model);
            if (resource == null || !body.path("messages").isArray()
                    || !body.path("max_tokens").isIntegralNumber() || body.path("max_tokens").asLong() < 1
                    || body.has("stream") && !body.path("stream").isBoolean()) {
                output.error(400);
                return;
            }
            if (!resource.allows(caller.userId()) || (resource.codingOnly() && !codingClient(request))) {
                output.error(403);
                return;
            }
            stream = body.path("stream").asBoolean(false);
            for (String name : List.of("anthropic-version", "anthropic-beta", "x-claude-code-session-id",
                    "x-opencode-session", "user-agent")) {
                var values = Collections.list(request.getHeaders(name));
                if (!values.isEmpty()) headers.put(name, String.join(",", values));
            }
        } catch (java.nio.charset.CharacterCodingException | tools.jackson.core.JacksonException invalid) {
            output.error(400);
            return;
        }
        var input = Map.<String, Object>of("messagesBody", raw, "headers", headers,
                "beta", "true".equals(request.getParameter("beta")));
        ShortSseSessions.Session session;
        try {
            session = executions.submit(channel.service, ChatChannel.PROJECT, caller.identityKey(), UUID.randomUUID(),
                    channel.taskId(), ChatChannel.EVENT, channel.selector(model), Map.of(), input,
                    id -> response.setHeader("X-XA-Message-Id", id));
        } catch (ResponseStatusException error) {
            output.error(error.getStatusCode().value());
            return;
        } catch (ServerException unavailable) {
            output.error(503);
            return;
        }
        output.write(session, stream, model);
    }
}
