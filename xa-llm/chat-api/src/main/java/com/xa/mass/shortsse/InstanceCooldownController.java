package com.xa.mass.shortsse;

import com.xa.mass.server.api.ApiTags;
import com.xa.mass.server.api.TaskCallerHttpConfiguration.Capability;
import com.xa.mass.server.project.TargetPoolAdmissionService;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.worker.resource.WorkerPropertyQuery;
import com.xa.mass.server.worker.resource.WorkerResourceCommandService;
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
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@Tag(name = ApiTags.TASKS)
@RestController
@RequestMapping("/api/v1/llm/supply/cooldowns")
@ApiResponse(responseCode = "400", description = "Invalid instance or absolute deadline")
@ApiResponse(responseCode = "409", description = "Cooling unavailable, incomplete or changed membership")
@ApiResponse(responseCode = "503", description = "Resource observation unavailable")
public final class InstanceCooldownController {
    static final String PROPERTY = "llm.cooldownUntil";
    private final TargetPoolAdmissionService targets;
    private final WorkerPropertyQuery query;
    private final WorkerResourceCommandService resources;
    private final Clock clock;
    private final AtomicBoolean writing = new AtomicBoolean();

    InstanceCooldownController(TargetPoolAdmissionService targets, WorkerPropertyQuery query,
                               WorkerResourceCommandService resources, Clock clock) {
        this.targets = targets;
        this.query = query;
        this.resources = resources;
        this.clock = clock;
    }

    public record Instance(String hostKey, String providerId, boolean builtIn) {}
    public record Change(String hostKey, String providerId, boolean builtIn, String selection,
                         @Schema(nullable = true) Long cooldownUntil) {}
    public record View(int matched, int cooling, Long earliest, Long latest, long observedAt,
                       boolean complete, String selection) {}
    public record Receipt(int matched, int applied, int unchanged, int failed, int unconfirmed, boolean complete) {}

    @PostMapping(value = "/observe", consumes = "application/json")
    @Capability("runtime.view")
    @Operation(summary = "Inspect current instance scheduling cooldowns without changing Worker state",
            requestBody = @RequestBody(required = true, content = @Content(schema = @Schema(implementation = Instance.class))))
    public View observe(@Parameter(hidden = true) TaskCaller caller,
                        HttpServletRequest request, HttpServletResponse response) {
        SupplyController.consumer(caller, request, response);
        caller.requirePermission("runtime.view");
        var input = read(request);
        var instance = instance(input, false);
        var snapshot = lookup(instance);
        long now = clock.millis();
        var active = snapshot.deadlines().values().stream().mapToLong(Long::longValue).filter(t -> t > now).summaryStatistics();
        return new View(snapshot.deadlines().size(), (int) active.getCount(),
                active.getCount() == 0 ? null : active.getMin(), active.getCount() == 0 ? null : active.getMax(),
                now, snapshot.complete(), selection(instance, snapshot));
    }

    @PostMapping(consumes = "application/json")
    @Capability("runtime.view")
    @Operation(summary = "Apply or clear an absolute scheduling deadline for the observed replicas (admin only)",
            requestBody = @RequestBody(required = true, content = @Content(schema = @Schema(implementation = Change.class))))
    public Receipt change(@Parameter(hidden = true) TaskCaller caller,
                          HttpServletRequest request, HttpServletResponse response) {
        SupplyController.authorize(caller, request, response);
        var input = read(request);
        var instance = instance(input, true);
        Object value = input.get("cooldownUntil");
        if (value != null && (!(value instanceof Long time) || time <= clock.millis() || time > 9_007_199_254_740_991L))
            throw new Failure(400, "invalid_deadline");
        if (!writing.compareAndSet(false, true)) throw new Failure(409, "management_busy");
        try {
            var snapshot = lookup(instance);
            if (!snapshot.complete() || snapshot.deadlines().isEmpty()
                    || !selection(instance, snapshot).equals(input.get("selection")))
                throw new Failure(409, "selection_changed");
            var ids = List.copyOf(snapshot.deadlines().keySet());
            int applied = 0, unchanged = 0, failed = 0, unconfirmed = 0;
            for (int i = 0; i < ids.size(); i += 100) {
                var batch = ids.subList(i, Math.min(i + 100, ids.size()));
                var result = resources.patchSelection(ChatChannel.GROUP, batch, PROPERTY, (Long) value);
                applied += result.applied();
                unchanged += result.unchanged();
                failed += result.failed();
                unconfirmed += result.unconfirmed();
            }
            return new Receipt(ids.size(), applied, unchanged, failed, unconfirmed, failed + unconfirmed == 0);
        } finally {
            writing.set(false);
        }
    }

    private WorkerPropertyQuery.Selection lookup(Instance i) {
        var pool = targets.targetPoolForFunction(ChatChannel.GROUP, ChatResources.QUERY_FUNCTION);
        if (pool.isEmpty() || !PROPERTY.equals(pool.get().cooldownUntilProperty()))
            throw new Failure(409, "cooldown_not_enabled");
        return query.observe(ChatChannel.GROUP, i.builtIn ? "xa-llm/" + i.hostKey + "/" + i.providerId : null,
                Map.of("llm.hostKey", i.hostKey, "llm.providerId", i.providerId), "llm.replica", PROPERTY);
    }

    // A stale page cannot address a replacement set. Never serialize individual IDs to the client.
    private static String selection(Instance i, WorkerPropertyQuery.Selection snapshot) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update((i.hostKey + "/" + i.providerId + "/" + i.builtIn).getBytes(StandardCharsets.UTF_8));
            snapshot.deadlines().keySet().stream().sorted().forEach(id ->
                    digest.update(("/" + id).getBytes(StandardCharsets.UTF_8)));
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static Map<String, Object> read(HttpServletRequest request) {
        try { return SupplyController.input(request); }
        catch (IOException | IllegalArgumentException e) { throw new Failure(400, "invalid_request"); }
    }

    private static Instance instance(Map<String, Object> input, boolean change) {
        if (!input.keySet().equals(change ? Set.of("hostKey", "providerId", "builtIn", "selection", "cooldownUntil")
                : Set.of("hostKey", "providerId", "builtIn"))
                || !(input.get("hostKey") instanceof String host) || host.isBlank() || host.contains("/")
                || host.length() > 128 || host.chars().anyMatch(Character::isISOControl)
                || !(input.get("providerId") instanceof String id) || !id.matches("[a-zA-Z0-9_-]{1,64}")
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
