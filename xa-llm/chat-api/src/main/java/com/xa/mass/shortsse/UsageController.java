package com.xa.mass.shortsse;

import com.xa.mass.server.api.TaskCallerHttpConfiguration.Capability;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.xa.mass.server.api.ApiTags;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.shortsse.CallObserver.Outcome;
import com.xa.mass.shortsse.InMemoryCallObserver.Entry;
import com.xa.mass.shortsse.UsageTotals.UsageSummary;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = ApiTags.TASKS)
@RestController
public final class UsageController {
    private final ChatChannel channel;
    private final InMemoryCallObserver usage;
    private static final Set<String> QUERY = Set.of("scope", "view", "model", "outcome", "messageId", "consumptionKeyId", "apiProvider", "entrypoint", "cursor", "limit");

    UsageController(ChatChannel channel, InMemoryCallObserver usage) {
        this.channel = channel;
        this.usage = usage;
    }

    public record UserUsage(String userId, UsageSummary summary) {}
    public record RecentCall(long sequence, String userId, long startedAt, long finishedAt,
            double durationMs, Double firstTextMs, String requestedModel, String model, Boolean streaming,
            Integer inputBytes, String messageId, @JsonInclude(JsonInclude.Include.NON_NULL) String taskId,
            boolean submitted, @JsonInclude(JsonInclude.Include.NON_NULL) String workerId, String selection,
            @JsonInclude(JsonInclude.Include.NON_NULL) String provider,
            @JsonInclude(JsonInclude.Include.NON_NULL) String preferredProvider,
            @JsonInclude(JsonInclude.Include.NON_NULL) String apiProvider,
            @JsonInclude(JsonInclude.Include.NON_NULL) String usageType,
            @JsonInclude(JsonInclude.Include.NON_NULL) String upstreamRequestModel,
            Integer upstreamStatus, String upstreamModel, String stopReason, int gatewayStatus,
            boolean nativeStop, boolean receiptVerified, boolean terminalWritten, boolean writeFailed,
            Outcome outcome, String reason, CallObserver.Tokens tokens,
            @JsonInclude(JsonInclude.Include.NON_NULL) String consumptionKeyId,
            @JsonInclude(JsonInclude.Include.NON_NULL) String consumptionKeyName,
            @JsonInclude(JsonInclude.Include.NON_NULL) String modelProvider,
            @JsonInclude(JsonInclude.Include.NON_NULL) String requestedApiProvider,
            @JsonInclude(JsonInclude.Include.NON_NULL) String requestedApiProviderName,
            @JsonInclude(JsonInclude.Include.NON_NULL) String actualApiProvider,
            @JsonInclude(JsonInclude.Include.NON_NULL) Long appliedDefinitionRevision,
            @JsonInclude(JsonInclude.Include.NON_NULL) String entrypoint,
            @JsonInclude(JsonInclude.Include.NON_NULL) String desktopModelProvider) {}
    public record Retention(int retained, long evicted, Long oldestAt, Long latestAt) {}
    public record UsagePage(boolean enabled, Long startedAt, long snapshotAt, String scope, String view, String model,
            UsageSummary summary, Long active, Long peak, InMemoryCallObserver.UsageCoverage coverage,
            Retention retention, List<RecentCall> recent, List<UserUsage> users, String nextCursor) {}

    private static ServerException invalid() {
        return new ServerException(ServerErrorCode.INVALID_TASK_DATA_REQUEST, "llm.usage", null, null);
    }

    private static String identity(ProviderAffinity.Provider provider) {
        return provider == null ? null : provider.hostKey() + "/" + provider.providerId();
    }

    enum Visibility {
        PERSONAL, INSTANCE, RUNTIME, RUNTIME_ADMIN;
        static Visibility of(TaskCaller caller) {
            boolean manager = caller.allowed("projects.manage", ChatChannel.PROJECT);
            if (caller.hasPermission("runtime.view")) return manager ? RUNTIME_ADMIN : RUNTIME;
            return manager ? INSTANCE : PERSONAL;
        }
        boolean runtime() { return this == RUNTIME || this == RUNTIME_ADMIN; }
        String reason(String cause) {
            if (cause == null || this == INSTANCE || this == RUNTIME_ADMIN) return cause;
            return Settlement.publicReason(cause);
        }
    }

    static RecentCall project(Entry entry, boolean global, Visibility access) {
        boolean details = access.runtime();
        boolean instances = access != Visibility.PERSONAL;
        var c = entry.call();
        return new RecentCall(global ? entry.sequence() : entry.personalSequence(), c.userId(),
                c.startedAt(), c.finishedAt(), c.durationNanos() / 1e6,
                c.firstTextNanos() == null ? null : c.firstTextNanos() / 1e6,
                c.requestedModel(), c.model(), c.streaming(), c.inputBytes(), c.messageId(), details ? c.taskId() : null, c.submitted(),
                details ? c.workerId() : null, c.selection(), instances ? identity(c.provider()) : null,
                details ? identity(c.preferred()) : null, details ? c.apiProvider() : null,
                details ? c.usageType() : null, c.upstreamRequestModel(), c.upstreamStatus(), c.upstreamModel(), c.stopReason(),
                c.gatewayStatus(), c.nativeStop(), c.receiptVerified(), c.terminalWritten(), c.writeFailed(), c.outcome(), access.reason(c.reason()), c.tokens(),
                c.consumptionKeyId(), c.consumptionKeyName(), c.modelProvider(), c.requestedApiProvider(),
                c.requestedApiProviderName(), instances || c.consumptionKeyId() != null ? c.actualApiProvider() : null,
                instances || c.consumptionKeyId() != null ? c.appliedDefinitionRevision() : null,
                c.entrypoint(), c.desktopModelProvider());
    }

    @Operation(summary = "Read XA LLM runtime-local usage since startup",
            description = "Requires chat.use and chat Project. Global reads require projects.manage for chat. Project managers can read delivered instances. Worker and Task IDs require runtime.view. Times are UTC epoch ms. Filters on recent calls do not affect totals.",
            parameters = {
                @Parameter(in = ParameterIn.QUERY, name = "scope", schema = @Schema(defaultValue = "me", allowableValues = {"me","global"})),
                @Parameter(in = ParameterIn.QUERY, name = "view", schema = @Schema(defaultValue = "recent", allowableValues = {"recent","users"})),
                @Parameter(in = ParameterIn.QUERY, name = "model", description = "Resolved model ID"),
                @Parameter(in = ParameterIn.QUERY, name = "outcome", schema = @Schema(implementation = Outcome.class)),
                @Parameter(in = ParameterIn.QUERY, name = "messageId", description = "Exact retained Message ID"),
                @Parameter(in = ParameterIn.QUERY, name = "consumptionKeyId", description = "Personal key ID"),
                @Parameter(in = ParameterIn.QUERY, name = "apiProvider", description = "Requested global channel ID"),
                @Parameter(in = ParameterIn.QUERY, name = "entrypoint", schema = @Schema(allowableValues = {"native", "desktop", "playground", "responses"})),
                @Parameter(in = ParameterIn.QUERY, name = "cursor", description = "Next page of this query on this Runtime"),
                @Parameter(in = ParameterIn.QUERY, name = "limit", schema = @Schema(type = "integer", minimum = "1", maximum = "100", defaultValue = "50"))
            })
    @ApiResponse(responseCode = "200", description = "Counters, scope retention and one bounded page, or enabled=false")
    @ApiResponse(responseCode = "400", description = "Invalid query or expired cursor", content = @Content(mediaType = "application/json", schema = @Schema(ref = "#/components/schemas/ApiErrorResponse")))
    @ApiResponse(responseCode = "403", description = "Usage access denied", content = @Content(mediaType = "application/json", schema = @Schema(ref = "#/components/schemas/ApiErrorResponse")))
    @Capability("chat.use")
    @GetMapping("/api/v1/llm/usage")
    public UsagePage page(@Parameter(hidden = true) TaskCaller caller, HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        caller.requirePermission("chat.use");
        caller.requireProject(ChatChannel.PROJECT);
        for (var param : request.getParameterMap().entrySet()) {
            if (!QUERY.contains(param.getKey()) || param.getValue().length != 1
                    || param.getValue()[0].isBlank() || param.getValue()[0].length() > 128) throw invalid();
        }
        String scope = java.util.Objects.requireNonNullElse(request.getParameter("scope"), "me");
        String view = java.util.Objects.requireNonNullElse(request.getParameter("view"), "recent");
        boolean global = scope.equals("global"), users = view.equals("users");
        if (global || users) caller.require("projects.manage", ChatChannel.PROJECT);
        if (!global && !scope.equals("me") || !users && !view.equals("recent") || users && !global) throw invalid();
        String user = global ? null : caller.userId();
        String model = request.getParameter("model");
        if (model != null) {
            var descriptor = channel.model(model);
            if (descriptor == null || !model.equals(descriptor.modelId())) throw invalid();
        }
        String outcome = request.getParameter("outcome");
        String message = request.getParameter("messageId");
        String personal = request.getParameter("consumptionKeyId");
        String channelId = request.getParameter("apiProvider");
        String entry = request.getParameter("entrypoint");
        if (entry != null && !Set.of("native", "desktop", "playground", "responses").contains(entry)) throw invalid();
        if (personal != null && !personal.matches("[0-9a-f-]{36}")) throw invalid();
        if (channelId != null && !com.xa.mass.worker.javase.ApiProviderConfig.validId(channelId)) throw invalid();
        if (users && (entry != null || outcome != null || message != null || personal != null || channelId != null)) throw invalid();
        if (message != null && !message.matches("[a-zA-Z0-9_.:-]{1,128}")) throw invalid();
        int limit;
        try {
            if (outcome != null) Outcome.valueOf(outcome);
            limit = Integer.parseInt(java.util.Objects.requireNonNullElse(request.getParameter("limit"), "50"));
        } catch (IllegalArgumentException error) {
            throw invalid();
        }
        if (limit < 1 || limit > 100) throw invalid();
        long now = System.currentTimeMillis();
        if (usage == null) return new UsagePage(false, null, now, scope, view, model, null, null, null,
                null, null, List.of(), List.of(), null);

        // The cursor is a position only. Never obtain a caller, permission or filter from it.
        var access = Visibility.of(caller);
        String key = UUID.nameUUIDFromBytes((usage.instance + "|" + access + "|" + caller.identityKey() + "|" + scope + "|" + view
                + "|" + model + "|" + outcome + "|" + message + "|" + personal + "|" + channelId + "|" + entry).getBytes(StandardCharsets.UTF_8)) + ".";
        String cursor = request.getParameter("cursor");
        if (cursor != null && !cursor.startsWith(key)) throw invalid();
        String position = cursor == null ? "" : cursor.substring(key.length());
        String next = null;
        List<RecentCall> calls = List.of();
        List<UserUsage> rows = List.of();
        var history = usage.history(user);
        var entries = history.entries();
        if (users) {
            if (cursor != null && !position.matches("[1-9a-z][0-9a-z]{3,8}")) throw invalid();
            var ids = usage.userIds(model, position, limit + 1);
            rows = ids.stream().limit(limit).map(id -> new UserUsage(id, usage.summary(id, model))).toList();
            if (ids.size() > limit) next = key + rows.getLast().userId();
        } else {
            long before;
            try {
                before = cursor == null ? Long.MAX_VALUE : Long.parseLong(position);
            } catch (NumberFormatException error) {
                throw invalid();
            }
            if (before < 1) throw invalid();
            var page = entries.reversed().stream()
                    .filter(e -> (global ? e.sequence() : e.personalSequence()) < before)
                    .filter(e -> model == null || model.equals(e.call().model()))
                    .filter(e -> outcome == null || outcome.equals(e.call().outcome().name()))
                    .filter(e -> entry == null || entry.equals(e.call().entrypoint()))
                    .filter(e -> personal == null || personal.equals(e.call().consumptionKeyId()))
                    .filter(e -> channelId == null || channelId.equals(e.call().requestedApiProvider()))
                    .filter(e -> message == null || message.equals(e.call().messageId()))
                    .limit(limit + 1L).toList();
            calls = page.stream().limit(limit).map(e -> project(e, global, access)).toList();
            if (page.size() > limit) next = key + calls.getLast().sequence();
        }
        var retention = new Retention(entries.size(), history.evicted(),
                entries.isEmpty() ? null : entries.getFirst().call().finishedAt(),
                entries.isEmpty() ? null : entries.getLast().call().finishedAt());
        var all = usage.summary(user, null);
        var summary = model == null ? all : usage.summary(user, model);
        var coverage = usage.coverage(user);
        if (summary == null && !coverage.missingUser() && !(model != null && coverage.modelLimit()))
            summary = new UsageTotals().snapshot(model == null);
        return new UsagePage(true, usage.startedAt, System.currentTimeMillis(), scope, view, model, summary,
                all == null ? null : all.active(), all == null ? null : all.peak(), coverage, retention, calls, rows, next);
    }
}
