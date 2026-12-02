package com.xa.mass.workermatching.refill;

import com.xa.mass.kernel.assignment.EligibilityQuery;
import com.xa.mass.kernel.assignment.WorkerMatching.RefillOutcome;
import com.xa.mass.kernel.assignment.WorkerMatching.WorkerCandidate;
import com.xa.mass.workermatching.FixedWindowPoolDefinition.WindowLimit;
import com.xa.mass.workermatching.PoolRefillPolicy;
import com.xa.mass.workermatching.RuleInputs;
import com.xa.mass.workermatching.TargetPoolDefinition;
import com.xa.mass.workermatching.WorkerProperties.WorkerFacts;
import com.xa.mass.workermatching.buckets.TupleBuckets;
import com.xa.mass.workermatching.pool.PoolQualificationMetrics;
import com.xa.mass.workermatching.pool.WorkerCandidatePool;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.LongSupplier;
import org.jspecify.annotations.Nullable;

/**
 * Orthogonal TargetPool refill policy combining multi-attribute tuple bucketing,
 * optional fixed-window rate limiting, and optional cooldown deferred admission.
 */
public final class TargetPoolPolicy implements PoolRefillPolicy {
    private static final System.Logger LOG = System.getLogger(TargetPoolPolicy.class.getName());

    private final WorkerCandidatePool pool;
    private final BiFunction<String, List<String>, Map<String, WorkerFacts>> readFacts;
    private final LongSupplier clock;
    private final TargetPoolDefinition definition;
    private final TupleBuckets buckets;
    private final PoolQualificationMetrics metrics;

    public TargetPoolPolicy(
            WorkerCandidatePool pool,
            BiFunction<String, List<String>, Map<String, WorkerFacts>> readFacts,
            LongSupplier clock,
            TargetPoolDefinition definition,
            PoolQualificationMetrics metrics
    ) {
        this.pool = Objects.requireNonNull(pool, "pool");
        this.readFacts = Objects.requireNonNull(readFacts, "readFacts");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.definition = Objects.requireNonNull(definition, "definition");
        this.buckets = new TupleBuckets(definition.dimensions());
        this.metrics = Objects.requireNonNull(metrics, "metrics");
    }

    public TargetPoolDefinition definition() {
        return definition;
    }

    public TupleBuckets buckets() {
        return buckets;
    }

    public PoolQualificationMetrics metrics() {
        return metrics;
    }

    @Override public TargetBatching targetBatching() {
        return TargetBatching.PAGED;
    }

    @Override public EligibilityQuery normalizeQuery(String group, EligibilityQuery query) {
        Objects.requireNonNull(query, "query");
        if (definition.fixedWindow() != null && !definition.fixedWindow().limitsByGroup().containsKey(group)) {
            throw new IllegalArgumentException("TargetPool fixed-window limit is unavailable for Group " + group);
        }
        var raw = query.query();
        if (raw.isEmpty()) {
            return query;
        }
        if (!buckets.dimensionNames().containsAll(raw.keySet())) {
            throw new IllegalArgumentException(
                    "TargetPool " + definition.poolName() + " supports only dimensions " + buckets.dimensionNames()
            );
        }
        var normalized = new LinkedHashMap<String, List<String>>();
        for (String name : buckets.dimensionNames()) {
            if (raw.containsKey(name)) {
                normalized.put(name, RuleInputs.strings(raw.get(name)));
            }
        }
        return new EligibilityQuery(normalized);
    }

    private Map<EligibilityQuery, Integer> admitTargets(String group, Map<EligibilityQuery, Integer> targets) {
        if (targets.size() > 100) {
            throw new IllegalArgumentException("at most 100 TargetPool targets");
        }
        var normalized = new LinkedHashMap<EligibilityQuery, Integer>();
        targets.forEach((query, count) -> {
            if (count == null || count < 1 || count > 1000) {
                throw new IllegalArgumentException("target requires 1..1000");
            }
            normalized.merge(normalizeQuery(group, query), count, Math::max);
        });
        return normalized;
    }

    @Override public Map<EligibilityQuery, Integer> deficits(String group, Map<EligibilityQuery, Integer> targets) {
        var normalized = admitTargets(group, targets);
        var liveCounts = definition.cooldownUntilProperty() != null
                ? pool.liveCountByKey(group)
                : pool.countByKey(group);
        int room = definition.cooldownUntilProperty() != null
                ? pool.leaseSupplyCapacity(group)
                : pool.remainingCapacity(group);
        var directory = buckets.decodeKeys(liveCounts.keySet());
        var result = new LinkedHashMap<EligibilityQuery, Integer>();
        targets.forEach((query, ignored) -> {
            EligibilityQuery norm = normalizeQuery(group, query);
            int targetCount = normalized.get(norm);
            int present = 0;
            for (String key : buckets.matchingKeys(norm.query(), directory)) {
                present += liveCounts.getOrDefault(key, 0);
            }
            result.put(query, Math.min(room, Math.max(0, targetCount - present)));
        });
        return Collections.unmodifiableMap(result);
    }

    @Override public RefillOutcome refill(
            String group,
            Map<EligibilityQuery, Integer> targets,
            Map<String, Long> offered,
            int maxAccepted
    ) {
        var normalized = admitTargets(group, targets);
        if (maxAccepted < 0) {
            throw new IllegalArgumentException("negative admission budget");
        }
        offered.forEach((id, score) -> {
            RuleInputs.text(id);
            if (score == null || score == 0) {
                throw new IllegalArgumentException("strict candidate required");
            }
        });
        if (offered.isEmpty() || maxAccepted == 0 || normalized.isEmpty()) {
            return new RefillOutcome(List.of(), List.of());
        }
        List<String> ids = offered.keySet().stream().limit(maxAccepted).toList();
        var factsById = readFacts.apply(group, ids);
        long now = clock.getAsLong();

        var fixedWindow = definition.fixedWindow();
        WindowLimit windowLimit = fixedWindow == null ? null : fixedWindow.limitsByGroup().get(group);
        long currentWindow = windowLimit == null ? 0L : Math.floorDiv(now, windowLimit.windowMillis());
        String cooldownProperty = definition.cooldownUntilProperty();

        int evaluated = 0;
        int skippedMissing = 0;
        int skippedWindow = 0;
        int skippedLongCooldown = 0;
        int skippedMalformed = 0;

        record QualifiedOffer(WorkerCandidate candidate, String bucketKey, long availableAt) {}
        var qualifiedOffers = new ArrayList<QualifiedOffer>();
        var candidateKeys = new LinkedHashSet<String>();

        for (String id : ids) {
            evaluated++;
            WorkerFacts snapshot = factsById.get(id);
            if (snapshot == null) {
                skippedMissing++;
                continue;
            }
            String bucketKey = buckets.encode(snapshot);
            if (bucketKey == null) {
                skippedMissing++;
                continue;
            }
            if (fixedWindow != null && windowLimit != null) {
                try {
                    if (!windowAvailable(snapshot.platformProperties(), fixedWindow, windowLimit, currentWindow)) {
                        skippedWindow++;
                        continue;
                    }
                } catch (IllegalArgumentException | ArithmeticException invalid) {
                    skippedMalformed++;
                    continue;
                }
            }
            long availableAt = 0L;
            if (cooldownProperty != null) {
                try {
                    long cooldownUntil = readCooldownUntil(snapshot.platformProperties(), cooldownProperty);
                    if (cooldownUntil > now) {
                        if (cooldownUntil - now > WorkerCandidatePool.CANDIDATE_TTL_MILLIS) {
                            skippedLongCooldown++;
                            continue;
                        }
                        availableAt = cooldownUntil;
                    }
                } catch (IllegalArgumentException | ArithmeticException invalid) {
                    skippedMalformed++;
                    continue;
                }
            }
            qualifiedOffers.add(new QualifiedOffer(new WorkerCandidate(id, offered.get(id)), bucketKey, availableAt));
            candidateKeys.add(bucketKey);
        }

        metrics.recordEvaluated(group, evaluated);
        metrics.recordSkippedMissingDimension(group, skippedMissing);
        metrics.recordSkippedWindowLimit(group, skippedWindow);
        metrics.recordSkippedLongCooldown(group, skippedLongCooldown);
        metrics.recordSkippedMalformed(group, skippedMalformed);
        if (skippedMalformed != 0) {
            LOG.log(System.Logger.Level.WARNING,
                    "operation=targetPool.refill skipped {0} malformed property records in Group {1}, Pool {2}",
                    skippedMalformed, group, definition.poolName());
        }
        if (qualifiedOffers.isEmpty()) {
            return new RefillOutcome(List.of(), List.of());
        }

        // Determine which candidate bucketKeys satisfy at least one requested target and track max target watermark
        var directory = buckets.decodeKeys(candidateKeys);
        var maxTargetByBucket = new LinkedHashMap<String, Integer>();
        normalized.forEach((query, targetCount) -> {
            for (String key : buckets.matchingKeys(query.query(), directory)) {
                maxTargetByBucket.merge(key, targetCount, Math::max);
            }
        });
        if (maxTargetByBucket.isEmpty()) {
            return new RefillOutcome(List.of(), List.of());
        }

        var admittedIds = new LinkedHashSet<String>();
        var fullDeferred = new LinkedHashSet<String>();
        int admittedReady = 0;
        int admittedDeferred = 0;
        int capacityRefused = 0;

        if (cooldownProperty != null) {
            var shared = new LinkedHashMap<WorkerCandidate, Map<String, Long>>();
            var readySelected = new LinkedHashSet<String>();
            var deferredSelected = new LinkedHashSet<String>();
            for (QualifiedOffer offer : qualifiedOffers) {
                if (!maxTargetByBucket.containsKey(offer.bucketKey())) continue;
                shared.put(offer.candidate(), Map.of(offer.bucketKey(), offer.availableAt()));
                if (offer.availableAt() <= now) {
                    readySelected.add(offer.candidate().workerId());
                } else {
                    deferredSelected.add(offer.candidate().workerId());
                }
            }
            if (!shared.isEmpty()) {
                var accepted = pool.offerSharedBatch(group, shared, maxTargetByBucket);
                for (WorkerCandidate candidate : accepted) {
                    admittedIds.add(candidate.workerId());
                    if (readySelected.contains(candidate.workerId())) {
                        admittedReady++;
                    } else if (deferredSelected.contains(candidate.workerId())) {
                        admittedDeferred++;
                    }
                }
                for (String workerId : readySelected) {
                    if (!admittedIds.contains(workerId)) {
                        fullDeferred.add(workerId);
                        capacityRefused++;
                    }
                }
                for (String workerId : deferredSelected) {
                    if (!admittedIds.contains(workerId)) {
                        capacityRefused++;
                    }
                }
            }
        } else {
            var byBucket = new LinkedHashMap<String, List<WorkerCandidate>>();
            for (QualifiedOffer offer : qualifiedOffers) {
                if (!maxTargetByBucket.containsKey(offer.bucketKey())) continue;
                byBucket.computeIfAbsent(offer.bucketKey(), ignored -> new ArrayList<>()).add(offer.candidate());
            }
            for (var entry : byBucket.entrySet()) {
                var accepted = pool.offerBatch(group, entry.getKey(), entry.getValue());
                var acceptedIds = new LinkedHashSet<String>();
                for (WorkerCandidate candidate : accepted) {
                    acceptedIds.add(candidate.workerId());
                    admittedIds.add(candidate.workerId());
                }
                admittedReady += accepted.size();
                for (WorkerCandidate offeredCandidate : entry.getValue()) {
                    if (!acceptedIds.contains(offeredCandidate.workerId())) {
                        fullDeferred.add(offeredCandidate.workerId());
                        capacityRefused++;
                    }
                }
            }
        }

        metrics.recordAdmittedReady(group, admittedReady);
        metrics.recordAdmittedDeferred(group, admittedDeferred);
        metrics.recordCapacityRefused(group, capacityRefused);
        return new RefillOutcome(List.copyOf(admittedIds), List.copyOf(fullDeferred));
    }

    private static boolean windowAvailable(
            Map<String, Object> properties,
            TargetPoolDefinition.FixedWindowSpec spec,
            WindowLimit limit,
            long currentWindow
    ) {
        boolean present = properties.containsKey(spec.timestampProperty());
        if (present != properties.containsKey(spec.countProperty())) {
            throw new IllegalArgumentException("Incomplete fixed window");
        }
        if (!present) {
            return true;
        }
        long last = nonNegativeInteger(properties.get(spec.timestampProperty()));
        long count = nonNegativeInteger(properties.get(spec.countProperty()));
        long observedWindow = last / limit.windowMillis();
        if (observedWindow > currentWindow) {
            throw new IllegalArgumentException("Future fixed window");
        }
        return observedWindow < currentWindow || count < limit.maxCount();
    }

    private static long readCooldownUntil(Map<String, Object> properties, String propertyKey) {
        if (!properties.containsKey(propertyKey)) {
            return 0L;
        }
        Object raw = properties.get(propertyKey);
        if (raw == null) {
            return 0L;
        }
        return nonNegativeInteger(raw);
    }

    private static long nonNegativeInteger(@Nullable Object value) {
        long result = switch (value) {
            case Byte number -> number.longValue();
            case Short number -> number.longValue();
            case Integer number -> number.longValue();
            case Long number -> number;
            case BigInteger number -> number.longValueExact();
            case BigDecimal number -> number.longValueExact();
            case null -> throw new IllegalArgumentException("Property field must be an integer");
            default -> throw new IllegalArgumentException("Property field must be an integer");
        };
        if (result < 0) {
            throw new IllegalArgumentException("Property field must be non-negative");
        }
        return result;
    }
}
