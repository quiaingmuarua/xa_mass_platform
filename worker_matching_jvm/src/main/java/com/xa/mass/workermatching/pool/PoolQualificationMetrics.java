package com.xa.mass.workermatching.pool;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Lock-free, per-Group diagnostic counters explaining why refill candidates were admitted,
 * deferred (cooldown), or skipped. Pure observability; never influences scheduling decisions.
 */
public final class PoolQualificationMetrics {

    public record Snapshot(
            long evaluated,
            long admittedReady,
            long admittedDeferred,
            long skippedMissingDimension,
            long skippedWindowLimit,
            long skippedQualityThreshold,
            long skippedLongCooldown,
            long skippedMalformed,
            long capacityRefused
    ) {
        public static final Snapshot EMPTY = new Snapshot(0, 0, 0, 0, 0, 0, 0, 0, 0);
    }

    private static final class Counters {
        final LongAdder evaluated = new LongAdder();
        final LongAdder admittedReady = new LongAdder();
        final LongAdder admittedDeferred = new LongAdder();
        final LongAdder skippedMissingDimension = new LongAdder();
        final LongAdder skippedWindowLimit = new LongAdder();
        final LongAdder skippedQualityThreshold = new LongAdder();
        final LongAdder skippedLongCooldown = new LongAdder();
        final LongAdder skippedMalformed = new LongAdder();
        final LongAdder capacityRefused = new LongAdder();

        Snapshot snapshot() {
            return new Snapshot(
                    evaluated.sum(),
                    admittedReady.sum(),
                    admittedDeferred.sum(),
                    skippedMissingDimension.sum(),
                    skippedWindowLimit.sum(),
                    skippedQualityThreshold.sum(),
                    skippedLongCooldown.sum(),
                    skippedMalformed.sum(),
                    capacityRefused.sum()
            );
        }
    }

    private final ConcurrentHashMap<String, Counters> byGroup = new ConcurrentHashMap<>();

    private Counters counters(String group) {
        return byGroup.computeIfAbsent(group, ignored -> new Counters());
    }

    public void recordEvaluated(String group, long count) {
        if (count > 0) counters(group).evaluated.add(count);
    }

    public void recordAdmittedReady(String group, long count) {
        if (count > 0) counters(group).admittedReady.add(count);
    }

    public void recordAdmittedDeferred(String group, long count) {
        if (count > 0) counters(group).admittedDeferred.add(count);
    }

    public void recordSkippedMissingDimension(String group, long count) {
        if (count > 0) counters(group).skippedMissingDimension.add(count);
    }

    public void recordSkippedWindowLimit(String group, long count) {
        if (count > 0) counters(group).skippedWindowLimit.add(count);
    }

    public void recordSkippedQualityThreshold(String group, long count) {
        if (count > 0) counters(group).skippedQualityThreshold.add(count);
    }

    public void recordSkippedLongCooldown(String group, long count) {
        if (count > 0) counters(group).skippedLongCooldown.add(count);
    }

    public void recordSkippedMalformed(String group, long count) {
        if (count > 0) counters(group).skippedMalformed.add(count);
    }

    public void recordCapacityRefused(String group, long count) {
        if (count > 0) counters(group).capacityRefused.add(count);
    }

    public Snapshot snapshot(String group) {
        Counters c = byGroup.get(group);
        return c == null ? Snapshot.EMPTY : c.snapshot();
    }

    public Snapshot totalSnapshot() {
        long evaluated = 0, admittedReady = 0, admittedDeferred = 0;
        long missingDim = 0, windowLimit = 0, qualityThreshold = 0, longCooldown = 0, malformed = 0, capacityRefused = 0;
        for (Counters c : byGroup.values()) {
            Snapshot s = c.snapshot();
            evaluated += s.evaluated();
            admittedReady += s.admittedReady();
            admittedDeferred += s.admittedDeferred();
            missingDim += s.skippedMissingDimension();
            windowLimit += s.skippedWindowLimit();
            qualityThreshold += s.skippedQualityThreshold();
            longCooldown += s.skippedLongCooldown();
            malformed += s.skippedMalformed();
            capacityRefused += s.capacityRefused();
        }
        return new Snapshot(
                evaluated,
                admittedReady,
                admittedDeferred,
                missingDim,
                windowLimit,
                qualityThreshold,
                longCooldown,
                malformed,
                capacityRefused
        );
    }
}
