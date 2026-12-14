package com.xa.mass.shortsse;

import com.xa.mass.server.api.ApiTags;
import com.xa.mass.server.task.access.TaskCaller;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import org.springframework.web.bind.annotation.*;

@Tag(name = ApiTags.TASKS)
@RestController
@RequestMapping("/api/v1/llm")
public final class ModelController {
    public record Catalog(boolean enabled, List<String> models, String defaultModel) {}
    private final ChatChannel channel;

    ModelController(ChatChannel channel) { this.channel = channel; }

    private static void authorize(TaskCaller caller) {
        caller.requirePermission("chat.use");
        caller.requireProject(ChatChannel.PROJECT);
    }

    @Operation(summary = "Read configured LLM models", description = "Available when XA LLM is enabled and the caller has chat.use and access to the chat Project.")
    @ApiResponse(responseCode = "200", description = "Model catalog")
    @ApiResponse(responseCode = "403", description = "Chat access denied", content = @Content(mediaType = "application/json", schema = @Schema(ref = "#/components/schemas/ApiErrorResponse")))
    @GetMapping("/catalog")
    public Catalog catalog(@Parameter(hidden = true) TaskCaller caller) {
        authorize(caller);
        var models = channel.models();
        return new Catalog(true, models, channel.resources.defaultModel());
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
}
