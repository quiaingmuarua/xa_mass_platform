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
import com.xa.mass.worker.javase.OfficialQuotas;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledFuture;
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
    private final OfficialQuotas official;
    private final Map<Instance, Account> accounts = new ConcurrentHashMap<>();
    private volatile boolean stopped;
    private ExecutorService requests;
    private ScheduledFuture<?> wake;
    private final PriorityQueue<Account> pending = new PriorityQueue<>(Comparator.comparingLong(a -> a.due));
    private final Set<Instance> inFlight = new HashSet<>();
    private int activeJobs;
    private ScheduledExecutorService timer;

    // Retain only confirmed automatic deadlines. Manual writes invalidate any earlier observation.
    private static final class Account {
        final Instance id;
        final String owner;
        final ProviderQuotaSource source;
        final OfficialQuotas.Reader reader;
        long due;
        final Map<String, Long> owned = new HashMap<>();
        volatile long revision;
        volatile Check last;
        Instant newest;
        Account(Instance id, String owner, ProviderQuotaSource source) {
            this.id = id;
            this.owner = owner;
            this.source = source;
            reader = source instanceof OfficialQuotas.Reader r ? r : null;
        }
        boolean current() { return reader == null || reader.current(); }
        String mode() { return reader == null ? "protect" : reader.settings().mode(); }
        Object guard() { return reader == null ? this : reader; }
    }

    private record Check(long time, ProviderQuotaSource.Quota quota, SupplyPolicy.Decision decision, String issue, int unconfirmed) {}

    InstanceCooldowns(TargetPoolAdmissionService targets, WorkerPropertyQuery query, WorkerResourceCommandService resources,
                      Clock clock, SupplyPolicy policy,
                      java.util.function.Function<SupplyPolicy.Binding, ProviderQuotaSource> local, OfficialQuotas official) {
        this.targets = targets;
        this.query = query;
        this.resources = resources;
        this.clock = clock;
        this.policy = policy;
        this.official = official;
        if (policy != null && policy.enabled()) {
            if (!enabled()) throw new IllegalArgumentException(
                    "XA LLM supply-policy requires chat-model-target cooldown-until-property: " + PROPERTY);
            for (var binding : policy.instances())
                accounts.put(binding.identity(), new Account(binding.identity(), binding.providerUserId(), local.apply(binding)));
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
            synchronized (account.guard()) {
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
            if (automatic != null && (stopped || !automatic.current() || writing.get() || Thread.currentThread().isInterrupted() || clock.millis() >= until)) {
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
        if (account == null || !account.current()) return null;
        var reader = account.reader;
        var last = account.last;
        var quota = last == null ? null : last.quota;
        boolean valid = last != null && last.decision != null &&
                quota.fresh(Instant.ofEpochMilli(now), interval() * 2);
        String queryStatus = last == null ? "pending" : last.decision == null ? last.issue : valid ? "ok" : "stale";
        boolean matched = snapshot.complete() && Objects.equals(snapshot.providerUserId(), account.owner);
        if (!matched) quota = null;
        int n = snapshot.deadlines().size();
        var decision = valid && matched ? last.decision : null;
        Integer keep = decision == null ? null : decision.keep(n);
        String status;
        if (!matched) status = "unknown";
        else if (!valid) status = queryStatus.equals("stale") ? "stale" : "unknown";
        else if (account.mode().equals("observe")) status = "observing";
        else {
            boolean releasing;
            synchronized (account.guard()) {
                releasing = cooling > n - keep && account.owned.entrySet().stream()
                        .anyMatch(e -> e.getValue() > now && e.getValue().equals(snapshot.deadlines().get(e.getKey())));
            }
            status = last.issue != null ? last.issue : cooling < n - keep ? "pending"
                    : releasing ? "recovering" : decision.percent() == 0 ? "exhausted"
                    : decision.percent() < 100 ? "protecting" : "normal";
        }
        return new Protection(status, last == null ? null : last.time, quota, decision == null ? null : decision.reason(),
                decision == null ? null : decision.percent(), keep, decision == null ? 0 : last.unconfirmed,
                reader == null ? "file" : reader.preset(), account.mode(), policy.thresholds(), queryStatus,
                reader == null ? null : reader.settings().currency(),
                reader == null ? null : reader.settings().referenceBalance(),
                !matched || reader == null ? null : reader.details());
    }

    private long interval() { return policy.checkInterval().toMillis(); }

    void check() {
        for (var account : accounts.values()) {
            if (Thread.currentThread().isInterrupted()) return;
            if (account.reader == null) attempt(account, null);
        }
    }

    private void attempt(Account a, OfficialQuotas.Reader.Batch batch) {
        if (stopped || !a.current()) return;
        try {
            check(a, batch);
        } catch (Exception failure) {
            // Keep the last reading for display only. Never propagate supplier text or retry a GET.
            String reason = failure instanceof ProviderQuotaSource.Unavailable safe ? safe.getMessage() : "unknown";
            var previous = a.last;
            a.last = new Check(clock.millis(), previous == null || batch != null ? null : previous.quota, null, reason, 0);
        }
    }

    private void check(Account a, OfficialQuotas.Reader.Batch batch) throws java.io.IOException {
        long revision = a.revision;
        long started = clock.millis();
        synchronized (a.guard()) { a.owned.values().removeIf(until -> until <= started); }
        var quota = batch == null ? a.source.read() : a.reader.read(batch);
        if (stopped || !a.current()) return;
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
        if (decision.percent() == 100 || a.mode().equals("observe")) {
            a.last = new Check(now, quota, decision, null, 0);
            return;
        }
        if (writing.get()) return;
        var current = lookup(a.id);
        synchronized (a.guard()) {
            if (stopped || !a.current() || writing.get() || revision != a.revision || !quota.fresh(clock.instant(), interval() * 2)) return;
            if (!current.complete() || current.deadlines().isEmpty()
                    || !Objects.equals(current.providerUserId(), a.owner)) {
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

    // One due entry per idle instance. HTTP never runs on the file-check thread.
    private synchronized void refreshOfficial() {
        if (timer == null || stopped) return;
        var live = official.readers();
        accounts.values().removeIf(a -> !a.current());
        pending.removeIf(a -> !a.current());
        live.forEach((id, reader) -> {
            if (!accounts.containsKey(id)) {
                var a = new Account(id, null, reader);
                // Staggered installs converge on one deadline per installed Gateway credential.
                if (reader.settings().magpie()) {
                    for (var peer : accounts.values()) {
                        if (peer.reader != null && reader.together(peer.reader)) {
                            a.due = peer.due;
                            break;
                        }
                    }
                }
                accounts.put(id, a);
                if (!inFlight.contains(id)) pending.add(a);
            }
        });
        dispatch();
    }

    private synchronized void dispatch() {
        if (timer == null || stopped) return;
        if (wake != null) wake.cancel(false);
        wake = null;
        while (activeJobs < 4 && !pending.isEmpty()) {
            var a = pending.peek();
            long now = clock.millis();
            if (a.due > now) {
                wake = timer.schedule(this::dispatch, a.due - now, TimeUnit.MILLISECONDS);
                return;
            }
            pending.remove();
            if (!a.current()) continue;
            var group = new ArrayList<Account>();
            group.add(a);
            boolean magpie = a.reader.settings().magpie();
            if (magpie) pending.removeIf(peer -> {
                if (peer.due > now || !a.reader.together(peer.reader)) return false;
                group.add(peer);
                return true;
            });
            for (var item : group) {
                inFlight.add(item.id);
                item.due = now + interval();
            }
            activeJobs++;
            requests.execute(() -> {
                try {
                    var batch = magpie ? a.reader.new Batch(group.stream().map(item -> item.reader).toList()) : null;
                    for (var item : group) attempt(item, batch);
                } finally { finished(group); }
            });
        }
    }

    private synchronized void finished(List<Account> group) {
        activeJobs--;
        for (var a : group) {
            inFlight.remove(a.id);
            var next = accounts.get(a.id);
            if (!stopped && next != null && next.current()) pending.add(next);
        }
        dispatch();
    }

    @Override public synchronized void start() {
        if (timer != null || accounts.isEmpty() && !official.allowed()) return;
        stopped = false;
        var scheduler = new java.util.concurrent.ScheduledThreadPoolExecutor(1,
                Thread.ofPlatform().daemon().name("llm-quota").factory());
        scheduler.setRemoveOnCancelPolicy(true);
        timer = scheduler;
        if (!accounts.isEmpty()) timer.scheduleWithFixedDelay(this::check, 0, interval(), TimeUnit.MILLISECONDS);
        if (official.allowed()) {
            requests = Executors.newFixedThreadPool(4, Thread.ofPlatform().daemon().name("llm-quota-http-", 1).factory());
            official.onChange(this::refreshOfficial);
            refreshOfficial();
        }
    }

    @Override public synchronized boolean isRunning() { return timer != null; }

    @Override public void stop() {
        ExecutorService scheduled, http;
        synchronized (this) {
            if (timer == null) return;
            stopped = true;
            official.onChange(() -> {});
            scheduled = timer;
            timer = null;
            http = requests;
            pending.clear();
            accounts.values().removeIf(a -> a.reader != null);
            scheduled.shutdownNow();
            if (http != null) {
                official.cancel();
                http.shutdownNow();
            }
        }
        try {
            scheduled.awaitTermination(5, TimeUnit.SECONDS);
            if (http != null) http.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
