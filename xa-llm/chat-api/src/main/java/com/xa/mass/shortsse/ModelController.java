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
    public record Catalog(boolean enabled, List<String> models, List<String> playgroundModels, String defaultModel) {}
    public record ModelView(String modelId, String queryFunction, java.util.Map<String, List<String>> target,
                            boolean restricted, boolean codingOnly, boolean allowed) {}
    public record Configuration(String projectId, String workerGroupId, String eventCode, String defaultModel,
                                String poolName, int candidateCount,
                                @Schema(minimum = "1", maximum = "4096",
                                        description = "Runtime-wide admission limit shared by JSON and SSE requests.")
                                int maxActiveSessions, int maxRequestBytes, int maxInflightInputBytes,
                                long executionLeaseMillis, boolean providerAffinity, List<ModelView> models) {}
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
        var visible = channel.resources.models().stream().filter(m -> m.allows(caller.userId())).toList();
        var models = visible.stream().map(ChatResources.Model::modelId).toList();
        var playground = visible.stream().filter(m -> !m.codingOnly()).map(ChatResources.Model::modelId).toList();
        var preferred = channel.resources.defaultModel();
        return new Catalog(true, models, playground, models.contains(preferred) ? preferred :
                playground.stream().findFirst().orElse(models.isEmpty() ? "" : models.getFirst()));
    }

    @Operation(summary = "Inspect the active XA LLM resource declaration",
            description = "Requires chat.use, the chat Project and runtime.view. Does not prepare a Task or sample Workers.")
    @ApiResponse(responseCode = "200", description = "Configured selection and refill targets")
    @ApiResponse(responseCode = "403", description = "Resource inspection denied", content = @Content(mediaType = "application/json", schema = @Schema(ref = "#/components/schemas/ApiErrorResponse")))
    @GetMapping("/configuration")
    public Configuration configuration(@Parameter(hidden = true) TaskCaller caller) {
        authorize(caller);
        caller.requirePermission("runtime.view");
        var r = channel.resources;
        var views = r.models().stream().map(m -> new ModelView(m.modelId(), m.queryFunction(), m.target(),
                m.allowedUserIds() != null, m.codingOnly(), m.allows(caller.userId()))).toList();
        return new Configuration(r.projectId(), r.workerGroupId(), r.eventCode(), r.defaultModel(), r.poolName(),
                r.candidateCount(), r.maxActiveSessions(), r.maxRequestBytes(), r.maxInflightInputBytes(),
                r.executionLeaseMillis(), channel.providerAffinity, views);
    }
}
