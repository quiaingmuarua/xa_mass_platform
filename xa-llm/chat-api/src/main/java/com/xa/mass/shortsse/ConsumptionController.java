package com.xa.mass.shortsse;

import com.xa.mass.server.api.ApiTags;
import com.xa.mass.server.api.TaskCallerHttpConfiguration.Capability;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.worker.javase.Consumption;
import com.xa.mass.worker.javase.ApiProviderConfig;
import com.xa.mass.worker.javase.ModelGroups;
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

    private final ModelReference reference;

    ConsumptionController(Consumption consumption, ModelReference reference) {
        this.consumption = consumption;
        this.reference = reference;
    }

    static Scope resolve(Consumption consumption, TaskCaller caller, HttpServletRequest request, boolean playground, MessageObservation call) {
        var selectors = Collections.list(request.getHeaders(SELECTOR));
        String id = (String) request.getAttribute(AccessKeyFilter.APPLICATION_KEY);
        if (playground) {
            if (consumption == null || id != null || selectors.size() != 1) throw new Failure(403, "key_required");
            id = selectors.getFirst();
        } else if (!selectors.isEmpty()) throw new Failure(403, "unexpected_selector");
        if (consumption == null) throw new Failure(403, "key_required");
        if (id == null || request.getHeader("x-api-key") != null) throw new Failure(403, "key_required");
        var revision = playground ? null : (Long) request.getAttribute(AccessKeyFilter.APPLICATION_KEY_REVISION);
        return consumption.scope(caller.userId(), id, revision, call == null ? null : key -> {
            call.keyId = key.keyId();
            call.keyName = key.name();
        });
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

    public record KeyForm(String name, Map<String,String> assignments, String authorization,
            String expiresAt, String dailyLimitPoints, String totalLimitPoints, Integer maxConcurrency) {}
    public record KeyChange(long revision, String name, Map<String,String> assignments, String authorization,
            String expiresAt, String dailyLimitPoints, String totalLimitPoints, Integer maxConcurrency) {}
    public record GroupDraft(String id, String name, String description, long revision, boolean enabled,
                             boolean recommended, Map<String, ModelGroups.Grant> channels, Map<String,String> defaults) {}
    public record PolicyChange(long revision, long definitionRevision, GroupDraft group,
                               String userId, String groupId, String deleteGroupId, String confirmation) {}
    public record ApprovalChange(long revision, String providerUserId, String hostKey, String apiProvider, String definitionId,
            com.xa.mass.worker.javase.ChannelReview review) {}

    public record Offers(@com.fasterxml.jackson.annotation.JsonUnwrapped Access access, Map<String,UsagePricing.Price> prices) {}

    @Capability("chat.use")
    @GetMapping("/consumption")
    @Operation(summary = "Read own group, channel multipliers and eligible model prices",
            description = "Text protocol prices per million tokens. Video uses /usage/videos/quote. Source currency is informational. Final prices use admission-time terms. Requires chat.use and chat Project.")
    @ApiResponse(responseCode = "200", description = "Success")
    public Offers channels(@Parameter(hidden = true) TaskCaller caller,
            HttpServletRequest request, HttpServletResponse response) {
        SupplyController.consumer(caller, request, response);
        var access = enabled().access(caller.userId());
        var prices = new TreeMap<String,UsagePricing.Price>();
        // A single channel can price text tokens and quote video generation separately.
        for (var channel : access.channels().values()) {
            channel.modelsByProtocol().forEach((protocol, models) -> {
                if (!ApiProviderConfig.VIDEO.equals(protocol))
                    for (var model : models)
                        prices.computeIfAbsent(model, id -> reference.price(channel.models().get(id), id));
            });
        }
        return new Offers(access, prices);
    }

    @Capability("chat.use")
    @GetMapping("/keys")
    @Operation(summary = "List own personal keys without secrets", description = "chat.use and chat Project.")
    @ApiResponse(responseCode = "200", description = "Success")
    public List<Consumption.KeyAccess> keys(@Parameter(hidden = true) TaskCaller caller,
            HttpServletRequest request, HttpServletResponse response) {
        SupplyController.consumer(caller, request, response);
        return enabled().keyAccess(caller.userId());
    }

    @Capability("chat.use")
    @PostMapping(value = "/keys", consumes = "application/json")
    @Operation(summary = "Issue a personal key. Save the token now. It cannot be retrieved again.", description = "chat.use and chat Project.",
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
    @Operation(summary = "Edit a personal key and its maker routes without rotating the token", description = "Requires chat.use and chat Project. Send revision and changes. Omitted controls stay unchanged. Null clears a limit or expiry. Point amounts accept up to six decimal places. Zero blocks new paid calls. Already admitted work may exceed limits.",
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
    public record KeyEnabled(long revision, boolean enabled) {}

    @Capability("chat.use")
    @PostMapping(value = "/keys/{keyId}/enabled", consumes = "application/json")
    @Operation(summary = "Pause or resume an owned Key without replacing its credentials or limits",
            requestBody = @RequestBody(required = true, content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = KeyEnabled.class))))
    @ApiResponse(responseCode = "200", description = "Success")
    public PersonalKey enable(@Parameter(hidden = true) TaskCaller caller, @PathVariable String keyId,
                              HttpServletRequest request, HttpServletResponse response) throws IOException {
        SupplyController.consumer(caller, request, response);
        return enabled().enable(caller.userId(), keyId, SupplyController.input(request));
    }

    @Capability("chat.use")
    @PostMapping(value = "/keys/{keyId}/reset", consumes = "application/json")
    @Operation(summary = "Replace only the personal Key secret. Save the token now. It cannot be retrieved again.",
            requestBody = @RequestBody(required = true, content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = KeyRevision.class))))
    @ApiResponse(responseCode = "200", description = "Success")
    public Issued reset(@Parameter(hidden = true) TaskCaller caller, @PathVariable String keyId,
                        HttpServletRequest request, HttpServletResponse response) throws IOException {
        SupplyController.consumer(caller, request, response);
        return enabled().reset(caller.userId(),keyId,SupplyController.input(request));
    }

    @Capability("chat.use")
    @PostMapping(value = "/keys/{keyId}/revoke", consumes = "application/json")
    @Operation(summary = "Permanently revoke your own personal key", description = "Requires platform login. Already authorized deliveries may complete.",
            requestBody = @RequestBody(required = true, content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = KeyRevision.class))))
    @ApiResponse(responseCode = "204", description = "Credential removed from the active snapshot")
    public ResponseEntity<Void> revoke(@Parameter(hidden = true) TaskCaller caller,
            @PathVariable String keyId, HttpServletRequest request, HttpServletResponse response) throws IOException {
        SupplyController.consumer(caller, request, response);
        enabled().revoke(caller.userId(), keyId, SupplyController.input(request));
        return ResponseEntity.noContent().build();
    }

    @Capability("projects.manage")
    @GetMapping("/consumption/groups/options")
    @Operation(summary = "Read enabled model group options. Include disabled groups and counts for group administration.")
    public Options options(@Parameter(hidden = true) TaskCaller caller, HttpServletRequest request,
            HttpServletResponse response, @org.springframework.web.bind.annotation.RequestParam(defaultValue = "false") boolean includeDisabled) {
        SupplyController.authorize(caller, request, response);
        return enabled().options(includeDisabled);
    }

    @Capability("projects.manage")
    @GetMapping("/consumption/groups")
    @Operation(summary = "Read user groups and membership", description = "Requires chat.use and projects.manage for chat.")
    @ApiResponse(responseCode = "200", description = "Current policy and directory revisions")
    public Policy groups(@Parameter(hidden = true) TaskCaller caller,
            HttpServletRequest request, HttpServletResponse response) {
        SupplyController.authorize(caller, request, response);
        return enabled().policy();
    }

    @Capability("projects.manage")
    @PostMapping(value = "/consumption/groups/review", consumes = "application/json")
    @Operation(summary = "Preview a group edit, empty group deletion or membership replacement",
            description = "Submit a group draft, deleteGroupId for an empty group, or userId and groupId. Empty groupId unassigns. Deletion also clears the group's recommendation. Requires projects.manage for chat.",
            requestBody = @RequestBody(required = true, content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = PolicyChange.class))))
    @ApiResponse(responseCode = "200", description = "Changed destinations, affected members and confirmation")
    public Review review(@Parameter(hidden = true) TaskCaller caller,
            HttpServletRequest request, HttpServletResponse response) throws IOException {
        SupplyController.authorize(caller, request, response);
        return enabled().change(SupplyController.input(request), false);
    }

    @Capability("projects.manage")
    @PostMapping(value = "/consumption/groups", consumes = "application/json")
    @Operation(summary = "Apply the reviewed user group or member change",
            description = "Repeat the reviewed payload with confirmation. Changes affect subsequent calls of existing keys.",
            requestBody = @RequestBody(required = true, content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = PolicyChange.class))))
    @ApiResponse(responseCode = "200", description = "Applied change")
    public Review apply(@Parameter(hidden = true) TaskCaller caller,
            HttpServletRequest request, HttpServletResponse response) throws IOException {
        SupplyController.authorize(caller, request, response);
        return enabled().change(SupplyController.input(request), true);
    }

    @Capability("projects.manage")
    @GetMapping("/supply/approvals")
    @Operation(summary = "List trusted remote channel bindings", description = "Requires chat.use and projects.manage for chat.")
    @ApiResponse(responseCode = "200", description = "Success")
    public Approvals approvals(@Parameter(hidden = true) TaskCaller caller,
            HttpServletRequest request, HttpServletResponse response) {
        SupplyController.authorize(caller, request, response);
        return enabled().approvals();
    }

    @Capability("projects.manage")
    @PostMapping(value = "/supply/approvals", consumes = "application/json")
    @Operation(summary = "Approve a provider account and Host-local channel", description = "Requires chat.use and projects.manage for chat.",
            requestBody = @RequestBody(required = true, content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = ApprovalChange.class))))
    @ApiResponse(responseCode = "200", description = "Success")
    public Approvals approve(@Parameter(hidden = true) TaskCaller caller,
            HttpServletRequest request, HttpServletResponse response) throws IOException {
        SupplyController.authorize(caller, request, response);
        return enabled().approve(SupplyController.input(request), false);
    }

    @Capability("projects.manage")
    @PostMapping(value = "/supply/approvals/remove", consumes = "application/json")
    @Operation(summary = "Withdraw a remote approval", description = "Requires chat.use and projects.manage for chat.",
            requestBody = @RequestBody(required = true, content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = ApprovalChange.class))))
    @ApiResponse(responseCode = "200", description = "Success")
    public Approvals remove(@Parameter(hidden = true) TaskCaller caller,
            HttpServletRequest request, HttpServletResponse response) throws IOException {
        SupplyController.authorize(caller, request, response);
        return enabled().approve(SupplyController.input(request), true);
    }
}
