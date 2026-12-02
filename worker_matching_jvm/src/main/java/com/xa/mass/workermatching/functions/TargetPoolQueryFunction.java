package com.xa.mass.workermatching.functions;

import com.xa.mass.kernel.assignment.WorkerMatching.WorkerCandidate;
import com.xa.mass.workermatching.QueryFunction;
import com.xa.mass.workermatching.RuleInputs;
import com.xa.mass.workermatching.TargetPoolDefinition;
import com.xa.mass.workermatching.buckets.TupleBuckets;
import com.xa.mass.workermatching.pool.WorkerCandidatePool;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Zero-Redis-I/O query function for a declared TargetPool.
 * Accepts {@code {}} or {@code {"<dim>": ["v1", "v2"]}} matching declared dimensions.
 */
public final class TargetPoolQueryFunction implements QueryFunction {
    private final WorkerCandidatePool pool;
    private final TupleBuckets buckets;

    public TargetPoolQueryFunction(WorkerCandidatePool pool, TargetPoolDefinition definition) {
        this.pool = Objects.requireNonNull(pool, "pool");
        this.buckets = new TupleBuckets(Objects.requireNonNull(definition, "definition").dimensions());
    }

    @Override public Object normalizeInput(String group, Object input) {
        var raw = RuleInputs.object(input, buckets.dimensionNames());
        if (raw.isEmpty()) {
            return Map.of();
        }
        var normalized = new LinkedHashMap<String, List<String>>();
        for (String name : buckets.dimensionNames()) {
            if (raw.containsKey(name)) {
                normalized.put(name, RuleInputs.strings(raw.get(name)));
            }
        }
        return Collections.unmodifiableMap(normalized);
    }

    @Override public Map<String, WorkerCandidate> apply(String group, Map<String, Object> inputs) {
        var matchedByInput = new HashMap<Object, Set<String>>();
        boolean hasFiltered = inputs.values().stream().anyMatch(input -> !((Map<?, ?>) input).isEmpty());
        if (hasFiltered) {
            var directory = buckets.decodeKeys(pool.countByKey(group).keySet());
            for (Object input : inputs.values()) {
                @SuppressWarnings("unchecked")
                var query = (Map<String, List<String>>) input;
                if (!query.isEmpty()) {
                    matchedByInput.computeIfAbsent(input, ignored -> buckets.matchingKeys(query, directory));
                }
            }
        }
        return PoolCandidates.take(inputs, (input, limit) -> {
            @SuppressWarnings("unchecked")
            var query = (Map<String, List<String>>) input;
            return query.isEmpty()
                    ? pool.pollAnyBatch(group, limit)
                    : pool.pollBatch(group, matchedByInput.getOrDefault(input, Set.of()), limit);
        });
    }
}
