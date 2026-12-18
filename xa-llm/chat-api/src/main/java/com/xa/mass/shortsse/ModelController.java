package com.xa.mass.shortsse;

import com.xa.mass.server.api.TaskCallerHttpConfiguration.Capability;
import com.xa.mass.server.api.ApiTags;
import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.server.task.access.TaskCaller;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.annotation.*;

@Tag(name = ApiTags.TASKS)
@RestController
@RequestMapping("/api/v1/llm")
public final class ModelController {
    public record Catalog(boolean enabled, List<String> models, List<String> playgroundModels, String defaultModel,
                          @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, List<String>> aliases,
                          @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, String> modelProviders,
                          @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean canCreateMembers,
                          @JsonInclude(JsonInclude.Include.NON_NULL) List<String> memberModels,
                          @JsonInclude(JsonInclude.Include.NON_NULL) List<String> memberCodingOnlyModels) {}
    public record ModelInfo(String type, String id, @JsonProperty("display_name") String displayName,
                            @JsonProperty("created_at") String createdAt, String lifecycle) {
        static ModelInfo named(String name, String actual) {
            return new ModelInfo("model", name, name.equals(actual) ? actual : actual + " (XA LLM)",
                    "1970-01-01T00:00:00Z", "active");
        }
    }
    public record ModelPage(List<ModelInfo> data, @JsonProperty("has_more") boolean hasMore,
                            @JsonProperty("first_id") String firstId, @JsonProperty("last_id") String lastId) {}
    public record ModelView(String modelId, String queryFunction, java.util.Map<String, List<String>> target,
                            boolean restricted, boolean codingOnly, boolean allowed,
                            @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> aliases,
                            @JsonInclude(JsonInclude.Include.NON_NULL) String modelProvider) {}
    public record Configuration(String projectId, String workerGroupId, String eventCode, String defaultModel,
                                String poolName, int candidateCount,
                                @Schema(minimum = "1", maximum = "4096",
                                        description = "Runtime-wide admission limit shared by JSON and SSE requests.")
                                int maxActiveSessions, int maxRequestBytes, int maxInflightInputBytes,
                                long executionLeaseMillis, boolean providerAffinity, List<ModelView> models) {}
    private final ChatChannel channel;

    private final UserDirectory directory;

    ModelController(ChatChannel channel, UserDirectory directory) {
        this.channel = channel;
        this.directory = directory;
    }

    private static void authorize(TaskCaller caller) {
        caller.requirePermission("chat.use");
        caller.requireProject(ChatChannel.PROJECT);
    }

    @Operation(summary = "Read configured LLM models", description = "Available when XA LLM is enabled and the caller has chat.use and access to the chat Project.")
    @ApiResponse(responseCode = "200", description = "Model catalog")
    @ApiResponse(responseCode = "403", description = "Chat access denied", content = @Content(mediaType = "application/json", schema = @Schema(ref = "#/components/schemas/ApiErrorResponse")))
    @Capability("chat.use")
    @GetMapping("/catalog")
    public Catalog catalog(@Parameter(hidden = true) TaskCaller caller) {
        authorize(caller);
        var visible = channel.resources.models().stream().filter(m -> m.allows(caller.userId())).toList();
        var models = visible.stream().map(ChatResources.Model::modelId).toList();
        var playground = visible.stream().filter(m -> !m.codingOnly()).map(ChatResources.Model::modelId).toList();
        var preferred = channel.resources.defaultModel();
        var aliases = new LinkedHashMap<String, List<String>>();
        var providers = new LinkedHashMap<String, String>();
        for (var m : visible) {
            if (!m.aliases().isEmpty()) aliases.put(m.modelId(), m.aliases());
            if (m.modelProvider() != null) providers.put(m.modelId(), m.modelProvider());
        }
        boolean create = directory.canCreateMember(caller);
        // Explicit allowlists reserve every matching ID against delegated enrollment.
        var open = create ? visible.stream().filter(m -> m.allowedUserIds() == null).toList() : List.<ChatResources.Model>of();
        return new Catalog(true, models, playground, models.contains(preferred) ? preferred :
                playground.stream().findFirst().orElse(models.isEmpty() ? "" : models.getFirst()), aliases, providers,
                create, create ? open.stream().filter(m -> !m.codingOnly()).map(ChatResources.Model::modelId).toList() : null,
                create ? open.stream().filter(ChatResources.Model::codingOnly).map(ChatResources.Model::modelId).toList() : null);
    }

    @Operation(summary = "List authorized Messages models and their exact aliases",
            description = "Declaration order. No Worker availability check. Unknown release dates use the Unix epoch.")
    @ApiResponse(responseCode = "200", description = "Authorized model list")
    @ApiResponse(responseCode = "400", description = "Invalid pagination",
            content = @Content(mediaType = "application/json", schema = @Schema(implementation = DiscoveryError.class)))
    @ApiResponse(responseCode = "403", description = "Chat access denied", content = @Content(mediaType = "application/json", schema = @Schema(ref = "#/components/schemas/ApiErrorResponse")))
    @Capability("chat.use")
    @GetMapping("/v1/models")
    public ModelPage models(@Parameter(hidden = true) TaskCaller caller, HttpServletRequest request,
                            HttpServletResponse response, @RequestParam(defaultValue = "20") int limit,
                            @RequestParam(name = "after_id", required = false) String after,
                            @RequestParam(name = "before_id", required = false) String before) {
        response.setHeader("Cache-Control", "no-store");
        authorize(caller);
        if (limit < 1 || limit > 1000 || after != null && before != null)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var entries = new ArrayList<ModelInfo>();
        boolean coding = MessagesController.codingClient(request);
        for (var model : channel.resources.models()) {
            if (!model.allows(caller.userId()) || model.codingOnly() && !coding) continue;
            entries.add(ModelInfo.named(model.modelId(), model.modelId()));
            for (String alias : model.aliases()) entries.add(ModelInfo.named(alias, model.modelId()));
        }
        int start = 0, end = entries.size();
        if (before != null) {
            end = cursor(entries, before);
            start = Math.max(0, end - limit);
        } else {
            if (after != null) start = cursor(entries, after) + 1;
            end = Math.min(end, start + limit);
        }
        var page = entries.subList(start, end);
        return new ModelPage(page, before != null ? start > 0 : end < entries.size(),
                page.isEmpty() ? null : page.getFirst().id(), page.isEmpty() ? null : page.getLast().id());
    }

    private static int cursor(List<ModelInfo> entries, String id) {
        for (int i = 0; i < entries.size(); i++) if (id.equals(entries.get(i).id())) return i;
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
    }

    public record DiscoveryError(String type, Map<String, String> error) {}

    @io.swagger.v3.oas.annotations.Hidden // Documented only on the paginated operation.
    @ExceptionHandler({ResponseStatusException.class, org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class})
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    DiscoveryError invalidPage() {
        return new DiscoveryError("error", Map.of("type", "invalid_request_error", "message", "Invalid model pagination"));
    }

    @Operation(summary = "Inspect the active XA LLM resource declaration",
            description = "Requires chat.use, the chat Project and runtime.view. Does not prepare a Task or sample Workers.")
    @ApiResponse(responseCode = "200", description = "Configured selection and refill targets")
    @ApiResponse(responseCode = "403", description = "Resource inspection denied", content = @Content(mediaType = "application/json", schema = @Schema(ref = "#/components/schemas/ApiErrorResponse")))
    @Capability("runtime.view")
    @GetMapping("/configuration")
    public Configuration configuration(@Parameter(hidden = true) TaskCaller caller) {
        authorize(caller);
        caller.requirePermission("runtime.view");
        var r = channel.resources;
        var views = r.models().stream().map(m -> new ModelView(m.modelId(), m.queryFunction(), m.target(),
                m.allowedUserIds() != null, m.codingOnly(), m.allows(caller.userId()), m.aliases(), m.modelProvider())).toList();
        return new Configuration(r.projectId(), r.workerGroupId(), r.eventCode(), r.defaultModel(), r.poolName(),
                r.candidateCount(), r.maxActiveSessions(), r.maxRequestBytes(), r.maxInflightInputBytes(),
                r.executionLeaseMillis(), channel.providerAffinity, views);
    }
}
