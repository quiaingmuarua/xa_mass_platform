package com.xa.mass.shortsse;

import com.xa.mass.server.api.TaskCallerHttpConfiguration.Capability;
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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** Native Messages and the two application-specific ways to consume it. */
@RestController
public final class MessagesController {
    private final InferenceGateway gateway;

    MessagesController(InferenceGateway gateway) { this.gateway = gateway; }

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
        gateway.handle(caller, request, new MessagesResponse(response, gateway.mapper), false, null);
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
        gateway.handle(caller, request, new MessagesResponse(response, gateway.mapper), false, modelProvider);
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
        gateway.handle(caller, request, new MessagesResponse(response, gateway.mapper), true, null);
    }

    static Map<String, Object> command(HttpServletRequest request, String raw) {
        var headers = new LinkedHashMap<String, String>();
        for (String name : List.of("anthropic-version", "anthropic-beta", "x-claude-code-session-id",
                "x-opencode-session", "user-agent")) {
            var values = Collections.list(request.getHeaders(name));
            if (!values.isEmpty()) headers.put(name, String.join(",", values));
        }
        return Map.of("protocol", com.xa.mass.worker.javase.ApiProviderConfig.MESSAGES,
                "messagesBody", raw, "headers", headers, "beta", "true".equals(request.getParameter("beta")));
    }
}
