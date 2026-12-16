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
import java.util.HashSet;
import java.util.Objects;
import java.util.TreeMap;
import java.util.Set;

/**
 * Zero-Redis-I/O query function for a declared TargetPool.
 * Accepts {@code {}} or {@code {"<dim>": ["v1", "v2"]}} matching declared dimensions.
 */
public final class TargetPoolQueryFunction implements QueryFunction {
    private final WorkerCandidatePool pool;
    private static final String ORDER = "$order";
    private final TupleBuckets buckets;
    private final Set<String> fields;
    private final Map<String, Integer> scalars = new HashMap<>();

    public TargetPoolQueryFunction(WorkerCandidatePool pool, TargetPoolDefinition definition) {
        this.pool = Objects.requireNonNull(pool, "pool");
        this.buckets = new TupleBuckets(definition.dimensions());
        var names = new HashSet<>(buckets.dimensionNames());
        if (names.add(ORDER)) {
            for (int i = 0; i < buckets.dimensions().size(); i++) {
                var d = buckets.dimensions().get(i);
                if (!d.multiValue()) scalars.put(d.name(), i);
            }
        }
        fields = Set.copyOf(names);
    }

    @Override public Object normalizeInput(String group, Object input) {
        var raw = RuleInputs.object(input, fields);
        if (raw.isEmpty()) {
            return Map.of();
        }
        var normalized = new LinkedHashMap<String, Object>();
        for (String name : buckets.dimensionNames()) {
            if (raw.containsKey(name)) {
                normalized.put(name, RuleInputs.strings(raw.get(name)));
            }
        }
        // Preserve an existing dimension literally named "$order", including its array contract.
        if (raw.containsKey(ORDER) && !buckets.dimensionNames().contains(ORDER)) {
            var order = RuleInputs.object(raw.get(ORDER), Set.of("dimension", "preferred"));
            String name = RuleInputs.text(order.get("dimension"));
            if (!scalars.containsKey(name) || !(normalized.get(name) instanceof List<?> allowed))
                throw new IllegalArgumentException("order requires a constrained scalar dimension");
            if (order.containsKey("preferred") && !allowed.contains(RuleInputs.text(order.get("preferred"))))
                throw new IllegalArgumentException("preferred value outside query");
            normalized.put(ORDER, Map.copyOf(order));
        }
        return Collections.unmodifiableMap(normalized);
    }

    @Override public Map<String, WorkerCandidate> apply(String group, Map<String, Object> inputs) {
        // PoolCandidates groups equal normalized inputs. Decode the bounded directory once.
        var directory = inputs.values().stream().allMatch(v -> ((Map<?, ?>) v).isEmpty())
                ? Map.<String, List<Set<String>>>of() : buckets.decodeKeys(pool.countByKey(group).keySet());
        return PoolCandidates.take(inputs, (input, limit) -> {
            @SuppressWarnings("unchecked")
            var query = (Map<String, List<String>>) input;
            if (query.isEmpty()) return pool.pollAnyBatch(group, limit);
            if (!(((Map<?, ?>) input).get(ORDER) instanceof Map<?, ?> order))
                return pool.pollBatch(group, buckets.matchingKeys(query, directory), limit);

            var required = new LinkedHashMap<>(query);
            required.remove(ORDER);
            String name = (String) order.get("dimension");
            int position = scalars.get(name);
            var byBucket = new TreeMap<String, String>();
            for (String key : buckets.matchingKeys(required, directory))
                byBucket.put(key, directory.get(key).get(position).iterator().next());
            return pool.pollOrdered(group, byBucket, name, (String) order.get("preferred"), limit);
        });
    }
}
