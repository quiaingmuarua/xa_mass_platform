package com.xa.mass.shortsse;

import com.xa.mass.server.api.ApiTags;
import com.xa.mass.server.api.TaskCallerHttpConfiguration.Capability;
import com.xa.mass.server.task.access.TaskCaller;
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
@RequestMapping("/api/v1/llm/supply/cooldowns")
@ApiResponse(responseCode = "400", description = "Invalid instance or absolute deadline")
@ApiResponse(responseCode = "409", description = "Cooling unavailable, incomplete or changed membership")
@ApiResponse(responseCode = "503", description = "Resource observation unavailable")
public final class InstanceCooldownController {
    private final InstanceCooldowns controls;

    InstanceCooldownController(InstanceCooldowns controls) {
        this.controls = controls;
    }

    @Schema(name = "LlmCooldownInstance")
    public record Instance(String hostKey, String providerId, boolean builtIn) {
        static boolean valid(String host, String id) {
            return host != null && !host.isBlank() && !host.contains("/") && host.length() <= 128
                    && host.chars().noneMatch(Character::isISOControl)
                    && id != null && id.matches("[a-zA-Z0-9_-]{1,64}");
        }
    }
    @Schema(name = "LlmCooldownChange")
    public record Change(String hostKey, String providerId, boolean builtIn, String selection,
                         @Schema(nullable = true) Long cooldownUntil) {}
    @Schema(name = "LlmCooldownView")
    public record View(int matched, int cooling, Long earliest, Long latest, long observedAt,
                       boolean complete, String selection,
                       @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                       Protection protection) {}

    @Schema(name = "LlmCooldownProtection")
    public record Protection(String status, Long checkedAt, ProviderQuotaSource.Quota quota, String reason,
                             Integer capacityPercent, Integer targetCapacity, int unconfirmed,
                             String source, String mode, List<SupplyPolicy.Threshold> thresholds,
                             String queryStatus, String currency, java.math.BigDecimal referenceBalance,
                             @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                             com.xa.mass.worker.javase.MagpieAllowance.Details magpie) {}
    @Schema(name = "LlmCooldownReceipt")
    public record Receipt(int matched, int applied, int unchanged, int failed, int unconfirmed, boolean complete) {}

    @PostMapping(value = "/observe", consumes = "application/json")
    @Capability({"runtime.view", "projects.observe"})
    @Operation(summary = "Inspect current instance scheduling cooldowns without changing Worker state",
            description = "Only platform managers receive supply protection and quota details when configured. Target capacity is a soft limit.",
            requestBody = @RequestBody(required = true, content = @Content(schema = @Schema(implementation = Instance.class))))
    public View observe(@Parameter(hidden = true) TaskCaller caller,
                        HttpServletRequest request, HttpServletResponse response) {
        SupplyController.consumer(caller, request, response);
        if (!caller.hasPermission("runtime.view")) caller.require("projects.observe", ChatChannel.PROJECT);
        var input = read(request);
        var instance = instance(input, false);
        var snapshot = controls.lookup(instance);
        long now = controls.clock.millis();
        var active = snapshot.deadlines().values().stream().mapToLong(Long::longValue).filter(t -> t > now).summaryStatistics();
        return new View(snapshot.deadlines().size(), (int) active.getCount(),
                active.getCount() == 0 ? null : active.getMin(), active.getCount() == 0 ? null : active.getMax(),
                now, snapshot.complete(), InstanceCooldowns.selection(instance, snapshot),
                caller.managesPlatform() ? controls.protection(instance, snapshot, now, (int) active.getCount()) : null);
    }

    @PostMapping(consumes = "application/json")
    @Capability("projects.manage")
    @Operation(summary = "Apply or clear an absolute scheduling deadline for the observed replicas (chat Project management)",
            requestBody = @RequestBody(required = true, content = @Content(schema = @Schema(implementation = Change.class))))
    public Receipt change(@Parameter(hidden = true) TaskCaller caller,
                          HttpServletRequest request, HttpServletResponse response) {
        SupplyController.authorize(caller, request, response);
        var input = read(request);
        var instance = instance(input, true);
        Object value = input.get("cooldownUntil");
        if (value != null && (!(value instanceof Long time) || time <= controls.clock.millis() || time > 9_007_199_254_740_991L))
            throw new Failure(400, "invalid_deadline");
        return controls.change(instance, (String) input.get("selection"), (Long) value);
    }

    private static Map<String, Object> read(HttpServletRequest request) {
        try { return SupplyController.input(request); }
        catch (IOException | IllegalArgumentException e) { throw new Failure(400, "invalid_request"); }
    }

    private static Instance instance(Map<String, Object> input, boolean change) {
        if (!input.keySet().equals(change ? Set.of("hostKey", "providerId", "builtIn", "selection", "cooldownUntil")
                : Set.of("hostKey", "providerId", "builtIn"))
                || !(input.get("hostKey") instanceof String host)
                || !(input.get("providerId") instanceof String id) || !Instance.valid(host, id)
                || !(input.get("builtIn") instanceof Boolean local)
                || change && !(input.get("selection") instanceof String))
            throw new Failure(400, "invalid_instance");
        return new Instance(host, id, local);
    }

    @ExceptionHandler(Failure.class)
    ResponseEntity<SupplyController.SupplyError> failure(Failure error) {
        return ResponseEntity.status(error.status).header("Cache-Control", "no-store")
                .body(new SupplyController.SupplyError(error.reason));
    }
}
