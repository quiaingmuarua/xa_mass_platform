package com.xa.mass.server.task.call;

import com.xa.mass.server.task.call.TaskRpcStageEvent;

import com.xa.mass.kernel.task.TaskRuntime.TaskItemResult;
import com.xa.mass.server.api.v1.contract.task.TaskItemResultResponse;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.DelayQueue;
import java.util.concurrent.Delayed;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.async.DeferredResult;

@Component
public final class TaskRpcWaitRegistry {

    /** Passive, low-cardinality wait completion observer; exceptions are ignored. */
    @FunctionalInterface
    public interface WaitMetricsSink {
        WaitMetricsSink NOOP = (outcome, durationNanos) -> {};

        void onWaitCompleted(String outcome, long durationNanos);
    }

    private final int maxWaiters;
    private final int maxPendingObservations;
    private final long initialProbeIntervalMillis;
    private final long normalProbeIntervalMillis;
    private final long longProbeIntervalMillis;
    private volatile WaitMetricsSink metricsSink = WaitMetricsSink.NOOP;
    private final DelayQueue<DueItem> dueItems = new DelayQueue<>();
    private final Map<ItemKey, ItemWaitGroup> groups = new LinkedHashMap<>();
    private int waiterCount;
    /** Lock-free mirror of waiterCount so a Result notice with no waiters costs no lock. */
    private volatile int activeWaiters;
    // These single-item consumers already hold an application slot. They share
    // the probe and its per-round limit, without borrowing HTTP waiter capacity.
    private volatile int localWaiters;
    private int pendingObservationCount;
    /** Lock-free mirror of pendingObservationCount for non-blocking gauge reads. */
    private volatile int pendingObservations;
    private long nextGeneration;
    private long nextWaiterId;
    private boolean closed;

    public TaskRpcWaitRegistry(TaskRpcProperties properties) {
        this.maxWaiters = properties.maxWaiters();
        this.maxPendingObservations =
                properties.maxPendingObservations();
        this.initialProbeIntervalMillis =
                properties.initialProbeIntervalMillis();
        this.normalProbeIntervalMillis =
                properties.normalProbeIntervalMillis();
        this.longProbeIntervalMillis =
                properties.longProbeIntervalMillis();
    }

    public void setMetricsSink(WaitMetricsSink metricsSink) {
        this.metricsSink = Objects.requireNonNull(metricsSink, "metricsSink");
    }

    public boolean tryRegister(
            String taskId,
            List<String> messageIds,
            Map<String, TaskItemResult> observedResults,
            DeferredResult<Map<String, TaskItemResultResponse>> deferred
    ) {
        return tryRegister(taskId, messageIds, observedResults, deferred, java.util.function.Function.identity());
    }

    public <T> boolean tryRegister(String taskId, List<String> messageIds,
            Map<String, TaskItemResult> observedResults, DeferredResult<T> deferred,
            java.util.function.Function<Map<String, TaskItemResultResponse>, T> mapping) {
        long admittedAt = TaskRpcStageEvent.start();
        List<String> orderedIds = List.copyOf(messageIds);
        var observed = new LinkedHashMap<String, TaskItemResult>();
        orderedIds.forEach(messageId -> {
            TaskItemResult result = observedResults.get(messageId);
            if (result != null) {
                observed.put(messageId, result);
            }
        });
        var pending = new LinkedHashSet<ItemKey>();
        orderedIds.forEach(messageId -> {
            if (!observed.containsKey(messageId)) {
                pending.add(new ItemKey(taskId, messageId));
            }
        });
        if (pending.isEmpty()) {
            deferred.setResult(mapping.apply(TaskItemResultResponse.fromObservedResults(
                    orderedIds,
                    observed
            )));
            recordWait("immediate", 0L);
            return true;
        }

        BatchWaiter waiter = null;
        int admittedPending = 0;
        String rejectedOutcome = null;
        synchronized (this) {
            if (closed) {
                TaskRpcStageEvent.batch(admittedAt, "WAIT_CLOSED", orderedIds.size(), 0, false);
                rejectedOutcome = "closed";
            } else if (waiterCount >= maxWaiters
                    || pending.size() > maxPendingObservations
                            - pendingObservationCount) {
                TaskRpcStageEvent.batch(admittedAt, "WAIT_REJECTED", orderedIds.size(), 0, false);
                rejectedOutcome = "rejected";
            } else {
                waiter = new BatchWaiter(
                        this,
                        orderedIds,
                        observed,
                        pending,
                        response -> {
                            try { deferred.setResult(mapping.apply(response)); }
                            catch (RuntimeException error) { deferred.setErrorResult(error); }
                        },
                        System.nanoTime(),
                        ++nextWaiterId
                );
                for (ItemKey key : pending) {
                    ItemWaitGroup group = groups.computeIfAbsent(
                            key,
                            ItemWaitGroup::new
                    );
                    group.waiters.add(waiter);
                    if (!group.scheduled && !group.inFlight) {
                        schedule(group, 0);
                    }
                }
                waiterCount++;
                activeWaiters = waiterCount;
                pendingObservationCount += pending.size();
                pendingObservations = pendingObservationCount;
                admittedPending = pending.size();
            }
        }
        if (rejectedOutcome != null) {
            recordWait(rejectedOutcome, 0L);
            return false;
        }
        BatchWaiter admittedWaiter = waiter;
        TaskRpcStageEvent.items(admittedAt, "WAIT_ADMITTED", taskId, orderedIds, admittedPending, false);
        deferred.onTimeout(() -> admittedWaiter.completeNotObserved("WAIT_TIMEOUT"));
        deferred.onError(ignored -> admittedWaiter.cancel());
        deferred.onCompletion(admittedWaiter::cancel);
        return true;
    }

    public List<ProbeRequest> takeDueBatch(int maxItems)
            throws InterruptedException {
        if (maxItems <= 0) {
            throw new IllegalArgumentException("maxItems must be positive");
        }
        while (true) {
            var dueBatch = new ArrayList<DueItem>(maxItems);
            dueBatch.add(dueItems.take());
            if (maxItems > 1) {
                dueItems.drainTo(dueBatch, maxItems - 1);
            }
            List<ProbeRequest> requests = activateDueItems(dueBatch);
            if (!requests.isEmpty()) {
                return requests;
            }
        }
    }

    /**
     * Reserve the receiving waiters before consuming. A due batch alone is not
     * permission to take: its waiters may already have timed out. No registry
     * monitor is held while acquiring the waiter gates or calling Redis.
     */
    ProbeBatch beginProbe(List<ProbeRequest> requests) {
        var recipients = new LinkedHashMap<ProbeRequest, List<BatchWaiter>>();
        synchronized (this) {
            if (!closed) {
                for (ProbeRequest request : requests) {
                    ItemWaitGroup group = groups.get(new ItemKey(request.taskId(), request.messageId()));
                    if (group != null && group.inFlight) {
                        recipients.put(request, List.copyOf(group.waiters));
                    }
                }
            }
        }
        List<BatchWaiter> waiters = recipients.values().stream()
                .flatMap(List::stream).distinct()
                .sorted(java.util.Comparator.comparingLong(waiter -> waiter.id))
                .toList();
        waiters.forEach(waiter -> waiter.completionGate.lock());
        var admitted = new ArrayList<ProbeRequest>();
        var locals = new ArrayList<LocalObservation>();
        // Reserve exact local recipients at the same boundary as ordinary waiters.
        // A closed registration cannot admit a new take. A late replacement cannot
        // inherit an earlier take's result or its uncertain outcome.
        synchronized (this) {
            recipients.forEach((request, batch) -> {
                var key = new ItemKey(request.taskId(), request.messageId());
                ItemWaitGroup group = groups.get(key);
                LocalObservation local = closed || group == null ? null : group.local;
                if (local != null) locals.add(local);
                if (local != null || batch.stream().anyMatch(w -> !w.completed && w.pending.contains(key))) {
                    admitted.add(request);
                }
            });
        }
        return new ProbeBatch(admitted, waiters, locals);
    }

    record ProbeBatch(List<ProbeRequest> requests, List<BatchWaiter> waiters,
                      List<LocalObservation> locals) implements AutoCloseable {
        void deliverLocal(Map<String, TaskItemResult> results) {
            for (var local : locals) {
                var result = results.get(local.key.messageId);
                if (result != null) local.finish(TaskItemResultResponse.from(result));
            }
        }

        void unconfirmed() {
            for (var local : locals) local.finish(TaskItemResultResponse.notObserved());
        }

        @Override public void close() {
            for (int index = waiters.size() - 1; index >= 0; index--) {
                waiters.get(index).completionGate.unlock();
            }
        }
    }

    public void completeResult(
            String taskId,
            String messageId,
            TaskItemResult result
    ) {
        java.util.Objects.requireNonNull(result, "result");
        ItemKey key = new ItemKey(taskId, messageId);
        List<BatchWaiter> waiters;
        synchronized (this) {
            ItemWaitGroup group = groups.get(key);
            if (group == null) {
                return;
            }
            waiters = List.copyOf(group.waiters);
        }
        waiters.forEach(waiter -> waiter.completeResult(key, result));
    }

    /**
     * Best-effort in-process hint that these Results were just stored: waiting Items become
     * due now, and an Item whose probe is in flight is probed again right after it. Completion
     * still comes only from a probe read, so a lost or remote-instance notice keeps the interval.
     */
    public void wake(String taskId, List<String> messageIds) {
        if ((activeWaiters == 0 && localWaiters == 0) || messageIds.isEmpty()) {
            return;
        }
        synchronized (this) {
            if (closed) {
                return;
            }
            for (String messageId : messageIds) {
                ItemWaitGroup group = groups.get(new ItemKey(taskId, messageId));
                if (group == null || group.empty()) {
                    continue;
                }
                if (group.inFlight) {
                    group.wakeRequested = true;
                } else {
                    schedule(group, 0);
                }
            }
        }
    }

    public synchronized void finishProbe(
            String taskId,
            String messageId,
            long retryDelayMillis
    ) {
        ItemKey key = new ItemKey(taskId, messageId);
        ItemWaitGroup group = groups.get(key);
        if (group == null) {
            return;
        }
        group.inFlight = false;
        boolean woken = group.wakeRequested;
        group.wakeRequested = false;
        if (group.empty()) {
            groups.remove(key);
        } else if (!group.scheduled) {
            schedule(
                    group,
                    retryDelayMillis > 0
                            ? retryDelayMillis
                            : woken ? 0 : intervalForWaiterAgeMillis(
                                    oldestWaiterAgeMillis(group)
                            )
            );
        }
    }

    public void shutdown() {
        List<BatchWaiter> waiters;
        List<LocalObservation> locals;
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            locals = groups.values().stream().map(group -> group.local).filter(Objects::nonNull).toList();
            waiters = groups.values().stream()
                    .flatMap(group -> group.waiters.stream())
                    .distinct()
                    .toList();
        }
        locals.forEach(local -> local.finish(TaskItemResultResponse.notObserved()));
        waiters.forEach(waiter -> waiter.completeNotObserved("WAIT_SHUTDOWN"));
        dueItems.clear();
    }

    long intervalForWaiterAgeMillis(long ageMillis) {
        if (ageMillis <= 1_000) {
            return initialProbeIntervalMillis;
        }
        if (ageMillis <= 5_000) {
            return normalProbeIntervalMillis;
        }
        return longProbeIntervalMillis;
    }

    public int activeWaiterCount() {
        return activeWaiters;
    }

    public int pendingObservationCountSnapshot() {
        return pendingObservations;
    }

    synchronized int waiterCount() {
        return waiterCount;
    }

    synchronized int pendingObservationCount() {
        return pendingObservationCount;
    }

    private void recordWait(String outcome, long durationNanos) {
        try {
            metricsSink.onWaitCompleted(outcome, Math.max(0L, durationNanos));
        } catch (RuntimeException ignored) {
            // Best-effort telemetry must never interfere with wait completion.
        }
    }

    private synchronized List<ProbeRequest> activateDueItems(
            List<DueItem> dueBatch
    ) {
        var requests = new ArrayList<ProbeRequest>(dueBatch.size());
        long oldestDue = Long.MAX_VALUE;
        for (DueItem due : dueBatch) {
            ItemWaitGroup group = groups.get(due.key);
            if (group == null
                    || !group.scheduled
                    || group.generation != due.generation) {
                continue;
            }
            group.scheduled = false;
            if (group.empty()) {
                groups.remove(group.key);
                continue;
            }
            group.inFlight = true;
            oldestDue = Math.min(oldestDue, due.dueAtNanos);
            requests.add(new ProbeRequest(
                    group.key.taskId,
                    group.key.messageId
            ));
        }
        if (!requests.isEmpty() && TaskRpcStageEvent.start() != 0)
            TaskRpcStageEvent.batch(oldestDue, "PROBE_LATENESS", requests.size(), requests.size(), false);
        return List.copyOf(requests);
    }

    private synchronized void remove(
            BatchWaiter waiter,
            Set<ItemKey> keys,
            boolean releaseWaiter
    ) {
        int removedAssociations = 0;
        for (ItemKey key : keys) {
            ItemWaitGroup group = groups.get(key);
            if (group == null || !group.waiters.remove(waiter)) {
                continue;
            }
            removedAssociations++;
            if (group.empty() && !group.inFlight) {
                groups.remove(group.key);
            }
        }
        pendingObservationCount -= removedAssociations;
        pendingObservations = pendingObservationCount;
        if (releaseWaiter) {
            waiterCount--;
            activeWaiters = waiterCount;
        }
    }

    private void schedule(ItemWaitGroup group, long delayMillis) {
        // Multiple write notices before the next probe need only one immediate entry.
        if (group.scheduled && group.immediate && delayMillis == 0) return;
        group.scheduled = true;
        group.immediate = delayMillis == 0;
        group.generation = ++nextGeneration;
        dueItems.offer(new DueItem(
                group.key,
                group.generation,
                System.nanoTime()
                        + TimeUnit.MILLISECONDS.toNanos(delayMillis)
        ));
    }

    private static long oldestWaiterAgeMillis(ItemWaitGroup group) {
        long oldest = group.waiters.stream()
                .mapToLong(waiter -> waiter.registeredAtNanos)
                .min()
                .orElse(Long.MAX_VALUE);
        if (group.local != null) oldest = Math.min(oldest, group.local.registeredAtNanos);
        return Math.max(
                0,
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - oldest)
        );
    }

    record ProbeRequest(
            String taskId,
            String messageId
    ) {
    }

    private static final class BatchWaiter {

        private final TaskRpcWaitRegistry registry;
        private final List<String> orderedMessageIds;
        private final Map<String, TaskItemResult> observedResults;
        private final Set<ItemKey> pending;
        private final Consumer<Map<String, TaskItemResultResponse>> publish;
        private final long registeredAtNanos;
        private final long id;
        // Fairness lets an already queued timeout win before a subsequent take.
        private final ReentrantLock completionGate = new ReentrantLock(true);
        private boolean completed;

        private BatchWaiter(
                TaskRpcWaitRegistry registry,
                List<String> orderedMessageIds,
                Map<String, TaskItemResult> observedResults,
                Set<ItemKey> pending,
                Consumer<Map<String, TaskItemResultResponse>> publish,
                long registeredAtNanos,
                long id
        ) {
            this.registry = registry;
            this.orderedMessageIds = orderedMessageIds;
            this.observedResults = observedResults;
            this.pending = pending;
            this.publish = publish;
            this.registeredAtNanos = registeredAtNanos;
            this.id = id;
        }

        private void completeResult(
                ItemKey key,
                TaskItemResult result
        ) {
            completionGate.lock();
            try {
                if (completed || !pending.remove(key)) {
                    return;
                }
                observedResults.put(key.messageId, result);
                TaskRpcStageEvent.items(TaskRpcStageEvent.start(), "OBSERVED", key.taskId, List.of(key.messageId), 1, false);
                boolean finished = pending.isEmpty();
                if (finished) {
                    completed = true;
                }
                registry.remove(this, Set.of(key), finished);
                if (!finished) return;
                publish.accept(response());
                registry.recordWait("observed", System.nanoTime() - registeredAtNanos);
            } finally {
                completionGate.unlock();
            }
        }

        private void completeNotObserved(String reason) {
            completionGate.lock();
            try {
                if (completed) {
                    return;
                }
                completed = true;
                Set<ItemKey> remaining = Set.copyOf(pending);
                long observation = TaskRpcStageEvent.start();
                if (observation != 0) for (ItemKey key : remaining)
                    TaskRpcStageEvent.items(observation, reason, key.taskId, List.of(key.messageId), 0, false);
                pending.clear();
                registry.remove(this, remaining, true);
                publish.accept(response());
                String outcome = "WAIT_TIMEOUT".equals(reason) ? "timeout" : "shutdown";
                registry.recordWait(outcome, System.nanoTime() - registeredAtNanos);
            } finally {
                completionGate.unlock();
            }
        }

        private void cancel() {
            completionGate.lock();
            try {
                if (completed) {
                    return;
                }
                completed = true;
                Set<ItemKey> remaining = Set.copyOf(pending);
                long observation = TaskRpcStageEvent.start();
                if (observation != 0) for (ItemKey key : remaining)
                    TaskRpcStageEvent.items(observation, "WAIT_CANCELLED", key.taskId, List.of(key.messageId), 0, false);
                pending.clear();
                registry.remove(this, remaining, true);
                registry.recordWait("cancelled", System.nanoTime() - registeredAtNanos);
            } finally {
                completionGate.unlock();
            }
        }

        private Map<String, TaskItemResultResponse> response() {
            return TaskItemResultResponse.fromObservedResults(
                    orderedMessageIds,
                    observedResults
            );
        }
    }

    private record ItemKey(
            String taskId,
            String messageId
    ) {
    }

    /** Lifetime belongs to the submitting caller. No servlet timeout, HTTP mapping or polling loop. */
    final class LocalObservation implements TaskRpcCallService.Observation {
        private final ItemKey key;
        private final Consumer<TaskItemResultResponse> receiver;
        private final long registeredAtNanos = System.nanoTime();
        private boolean done;

        LocalObservation(String taskId, String messageId, Consumer<TaskItemResultResponse> receiver) {
            key = new ItemKey(taskId, messageId);
            this.receiver = Objects.requireNonNull(receiver);
        }

        void activate() {
            synchronized (TaskRpcWaitRegistry.this) {
                if (done) return;
                if (!closed) {
                    ItemWaitGroup group = groups.computeIfAbsent(key, ItemWaitGroup::new);
                    if (group.local != null) throw new IllegalStateException("Duplicate local Result consumer");
                    group.local = this;
                    localWaiters++;
                    if (group.inFlight) group.wakeRequested = true;
                    else schedule(group, 0);
                    return;
                }
            }
            finish(TaskItemResultResponse.notObserved());
        }

        private void finish(TaskItemResultResponse result) {
            synchronized (TaskRpcWaitRegistry.this) {
                if (done) return;
                done = true;
                ItemWaitGroup group = groups.get(key);
                if (group != null && group.local == this) {
                    group.local = null;
                    localWaiters--;
                    if (group.empty() && !group.inFlight) groups.remove(key);
                }
            }
            if (result != null) {
                try {
                    receiver.accept(result);
                } catch (RuntimeException failure) {
                    // A broken receiver cannot discard other Results already consumed by this batch.
                    System.getLogger(TaskRpcWaitRegistry.class.getName()).log(System.Logger.Level.WARNING,
                            "operation=taskRpc.publishLocalResult receiver failed");
                }
            }
        }

        @Override public void close() {
            finish(null);
        }
    }

    private static final class ItemWaitGroup {

        private final ItemKey key;
        private final Set<BatchWaiter> waiters = new LinkedHashSet<>();
        private LocalObservation local;
        private boolean empty() { return local == null && waiters.isEmpty(); }
        private long generation;
        private boolean scheduled;
        private boolean immediate;
        private boolean inFlight;
        private boolean wakeRequested;

        private ItemWaitGroup(ItemKey key) {
            this.key = key;
        }
    }

    private static final class DueItem implements Delayed {

        private final ItemKey key;
        private final long generation;
        private final long dueAtNanos;

        private DueItem(
                ItemKey key,
                long generation,
                long dueAtNanos
        ) {
            this.key = key;
            this.generation = generation;
            this.dueAtNanos = dueAtNanos;
        }

        @Override
        public long getDelay(TimeUnit unit) {
            return unit.convert(
                    dueAtNanos - System.nanoTime(),
                    TimeUnit.NANOSECONDS
            );
        }

        @Override
        public int compareTo(Delayed other) {
            return Long.compare(
                    dueAtNanos,
                    ((DueItem) other).dueAtNanos
            );
        }
    }
}
