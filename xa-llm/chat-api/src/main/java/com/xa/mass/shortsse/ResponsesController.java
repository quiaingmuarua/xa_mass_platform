package com.xa.mass.shortsse;

import com.xa.mass.server.api.TaskCallerHttpConfiguration.Capability;
import com.xa.mass.server.task.access.TaskCaller;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class ResponsesController {
    private final InferenceGateway gateway;
    private final ResponsesOutput.Budget budget = new ResponsesOutput.Budget(32 * 1024 * 1024);

    ResponsesController(InferenceGateway gateway) { this.gateway = gateway; }

    @Operation(summary = "Stream a stateless OpenAI Responses request",
            description = "Requires chat.use, chat Project and a personal Bearer Key selecting an openai_responses channel. "
                    + "Supply model, input, stream=true and store=false. Client owns tools and history. "
                    + "Executable items and response.completed follow verified delivery. The optional upstream [DONE] trailer is consumed locally. No stored conversations or hosted tools.",
            parameters = {
                @Parameter(in = ParameterIn.HEADER, name = "X-XA-Expected-Key-Id", description = "Optional personal Bearer Key ID check. Send all three X-XA-Expected headers together, once each."),
                @Parameter(in = ParameterIn.HEADER, name = "X-XA-Expected-Channel", description = "Reject if the selected channel has changed."),
                @Parameter(in = ParameterIn.HEADER, name = "X-XA-Expected-Authorization", description = "Authorization from GET /consumption. Reject stale access before dispatch."),
                @Parameter(in = ParameterIn.HEADER, name = "thread-id", description = "Optional Provider preference for this thread"),
                @Parameter(in = ParameterIn.HEADER, name = "session-id", description = "Fallback when thread-id is absent"),
                @Parameter(in = ParameterIn.HEADER, name = "X-XA-Session-Id", description = "Fallback for other clients")
            },
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
                    content = @Content(mediaType = "application/json", schema = @Schema(type = "object"))),
            responses = {
                @ApiResponse(responseCode = "200", description = "Responses SSE. Only response.completed confirms success.",
                        content = @Content(mediaType = "text/event-stream", schema = @Schema(type = "string"))),
                @ApiResponse(responseCode = "400", description = "Invalid input or unsupported Responses mode"),
                @ApiResponse(responseCode = "401", description = "Invalid credential"),
                @ApiResponse(responseCode = "402", description = "Insufficient service points or Key limit"),
                @ApiResponse(responseCode = "403", description = "Access or channel protocol denied"),
                @ApiResponse(responseCode = "413", description = "Request exceeds the shared size limit"),
                @ApiResponse(responseCode = "429", description = "Input, concurrency or upstream capacity exhausted"),
                @ApiResponse(responseCode = "503", description = "Execution, price or metering unavailable"),
                @ApiResponse(responseCode = "default", description = "Request or delivery failure")
            })
    @Capability("chat.use")
    @PostMapping(value = "/api/v1/llm/v1/responses", consumes = MediaType.APPLICATION_JSON_VALUE)
    public void responses(TaskCaller caller, HttpServletRequest request, HttpServletResponse response) throws IOException {
        gateway.handle(caller, request, new ResponsesOutput(response, gateway.mapper, budget), null);
    }
}
