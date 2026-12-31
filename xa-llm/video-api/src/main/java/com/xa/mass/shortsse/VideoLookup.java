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
    // Only the identifiers known after the one provider call survive a local link failure.
    // Never retain the input or reissue a create. A restart recovers an unlinked intent as uncertain.
    private record LinkAttempt(Task intent, Origin origin,String upstream,String error) {}
    private final Map<String,LinkAttempt> unlinked = new ConcurrentHashMap<>();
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

    Task submitted(Task task,Origin origin,String upstream,String error) {
        try {
            var linked=store.submitted(task,origin,upstream,error);
            watch(linked);
            return linked;
        }
        catch (Failure failure) {
            if ("video_storage_unavailable".equals(failure.reason))
                unlinked.put(task.id(),new LinkAttempt(task,origin,upstream,error));
            throw failure;
        }
    }

    void watch(Task task) {
        if (task.active()) pending.put(task.id(), task);
        else if (task.unresolved() || "uncertain".equals(task.state()) && task.receipt()==null) uncertain.put(task.id(), task);
    }

    private ManagedBuiltInChatHost.VideoStatus status(String id, boolean stopped) {
        int queued = 0, running = 0, unknown = 0;
        for (var task : pending.values()) {
            if (!task.origin().instance().equals(id)) continue;
            if (task.error() != null || task.review()!=null) unknown++;
            else if (task.state().equals("queued")) queued++;
            else running++;
        }
        for (var operation:unlinked.values())
            if (operation.origin!=null && id.equals(operation.origin.instance())) unknown++;
        for (var task : uncertain.values())
            if (task.origin() != null && id.equals(task.origin().instance())) unknown++;
        var account = accounts.get(id);
        return new ManagedBuiltInChatHost.VideoStatus(stopped, queued, running, unknown,
                account == null ? null : account.lastSuccess, account == null ? 0 : account.largestBatch,
                account == null ? 0 : account.ignoredResults);
    }

    void tick() {
        if (!unlinked.isEmpty()) {
            for (var attempt:unlinked.values()) {
                try {
                    watch(store.submitted(attempt.intent,attempt.origin,attempt.upstream,attempt.error));
                    unlinked.remove(attempt.intent.id(),attempt);
                } catch (RuntimeException unavailable) { break; }
            }
        }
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
                // Each immutable instance points to one channel. The /doubao endpoint only accepts single task reads.
                if (exchange.singleLookup(models.keySet().iterator().next().channel())) {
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
        VideoExchange.Reply reply;
        try { reply = exchange.query(origin, "batch", ids); }
        catch (Failure unavailable) {
            tasks.forEach(t -> unavailable(t,false));
            throw unavailable;
        }
        if (!reply.success() && reply.status() != 400 && reply.status() != 404) {
            tasks.forEach(t -> unavailable(t,false));
            defer(account, Math.max(10, reply.retryAfter()));
            return;
        }
        Map<String,SeedanceProtocol.Status> results;
        try {
            results=reply.success()?SeedanceProtocol.results(reply.body(),true,Set.copyOf(ids),account::ignored):Map.of();
        } catch (Failure invalid) {
            tasks.forEach(t -> unavailable(t,false));
            throw invalid;
        }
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

    // Record one durable review reason only after repeated failed observations.
    // Missing responses, account withdrawal and throttling never imply a free task.
    private void unavailable(Task task,boolean absent) {
        if (!task.active() || task.receipt()!=null || task.error()!=null || !absent && !task.funded()) return;
        if (missing.merge(task.id(),1,Integer::sum)<3) return;
        var marked=store.advance(task,new SeedanceProtocol.Status(task.state(),task.created(),task.updated(),
                Map.of(),null,null,absent?"video_lookup_missing":"video_lookup_unavailable",Map.of()));
        pending.replace(task.id(),marked);
    }

    private SeedanceProtocol.Status exact(Account account, Task task) {
        VideoExchange.Reply reply;
        try { reply=exchange.query(task.origin(), "lookup", List.of(task.upstream())); }
        catch (Failure failure) {
            unavailable(task,false);
            throw failure;
        }
        if (!reply.success()) {
            unavailable(task,reply.status()==404);
            if (reply.status()!=404) defer(account, Math.max(10, reply.retryAfter()));
            return null;
        }
        SeedanceProtocol.Status result;
        try {
            result=SeedanceProtocol.results(reply.body(),false,Set.of(task.upstream()),account::ignored)
                    .get(task.upstream());
        } catch (Failure invalid) {
            unavailable(task,false);
            throw invalid;
        }
        if (result != null) account.largestBatch = Math.max(1, account.largestBatch);
        else unavailable(task,false);
        return result;
    }

    private void apply(Account account, Task task, SeedanceProtocol.Status result) {
        var next = store.advance(task, result);
        account.lastSuccess = System.currentTimeMillis();
        missing.remove(task.id());
        if (next.unresolved() && next.state().equals("succeeded")) {
            // No change to the confirmed execution. A missing meter gets one more
            // exact lookup on operator request, never another create.
            pending.remove(task.id());
            uncertain.put(task.id(),next);
        } else if (next.active()) pending.replace(task.id(), next);
        else {
            if (next.state().equals("succeeded") && !result.links().isEmpty()) remember(task.id(), result.links());
            pending.remove(task.id());
        }
    }

    Task recheck(Task input) {
        if (input.upstream()==null || input.origin()==null) {
            if (!input.unresolved()) throw new Failure(409,"video_state_changed");
            return store.checked(input);
        }
        var account=account(input.origin());
        account.lock.lock();
        try {
            var task=store.get(input.id());
            if (!task.unresolved() && (task.receipt()==null || !"waived".equals(task.receipt().status())))
                throw new Failure(409,"video_state_changed");
            if (!eligible(account)) throw new Failure(503,"video_lookup_delayed");
            SeedanceProtocol.Status result;
            try { result=exact(account,task); }
            catch(Failure failure) {
                if (!Set.of("video_supply_unavailable","video_exchange_unavailable","video_receipt","video_response")
                        .contains(failure.reason)) throw failure;
                defer(account,10);
                result=null;
            }
            // A check attempted after the backoff can itself be inconclusive. Preserve
            // its timestamp even when the provider applies a new rate limit.
            if (task.receipt()!=null) {
                if (result!=null && result.completion()!=null && result.state().equals("succeeded"))
                    return store.late(task);
                return task;
            }
            if (result!=null) apply(account,task,result);
            var now=store.get(task.id());
            if (!now.unresolved()) { uncertain.remove(task.id()); return now; }
            if (result!=null && !result.state().equals("succeeded")) throw new Failure(409,"video_state_changed");
            return store.checked(now);
        } finally { account.lock.unlock(); }
    }

    Task waive(Task task,VideoTaskStore.Waiver decision) {
        var account=task.origin()==null ? null : account(task.origin());
        if(account!=null) account.lock.lock();
        try {
            var result=store.waive(task,decision);
            uncertain.remove(task.id());
            if (result.active()) pending.replace(task.id(),result);
            else pending.remove(task.id());
            return result;
        } finally { if(account!=null) account.lock.unlock(); }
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
            if (result!=null) {
                if (task.unresolved()) apply(account,task,result);
                else if (task.receipt()!=null) store.advance(task,result);
            }
            value = result == null ? Map.of() : result.links();
            remember(task.id(), value);
            return value;
        } finally { account.lock.unlock(); }
    }

    void delete(Task task) {
        if (task.unresolved()) throw new Failure(409,"video_state_changed");
        if (exchange.singleLookup(task.channel())) throw new Failure(409, "video_delete_unsupported");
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
