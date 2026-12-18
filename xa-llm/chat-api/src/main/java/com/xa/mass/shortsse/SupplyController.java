package com.xa.mass.shortsse;

import com.xa.mass.server.api.ApiTags;
import com.xa.mass.server.api.TaskCallerHttpConfiguration.Capability;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost;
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

    SupplyController(Optional<ManagedBuiltInChatHost> host, ChatResources resources) {
        this.host = host;
        this.resources = resources;
    }

    public record CreateChannel(long revision, String id, String endpoint, String authentication,
                                Map<String, String> modelMapping) {
        @Override public String toString() { return "CreateChannel[redacted]"; }
    }
    public record CreateInstance(long revision, String id, String apiProvider, String usageType,
                                 @Schema(accessMode = Schema.AccessMode.WRITE_ONLY) String apiKey,
                                 List<String> models, int maxParallel) {
        @Override public String toString() { return "CreateInstance[redacted]"; }
    }
    public record ConfigureInstance(long revision, String usageType, List<String> models, Integer maxParallel,
                                    @Schema(accessMode = Schema.AccessMode.WRITE_ONLY) String apiKey) {
        @Override public String toString() { return "ConfigureInstance[redacted]"; }
    }
    public record VerifyInstance(long revision, String model) {}
    public record SupplyRevision(long revision) {}
    public record SupplyError(String code) {}

    private ManagedBuiltInChatHost authorize(TaskCaller caller, HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        caller.requirePermission("chat.use");
        caller.requireProject(ChatChannel.PROJECT);
        caller.requirePermission("runtime.view");
        caller.requireAdmin();
        if (host.isEmpty()) throw new Failure(404, "not_managed");
        if (request.getQueryString() != null) throw new Failure(400, "invalid_request");
        boolean proxy = Set.of("127.0.0.1", "0:0:0:0:0:0:0:1", "::1").contains(request.getRemoteAddr())
                && "https".equals(request.getHeader("X-Forwarded-Proto"));
        if (!request.isSecure() && !proxy || "cross-site".equalsIgnoreCase(request.getHeader("Sec-Fetch-Site")))
            throw new Failure(403, "secure_origin_required");
        return host.get();
    }

    @GetMapping
    @Capability("runtime.view")
    @Operation(summary = "Inspect managed built-in supply", description = ADMIN)
    public ManagedBuiltInChatHost.View supply(@Parameter(hidden = true) TaskCaller caller, HttpServletRequest request, HttpServletResponse response) {
        return authorize(caller, request, response).view();
    }

    private ResponseEntity<?> execute(TaskCaller caller, HttpServletRequest request, HttpServletResponse response,
                                      ManagedBuiltInChatHost.Operation op, String id) {
        var managed = authorize(caller, request, response);
        try {
            byte[] bytes = request.getInputStream().readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) throw new Failure(400, "request_too_large");
            var input = ManagedBuiltInChatHost.parse(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString());
            if (op == ManagedBuiltInChatHost.Operation.VERIFY && resources.models().stream().noneMatch(model ->
                    model.modelId().equals(input.get("model")) && model.allows(caller.userId()) && !model.codingOnly()))
                throw new Failure(403, "model_denied");
            Object result = managed.apply(op, id, input);
            int status = op == ManagedBuiltInChatHost.Operation.CHANNEL || op == ManagedBuiltInChatHost.Operation.CREATE ? 201 : 200;
            if (op == ManagedBuiltInChatHost.Operation.DISABLE && result instanceof ManagedBuiltInChatHost.View view
                    && view.providers().get(id).state().equals("draining")) status = 202;
            return ResponseEntity.status(status).body(result);
        } catch (IllegalArgumentException | IOException invalid) {
            throw new Failure(400, "invalid_supply");
        }
    }

    @io.swagger.v3.oas.annotations.Hidden
    @ExceptionHandler(Failure.class)
    ResponseEntity<SupplyError> failure(Failure error) {
        return ResponseEntity.status(error.status).header("Cache-Control", "no-store").body(new SupplyError(error.reason));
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

    @Capability("runtime.view")
    @PostMapping(value = "/instances/{id}/configure", consumes = "application/json")
    @Operation(summary = "Configure managed instance", description = ADMIN,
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
}
