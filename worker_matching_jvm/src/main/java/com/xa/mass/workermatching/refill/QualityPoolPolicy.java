package com.xa.mass.workermatching.refill;

import com.xa.mass.kernel.assignment.EligibilityQuery;
import com.xa.mass.kernel.assignment.WorkerMatching.RefillOutcome;
import com.xa.mass.kernel.assignment.WorkerMatching.WorkerCandidate;
import com.xa.mass.workermatching.PoolRefillPolicy;
import com.xa.mass.workermatching.QualityPoolDefinition;
import com.xa.mass.workermatching.QualityThreshold;
import com.xa.mass.workermatching.RuleInputs;
import com.xa.mass.workermatching.WorkerProperties.WorkerFacts;
import com.xa.mass.workermatching.pool.PoolQualificationMetrics;
import com.xa.mass.workermatching.pool.WorkerCandidatePool;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;

/**
 * Read-only {@code QUALITY} refill policy qualifying offered Workers whose external
 * {@code PlatformProperties} score satisfies {@link QualityThreshold}.
 */
public final class QualityPoolPolicy implements PoolRefillPolicy {
    static final String BUCKET = "qualified";
    private static final System.Logger LOG = System.getLogger(QualityPoolPolicy.class.getName());

    private final WorkerCandidatePool pool;
    private final BiFunction<String, List<String>, Map<String, WorkerFacts>> readFacts;
    private final QualityPoolDefinition definition;
    private final PoolQualificationMetrics metrics;

    public QualityPoolPolicy(
            WorkerCandidatePool pool,
            BiFunction<String, List<String>, Map<String, WorkerFacts>> readFacts,
            QualityPoolDefinition definition,
            PoolQualificationMetrics metrics
    ) {
        this.pool = Objects.requireNonNull(pool, "pool");
        this.readFacts = Objects.requireNonNull(readFacts, "readFacts");
        this.definition = Objects.requireNonNull(definition, "definition");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
    }

    public QualityPoolPolicy(
            WorkerCandidatePool pool,
            BiFunction<String, List<String>, Map<String, WorkerFacts>> readFacts,
            QualityPoolDefinition definition
    ) {
        this(pool, readFacts, definition, new PoolQualificationMetrics());
    }

    public PoolQualificationMetrics metrics() {
        return metrics;
    }

    @Override public TargetBatching targetBatching() {
        return TargetBatching.PAGED;
    }

    @Override public EligibilityQuery normalizeQuery(String group, EligibilityQuery query) {
        RuleInputs.text(group);
        Objects.requireNonNull(query, "query");
        if (!query.query().isEmpty()) {
            throw new IllegalArgumentException("quality Pool requires an empty target");
        }
        return query;
    }

    @Override public Map<EligibilityQuery, Integer> deficits(String group, Map<EligibilityQuery, Integer> targets) {
        var admitted = admitTargets(group, targets);
        int room = pool.remainingCapacity(group);
        int resident = pool.countByKey(group).getOrDefault(BUCKET, 0);
        var result = new LinkedHashMap<EligibilityQuery, Integer>();
        admitted.forEach((query, count) -> result.put(query, Math.min(room, Math.max(0, count - resident))));
        return Collections.unmodifiableMap(result);
    }

    @Override public RefillOutcome refill(
            String group,
            Map<EligibilityQuery, Integer> targets,
            Map<String, Long> offered,
            int maxAccepted
    ) {
        admitTargets(group, targets);
        Objects.requireNonNull(offered, "offered");
        if (maxAccepted < 0) {
            throw new IllegalArgumentException("negative admission budget");
        }
        offered.forEach((id, score) -> {
            RuleInputs.text(id);
            if (score == null || score == 0) {
                throw new IllegalArgumentException("strict candidate required");
            }
        });
        if (offered.isEmpty() || maxAccepted == 0 || targets.isEmpty()) {
            return new RefillOutcome(List.of(), List.of());
        }

        List<String> ids = List.copyOf(offered.keySet());
        var snapshots = readFacts.apply(group, ids);
        var threshold = definition.threshold();

        int evaluated = 0;
        int skippedThreshold = 0;
        int skippedMalformed = 0;
        var selected = new ArrayList<WorkerCandidate>();

        for (String id : ids) {
            evaluated++;
            WorkerFacts snapshot = snapshots.get(id);
            if (snapshot == null) {
                skippedThreshold++;
                continue;
            }
            QualityThreshold.Outcome outcome = threshold.evaluate(snapshot.platformProperties());
            switch (outcome) {
                case QUALIFIED -> {
                    if (selected.size() < maxAccepted) {
                        selected.add(new WorkerCandidate(id, offered.get(id)));
                    }
                }
                case MISSING, OUT_OF_RANGE -> skippedThreshold++;
                case MALFORMED -> skippedMalformed++;
            }
        }

        metrics.recordEvaluated(group, evaluated);
        metrics.recordSkippedQualityThreshold(group, skippedThreshold);
        metrics.recordSkippedMalformed(group, skippedMalformed);
        if (skippedMalformed != 0) {
            LOG.log(System.Logger.Level.WARNING,
                    "operation=qualityPool.refill skipped {0} malformed score records in Group {1}, Pool {2}",
                    skippedMalformed, group, definition.poolName());
        }
        if (selected.isEmpty()) {
            return new RefillOutcome(List.of(), List.of());
        }

        var accepted = pool.offerBatch(group, BUCKET, selected);
        var admittedIds = new LinkedHashSet<String>();
        for (WorkerCandidate candidate : accepted) {
            admittedIds.add(candidate.workerId());
        }
        var fullDeferred = new LinkedHashSet<String>();
        for (WorkerCandidate candidate : selected) {
            if (!admittedIds.contains(candidate.workerId())) {
                fullDeferred.add(candidate.workerId());
            }
        }
        metrics.recordAdmittedReady(group, accepted.size());
        metrics.recordCapacityRefused(group, fullDeferred.size());
        return new RefillOutcome(List.copyOf(admittedIds), List.copyOf(fullDeferred));
    }

    private Map<EligibilityQuery, Integer> admitTargets(String group, Map<EligibilityQuery, Integer> targets) {
        RuleInputs.text(group);
        Objects.requireNonNull(targets, "targets");
        if (targets.size() > 100) {
            throw new IllegalArgumentException("at most 100 targets");
        }
        var result = new LinkedHashMap<EligibilityQuery, Integer>();
        targets.forEach((query, count) -> {
            if (count == null || count < 1 || count > 1000) {
                throw new IllegalArgumentException("target requires 1..1000");
            }
            result.merge(normalizeQuery(group, query), count, Math::max);
        });
        return result;
    }
}
