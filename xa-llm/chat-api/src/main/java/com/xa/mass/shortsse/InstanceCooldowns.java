package com.xa.mass.shortsse;

import com.xa.mass.server.project.TargetPoolAdmissionService;
import com.xa.mass.server.worker.resource.WorkerPropertyQuery;
import com.xa.mass.server.worker.resource.WorkerResourceCommandService;
import com.xa.mass.shortsse.InstanceCooldownController.Instance;
import com.xa.mass.shortsse.InstanceCooldownController.Protection;
import com.xa.mass.shortsse.InstanceCooldownController.Receipt;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.context.SmartLifecycle;

/** Shared manual and automatic control of the verified current set. No inference-path callbacks. */
final class InstanceCooldowns implements SmartLifecycle {
    static final String PROPERTY = "llm.cooldownUntil";
    final Clock clock;
    private final TargetPoolAdmissionService targets;
    private final WorkerPropertyQuery query;
    private final WorkerResourceCommandService resources;
    private final AtomicBoolean writing = new AtomicBoolean();
    private final SupplyPolicy policy;
    private final ProviderQuotaSource source;
    private final Map<Instance, Account> accounts = new LinkedHashMap<>();
    private ScheduledExecutorService timer;

    // Retain only confirmed automatic deadlines. Manual writes invalidate any earlier observation.
    private static final class Account {
        final SupplyPolicy.Binding binding;
        final Map<String, Long> owned = new HashMap<>();
        volatile long revision;
        volatile Check last;
        Instant newest;
        Account(SupplyPolicy.Binding binding) { this.binding = binding; }
    }

    private record Check(long time, ProviderQuotaSource.Quota quota, SupplyPolicy.Decision decision, String issue, int unconfirmed) {}

    InstanceCooldowns(TargetPoolAdmissionService targets, WorkerPropertyQuery query, WorkerResourceCommandService resources,
                      Clock clock, SupplyPolicy policy, ProviderQuotaSource source) {
        this.targets = targets;
        this.query = query;
        this.resources = resources;
        this.clock = clock;
        this.policy = policy;
        this.source = source;
        if (policy != null && policy.enabled()) {
            if (!enabled()) throw new IllegalArgumentException(
                    "XA LLM supply-policy requires chat-model-target cooldown-until-property: " + PROPERTY);
            for (var binding : policy.instances()) accounts.put(binding.identity(), new Account(binding));
        }
    }

    private boolean enabled() {
        return targets.targetPoolForFunction(ChatChannel.GROUP, ChatResources.QUERY_FUNCTION)
                .filter(pool -> PROPERTY.equals(pool.cooldownUntilProperty())).isPresent();
    }

    WorkerPropertyQuery.Selection lookup(Instance i) {
        if (!enabled()) throw new Failure(409, "cooldown_not_enabled");
        return query.observe(ChatChannel.GROUP, i.builtIn() ? "xa-llm/" + i.hostKey() + "/" + i.providerId() : null,
                Map.of("llm.hostKey", i.hostKey(), "llm.providerId", i.providerId()), "llm.replica", PROPERTY);
    }

    Receipt change(Instance instance, String expected, Long until) {
        if (!writing.compareAndSet(false, true)) throw new Failure(409, "management_busy");
        try {
            var snapshot = lookup(instance);
            if (!snapshot.complete() || snapshot.deadlines().isEmpty() || !selection(instance, snapshot).equals(expected))
                throw new Failure(409, "selection_changed");
            var ids = List.copyOf(snapshot.deadlines().keySet());
            var account = accounts.get(instance);
            if (account == null) return patch(ids, until, null);
            synchronized (account) {
                account.revision++;
                account.owned.clear();
                return patch(ids, until, null);
            }
        } finally {
            writing.set(false);
        }
    }

    private Receipt patch(List<String> ids, Long until, Account automatic) {
        int applied = 0, unchanged = 0, failed = 0, unconfirmed = 0;
        for (int i = 0; i < ids.size(); i += 100) {
            if (automatic != null && (writing.get() || Thread.currentThread().isInterrupted() || clock.millis() >= until)) {
                failed += ids.size() - i;
                break;
            }
            var batch = ids.subList(i, Math.min(i + 100, ids.size()));
            var result = resources.patchSelection(ChatChannel.GROUP, batch, PROPERTY, until);
            applied += result.applied();
            unchanged += result.unchanged();
            failed += result.failed();
            unconfirmed += result.unconfirmed();
            // Partial receipts do not identify successful IDs. Never claim an uncertain deadline.
            if (automatic != null && result.failed() == 0)
                batch.forEach(id -> automatic.owned.put(id, until));
        }
        return new Receipt(ids.size(), applied, unchanged, failed, unconfirmed, failed + unconfirmed == 0);
    }

    // A stale page cannot address a replacement set. Never serialize individual IDs to the client.
    static String selection(Instance i, WorkerPropertyQuery.Selection snapshot) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update((i.hostKey() + "/" + i.providerId() + "/" + i.builtIn()).getBytes(StandardCharsets.UTF_8));
            snapshot.deadlines().keySet().stream().sorted().forEach(id ->
                    digest.update(("/" + id).getBytes(StandardCharsets.UTF_8)));
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    Protection protection(Instance instance, WorkerPropertyQuery.Selection snapshot, long now, int cooling) {
        var account = accounts.get(instance);
        if (account == null) return null;
        var last = account.last;
        if (last == null) return new Protection("unknown", null, null, null, null, null, 0);
        if (!snapshot.complete() || !Objects.equals(snapshot.providerUserId(), account.binding.providerUserId()))
            return new Protection("unknown", last.time, null, null, null, null, 0);
        if (last.decision == null || !last.quota.fresh(Instant.ofEpochMilli(now), interval() * 2))
            return new Protection(last.quota == null ? "unknown" : "stale", last.time, last.quota, null, null, null, 0);
        int n = snapshot.deadlines().size();
        int keep = last.decision.keep(n);
        boolean releasing;
        synchronized (account) {
            releasing = cooling > n - keep && account.owned.entrySet().stream()
                    .anyMatch(e -> e.getValue() > now && e.getValue().equals(snapshot.deadlines().get(e.getKey())));
        }
        String status = last.issue != null ? last.issue : cooling < n - keep ? "pending"
                : releasing ? "recovering" : last.decision.percent() == 0 ? "exhausted"
                : last.decision.percent() < 100 ? "protecting" : "normal";
        return new Protection(status, last.time, last.quota, last.decision.reason(), last.decision.percent(), keep, last.unconfirmed);
    }

    private long interval() { return policy.checkInterval().toMillis(); }

    void check() {
        for (var account : accounts.values()) {
            if (Thread.currentThread().isInterrupted()) return;
            try {
                check(account);
            } catch (Exception ignored) {
                // File and transport errors may contain private input. Publish only a bounded status.
                account.last = new Check(clock.millis(), null, null, "unknown", 0);
            }
        }
    }

    private void check(Account a) throws java.io.IOException {
        long revision = a.revision;
        long started = clock.millis();
        synchronized (a) { a.owned.values().removeIf(until -> until <= started); }
        var quota = source.read(a.binding);
        long now = clock.millis();
        if (a.newest != null && quota.observedAt().isBefore(a.newest)) {
            a.last = new Check(now, quota, null, "stale", 0);
            return;
        }
        if (!quota.fresh(clock.instant(), interval() * 2)) {
            a.last = new Check(now, quota, null, "stale", 0);
            return;
        }
        a.newest = quota.observedAt();
        var decision = policy.decide(quota);
        if (decision.percent() == 100) {
            a.last = new Check(now, quota, decision, null, 0);
            return;
        }
        if (writing.get()) return;
        var current = lookup(a.binding.identity());
        synchronized (a) {
            if (writing.get() || revision != a.revision || !quota.fresh(clock.instant(), interval() * 2)) return;
            if (!current.complete() || current.deadlines().isEmpty()
                    || !Objects.equals(current.providerUserId(), a.binding.providerUserId())) {
                a.last = new Check(now, quota, decision, "unknown", 0);
                return;
            }
            var result = protect(a, current.deadlines(), decision, clock.millis());
            a.last = new Check(now, quota, decision, result.complete() ? null : "partial", result.failed() + result.unconfirmed());
        }
    }

    // The query is ordered by Worker ID. Reserve the already protected slots first.
    private Receipt protect(Account a, Map<String, Long> current, SupplyPolicy.Decision decision, long now) {
        a.owned.entrySet().removeIf(e -> e.getValue() <= now || !e.getValue().equals(current.get(e.getKey())));
        int needed = current.size() - decision.keep(current.size());
        var eligible = new ArrayList<String>();
        var renew = new ArrayList<String>();
        for (var entry : current.entrySet()) {
            var id = entry.getKey();
            if (entry.getValue() <= now) eligible.add(id);
            else if (a.owned.containsKey(id)) renew.add(id);
            else needed--;
        }
        var updates = new ArrayList<String>();
        for (String id : renew) {
            if (needed <= 0) break;
            needed--;
            if (current.get(id) <= now + 2 * interval()) updates.add(id);
        }
        if (needed > 0) updates.addAll(eligible.subList(0, needed));
        return patch(updates, now + 3 * interval(), a);
    }

    @Override public synchronized void start() {
        if (accounts.isEmpty() || timer != null) return;
        timer = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("llm-quota").factory());
        timer.scheduleWithFixedDelay(this::check, 0, interval(), TimeUnit.MILLISECONDS);
    }

    @Override public synchronized boolean isRunning() { return timer != null; }

    @Override public synchronized void stop() {
        if (timer == null) return;
        timer.shutdownNow();
        try {
            timer.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        timer = null;
    }
}
