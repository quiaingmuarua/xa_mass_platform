package com.xa.mass.server.pool;

import com.xa.mass.kernel.assignment.EligibilityQuery;
import com.xa.mass.kernel.assignment.RefillTarget;
import com.xa.mass.kernel.pacer.KernelPacerRuntime;
import com.xa.mass.server.assembly.controlplane.ControlPlaneDatabase;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.task.directory.TaskAttribution;
import com.xa.mass.workermatching.MatchingComposition;
import com.xa.mass.workermatching.refill.TargetPoolPolicy;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/** One startup-owned TARGET service. Cold writes publish only after the SQLite transaction commits. */
@Service
public final class PoolRefillDirectory {
    @io.swagger.v3.oas.annotations.media.Schema(name = "PoolRefillRule")
    public record Rule(Boolean enabled, Map<String, List<String>> target, Integer count) {
        public Rule {
            Objects.requireNonNull(enabled);
            Objects.requireNonNull(count);
            var copy = new LinkedHashMap<String, List<String>>();
            target.forEach((key, values) -> copy.put(key, List.copyOf(values)));
            target = Map.copyOf(copy);
        }
    }
    @io.swagger.v3.oas.annotations.media.Schema(name = "PoolRefillPolicy")
    public record Policy(Long revision, Boolean enabled, Integer sharedCount, List<Rule> targets) {
        public Policy {
            Objects.requireNonNull(revision);
            Objects.requireNonNull(enabled);
            Objects.requireNonNull(sharedCount);
            targets = List.copyOf(targets);
        }
    }
    record Saved(Policy policy, @Nullable String modifiedBy, long modifiedAt) {}
    @io.swagger.v3.oas.annotations.media.Schema(name = "PoolRefillDemand")
    public record Demand(Map<String, List<String>> target, int count) {}
    @io.swagger.v3.oas.annotations.media.Schema(name = "PoolRefillView")
    public record View(String service, int defaultCount, Policy policy, boolean compatible, boolean writable,
                       @Nullable Long observedRevision, @Nullable Long observedAtMillis, @Nullable Boolean active,
                       List<Demand> otherDemand, List<Demand> effectiveDemand,
                       TargetPoolPolicy.CoverageSnapshot coverage, ManagedRefillService.@Nullable Options options,
                       @Nullable String modifiedBy, long modifiedAt) {}

    private final @Nullable ManagedRefillService service;
    private final SqlitePoolDirectoryStore store;
    private final MatchingComposition matching;
    private final KernelPacerRuntime.RefillControl control;
    private volatile Saved saved;
    private volatile boolean compatible = true;

    public PoolRefillDirectory(Optional<ManagedRefillService> registration, MatchingComposition matching,
                               ControlPlaneDatabase database, ObjectMapper mapper, KernelPacerRuntime.RefillControl control) throws IOException {
        this.service = registration.orElse(null);
        this.matching = matching;
        this.control = control;
        this.store = database.isEnabled() ? SqlitePoolDirectoryStore.backedBy(database, mapper)
                : SqlitePoolDirectoryStore.readOnly();
        if (service == null) return;
        saved = store.loadPolicy(service);
        if (saved == null) saved = new Saved(new Policy(0L, false, service.original().count(), List.of()), null, 0);
        var policy = saved.policy();
        List<RefillTarget> rows;
        var options = service.options().get();
        try {
            rows = validate(policy, options);
        } catch (IllegalArgumentException invalid) {
            compatible = false;
            rows = List.of();
            System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,
                    "pool.restoreRefill incompatible revision {0}, using original Task declaration", policy.revision());
        }
        control.publish(plan(policy, rows));
    }

    private KernelPacerRuntime.RefillPlan plan(Policy policy, List<RefillTarget> rows) {
        return new KernelPacerRuntime.RefillPlan(service.group(),
                Map.of(TaskAttribution.PROJECT, service.project(), TaskCaller.INPUT_OWNER, service.project()),
                "userId", TaskAttribution.CREATED, service.original(), policy.revision(),
                policy.enabled() ? rows : List.of());
    }

    private List<RefillTarget> validate(Policy policy, ManagedRefillService.Options options) {
        if (policy.targets().size() >= 100 || policy.revision() < 0)
            throw new IllegalArgumentException("Invalid refill policy bounds");
        String pool = service.original().poolName();
        var rows = new ArrayList<RefillTarget>();
        rows.add(new RefillTarget(pool, new EligibilityQuery(Map.of()), policy.sharedCount()));
        var seen = new HashSet<EligibilityQuery>();
        for (var rule : policy.targets()) {
            var target = rule.target();
            var first = target.get(options.primaryDimension());
            var second = target.get(options.secondaryDimension());
            if (target.isEmpty() || target.size() != (first == null ? 0 : 1) + (second == null ? 0 : 1)
                    || first != null && (first.size() != 1 || !options.primary().containsKey(first.getFirst()))
                    || second != null && (second.size() != 1 || !options.secondary().containsKey(second.getFirst()))
                    || first != null && second != null && !options.supported().get(first.getFirst()).contains(second.getFirst()))
                throw new IllegalArgumentException("Unsupported service target");
            var row = new RefillTarget(pool, new EligibilityQuery(target), rule.count());
            if (!seen.add(targetPolicy().normalizeQuery(service.group(), row.target())))
                throw new IllegalArgumentException("Duplicate normalized target");
            if (rule.enabled()) rows.add(row);
        }
        return matching.catalog().normalizeRefill(service.group(), rows);
    }

    private TargetPoolPolicy targetPolicy() {
        return (TargetPoolPolicy) matching.policies().get(service.original().poolName());
    }

    private boolean matches(String group, String pool) {
        return service != null && service.group().equals(group) && service.original().poolName().equals(pool);
    }

    public @Nullable String source(TaskCaller caller, String group, String pool) {
        if (!matches(group, pool) || !caller.hasPermission("platform.use")
                || !caller.hasPermission(service.permission())) return null;
        try { caller.requireProject(service.project()); }
        catch (ServerException denied) { return null; }
        if (!compatible) return "incompatible";
        return saved.policy().enabled() ? "managed" : "default";
    }

    private void authorize(TaskCaller caller, String group, String pool) {
        caller.requirePermission("runtime.view");
        caller.requirePermission("platform.use");
        if (!matches(group, pool)) throw invalid(null);
        caller.requirePermission(service.permission());
        caller.requireProject(service.project());
    }

    public synchronized View get(TaskCaller caller, String group, String pool) {
        authorize(caller, group, pool);
        var policy = saved.policy();
        var round = control.lastRound();
        boolean admin = "admin".equals(caller.role());
        var others = new LinkedHashMap<EligibilityQuery, Integer>();
        if (round != null) round.others().forEach(row -> others.merge(
                targetPolicy().normalizeQuery(group, row.target()), row.count(), Math::max));
        var effective = new LinkedHashMap<>(others);
        var current = control.current();
        if (round != null && round.revision() == current.revision() && round.active()) {
            var rows = current.replacements().isEmpty() ? List.of(service.original()) : current.replacements();
            rows.forEach(row -> effective.merge(row.target(), row.count(), Math::max));
        }
        var queries = new ArrayList<EligibilityQuery>();
        queries.add(new EligibilityQuery(Map.of()));
        if (compatible) policy.targets().forEach(rule -> queries.add(new EligibilityQuery(rule.target())));
        return new View(service.displayName(), service.original().count(), policy, compatible, admin && store.isWritable(),
                round == null || round.revision() < 0 ? null : round.revision(), round == null ? null : round.observedAtMillis(),
                round != null && round.active(), demands(others), demands(effective),
                targetPolicy().observeCoverage(group, queries), admin ? service.options().get() : null,
                admin ? saved.modifiedBy() : null, saved.modifiedAt());
    }

    private static List<Demand> demands(Map<EligibilityQuery, Integer> targets) {
        return targets.entrySet().stream().map(e -> new Demand(e.getKey().query(), e.getValue())).toList();
    }

    public synchronized View put(TaskCaller caller, String group, String pool, Policy policy) {
        authorize(caller, group, pool);
        caller.requireAdmin();
        if (!store.isWritable() || !saved.policy().revision().equals(policy.revision())) throw conflict();
        var updated = new Policy(policy.revision() + 1, policy.enabled(), policy.sharedCount(), policy.targets());
        var next = new Saved(updated, caller.userId(), System.currentTimeMillis());
        var options = service.options().get();
        KernelPacerRuntime.RefillPlan prepared;
        try {
            prepared = plan(updated, validate(updated, options));
        } catch (IllegalArgumentException invalid) {
            throw invalid(invalid);
        }
        try {
            if (!store.savePolicy(service, next)) throw conflict();
        } catch (IOException failure) {
            throw new ServerException(ServerErrorCode.POOL_DIRECTORY_UNAVAILABLE, "pool.saveRefill",
                    "Could not persist refill policy", failure);
        }
        saved = next;
        compatible = true;
        control.publish(prepared);
        return get(caller, group, pool);
    }

    private static ServerException invalid(@Nullable Throwable cause) {
        return new ServerException(ServerErrorCode.INVALID_POOL_REQUEST, "pool.refill",
                "Invalid managed scope or refill target", cause);
    }

    private static ServerException conflict() {
        return new ServerException(ServerErrorCode.POOL_DIRECTORY_CONFLICT, "pool.saveRefill",
                "Read-only or stale refill policy", null);
    }
}
