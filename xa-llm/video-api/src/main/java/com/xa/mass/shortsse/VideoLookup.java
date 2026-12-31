package com.xa.mass.shortsse;

import com.xa.mass.shortsse.VideoExchange.Origin;
import com.xa.mass.shortsse.VideoTaskStore.Task;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/** Only unfinished work is recovered. Neither an idle tick nor a customer's status read schedules any work. */
final class VideoLookup implements AutoCloseable {
    private static final int BATCH = 20;
    private final VideoTaskStore store;
    private final VideoExchange exchange;
    private final Map<String,Task> pending = new ConcurrentHashMap<>();
    private final Map<String,Task> uncertain = new ConcurrentHashMap<>();
    private final Map<String,Integer> missing = new ConcurrentHashMap<>();
    private final Map<String,Account> accounts = new ConcurrentHashMap<>();
    private final ScheduledExecutorService timer;
    private final java.util.concurrent.ExecutorService workers = Executors.newFixedThreadPool(4,
            Thread.ofVirtual().name("video-lookup-", 0).factory());

    private static final class Account {
        final ReentrantLock lock = new ReentrantLock();
        volatile Long lastSuccess;
        volatile int largestBatch;
        volatile long ignoredResults;
        void ignored(int count) { ignoredResults += count; } // Only written under this account's lock.
        long resumeAt;
        String lastLookup = "";
    }

    private record Link(long expires, Map<String,String> content) {
        @Override public String toString() { return "VideoLinks[redacted]"; }
    }
    // Capability URLs never leave memory except on an authorized read.
    private final LinkedHashMap<String,Link> links = new LinkedHashMap<>(128, 0.75f, true);

    VideoLookup(VideoTaskStore store, VideoExchange exchange, ManagedBuiltInChatHost host) {
        this.store = store;
        this.exchange = exchange;
        store.restore().forEach(this::watch);
        host.observeVideo(this::status);
        timer = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("llm-video-lookup").factory());
        timer.scheduleWithFixedDelay(this::tick, 10, 10, TimeUnit.SECONDS);
    }

    void watch(Task task) {
        if (task.active()) pending.put(task.id(), task);
        else if ("uncertain".equals(task.state())) uncertain.put(task.id(), task);
    }

    private ManagedBuiltInChatHost.VideoStatus status(String id, boolean stopped) {
        int queued = 0, running = 0, unknown = 0;
        for (var task : pending.values()) {
            if (!task.origin().instance().equals(id)) continue;
            if (task.error() != null) unknown++;
            else if (task.state().equals("queued")) queued++;
            else running++;
        }
        for (var task : uncertain.values())
            if (task.origin() != null && id.equals(task.origin().instance())) unknown++;
        var account = accounts.get(id);
        return new ManagedBuiltInChatHost.VideoStatus(stopped, queued, running, unknown,
                account == null ? null : account.lastSuccess, account == null ? 0 : account.largestBatch,
                account == null ? 0 : account.ignoredResults);
    }

    private void tick() {
        if (pending.isEmpty()) return;
        // One lane per original account. No concurrent poll of the same IDs, even if one supplier stalls.
        var groups = new LinkedHashMap<String,Map<Origin,List<Task>>>();
        pending.values().forEach(t -> groups.computeIfAbsent(t.origin().instance(), ignored -> new LinkedHashMap<>())
                .computeIfAbsent(t.origin(), ignored -> new ArrayList<>()).add(t));
        var work = new ArrayList<java.util.concurrent.Callable<Void>>();
        groups.forEach((id, models) -> work.add(() -> {
            var account = accounts.computeIfAbsent(id, ignored -> new Account());
            account.lock.lockInterruptibly();
            try {
                // Distinct models on one credential share an account lock and rate limit. Skipping a
                // contended lock here could indefinitely starve the second model after a restart.
                // Each immutable instance points to one channel. New API has no batch endpoint.
                if (exchange.newApi(models.keySet().iterator().next().channel())) {
                    var ready = models.values().stream().flatMap(List::stream)
                            .sorted(java.util.Comparator.comparing(Task::id)).toList();
                    int start = 0;
                    while (start < ready.size() && ready.get(start).id().compareTo(account.lastLookup) <= 0) start++;
                    for (int i = 0; i < Math.min(BATCH, ready.size()); i++) {
                        if (!eligible(account) || Thread.currentThread().isInterrupted()) break;
                        var task = ready.get((start + i) % ready.size());
                        account.lastLookup = task.id();
                        var result = exact(account, task);
                        if (result != null) apply(account, task, result);
                    }
                    return null;
                }
                for (var group : models.entrySet()) {
                    var tasks = group.getValue();
                    for (int from = 0; from < tasks.size() && !Thread.currentThread().isInterrupted(); from += BATCH) {
                        if (!eligible(account)) return null;
                        lookup(account, group.getKey(), tasks.subList(from, Math.min(from + BATCH, tasks.size())));
                    }
                }
            } catch (RuntimeException failure) {
                // Retain all unconfirmed tasks. No response, key or URL in logs.
                defer(account, 10);
            } finally { account.lock.unlock(); }
            return null;
        }));
        try { workers.invokeAll(work); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
    }

    private Account account(Origin origin) {
        return accounts.computeIfAbsent(origin.instance(), ignored -> new Account());
    }
    private static void defer(Account account, int seconds) {
        account.resumeAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(Math.max(seconds, 1));
    }
    private static boolean eligible(Account account) {
        return account.resumeAt == 0 || System.nanoTime() - account.resumeAt >= 0;
    }

    private void lookup(Account account, Origin origin, List<Task> tasks) {
        var ids = tasks.stream().map(Task::upstream).toList();
        var reply = exchange.query(origin, "batch", ids);
        if (!reply.success() && reply.status() != 400 && reply.status() != 404) {
            defer(account, Math.max(10, reply.retryAfter()));
            return;
        }
        Map<String,SeedanceProtocol.Status> results = reply.success()
                ? SeedanceProtocol.results(reply.body(), true, Set.copyOf(ids), account::ignored) : Map.of();
        account.largestBatch = Math.max(account.largestBatch, results.size());
        // Process all valid batch results first. A single missing item must not starve its peers.
        for (var task : tasks) {
            var result = results.get(task.upstream());
            if (result != null) apply(account, task, result);
        }
        for (var task : tasks) {
            if (results.containsKey(task.upstream())) continue;
            if (!eligible(account) || Thread.currentThread().isInterrupted()) break;
            var result = exact(account, task);
            if (result != null) apply(account, task, result);
        }
    }

    private SeedanceProtocol.Status exact(Account account, Task task) {
        var reply = exchange.query(task.origin(), "lookup", List.of(task.upstream()));
        if (reply.status() == 404 && task.active()) {
            if (missing.merge(task.id(), 1, Integer::sum) >= 3 && task.error() == null)
                pending.put(task.id(), store.advance(task, new SeedanceProtocol.Status(task.state(),
                        task.created(), task.updated(), Map.of(), null, null, "video_lookup_missing", Map.of())));
            return null;
        }
        if (!reply.success()) {
            defer(account, Math.max(10, reply.retryAfter()));
            return null;
        }
        if (exchange.newApi(task.channel())) {
            var result = NewApiVideo.result(reply.body(), task.upstream());
            if (result == null) account.ignored(1);
            else account.largestBatch = Math.max(1, account.largestBatch);
            return result;
        }
        return SeedanceProtocol.results(reply.body(), false, Set.of(task.upstream()), account::ignored)
                .get(task.upstream());
    }

    private void apply(Account account, Task task, SeedanceProtocol.Status result) {
        var next = store.advance(task, result);
        account.lastSuccess = System.currentTimeMillis();
        missing.remove(task.id());
        if (next.active()) pending.replace(task.id(), next);
        else {
            if (next.state().equals("succeeded") && !result.links().isEmpty()) remember(task.id(), result.links());
            pending.remove(task.id());
        }
    }

    private synchronized void remember(String id, Map<String,String> content) {
        links.put(id, new Link(System.nanoTime() + TimeUnit.SECONDS.toNanos(content.isEmpty() ? 10 : 120), content));
        while (links.size() > 1024) links.pollFirstEntry();
    }

    private synchronized Map<String,String> cached(String id) {
        var link = links.get(id);
        if (link == null) return null;
        if (System.nanoTime() - link.expires < 0) return link.content;
        links.remove(id);
        return null;
    }

    Map<String,String> media(Task task, boolean refresh) {
        if (!task.state().equals("succeeded")) return Map.of();
        var value = cached(task.id());
        if (value != null || !refresh) return value == null ? Map.of() : value;
        var account = account(task.origin());
        account.lock.lock();
        try {
            value = cached(task.id());
            if (value != null) return value;
            if (!eligible(account)) throw new Failure(503, "video_lookup_delayed");
            var result = exact(account, task);
            value = result == null ? Map.of() : result.links();
            remember(task.id(), value);
            return value;
        } finally { account.lock.unlock(); }
    }

    void delete(Task task) {
        if (exchange.newApi(task.channel())) throw new Failure(409, "video_delete_unsupported");
        boolean cancel = task.state().equals("queued") && exchange.cancelsQueued(task.origin());
        if (task.active() && !cancel) throw new Failure(400, "video_not_terminal");
        var account = account(task.origin());
        account.lock.lock();
        try {
            if (!eligible(account)) throw new Failure(503, "video_lookup_delayed");
            // DELETE has two meanings in Ark. Do not turn an intended cancellation into a later deletion.
            if (cancel) {
                var latest = store.owned(task.user(), task.key(), task.id());
                if (!latest.state().equals("queued")) throw new Failure(409, "video_state_changed");
                var fresh = exact(account, latest);
                if (fresh == null) throw new Failure(503, "video_lookup_delayed");
                if (!fresh.state().equals("queued")) {
                    apply(account, latest, fresh);
                    throw new Failure(409, "video_state_changed");
                }
            } else {
                store.owned(task.user(), task.key(), task.id());
            }
            var result = exchange.query(task.origin(), "delete", List.of(task.upstream()));
            if (!result.success()) {
                if (result.status() == 429) defer(account, Math.max(10, result.retryAfter()));
                throw new Failure(502, "video_delete_unconfirmed");
            }
            if (cancel) {
                // Keep a cancelled task visible. Only a verified status can close a still-active task.
                var confirmed = exact(account, task);
                if (confirmed != null) apply(account, task, confirmed);
                if (confirmed == null || !confirmed.state().equals("cancelled"))
                    throw new Failure(502, "video_cancel_unconfirmed");
                return;
            }
            store.hide(task);
            synchronized (this) { links.remove(task.id()); }
        } finally { account.lock.unlock(); }
    }

    @Override public void close() {
        timer.shutdownNow();
        workers.shutdownNow();
        try { workers.awaitTermination(5, TimeUnit.SECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        synchronized (this) { links.clear(); }
    }
}
