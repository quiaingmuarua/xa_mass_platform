package com.xa.mass.shortsse;

import com.xa.mass.server.api.ApiTags;
import com.xa.mass.server.api.TaskCallerHttpConfiguration.Capability;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.worker.javase.MagpieCatalog;
import com.xa.mass.worker.javase.Consumption;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost;
import com.xa.mass.worker.javase.QuotaSettings;
import com.xa.mass.worker.javase.SupplyDefinitions;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@Tag(name = ApiTags.TASKS)
@RestController
@RequestMapping("/api/v1/llm/supply")
@ApiResponse(responseCode = "400", description = "Invalid supply input")
@ApiResponse(responseCode = "404", description = "Online management disabled or instance missing")
@ApiResponse(responseCode = "409", description = "Revision, identity or activity conflict")
@ApiResponse(responseCode = "503", description = "Storage or installation unavailable")
public final class SupplyController {
    private static final String ADMIN = "Managed built-in Host only. Requires platform admin, chat.use, chat Project and runtime.view. Never retry a write or verification automatically.";
    private static final int MAX_BYTES = 131072;
    private final Optional<ManagedBuiltInChatHost> host;
    private final ChatResources resources;
    private final Consumption consumption;
    private final Optional<SupplyDefinitions> definitions;

    SupplyController(Optional<ManagedBuiltInChatHost> host, ChatResources resources) {
        this(host, resources, Optional.empty());
    }

    SupplyController(Optional<ManagedBuiltInChatHost> host, ChatResources resources,
                     Optional<SupplyDefinitions> definitions) {
        this(host, resources, definitions, null);
    }

    SupplyController(Optional<ManagedBuiltInChatHost> host, ChatResources resources,
                     Optional<SupplyDefinitions> definitions, Consumption consumption) {
        this.consumption = consumption;
        this.definitions = definitions;
        this.host = host;
        this.resources = resources;
    }

    public record CreateChannel(long revision, String id, String endpoint, String authentication,
                                Map<String, String> modelMapping) {
        @Override public String toString() { return "CreateChannel[redacted]"; }
    }
    public record CreateInstance(long revision, String id, String apiProvider, String usageType,
                                 @Schema(accessMode = Schema.AccessMode.WRITE_ONLY) String apiKey,
                                 List<String> models, int maxParallel, QuotaSettings quota) {
        @Override public String toString() { return "CreateInstance[redacted]"; }
    }
    public record ConfigureInstance(long revision, String usageType, List<String> models, Integer maxParallel,
                                    @Schema(accessMode = Schema.AccessMode.WRITE_ONLY) String apiKey, QuotaSettings quota,
                                    @Schema(accessMode = Schema.AccessMode.WRITE_ONLY) String confirmation) {
        @Override public String toString() { return "ConfigureInstance[redacted]"; }
    }
    public record VerifyInstance(long revision, String model) {}
    public record SupplyRevision(long revision) {}
    public record SupplyError(String code) {}

    static void authorize(TaskCaller caller, HttpServletRequest request, HttpServletResponse response) {
        consumer(caller, request, response);
        caller.requirePermission("runtime.view");
        caller.requireAdmin();
    }

    static void consumer(TaskCaller caller, HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        caller.requirePermission("chat.use");
        caller.requireProject(ChatChannel.PROJECT);
        if (request.getQueryString() != null && !("GET".equals(request.getMethod())
                && "/api/v1/llm/supply/hosts".equals(request.getRequestURI())
                && request.getQueryString().matches("workerId=[a-f0-9-]{36}")))
            throw new Failure(400, "invalid_request");
        secureOrigin(request);
    }

    static void secureOrigin(HttpServletRequest request) {
        boolean proxy = Set.of("127.0.0.1", "0:0:0:0:0:0:0:1", "::1").contains(request.getRemoteAddr())
                && "https".equals(request.getHeader("X-Forwarded-Proto"));
        if (!request.isSecure() && !proxy || "cross-site".equalsIgnoreCase(request.getHeader("Sec-Fetch-Site")))
            throw new Failure(403, "secure_origin_required");
    }

    private ManagedBuiltInChatHost managed() {
        return host.orElseThrow(() -> new Failure(404, "not_managed"));
    }

    private SupplyDefinitions definitions() {
        return definitions.orElseThrow(() -> new Failure(404, "definitions_disabled"));
    }

    @GetMapping
    @Capability("runtime.view")
    @Operation(summary = "Inspect managed built-in supply", description = ADMIN)
    public ManagedBuiltInChatHost.View supply(@Parameter(hidden = true) TaskCaller caller, HttpServletRequest request, HttpServletResponse response) {
        authorize(caller, request, response);
        return managed().view();
    }

    private ResponseEntity<?> execute(TaskCaller caller, HttpServletRequest request, HttpServletResponse response,
                                      ManagedBuiltInChatHost.Operation op, String id) {
        authorize(caller, request, response);
        var managed = managed();
        try {
            var input = input(request);
            if (op == ManagedBuiltInChatHost.Operation.VERIFY && definitions.map(d -> d.catalog().models()).orElseGet(resources::models).stream().noneMatch(model ->
                    model.modelId().equals(input.get("model")) && !model.codingOnly()))
                throw new Failure(403, "model_denied");
            if (op == ManagedBuiltInChatHost.Operation.REFERENCE || op == ManagedBuiltInChatHost.Operation.LINK ||
                    op == ManagedBuiltInChatHost.Operation.ADOPT)
                return ResponseEntity.status(op == ManagedBuiltInChatHost.Operation.REFERENCE ? 201 : 200)
                        .body(managed.apply(op, id, input, definitions()));
            Object result = managed.apply(op, id, input);
            int status = op == ManagedBuiltInChatHost.Operation.CHANNEL || op == ManagedBuiltInChatHost.Operation.CREATE ? 201 : 200;
            if (op == ManagedBuiltInChatHost.Operation.DISABLE && result instanceof ManagedBuiltInChatHost.View view
                    && view.providers().get(id).state().equals("draining")) status = 202;
            return ResponseEntity.status(status).body(result);
        } catch (IllegalArgumentException | IOException invalid) {
            throw new Failure(400, "invalid_supply");
        }
    }

    static Map<String, Object> input(HttpServletRequest request) throws IOException {
        byte[] bytes = request.getInputStream().readNBytes(MAX_BYTES + 1);
        if (bytes.length > MAX_BYTES) throw new Failure(400, "request_too_large");
        return ManagedBuiltInChatHost.parse(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString());
    }

    private static final String DEFINITION_ACCESS = "Independent XA LLM definitions. Requires platform admin, chat.use, chat Project and runtime.view over HTTPS.";
    public record DefineMaker(long revision, String operation, String id, String displayName) {}
    public record DefineModel(long revision, String operation, String id, String displayName, String modelProvider,
                              Boolean codingOnly, java.util.List<String> aliases, Boolean defaultModel) {}
    public record DefineChannel(long revision, String operation, String id, String displayName, String addressMode,
                                String endpoint, String authentication, Map<String,String> modelMapping, String confirmation) {
        @Override public String toString() { return "DefineChannel[redacted]"; }
    }
    public record ChannelReference(long revision, String id, String definitionId, long definitionRevision,
            @Schema(description = "Required only for a Host-addressed channel. Cannot override a fixed target.") String endpoint) {
        @Override public String toString() { return "ChannelReference[redacted]"; }
    }
    public record ChannelLink(long revision, String definitionId, long definitionRevision) {}
    public record ChannelAdoption(long revision, String definitionId, long currentDefinitionRevision,
                                  long definitionRevision, Map<String, List<String>> modelsByProvider) {}

    public record DesktopChange(long revision, boolean enabled, Map<String, String> models, boolean confirmChange) {}

    @Capability("runtime.view")
    @PostMapping(value = "/definitions/desktop/{modelProvider:[a-zA-Z0-9_-]{1,64}}", consumes = "application/json")
    @Operation(summary = "Replace the ordered Desktop mappings for one model provider", description = DEFINITION_ACCESS,
            requestBody = @RequestBody(required = true, content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = DesktopChange.class))))
    @ApiResponse(responseCode = "200", description = "Updated global definitions")
    public SupplyDefinitions.Directory desktop(@Parameter(hidden = true) TaskCaller caller,
            @PathVariable String modelProvider, HttpServletRequest request, HttpServletResponse response) {
        authorize(caller, request, response);
        try {
            return definitions().desktop(modelProvider, input(request));
        } catch (IllegalArgumentException | IOException invalid) {
            throw new Failure(400, "invalid_desktop_mapping");
        }
    }

    @GetMapping("/definitions")
    @Capability("runtime.view")
    @Operation(summary = "Inspect XA LLM global definitions", description = DEFINITION_ACCESS)
    public SupplyDefinitions.Directory directory(@Parameter(hidden = true) TaskCaller caller,
            HttpServletRequest request, HttpServletResponse response) {
        authorize(caller, request, response);
        return definitions().read();
    }

    private ResponseEntity<SupplyDefinitions.Directory> define(TaskCaller caller, HttpServletRequest request,
            HttpServletResponse response, SupplyDefinitions.Kind kind) {
        authorize(caller, request, response);
        var directory = definitions();
        try {
            var input = input(request);
            var changed = kind == SupplyDefinitions.Kind.CHANNEL && "update".equals(input.get("operation"))
                    && consumption != null ? consumption.extend(input) : directory.change(kind, input);
            return ResponseEntity.status("create".equals(input.get("operation")) ? 201 : 200).body(changed);
        } catch (IllegalArgumentException | IOException invalid) {
            throw new Failure(400, "invalid_definition");
        }
    }

    @io.swagger.v3.oas.annotations.Hidden
    @ExceptionHandler(Failure.class)
    ResponseEntity<SupplyError> failure(Failure error) {
        return ResponseEntity.status(error.status).header("Cache-Control", "no-store").body(new SupplyError(error.reason));
    }

    public record MagpieDiscovery(String gatewayUrl, @Schema(accessMode = Schema.AccessMode.WRITE_ONLY) String apiKey,
                                  @Schema(allowableValues = {"fixed","host"}, defaultValue = "fixed") String addressMode) {
        @Override public String toString() { return "MagpieDiscovery[redacted]"; }
    }

    @Capability("runtime.view")
    @PostMapping(value = "/magpie/discover", consumes = "application/json")
    @Operation(summary = "Preview Magpie channels and chat models without saving credentials or starting inference",
            description = ADMIN + " Requires global definitions. Reads /v1/models once on the confirmed origin under the Host network policy.",
            requestBody = @RequestBody(required = true, content = @Content(schema = @Schema(implementation = MagpieDiscovery.class))))
    @ApiResponse(responseCode = "200", description = "Filtered model catalog",
            content = @Content(schema = @Schema(implementation = MagpieCatalog.class)))
    @ApiResponse(responseCode = "502", description = "Gateway refused discovery or returned an unusable catalog")
    @ApiResponse(responseCode = "504", description = "Gateway discovery timed out")
    public MagpieCatalog discover(@Parameter(hidden = true) TaskCaller caller,
                                  HttpServletRequest request, HttpServletResponse response) {
        authorize(caller, request, response);
        var managed = managed();
        definitions().read();
        try {
            return managed.discoverMagpie(input(request));
        } catch (IllegalArgumentException | IOException invalid) {
            throw new Failure(400, "invalid_supply");
        }
    }

    @Capability("runtime.view")
    @PostMapping(value = "/channels", consumes = "application/json")
    @Operation(summary = "Create managed channel", description = ADMIN,
            requestBody = @RequestBody(required = true, content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = CreateChannel.class))))
    @ApiResponse(responseCode = "201", description = "Local operation result",
            content = @Content(schema = @Schema(implementation = ManagedBuiltInChatHost.View.class)))
    public ResponseEntity<?> createChannel(@Parameter(hidden = true) TaskCaller caller,
            HttpServletRequest request, HttpServletResponse response) {
        return execute(caller, request, response, ManagedBuiltInChatHost.Operation.CHANNEL, null);
    }

    @Capability("runtime.view")
    @PostMapping(value = "/instances", consumes = "application/json")
    @Operation(summary = "Create managed instance", description = ADMIN,
            requestBody = @RequestBody(required = true, content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = CreateInstance.class))))
    @ApiResponse(responseCode = "201", description = "Local operation result",
            content = @Content(schema = @Schema(implementation = ManagedBuiltInChatHost.View.class)))
    public ResponseEntity<?> createInstance(@Parameter(hidden = true) TaskCaller caller,
            HttpServletRequest request, HttpServletResponse response) {
        return execute(caller, request, response, ManagedBuiltInChatHost.Operation.CREATE, null);
    }

    public record RetireInstance(long revision, String confirmation) {}

    @Capability("runtime.view")
    @PostMapping(value = "/channels/{id}/remove", consumes = "application/json")
    @Operation(summary = "Remove an empty managed Host channel reference", description = ADMIN
            + " Confirm the local ID. Even disabled accounts must be removed first. The global API Provider remains.",
            requestBody = @RequestBody(required = true, content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = RetireInstance.class))))
    @ApiResponse(responseCode = "200", description = "Local operation result",
            content = @Content(schema = @Schema(implementation = ManagedBuiltInChatHost.View.class)))
    public ResponseEntity<?> removeChannel(@Parameter(hidden = true) TaskCaller caller,
            @PathVariable String id, HttpServletRequest request, HttpServletResponse response) {
        return execute(caller, request, response, ManagedBuiltInChatHost.Operation.REMOVE_CHANNEL, id);
    }

    @Capability("runtime.view")
    @PostMapping(value = "/instances/{id}/retire", consumes = "application/json")
    @Operation(summary = "Permanently retire a stopped, drained managed instance", description = ADMIN,
            requestBody = @RequestBody(required = true, content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = RetireInstance.class))))
    @ApiResponse(responseCode = "200", description = "Local operation result",
            content = @Content(schema = @Schema(implementation = ManagedBuiltInChatHost.View.class)))
    public ResponseEntity<?> retireInstance(@Parameter(hidden = true) TaskCaller caller,
            @PathVariable String id, HttpServletRequest request, HttpServletResponse response) {
        return execute(caller, request, response, ManagedBuiltInChatHost.Operation.RETIRE, id);
    }

    @Capability("runtime.view")
    @PostMapping(value = "/instances/{id}/configure", consumes = "application/json")
    @Operation(summary = "Configure an instance. Strict deployments accept only one operation per revision (capacity, original-target key rotation or quota).", description = ADMIN,
            requestBody = @RequestBody(required = true, content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = ConfigureInstance.class))))
    @ApiResponse(responseCode = "200", description = "Local operation result",
            content = @Content(schema = @Schema(implementation = ManagedBuiltInChatHost.View.class)))
    public ResponseEntity<?> configureInstance(@Parameter(hidden = true) TaskCaller caller,
            @PathVariable String id, HttpServletRequest request, HttpServletResponse response) {
        return execute(caller, request, response, ManagedBuiltInChatHost.Operation.CONFIGURE, id);
    }

    @Capability("runtime.view")
    @PostMapping(value = "/instances/{id}/enable", consumes = "application/json")
    @Operation(summary = "Enable managed instance", description = ADMIN,
            requestBody = @RequestBody(required = true, content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = SupplyRevision.class))))
    @ApiResponse(responseCode = "200", description = "Local operation result",
            content = @Content(schema = @Schema(implementation = ManagedBuiltInChatHost.View.class)))
    public ResponseEntity<?> enableInstance(@Parameter(hidden = true) TaskCaller caller,
            @PathVariable String id, HttpServletRequest request, HttpServletResponse response) {
        return execute(caller, request, response, ManagedBuiltInChatHost.Operation.ENABLE, id);
    }

    @Capability("runtime.view")
    @PostMapping(value = "/instances/{id}/disable", consumes = "application/json")
    @Operation(summary = "Disable managed instance", description = ADMIN,
            requestBody = @RequestBody(required = true, content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = SupplyRevision.class))))
    @ApiResponse(responseCode = "200", description = "Local operation result",
            content = @Content(schema = @Schema(implementation = ManagedBuiltInChatHost.View.class)))
    @ApiResponse(responseCode = "202", description = "Draining current executions")
    public ResponseEntity<?> disableInstance(@Parameter(hidden = true) TaskCaller caller,
            @PathVariable String id, HttpServletRequest request, HttpServletResponse response) {
        return execute(caller, request, response, ManagedBuiltInChatHost.Operation.DISABLE, id);
    }

    @Capability("runtime.view")
    @PostMapping(value = "/instances/{id}/verify", consumes = "application/json")
    @Operation(summary = "Verify managed instance", description = ADMIN,
            requestBody = @RequestBody(required = true, content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = VerifyInstance.class))))
    @ApiResponse(responseCode = "200", description = "Local operation result",
            content = @Content(schema = @Schema(implementation = ManagedBuiltInChatHost.Verification.class)))
    public ResponseEntity<?> verifyInstance(@Parameter(hidden = true) TaskCaller caller,
            @PathVariable String id, HttpServletRequest request, HttpServletResponse response) {
        return execute(caller, request, response, ManagedBuiltInChatHost.Operation.VERIFY, id);
    }

    @Capability("runtime.view")
    @PostMapping(value = "/definitions/model-providers", consumes = "application/json")
    @Operation(summary = "Create or edit model provider", description = DEFINITION_ACCESS,
            requestBody = @RequestBody(required = true, content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = DefineMaker.class))))
    @ApiResponse(responseCode = "200", description = "Saved configuration",
            content = @Content(schema = @Schema(implementation = SupplyDefinitions.Directory.class)))
    @ApiResponse(responseCode = "201", description = "Saved configuration",
            content = @Content(schema = @Schema(implementation = SupplyDefinitions.Directory.class)))
    public ResponseEntity<SupplyDefinitions.Directory> defineMaker(@Parameter(hidden = true) TaskCaller caller,
            HttpServletRequest request, HttpServletResponse response) {
        return define(caller, request, response, SupplyDefinitions.Kind.MAKER);
    }

    @Capability("runtime.view")
    @PostMapping(value = "/definitions/models", consumes = "application/json")
    @Operation(summary = "Create, edit or delete an actual model", description = DEFINITION_ACCESS
            + " To delete, send only revision, id and operation=delete. Channel and Desktop references block deletion. Native aliases and default selection are removed with the model.",
            requestBody = @RequestBody(required = true, content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = DefineModel.class))))
    @ApiResponse(responseCode = "200", description = "Saved configuration",
            content = @Content(schema = @Schema(implementation = SupplyDefinitions.Directory.class)))
    @ApiResponse(responseCode = "201", description = "Saved configuration",
            content = @Content(schema = @Schema(implementation = SupplyDefinitions.Directory.class)))
    public ResponseEntity<SupplyDefinitions.Directory> defineModel(@Parameter(hidden = true) TaskCaller caller,
            HttpServletRequest request, HttpServletResponse response) {
        return define(caller, request, response, SupplyDefinitions.Kind.MODEL);
    }

    @Capability("runtime.view")
    @PostMapping(value = "/definitions/channels/review", consumes = "application/json")
    @Operation(summary = "Review new models granted to whole-channel groups and existing keys",
            description = DEFINITION_ACCESS, requestBody = @RequestBody(required = true, content = @Content(
                    mediaType = "application/json", schema = @Schema(implementation = DefineChannel.class))))
    public Consumption.Expansion reviewChannel(@Parameter(hidden = true) TaskCaller caller,
            HttpServletRequest request, HttpServletResponse response) {
        authorize(caller, request, response);
        if (consumption == null) return new Consumption.Expansion(List.of(), Set.of(), 0, 0, "");
        try {
            return consumption.expansion(input(request));
        } catch (IllegalArgumentException | IOException invalid) {
            throw new Failure(400, "invalid_definition");
        }
    }

    @Capability("runtime.view")
    @PostMapping(value = "/definitions/channels", consumes = "application/json")
    @Operation(summary = "Create or edit API provider", description = DEFINITION_ACCESS,
            requestBody = @RequestBody(required = true, content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = DefineChannel.class))))
    @ApiResponse(responseCode = "200", description = "Saved configuration",
            content = @Content(schema = @Schema(implementation = SupplyDefinitions.Directory.class)))
    @ApiResponse(responseCode = "201", description = "Saved configuration",
            content = @Content(schema = @Schema(implementation = SupplyDefinitions.Directory.class)))
    public ResponseEntity<SupplyDefinitions.Directory> defineChannel(@Parameter(hidden = true) TaskCaller caller,
            HttpServletRequest request, HttpServletResponse response) {
        return define(caller, request, response, SupplyDefinitions.Kind.CHANNEL);
    }

    @Capability("runtime.view")
    @PostMapping(value = "/channels/reference", consumes = "application/json")
    @Operation(summary = "Install a channel definition on this Host", description = ADMIN,
            requestBody = @RequestBody(required = true, content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = ChannelReference.class))))
    @ApiResponse(responseCode = "201", description = "Saved configuration",
            content = @Content(schema = @Schema(implementation = ManagedBuiltInChatHost.View.class)))
    public ResponseEntity<?> channelReference(@Parameter(hidden = true) TaskCaller caller,
            HttpServletRequest request, HttpServletResponse response) {
        return execute(caller, request, response, ManagedBuiltInChatHost.Operation.REFERENCE, null);
    }

    @Capability("runtime.view")
    @PostMapping(value = "/channels/{id}/link", consumes = "application/json")
    @Operation(summary = "Link identical local channel", description = ADMIN,
            requestBody = @RequestBody(required = true, content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = ChannelLink.class))))
    @ApiResponse(responseCode = "200", description = "Saved configuration",
            content = @Content(schema = @Schema(implementation = ManagedBuiltInChatHost.View.class)))
    public ResponseEntity<?> channelLink(@Parameter(hidden = true) TaskCaller caller,
            @PathVariable String id, HttpServletRequest request, HttpServletResponse response) {
        return execute(caller, request, response, ManagedBuiltInChatHost.Operation.LINK, id);
    }

    @Capability("runtime.view")
    @PostMapping(value = "/channels/{id}/adopt", consumes = "application/json")
    @Operation(summary = "Adopt mapping and model subsets while stopped", description = ADMIN,
            requestBody = @RequestBody(required = true, content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = ChannelAdoption.class))))
    @ApiResponse(responseCode = "200", description = "Saved configuration",
            content = @Content(schema = @Schema(implementation = ManagedBuiltInChatHost.View.class)))
    public ResponseEntity<?> channelAdoption(@Parameter(hidden = true) TaskCaller caller,
            @PathVariable String id, HttpServletRequest request, HttpServletResponse response) {
        return execute(caller, request, response, ManagedBuiltInChatHost.Operation.ADOPT, id);
    }
}
