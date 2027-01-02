package com.xa.mass.shortsse;

import com.xa.mass.worker.javase.Consumption;

import com.xa.mass.server.api.TaskCallerHttpConfiguration.Capability;
import com.xa.mass.server.api.ApiTags;
import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.worker.javase.SupplySummary;
import com.xa.mass.worker.javase.SupplyDefinitions;
import com.xa.mass.worker.javase.ModelProfile;
import java.util.Optional;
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
                          @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, String> modelDisplayNames,
                          @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, ModelProfile> modelProfiles,
                          @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, String> providerDisplayNames,
                          @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean canCreateMembers,
                          @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean consumptionEnabled,
                          @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean requireQualifiedChannels,
                          @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, List<String>> desktopAliases,
                          @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> videoModels,
                          @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean videoEnabled,
                          @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String,List<String>> modelsByProtocol) {}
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
                            boolean restricted, boolean allowed,
                            @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> aliases,
                            @JsonInclude(JsonInclude.Include.NON_NULL) String modelProvider,
                            @JsonInclude(JsonInclude.Include.NON_NULL) String configuredModelProvider) {}
    public record Configuration(String projectId, String workerGroupId, String eventCode, String defaultModel,
                                String poolName, int candidateCount,
                                @Schema(minimum = "1", maximum = "4096",
                                        description = "Runtime-wide admission limit shared by JSON and SSE requests.")
                                int maxActiveSessions,
                                @Schema(minimum = "1", maximum = "" + MessageInputs.MAX_REQUEST_BYTES,
                                        defaultValue = "" + ChatResources.DEFAULT_REQUEST_BYTES)
                                int maxRequestBytes,
                                @Schema(minimum = "1", maximum = "268435456",
                                        defaultValue = "" + ChatResources.DEFAULT_INFLIGHT_INPUT_BYTES)
                                int maxInflightInputBytes,
                                long executionLeaseMillis, boolean providerAffinity, List<ModelView> models,
                                @JsonInclude(JsonInclude.Include.NON_NULL)
                                @Schema(implementation = SupplySummary.class,
                                        description = "Only with include=supply. Null when no built-in Host is configured.")
                                Optional<SupplySummary> builtInSupply,
                                @JsonInclude(JsonInclude.Include.NON_NULL)
                                com.xa.mass.server.task.call.ServiceTaskRotation.Lifecycle lifecycle) {}
    // In OpenAPI 3.1 a nullable sibling of $ref cannot widen its object-only target.
    static final class SupplySchema implements org.springdoc.core.customizers.OpenApiCustomizer {
        @Override public void customise(io.swagger.v3.oas.models.OpenAPI document) {
            var schemas = document.getComponents().getSchemas();
            io.swagger.v3.oas.models.media.Schema<?> supply = schemas.get("SupplySummary");
            if (supply == null) return;
            supply.setType(null);
            supply.setTypes(new java.util.LinkedHashSet<>(List.of("object", "null")));
            io.swagger.v3.oas.models.media.Schema<?> instance = schemas.get("SupplyInstance");
            for (var name : List.of("apiProvider", "authentication", "usageType")) {
                io.swagger.v3.oas.models.media.Schema<?> optional = instance.getProperties().get(name);
                optional.setType(null);
                optional.setTypes(new java.util.LinkedHashSet<>(List.of("string", "null")));
            }
        }
    }

    private final ChatChannel channel;
    private final ModelReference reference;
    private final Optional<SupplyDefinitions> definitions;

    private final UserDirectory directory;

    private final java.util.function.Supplier<Optional<SupplySummary>> supply;

    ModelController(ChatChannel channel, UserDirectory directory, Optional<SupplySummary> supply) {
        this(channel, directory, () -> supply, Optional.empty());
    }

    ModelController(ChatChannel channel, UserDirectory directory, java.util.function.Supplier<Optional<SupplySummary>> supply,
                    Optional<SupplyDefinitions> definitions) {
        this(channel, directory, supply, definitions, null);
    }

    ModelController(ChatChannel channel, UserDirectory directory, java.util.function.Supplier<Optional<SupplySummary>> supply,
                    Optional<SupplyDefinitions> definitions, ModelReference reference) {
        this.reference = reference;
        this.definitions = definitions;
        this.supply = supply;
        this.channel = channel;
        this.directory = directory;
    }

    private static void authorize(TaskCaller caller) {
        caller.requirePermission("chat.use");
        caller.requireProject(ChatChannel.PROJECT);
    }

    @Operation(summary = "Read configured LLM models", description = "modelProfiles contains only visible model specifications, with maintained fields overriding the local reference. Display metadata never grants access. Available when XA LLM is enabled and the caller has chat.use and access to the chat Project.")
    @ApiResponse(responseCode = "200", description = "Model catalog")
    @ApiResponse(responseCode = "403", description = "Chat access denied", content = @Content(mediaType = "application/json", schema = @Schema(ref = "#/components/schemas/ApiErrorResponse")))
    @Capability("chat.use")
    @GetMapping("/catalog")
    public Catalog catalog(@Parameter(hidden = true) TaskCaller caller) {
        authorize(caller);
        var live = channel.consumption == null ? null : channel.consumption.catalog();
        boolean video = channel.videoAvailable;
        var capabilities = new LinkedHashMap<String, List<String>>();
        if (live != null) capabilities.putAll(channel.consumption.modelsByProtocol(caller.userId(), live.directory()));
        if (!video) capabilities.remove("seedance");
        var allowed = live == null || caller.allowed("projects.manage", ChatChannel.PROJECT) ? null
                : capabilities.values().stream().flatMap(List::stream).collect(java.util.stream.Collectors.toSet());
        var visible = (live == null ? channel.resources.models() : live.models()).stream()
                 .filter(m -> (allowed == null || allowed.contains(m.modelId()))
                        && (video || live==null || !live.directory().actualModels().get(m.modelId()).video())).toList();
        var models = visible.stream().map(ChatResources.Model::modelId).toList();
        var videos = live == null ? List.<String>of() : models.stream().filter(id ->
                live.directory().actualModels().get(id).video()).toList();
        var text = live == null ? null : java.util.stream.Stream.of("anthropic_messages", "openai_responses")
                .flatMap(protocol -> capabilities.getOrDefault(protocol, List.of()).stream())
                .collect(java.util.stream.Collectors.toSet());
        var playground = visible.stream().filter(m -> !videos.contains(m.modelId())
                        && (text == null || text.contains(m.modelId())))
                .map(ChatResources.Model::modelId).toList();
        var preferred = live == null ? channel.resources.defaultModel() : live.directory().defaultModel();
        var aliases = new LinkedHashMap<String, List<String>>();
        var providers = new LinkedHashMap<String, String>();
        var modelNames = new LinkedHashMap<String, String>();
        var providerNames = new LinkedHashMap<String, String>();
        var profiles = new LinkedHashMap<String, ModelProfile>();
        var definitionsView = live == null ? definitions.map(SupplyDefinitions::presentation).orElse(null) : live.directory();
        for (var m : visible) {
            if (!m.aliases().isEmpty()) aliases.put(m.modelId(), m.aliases());
            var provider = definitionsView == null ? m.modelProvider() : definitionsView.provider(m);
            if (provider != null) providers.put(m.modelId(), provider);
            if (definitionsView != null) {
                var model = definitionsView.actualModels().get(m.modelId());
                if (model != null && model.displayName() != null) modelNames.put(m.modelId(), model.displayName());
                if (model != null) {
                    var profile = model.video() || reference == null ? model.profile() : reference.profile(provider,m.modelId(),model.profile());
                    if (profile != null) profiles.put(m.modelId(),profile);
                }
                if (provider != null && definitionsView.modelProviders().containsKey(provider))
                    providerNames.put(provider, definitionsView.modelProviders().get(provider).displayName());
            }
        }
        var desktopAliases = new LinkedHashMap<String, List<String>>();
        if (channel.consumption != null && definitionsView != null) {
            definitionsView.desktopMappings().forEach((maker, mapping) -> {
                if (mapping.enabled()) mapping.models().forEach((name, id) -> {
                    if (maker.equals(providers.get(id)))
                        desktopAliases.computeIfAbsent(id, ignored -> new ArrayList<>()).add(name);
                });
            });
        }
        boolean create = directory.canCreateMember(caller);
        return new Catalog(true, models, playground, models.contains(preferred) ? preferred :
                playground.stream().findFirst().orElseGet(() -> models.stream().filter(id -> !videos.contains(id)).findFirst().orElse("")), aliases, providers, modelNames, profiles, providerNames,
                create, channel.consumption != null, channel.consumption != null, desktopAliases, videos, video, capabilities);
    }

    @Operation(summary = "List authorized Messages models and their exact aliases",
            description = "Declaration order. No Worker availability check. Unknown release dates use the Unix epoch.")
    @ApiResponse(responseCode = "200", description = "Authorized model list")
    @ApiResponse(responseCode = "400", description = "Invalid pagination",
            content = @Content(mediaType = "application/json", schema = @Schema(implementation = DiscoveryError.class)))
    @ApiResponse(responseCode = "403", description = "Chat access denied", content = @Content(mediaType = "application/json", schema = @Schema(ref = "#/components/schemas/ApiErrorResponse")))
    @Capability("chat.use")
    @ApiResponse(responseCode = "503", description = "Consumption or definition storage unavailable")
    @GetMapping("/v1/models")
    public ModelPage models(@Parameter(hidden = true) TaskCaller caller, HttpServletRequest request,
                            HttpServletResponse response, @RequestParam(defaultValue = "20") int limit,
                            @RequestParam(name = "after_id", required = false) String after,
                            @RequestParam(name = "before_id", required = false) String before) {
        return discover(caller, request, response, limit, after, before, null);
    }

    @Operation(summary = "Discover authorized Desktop names for one model provider",
            description = "Personal Bearer key only. Desktop mapping order. No Worker availability check. Unknown release dates use the Unix epoch.")
    @ApiResponse(responseCode = "200", description = "Authorized model list")
    @ApiResponse(responseCode = "400", description = "Invalid pagination",
            content = @Content(mediaType = "application/json", schema = @Schema(implementation = DiscoveryError.class)))
    @ApiResponse(responseCode = "403", description = "Chat access denied", content = @Content(mediaType = "application/json", schema = @Schema(ref = "#/components/schemas/ApiErrorResponse")))
    @Capability("chat.use")
    @ApiResponse(responseCode = "503", description = "Consumption or definition storage unavailable")
    @ApiResponse(responseCode = "404", description = "Desktop mapping disabled")
    @GetMapping("/desktop/{modelProvider:[a-zA-Z0-9_-]{1,64}}/v1/models")
    public ModelPage desktopModels(@PathVariable String modelProvider, @Parameter(hidden = true) TaskCaller caller, HttpServletRequest request,
                            HttpServletResponse response, @RequestParam(defaultValue = "20") int limit,
                            @RequestParam(name = "after_id", required = false) String after,
                            @RequestParam(name = "before_id", required = false) String before) {
        return discover(caller, request, response, limit, after, before, modelProvider);
    }

    private ModelPage discover(TaskCaller caller, HttpServletRequest request, HttpServletResponse response,
                               int limit, String after, String before, String maker) {
        response.setHeader("Cache-Control", "no-store");
        authorize(caller);
        var scope = ConsumptionController.resolve(channel.consumption, caller, request, false, null);
        if (limit < 1 || limit > 1000 || after != null && before != null)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var entries = new ArrayList<ModelInfo>();
        if (maker == null) {
            for (var model : scope.catalog().models()) {
                if (!ClientModels.allows(model, scope)) continue;
                entries.add(ModelInfo.named(model.modelId(), model.modelId()));
                for (String alias : model.aliases()) entries.add(ModelInfo.named(alias, model.modelId()));
            }
        } else {
            var mappings = ClientModels.desktop(scope, maker);
            for (var name : mappings.keySet()) {
                var target = ClientModels.resolve(scope, mappings, name);
                if (ClientModels.allows(target, scope))
                    entries.add(ModelInfo.named(name, target.modelId()));
            }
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

    @io.swagger.v3.oas.annotations.Hidden
    @ExceptionHandler(com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure.class)
    org.springframework.http.ResponseEntity<DiscoveryError> denied(com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure failure) {
        var result = org.springframework.http.ResponseEntity.status(failure.status).header("Cache-Control", "no-store");
        if ("key_paused".equals(failure.reason) || "key_expired".equals(failure.reason))
            result.header("X-XA-Access-Reason", failure.reason);
        return result
                .body(new DiscoveryError("error", Map.of("type", failure.status == 403 ? "permission_error" : failure.status == 404 ? "not_found_error" : "api_error",
                        "message", failure.status == 403 ? "Personal key required" : failure.status == 404 ? "Desktop unavailable" : "Consumption unavailable")));
    }

    public record DiscoveryError(String type, Map<String, String> error) {}

    @io.swagger.v3.oas.annotations.Hidden // Documented only on the paginated operation.
    @ExceptionHandler({ResponseStatusException.class, org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class})
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    DiscoveryError invalidPage() {
        return new DiscoveryError("error", Map.of("type", "invalid_request_error", "message", "Invalid model pagination"));
    }

    @Operation(summary = "Inspect the active XA LLM resource declaration",
            description = "Requires chat.use, the chat Project and project or runtime observation. include=lifecycle reads the local maintenance snapshot. include=supply additionally requires project management. No Task preparation or Worker sampling.")
    @ApiResponse(responseCode = "400", description = "Invalid include", content = @Content(mediaType = "application/json", schema = @Schema(ref = "#/components/schemas/ApiErrorResponse")))
    @ApiResponse(responseCode = "200", description = "Configured selection and refill targets")
    @ApiResponse(responseCode = "403", description = "Resource inspection denied", content = @Content(mediaType = "application/json", schema = @Schema(ref = "#/components/schemas/ApiErrorResponse")))
    @Capability({"runtime.view","projects.observe"})
    @GetMapping("/configuration")
    public Configuration configuration(@Parameter(hidden = true) TaskCaller caller,
            @Parameter(schema = @Schema(allowableValues = {"supply", "lifecycle"}))
            @RequestParam(name = "include", required = false) String include, HttpServletResponse response) {
        authorize(caller);
        if (!caller.hasPermission("runtime.view")) caller.require("projects.observe",ChatChannel.PROJECT);
        if (include != null) {
            response.setHeader("Cache-Control", "no-store");
            if (!"supply".equals(include) && !"lifecycle".equals(include))
                throw new ServerException(ServerErrorCode.INVALID_TASK_DATA_REQUEST, "llm.configuration", null, null);
            if ("supply".equals(include)) caller.require("projects.manage", ChatChannel.PROJECT);
        }
        var r = channel.resources;
        var current = channel.consumption == null ? null : channel.consumption.catalog();
        var views = (current == null ? r.models() : current.models()).stream().map(m -> new ModelView(
                m.modelId(), m.queryFunction(), m.target(), false, true, m.aliases(), m.modelProvider(), null)).toList();
        return new Configuration(r.projectId(), r.workerGroupId(), r.eventCode(),
                current == null ? r.defaultModel() : current.directory().defaultModel(), r.poolName(),
                r.candidateCount(), r.maxActiveSessions(), r.maxRequestBytes(), r.maxInflightInputBytes(),
                r.executionLeaseMillis(), channel.providerAffinity, views,
                "supply".equals(include) ? supply.get() : null,
                "lifecycle".equals(include) ? channel.lifecycle() : null);
    }
}
