package com.xa.mass.workermatching.pool;

import com.xa.mass.kernel.assignment.WorkerMatching.WorkerCandidate;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.IntUnaryOperator;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/** Group-isolated queues of immutable candidate entries. Fences are opaque equality tokens. */
public final class WorkerCandidatePool {
    public static final long CANDIDATE_TTL_MILLIS = 60_000;
    public static final int MAX_OBSERVE_BUCKETS = 50;
    public static final int MAX_OBSERVE_SAMPLES = 50;

    public record StockSummary(
            int bucketCount,
            int totalEntries,
            int readyEntries,
            int deferredEntries,
            int expiredPendingEntries,
            int remainingCapacity
    ) {}

    public record BucketSummary(
            String bucketKey,
            int totalEntries,
            int readyEntries,
            int deferredEntries,
            int expiredPendingEntries
    ) {}

    public record SampledWorker(
            String workerId,
            String bucketKey,
            long admittedAtMillis,
            long ttlRemainingMillis,
            boolean ready,
            @org.jspecify.annotations.Nullable Long availableAtMillis,
            boolean expiredPending
    ) {}

    public record Observation(
            long observedAtMillis,
            long candidateTtlMillis,
            StockSummary summary,
            List<BucketSummary> buckets,
            boolean bucketsTruncated,
            List<SampledWorker> samples,
            boolean samplesTruncated
    ) {
        public Observation {
            buckets = List.copyOf(buckets);
            samples = List.copyOf(samples);
        }
    }

    private static final class Entry {
        final WorkerCandidate candidate;
        final long admittedAtMillis;
        final Map<String, Long> availableAt;
        Entry(WorkerCandidate candidate, long admittedAtMillis, Map<String, Long> availableAt) {
            this.candidate = candidate; this.admittedAtMillis = admittedAtMillis; this.availableAt = new LinkedHashMap<>(availableAt);
        }
    }
    private static final class Stock {
        boolean timedOffers;
        final Map<String, LinkedHashMap<Entry, Entry>> buckets = new LinkedHashMap<>();
    }

    private final Map<String, Stock> groups = new HashMap<>();
    private final LongSupplier clock;
    private final CandidateBudget budget;
    private boolean closed;

    public WorkerCandidatePool(LongSupplier clock, CandidateBudget budget) {
        this.clock = Objects.requireNonNull(clock);
        this.budget = Objects.requireNonNull(budget);
    }

    /** Appends an independent entry for every accepted occurrence, including identical candidates. */
    public synchronized List<WorkerCandidate> offerBatch(String group, String bucketKey,
            List<WorkerCandidate> candidates) {
        identity(group); identity(bucketKey);
        var offered = List.copyOf(candidates);
        for (var candidate : offered) {
            identity(candidate.workerId());
            if (candidate.expectedScore() == 0) throw new IllegalArgumentException("strict candidate required");
        }
        if (offered.isEmpty() || closed) return List.of();
        long now = clock.getAsLong();
        Stock stock = groups.getOrDefault(group, new Stock());
        var accepted = new ArrayList<WorkerCandidate>();
        for (var candidate : offered) {
            if (!budget.acquire(stock)) break;
            Entry entry = new Entry(candidate, now, Map.of(bucketKey, 0L));
            stock.buckets.computeIfAbsent(bucketKey, ignored -> new LinkedHashMap<>()).put(entry, entry);
            accepted.add(candidate);
        }
        if (!accepted.isEmpty()) groups.put(group, stock);
        return List.copyOf(accepted);
    }

    /** Shared time-qualified snapshots. Deferred views are replaceable and do not count as ready stock. */
    public synchronized List<WorkerCandidate> offerSharedBatch(String group,
            Map<WorkerCandidate, Map<String, Long>> candidates, Map<String, Integer> targets) {
        identity(group);
        var captured = new LinkedHashMap<WorkerCandidate, Map<String, Long>>();
        var limits = Map.copyOf(targets);
        candidates.forEach((candidate, availability) -> {
            identity(candidate.workerId());
            if (candidate.expectedScore() == 0) throw new IllegalArgumentException("strict candidate required");
            var values = Collections.unmodifiableMap(new LinkedHashMap<>(availability));
            values.forEach((key, at) -> {
                identity(key);
                if (limits.getOrDefault(key, 0) < 1 || at < 0) throw new IllegalArgumentException("invalid timed bucket");
            });
            captured.put(candidate, values);
        });
        if (captured.values().stream().mapToInt(Map::size).sum() > 1000)
            throw new IllegalArgumentException("at most 1000 shared references per admission");
        if (captured.isEmpty() || closed) return List.of();
        discardExpired(group);
        Stock stock = groups.getOrDefault(group, new Stock());
        stock.timedOffers = true;
        var admitted = new LinkedHashMap<WorkerCandidate, Entry>();
        long now = clock.getAsLong();
        // Ready references always get first use of the bounded capacity.
        for (boolean readyPass : new boolean[]{true, false}) for (var row : captured.entrySet()) {
            for (var view : row.getValue().entrySet()) {
                boolean ready = view.getValue() <= now;
                if (ready != readyPass) continue;
                String key = view.getKey();
                var bucket = stock.buckets.get(key);
                if (bucket != null && bucket.size() >= limits.get(key)) {
                    if (!ready) continue;
                    // Targets are refill watermarks, not reservations. Keep the qualified
                    // ready batch under the resource budget instead of discarding its fences.
                    replaceDeferred(stock, List.of(key), now);
                }
                if (budget.room(stock) == 0 && (!ready || !replaceDeferred(stock, List.copyOf(stock.buckets.keySet()), now))) continue;
                if (!budget.acquire(stock)) continue;
                Entry entry = admitted.computeIfAbsent(row.getKey(), candidate -> new Entry(candidate, now, Map.of()));
                entry.availableAt.put(key, view.getValue());
                stock.buckets.computeIfAbsent(key, ignored -> new LinkedHashMap<>()).put(entry, entry);
            }
        }
        if (!stock.buckets.isEmpty()) groups.put(group, stock);
        return List.copyOf(admitted.keySet());
    }

    private boolean replaceDeferred(Stock stock, List<String> keys, long now) {
        for (String key : keys) {
            var bucket = stock.buckets.get(key);
            if (bucket == null) continue;
            Entry found = null;
            for (Entry entry : bucket.values()) if (entry.availableAt.get(key) > now) { found = entry; break; }
            if (found == null) continue;
            bucket.remove(found); found.availableAt.remove(key);
            if (bucket.isEmpty()) stock.buckets.remove(key);
            budget.replaceDeferred(stock);
            return true;
        }
        return false;
    }

    /** Deferred references can make room for fresh eligible stock without a Worker/Facts scan. */
    public synchronized int leaseSupplyCapacity(String group) {
        identity(group);
        Stock stock = groups.get(group);
        if (stock == null) return budget.room(null);
        long now = clock.getAsLong();
        int deferred = 0;
        for (var bucket : stock.buckets.entrySet())
            for (Entry entry : bucket.getValue().values()) if (entry.availableAt.get(bucket.getKey()) > now) deferred++;
        return budget.room(stock) + deferred;
    }

    /** Capacity pressure may discard deferred hints; ready stock is preserved. */
    public synchronized void reclaimDeferred(String group) {
        Stock stock = groups.get(group);
        if (stock == null || budget.room(stock) != 0) return;
        long now = clock.getAsLong();
        var keys = List.copyOf(stock.buckets.keySet());
        while (replaceDeferred(stock, keys, now)) { /* At most the resident reference budget. */ }
        if (stock.buckets.isEmpty()) groups.remove(group);
    }

    /** Lexicographic bucket order, FIFO within each bucket; an empty set matches nothing. */
    public List<WorkerCandidate> pollBatch(String group, Set<String> bucketKeys, int limit) {
        return pollBatch(group, bucketKeys, Set.of(), limit);
    }

    /** A preference changes the order of already qualified keys only. */
    public synchronized List<WorkerCandidate> pollBatch(String group, Set<String> bucketKeys,
            Set<String> preferred, int limit) {
        identity(group); limit(limit); Objects.requireNonNull(bucketKeys);
        var keys = preferred.isEmpty() ? new TreeSet<String>()
                : new TreeSet<>(Comparator.comparing((String key) -> !preferred.contains(key))
                        .thenComparing(Comparator.naturalOrder()));
        for (String key : bucketKeys) { identity(key); keys.add(key); }
        Stock stock = groups.get(group);
        if (limit == 0 || keys.isEmpty() || stock == null) return List.of();
        long now = clock.getAsLong();
        var result = new ArrayList<WorkerCandidate>();
        for (String key : keys) {
            var bucket = stock.buckets.get(key);
            if (bucket != null) {
                pollBucket(stock, key, bucket, limit, now, result);
            }
            if (result.size() == limit) break;
        }
        if (stock.buckets.isEmpty()) groups.remove(group);
        return List.copyOf(result);
    }

    public List<WorkerCandidate> pollRandomBatch(String group, Set<String> keys, Set<String> preferred, int limit) {
        return pollRandomBatch(group, keys, preferred, limit, ThreadLocalRandom.current()::nextInt);
    }

    /** One weight per ready entry. Draw buckets without replacement and consume FIFO inside each.
     * A call-local sum tree costs O(buckets) to build and O(log buckets) per draw. */
    synchronized List<WorkerCandidate> pollRandomBatch(String group, Set<String> keys, Set<String> preferred,
            int limit, IntUnaryOperator draw) {
        identity(group); limit(limit);
        Stock stock = groups.get(group);
        if (stock == null || limit == 0 || keys.isEmpty()) return List.of();
        long now = clock.getAsLong();
        var result = new ArrayList<WorkerCandidate>();
        // One lock and clock sample. Reuse FIFO removal before counting the remaining stock.
        if (keys.size() == 1 || !preferred.isEmpty()) {
            var first = keys.size() == 1 ? keys : new TreeSet<>(preferred);
            for (String key : first) {
                if (!keys.contains(key)) continue;
                var bucket = stock.buckets.get(key);
                if (bucket != null) pollBucket(stock, key, bucket, limit, now, result);
                if (result.size() == limit) break;
            }
            if (stock.buckets.isEmpty()) groups.remove(group);
            if (keys.size() == 1 || result.size() == limit || stock.buckets.isEmpty()) return List.copyOf(result);
        }
        var names = keys.toArray(String[]::new);
        int base = 1;
        while (base < names.length) base <<= 1;
        int[] weights = new int[2 * base];
        // Overlapping views of the same physical entry contribute a single ticket.
        var shared = stock.timedOffers ? new IdentityHashMap<Entry, String>() : null;
        for (int i = 0; i < names.length; i++) {
            String key = names[i];
            var bucket = stock.buckets.get(key);
            if (bucket == null) continue;
            pruneExpiredHead(stock, bucket, now);
            if (shared == null) {
                weights[base + i] = bucket.size();
            } else {
                for (var entry : bucket.values()) {
                    if (entry.availableAt.get(key) > now) continue;
                    if (entry.availableAt.size() == 1 || shared.putIfAbsent(entry, key) == null)
                        weights[base + i]++;
                }
            }
        }
        for (int i = base - 1; i > 0; i--) weights[i] = weights[2 * i] + weights[2 * i + 1];

        // Delay removal until the batch is decided so deferred prefixes are skipped just once.
        var cursors = new HashMap<String, Iterator<Entry>>();
        var selected = new ArrayList<Entry>();
        while (weights[1] > 0 && result.size() + selected.size() < limit) {
            int ticket = draw.applyAsInt(weights[1]);
            int node = 1;
            while (node < base) {
                weights[node]--;
                node *= 2;
                if (ticket >= weights[node]) ticket -= weights[node++];
            }
            weights[node]--;
            String key = names[node - base];
            var cursor = cursors.computeIfAbsent(key, k -> stock.buckets.get(k).values().iterator());
            Entry entry;
            do {
                entry = cursor.next();
            } while (shared != null && (entry.availableAt.get(key) > now
                    || !key.equals(shared.getOrDefault(entry, key))));
            selected.add(entry);
        }
        for (Entry entry : selected) {
            remove(stock, entry, false);
            result.add(entry.candidate);
        }
        if (stock.buckets.isEmpty()) groups.remove(group);
        return List.copyOf(result);
    }

    /** Visits buckets in creation order without a global entry order or fairness cursor. */
    public synchronized List<WorkerCandidate> pollAnyBatch(String group, int limit) {
        identity(group); limit(limit);
        Stock stock = groups.get(group);
        if (limit == 0 || stock == null) return List.of();
        long now = clock.getAsLong();
        var result = new ArrayList<WorkerCandidate>();
        for (String key : List.copyOf(stock.buckets.keySet())) {
            var bucket = stock.buckets.get(key);
            if (bucket != null) pollBucket(stock, key, bucket, limit, now, result);
            if (result.size() == limit) break;
        }
        if (stock.buckets.isEmpty()) groups.remove(group);
        return List.copyOf(result);
    }

    private void pollBucket(Stock stock, String key, LinkedHashMap<Entry, Entry> bucket, int limit, long now,
            List<WorkerCandidate> result) {
        pruneExpiredHead(stock, bucket, now);
        var selected = new ArrayList<Entry>();
        for (Entry entry : bucket.values()) {
            if (result.size() + selected.size() == limit) break;
            if (entry.availableAt.get(key) <= now) selected.add(entry);
        }
        for (Entry entry : selected) { remove(stock, entry, false); result.add(entry.candidate); }
    }

    private void pruneExpiredHead(Stock stock, LinkedHashMap<Entry, Entry> bucket, long now) {
        while (!bucket.isEmpty() && expired(bucket.firstEntry().getValue(), now))
            remove(stock, bucket.firstEntry().getValue(), true);
    }

    private void remove(Stock stock, Entry entry, boolean expiration) {
        int removed = 0;
        for (String key : entry.availableAt.keySet()) {
            var bucket = stock.buckets.get(key);
            if (bucket != null && bucket.remove(entry) != null) {
                removed++;
                if (bucket.isEmpty()) stock.buckets.remove(key);
            }
        }
        budget.release(stock, removed, expiration);
    }

    /**
     * A single-flight TARGET refill has qualified a newly supplied generation. Only
     * visit its actual buckets, once each. Never renew an identical occurrence or
     * remove a different Worker's stock. A concurrent destructive take wins normally.
     */
    public synchronized boolean discardSuperseded(String group, Map<String, Map<String, Long>> qualifiedByBucket) {
        Stock stock = groups.get(group);
        if (stock == null) return false;
        var obsolete = new LinkedHashSet<Entry>();
        qualifiedByBucket.forEach((key, fences) -> {
            var bucket = stock.buckets.get(key);
            if (bucket == null) return;
            for (Entry entry : bucket.values()) {
                Long supplied = fences.get(entry.candidate.workerId());
                if (supplied != null && supplied != entry.candidate.expectedScore()) obsolete.add(entry);
            }
        });
        for (Entry entry : obsolete) remove(stock, entry, false);
        if (stock.buckets.isEmpty()) groups.remove(group);
        return !obsolete.isEmpty();
    }

    /** Resident entry counts, including entries not yet lazily checked for age. */
    public synchronized Map<String, Integer> countByKey(String group) {
        identity(group);
        var counts = new LinkedHashMap<String, Integer>();
        Stock stock = groups.get(group);
        if (stock != null) stock.buckets.forEach((key, bucket) -> counts.put(key, bucket.size()));
        return Collections.unmodifiableMap(counts);
    }

    /** Partitioned pools count live local references before deciding whether a target is full. */
    public synchronized Map<String, Integer> liveCountByKey(String group) {
        discardExpired(group);
        var counts = new LinkedHashMap<String, Integer>();
        Stock stock = groups.get(group);
        long now = clock.getAsLong();
        if (stock != null) stock.buckets.forEach((key, bucket) -> {
            int ready = (int) bucket.values().stream().filter(entry -> entry.availableAt.get(key) <= now).count();
            if (ready > 0) counts.put(key, ready);
        });
        return Collections.unmodifiableMap(counts);
    }

    public synchronized int remainingCapacity(String group) {
        identity(group);
        return budget.room(groups.get(group));
    }

    /** Called by Matching under capacity pressure; no timer or cross-Pool ownership. */
    public synchronized void discardExpired() {
        for (String group : List.copyOf(groups.keySet())) discardExpired(group);
    }

    /** Permanently closes this Pool, clearing every active Group and returning all CandidateBudget slots. */
    public synchronized void close() {
        if (closed) return;
        closed = true;
        for (String group : List.copyOf(groups.keySet())) {
            clearGroup(group);
        }
    }

    /** Clears all resident candidates for one Group and returns their budget. */
    public synchronized void clearGroup(String group) {
        identity(group);
        Stock stock = groups.get(group);
        if (stock == null) return;
        var entries = Collections.newSetFromMap(new IdentityHashMap<Entry, Boolean>());
        stock.buckets.values().forEach(bucket -> entries.addAll(bucket.values()));
        for (Entry entry : entries) {
            remove(stock, entry, false);
        }
        groups.remove(group);
    }

    /** Removes resident candidates belonging to one Worker in a Group and returns their budget. */
    public synchronized void removeWorker(String group, String workerId) {
        identity(group);
        identity(workerId);
        discard(group, candidate -> workerId.equals(candidate.workerId()));
    }

    /** One pass over this Group's bounded references under the same lock as destructive take. */
    public synchronized int discardRecycled(String group, Map<String, Long> fences) {
        return discard(group, candidate -> {
            Long fence = fences.get(candidate.workerId());
            return fence != null && fence == candidate.expectedScore();
        });
    }

    private int discard(String group, Predicate<WorkerCandidate> matches) {
        Stock stock = groups.get(group);
        if (stock == null) return 0;
        var matching = Collections.newSetFromMap(new IdentityHashMap<Entry, Boolean>());
        for (var bucket : stock.buckets.values()) {
            for (Entry entry : bucket.values()) {
                if (matches.test(entry.candidate)) {
                    matching.add(entry);
                }
            }
        }
        for (Entry entry : matching) {
            remove(stock, entry, false);
        }
        if (stock.buckets.isEmpty()) groups.remove(group);
        return matching.size();
    }

    /** Pure read-only inventory summary for one Group without mutating stock or reclaiming expired entries. */
    public synchronized StockSummary summarize(String group) {
        identity(group);
        long now = clock.getAsLong();
        Stock stock = groups.get(group);
        if (stock == null) {
            return new StockSummary(0, 0, 0, 0, 0, budget.room(null));
        }
        int total = 0;
        int ready = 0;
        int deferred = 0;
        int expiredPending = 0;
        for (var entryBucket : stock.buckets.entrySet()) {
            String key = entryBucket.getKey();
            for (Entry entry : entryBucket.getValue().values()) {
                total++;
                if (expired(entry, now)) {
                    expiredPending++;
                } else if (entry.availableAt.get(key) <= now) {
                    ready++;
                } else {
                    deferred++;
                }
            }
        }
        return new StockSummary(
                stock.buckets.size(),
                total,
                ready,
                deferred,
                expiredPending,
                budget.room(stock)
        );
    }

    /**
     * Pure read-only bounded observation of one Group's buckets and sampled Workers.
     * Never calls {@code discardExpired}, never mutates {@code CandidateBudget}, and never exposes opaque Scores.
     */
    public synchronized Observation observe(
            String group,
            @org.jspecify.annotations.Nullable String bucketKeyFilter,
            int maxBuckets,
            int maxSamples
    ) {
        identity(group);
        if (maxBuckets < 1 || maxBuckets > MAX_OBSERVE_BUCKETS) {
            throw new IllegalArgumentException("maxBuckets must be between 1 and " + MAX_OBSERVE_BUCKETS);
        }
        if (maxSamples < 1 || maxSamples > MAX_OBSERVE_SAMPLES) {
            throw new IllegalArgumentException("maxSamples must be between 1 and " + MAX_OBSERVE_SAMPLES);
        }
        return observeEntries(group, bucketKeyFilter, maxBuckets, maxSamples);
    }

    /** Full bounded bucket counts for target aggregation. No samples, expiry or cursor movement. */
    public synchronized Observation observeCoverage(String group) {
        identity(group);
        return observeEntries(group, null, CandidateBudget.PER_ELIGIBILITY, 0);
    }

    private Observation observeEntries(String group, @org.jspecify.annotations.Nullable String bucketKeyFilter,
                                       int maxBuckets, int maxSamples) {
        String normalizedFilter = bucketKeyFilter == null || bucketKeyFilter.isEmpty() ? null : bucketKeyFilter;
        if (normalizedFilter != null) {
            identity(normalizedFilter);
        }
        long now = clock.getAsLong();
        Stock stock = groups.get(group);
        if (stock == null) {
            return new Observation(
                    now,
                    CANDIDATE_TTL_MILLIS,
                    new StockSummary(0, 0, 0, 0, 0, budget.room(null)),
                    List.of(),
                    false,
                    List.of(),
                    false
            );
        }
        int total = 0;
        int ready = 0;
        int deferred = 0;
        int expiredPending = 0;
        var buckets = new ArrayList<BucketSummary>(Math.min(stock.buckets.size(), maxBuckets));
        for (var entryBucket : stock.buckets.entrySet()) {
            String key = entryBucket.getKey();
            int bTotal = 0;
            int bReady = 0;
            int bDeferred = 0;
            int bExpired = 0;
            for (Entry entry : entryBucket.getValue().values()) {
                bTotal++;
                if (expired(entry, now)) {
                    bExpired++;
                } else if (entry.availableAt.get(key) <= now) {
                    bReady++;
                } else {
                    bDeferred++;
                }
            }
            total += bTotal;
            ready += bReady;
            deferred += bDeferred;
            expiredPending += bExpired;
            if (buckets.size() < maxBuckets) {
                buckets.add(new BucketSummary(key, bTotal, bReady, bDeferred, bExpired));
            }
        }
        boolean bucketsTruncated = stock.buckets.size() > buckets.size();

        if (maxSamples == 0) {
            return new Observation(now, CANDIDATE_TTL_MILLIS,
                    new StockSummary(stock.buckets.size(), total, ready, deferred, expiredPending, budget.room(stock)),
                    buckets, bucketsTruncated, List.of(), total > 0);
        }
        int matchingTotal = 0;
        var readySamples = new ArrayList<SampledWorker>(maxSamples);
        var deferredSamples = new ArrayList<SampledWorker>(maxSamples);
        var expiredSamples = new ArrayList<SampledWorker>(maxSamples);
        for (var entryBucket : stock.buckets.entrySet()) {
            String key = entryBucket.getKey();
            if (normalizedFilter != null && !normalizedFilter.equals(key)) {
                continue;
            }
            for (Entry entry : entryBucket.getValue().values()) {
                matchingTotal++;
                boolean isExpired = expired(entry, now);
                long availableAt = entry.availableAt.get(key);
                boolean isReady = !isExpired && availableAt <= now;
                long ageMillis = Math.max(0L, now - entry.admittedAtMillis);
                long ttlRemaining = Math.max(0L, CANDIDATE_TTL_MILLIS - ageMillis);
                if (isReady) {
                    if (readySamples.size() < maxSamples) {
                        readySamples.add(new SampledWorker(
                                entry.candidate.workerId(), key, entry.admittedAtMillis, ttlRemaining,
                                true, null, false
                        ));
                    }
                } else if (!isExpired) {
                    if (deferredSamples.size() < maxSamples) {
                        deferredSamples.add(new SampledWorker(
                                entry.candidate.workerId(), key, entry.admittedAtMillis, ttlRemaining,
                                false, availableAt, false
                        ));
                    }
                } else {
                    if (expiredSamples.size() < maxSamples) {
                        expiredSamples.add(new SampledWorker(
                                entry.candidate.workerId(), key, entry.admittedAtMillis, 0L,
                                false, null, true
                        ));
                    }
                }
            }
        }
        var samples = new ArrayList<SampledWorker>(Math.min(matchingTotal, maxSamples));
        for (SampledWorker s : readySamples) {
            if (samples.size() >= maxSamples) break;
            samples.add(s);
        }
        for (SampledWorker s : deferredSamples) {
            if (samples.size() >= maxSamples) break;
            samples.add(s);
        }
        for (SampledWorker s : expiredSamples) {
            if (samples.size() >= maxSamples) break;
            samples.add(s);
        }
        boolean samplesTruncated = matchingTotal > samples.size();

        return new Observation(
                now,
                CANDIDATE_TTL_MILLIS,
                new StockSummary(stock.buckets.size(), total, ready, deferred, expiredPending, budget.room(stock)),
                buckets,
                bucketsTruncated,
                samples,
                samplesTruncated
        );
    }

    /** Returns an immutable snapshot of Group IDs currently holding entries in this Pool. */
    public synchronized Set<String> activeGroups() {
        return Set.copyOf(groups.keySet());
    }

    private void discardExpired(String group) {
        long now = clock.getAsLong();
        Stock stock = groups.get(group);
        if (stock == null) return;
        for (String key : List.copyOf(stock.buckets.keySet())) {
            var bucket = stock.buckets.get(key);
            if (bucket == null) continue;
            while (!bucket.isEmpty() && expired(bucket.firstEntry().getValue(), now)) {
                remove(stock, bucket.firstEntry().getValue(), true);
            }
        }
        if (stock.buckets.isEmpty()) groups.remove(group);
    }

    private static boolean expired(Entry entry, long now) {
        return now - entry.admittedAtMillis >= CANDIDATE_TTL_MILLIS;
    }
    private static void identity(String value) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("non-blank identity required");
    }
    private static void limit(int value) {
        if (value < 0) throw new IllegalArgumentException("non-negative limit required");
    }
}
