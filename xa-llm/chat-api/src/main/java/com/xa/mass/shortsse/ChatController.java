package com.xa.mass.shortsse;

import com.xa.mass.server.api.ApiTags;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import org.springframework.web.server.ResponseStatusException;
import com.xa.mass.server.task.access.TaskCaller;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;

@Tag(name = ApiTags.TASKS)
@RestController
@RequestMapping("/api/v1/chat")
public final class ChatController {
    public record Catalog(boolean enabled, List<String> models, String defaultModel) {}
    public record AdmissionError(String reason) {}

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<AdmissionError> admissionError(ResponseStatusException error) {
        return switch (error.getStatusCode().value()) {
            case 409 -> ResponseEntity.status(409).body(new AdmissionError("turn_already_active"));
            case 429 -> ResponseEntity.status(429).body(new AdmissionError("chat_capacity"));
            default -> throw error;
        };
    }
    private final ChatChannel channel;
    private final ShortSseService streams;
    private final ShortSseSessions sessions;
    private final ShortSseResponse responseWriter;
    private final ObjectMapper mapper;

    ChatController(ChatChannel channel, ShortSseService streams, ShortSseSessions sessions, ObjectMapper mapper) {
        this.channel = channel;
        this.streams = streams;
        this.sessions = sessions;
        this.mapper = mapper;
        this.responseWriter = new ShortSseResponse((id, seq) -> {}, mapper);
    }

    private static void authorize(TaskCaller caller) {
        caller.requirePermission("chat.use");
        caller.requireProject(ChatChannel.PROJECT);
    }

    @Operation(summary = "Read Chat availability", description = "Available when the Chat Scenario is enabled and the caller has chat.use and access to the chat Project.")
    @ApiResponse(responseCode = "200", description = "Chat is available")
    @ApiResponse(responseCode = "403", description = "Chat access denied", content = @Content(mediaType = "application/json", schema = @Schema(ref = "#/components/schemas/ApiErrorResponse")))
    @GetMapping("/catalog")
    public Catalog catalog(@Parameter(hidden = true) TaskCaller caller) {
        authorize(caller);
        var models = channel.models();
        return new Catalog(true, models, models.getFirst());
    }

    @Operation(summary = "Inspect the active XA LLM resource declaration",
            description = "Requires chat.use, the chat Project and runtime.view. Does not prepare a Task or sample Workers.")
    @ApiResponse(responseCode = "200", description = "Configured selection and refill targets")
    @ApiResponse(responseCode = "403", description = "Resource inspection denied", content = @Content(mediaType = "application/json", schema = @Schema(ref = "#/components/schemas/ApiErrorResponse")))
    @GetMapping("/configuration")
    public ChatResources configuration(@Parameter(hidden = true) TaskCaller caller) {
        authorize(caller);
        caller.requirePermission("runtime.view");
        return channel.resources;
    }

    @Operation(summary = "Stream one plain-text Chat turn",
            description = "Submit once using a fresh turn UUID. trace events carry stage and server-relative atMs, with workerId, provider, status or cause when observed. Trace stages are admitted, worker_bound, upstream_started, upstream_response and worker_failure. data events carry seq and data. A complete event carries the verified lastSeq, bytes, sha256 and workerId. An error event or EOF before complete means the answer is incomplete. Chat text is held in memory for delivery to the selected Worker.",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
                    content = @Content(mediaType = "application/json", schema = @Schema(implementation = ChatTurnRequest.class))))
    @ApiResponse(responseCode = "200", description = "SSE stream", content = @Content(mediaType = "text/event-stream", schema = @Schema(type = "string")))
    @ApiResponse(responseCode = "400", description = "Invalid turn, model or messages", content = @Content(mediaType = "application/json", schema = @Schema(ref = "#/components/schemas/ApiErrorResponse")))
    @ApiResponse(responseCode = "403", description = "Chat access denied", content = @Content(mediaType = "application/json", schema = @Schema(ref = "#/components/schemas/ApiErrorResponse")))
    @ApiResponse(responseCode = "409", description = "Turn ID already active", content = @Content(mediaType = "application/json", schema = @Schema(implementation = AdmissionError.class)))
    @ApiResponse(responseCode = "429", description = "Stream capacity reached", content = @Content(mediaType = "application/json", schema = @Schema(implementation = AdmissionError.class)))
    @ApiResponse(responseCode = "503", description = "Runtime unavailable", content = @Content(mediaType = "application/json", schema = @Schema(ref = "#/components/schemas/ApiErrorResponse")))
    @PostMapping(value = "/turns/{turnId}", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public void turn(@Parameter(hidden = true) TaskCaller caller, @PathVariable UUID turnId,
            HttpServletRequest request, HttpServletResponse response) throws IOException {
        authorize(caller);
        // Bound JSON syntax and escape overhead before deserializing caller-controlled text.
        var body = request.getInputStream().readNBytes(256 * 1024 + 1);
        if (body.length > 256 * 1024) throw ChatTurnRequest.invalid();
        ChatTurnRequest input;
        try { input = ChatTurnRequest.parse(mapper.readTree(body)); }
        catch (tools.jackson.core.JacksonException invalid) { throw ChatTurnRequest.invalid(); }
        var messages = input.checkedMessages();
        var selector = channel.selector(input.model());
        var session = streams.submit(channel.service, ChatChannel.PROJECT, caller.identityKey(), turnId,
                channel.taskId(), ChatChannel.EVENT, selector, Map.of(), Map.of("messages", messages),
                id -> response.setHeader("X-XA-Message-Id", id));
        responseWriter.write(session, response);
    }

    @Operation(summary = "Stop the caller's active Chat turn")
    @ApiResponse(responseCode = "204", description = "Cancelled or already finished", content = @Content)
    @ApiResponse(responseCode = "403", description = "Chat access or turn ownership denied", content = @Content(mediaType = "application/json", schema = @Schema(ref = "#/components/schemas/ApiErrorResponse")))
    @DeleteMapping("/turns/{turnId}")
    public ResponseEntity<Void> cancel(@Parameter(hidden = true) TaskCaller caller, @PathVariable UUID turnId) {
        authorize(caller);
        try { sessions.cancel(turnId, caller.identityKey()); }
        catch (ResponseStatusException denied) {
            if (denied.getStatusCode().value() == 403)
                throw new ServerException(ServerErrorCode.TASK_ACCESS_DENIED, "chat.cancel", null, null);
            throw denied;
        }
        return ResponseEntity.noContent().build();
    }
}
