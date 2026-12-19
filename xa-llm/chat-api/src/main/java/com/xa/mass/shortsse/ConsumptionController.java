package com.xa.mass.shortsse;

import com.xa.mass.server.api.ApiTags;
import com.xa.mass.server.api.TaskCallerHttpConfiguration.Capability;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.worker.javase.Consumption;
import com.xa.mass.worker.javase.Consumption.*;
import com.xa.mass.server.api.AccessKeyFilter;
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
import java.util.*;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@Tag(name = ApiTags.TASKS)
@RestController
@RequestMapping("/api/v1/llm")
@ApiResponse(responseCode = "400", description = "Invalid request")
@ApiResponse(responseCode = "403", description = "Access denied")
@ApiResponse(responseCode = "404", description = "Feature disabled or unknown resource")
@ApiResponse(responseCode = "409", description = "Revision or identity conflict")
@ApiResponse(responseCode = "503", description = "Protected storage unavailable")
public final class ConsumptionController {
    static final String SELECTOR = "X-XA-Consumption-Key-Id";
    private final Consumption consumption;

    ConsumptionController(Consumption consumption) { this.consumption = consumption; }

    static Scope resolve(Consumption consumption, TaskCaller caller, HttpServletRequest request, boolean playground) {
        var selectors = Collections.list(request.getHeaders(SELECTOR));
        String id = (String) request.getAttribute(AccessKeyFilter.APPLICATION_KEY);
        if (playground) {
            if (consumption == null || id != null || selectors.size() != 1) throw new Failure(403, "key_required");
            id = selectors.getFirst();
        } else if (!selectors.isEmpty()) throw new Failure(403, "unexpected_selector");
        if (consumption == null) return null;
        if (id == null || request.getHeader("x-api-key") != null) throw new Failure(403, "key_required");
        return consumption.scope(caller.userId(), id);
    }

    private Consumption enabled() {
        if (consumption == null) throw new Failure(404, "consumption_disabled");
        return consumption;
    }

    @ExceptionHandler(Failure.class)
    ResponseEntity<SupplyController.SupplyError> failure(Failure failure) {
        return ResponseEntity.status(failure.status).header("Cache-Control", "no-store")
                .body(new SupplyController.SupplyError(failure.reason));
    }

    @ExceptionHandler({IllegalArgumentException.class, IOException.class})
    ResponseEntity<SupplyController.SupplyError> invalid() { return failure(new Failure(400, "invalid_request")); }

    public record KeyForm(String name, Map<String, String> assignments) {}
    public record KeyChange(long revision, String name, Map<String, String> assignments) {}
    public record ApprovalChange(long revision, String providerUserId, String hostKey, String apiProvider, String definitionId) {}

    @Capability("chat.use")
    @GetMapping("/consumption")
    @Operation(summary = "List granted global channels and eligible model to maker mappings", description = "chat.use and chat Project over HTTPS.")
    @ApiResponse(responseCode = "200", description = "Success")
    public Map<String, Channel> channels(@Parameter(hidden = true) TaskCaller caller,
            HttpServletRequest request, HttpServletResponse response) {
        SupplyController.consumer(caller, request, response);
        return enabled().channels(caller.userId());
    }

    @Capability("chat.use")
    @GetMapping("/keys")
    @Operation(summary = "List own personal keys without secrets", description = "chat.use and chat Project over HTTPS.")
    @ApiResponse(responseCode = "200", description = "Success")
    public List<PersonalKey> keys(@Parameter(hidden = true) TaskCaller caller,
            HttpServletRequest request, HttpServletResponse response) {
        SupplyController.consumer(caller, request, response);
        return enabled().keys(caller.userId());
    }

    @Capability("chat.use")
    @PostMapping(value = "/keys", consumes = "application/json")
    @Operation(summary = "Issue a personal key. Save the token now. It cannot be retrieved again.", description = "chat.use and chat Project over HTTPS.",
            requestBody = @RequestBody(required = true, content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = KeyForm.class))))
    @ApiResponse(responseCode = "200", description = "Success")
    public Issued create(@Parameter(hidden = true) TaskCaller caller,
            HttpServletRequest request, HttpServletResponse response) throws IOException {
        SupplyController.consumer(caller, request, response);
        return enabled().issue(caller.userId(), null, SupplyController.input(request));
    }

    @Capability("chat.use")
    @PostMapping(value = "/keys/{keyId}/configure", consumes = "application/json")
    @Operation(summary = "Change name and assignments without rotating the token", description = "chat.use and chat Project over HTTPS.",
            requestBody = @RequestBody(required = true, content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = KeyChange.class))))
    @ApiResponse(responseCode = "200", description = "Success")
    public PersonalKey configure(@Parameter(hidden = true) TaskCaller caller,
            @PathVariable String keyId,
            HttpServletRequest request, HttpServletResponse response) throws IOException {
        SupplyController.consumer(caller, request, response);
        return enabled().issue(caller.userId(), keyId, SupplyController.input(request)).key();
    }

    public record KeyRevision(long revision) {}

    @Capability("chat.use")
    @PostMapping(value = "/keys/{keyId}/revoke", consumes = "application/json")
    @Operation(summary = "Permanently revoke your own personal key", description = "Requires platform login over HTTPS. Already authorized deliveries may complete.",
            requestBody = @RequestBody(required = true, content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = KeyRevision.class))))
    @ApiResponse(responseCode = "204", description = "Credential removed from the active snapshot")
    public ResponseEntity<Void> revoke(@Parameter(hidden = true) TaskCaller caller,
            @PathVariable String keyId, HttpServletRequest request, HttpServletResponse response) throws IOException {
        SupplyController.consumer(caller, request, response);
        enabled().revoke(caller.userId(), keyId, SupplyController.input(request));
        return ResponseEntity.noContent().build();
    }

    @Capability("runtime.view")
    @GetMapping("/consumption/grants/{userId}")
    @Operation(summary = "Read channel grants", description = "Platform admin with runtime.view, chat.use and chat Project over HTTPS.")
    @ApiResponse(responseCode = "200", description = "Success")
    public GrantList grants(@Parameter(hidden = true) TaskCaller caller,
            @PathVariable String userId,
            HttpServletRequest request, HttpServletResponse response) {
        SupplyController.authorize(caller, request, response);
        return enabled().grants(userId);
    }

    @Capability("runtime.view")
    @PostMapping(value = "/consumption/grants/{userId}", consumes = "application/json")
    @Operation(summary = "Replace channel grants", description = "Platform admin with runtime.view, chat.use and chat Project over HTTPS.",
            requestBody = @RequestBody(required = true, content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = GrantList.class))))
    @ApiResponse(responseCode = "200", description = "Success")
    public GrantList grant(@Parameter(hidden = true) TaskCaller caller,
            @PathVariable String userId,
            HttpServletRequest request, HttpServletResponse response) throws IOException {
        SupplyController.authorize(caller, request, response);
        return enabled().grant(userId, SupplyController.input(request));
    }

    @Capability("runtime.view")
    @GetMapping("/supply/approvals")
    @Operation(summary = "List trusted remote channel bindings", description = "Platform admin with runtime.view, chat.use and chat Project over HTTPS.")
    @ApiResponse(responseCode = "200", description = "Success")
    public Approvals approvals(@Parameter(hidden = true) TaskCaller caller,
            HttpServletRequest request, HttpServletResponse response) {
        SupplyController.authorize(caller, request, response);
        return enabled().approvals();
    }

    @Capability("runtime.view")
    @PostMapping(value = "/supply/approvals", consumes = "application/json")
    @Operation(summary = "Approve a provider account and Host-local channel", description = "Platform admin with runtime.view, chat.use and chat Project over HTTPS.",
            requestBody = @RequestBody(required = true, content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = ApprovalChange.class))))
    @ApiResponse(responseCode = "200", description = "Success")
    public Approvals approve(@Parameter(hidden = true) TaskCaller caller,
            HttpServletRequest request, HttpServletResponse response) throws IOException {
        SupplyController.authorize(caller, request, response);
        return enabled().approve(SupplyController.input(request), false);
    }

    @Capability("runtime.view")
    @PostMapping(value = "/supply/approvals/remove", consumes = "application/json")
    @Operation(summary = "Withdraw a remote approval", description = "Platform admin with runtime.view, chat.use and chat Project over HTTPS.",
            requestBody = @RequestBody(required = true, content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = ApprovalChange.class))))
    @ApiResponse(responseCode = "200", description = "Success")
    public Approvals remove(@Parameter(hidden = true) TaskCaller caller,
            HttpServletRequest request, HttpServletResponse response) throws IOException {
        SupplyController.authorize(caller, request, response);
        return enabled().approve(SupplyController.input(request), true);
    }
}
