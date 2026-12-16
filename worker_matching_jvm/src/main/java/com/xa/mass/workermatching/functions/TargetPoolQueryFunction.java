package com.xa.mass.workermatching.functions;

import com.xa.mass.kernel.assignment.WorkerMatching.WorkerCandidate;
import com.xa.mass.workermatching.QueryFunction;
import com.xa.mass.workermatching.RuleInputs;
import com.xa.mass.workermatching.TargetPoolDefinition;
import com.xa.mass.workermatching.buckets.TupleBuckets;
import com.xa.mass.workermatching.pool.WorkerCandidatePool;
import java.util.*;

/** TARGET predicates qualify buckets. Only Item queries can rank that qualified set. */
public final class TargetPoolQueryFunction implements QueryFunction {
    private final WorkerCandidatePool pool;
    private static final String ORDER = "$order";
    private final TupleBuckets buckets;
    private final Set<String> fields;
    private final Set<String> scalars = new HashSet<>();

    public TargetPoolQueryFunction(WorkerCandidatePool pool, TargetPoolDefinition definition) {
        this.pool = Objects.requireNonNull(pool, "pool");
        this.buckets = new TupleBuckets(definition.dimensions());
        var names = new HashSet<>(buckets.dimensionNames());
        if (names.add(ORDER)) {
            for (var dimension : buckets.dimensions())
                if (!dimension.multiValue()) scalars.add(dimension.name());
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
            var order = RuleInputs.object(raw.get(ORDER), Set.of("random", "preferred"));
            if (order.isEmpty() || order.containsKey("random") && !Boolean.TRUE.equals(order.get("random")))
                throw new IllegalArgumentException("expected random=true, preferred attributes or both");
            if (order.containsKey("preferred")) {
                var preferred = RuleInputs.object(order.get("preferred"), scalars);
                if (preferred.isEmpty()) throw new IllegalArgumentException("empty TARGET preference");
                preferred.forEach((name, value) -> {
                    String text = RuleInputs.text(value);
                    if (normalized.get(name) instanceof List<?> hard && !hard.contains(text))
                        throw new IllegalArgumentException("preference outside query");
                });
                order.put("preferred", Map.copyOf(preferred));
            }
            normalized.put(ORDER, Map.copyOf(order));
        }
        return Collections.unmodifiableMap(normalized);
    }

    @Override public Map<String, WorkerCandidate> apply(String group, Map<String, Object> inputs) {
        // PoolCandidates groups equal normalized inputs. Decode the bounded directory once.
        var directory = inputs.values().stream().allMatch(v -> ((Map<?, ?>) v).isEmpty())
                ? Map.<String, List<Set<String>>>of() : buckets.decodeKeys(pool.countByKey(group).keySet());
        return PoolCandidates.take(inputs, (input, limit) -> {
            var query = (Map<?, ?>) input;
            if (query.isEmpty()) return pool.pollAnyBatch(group, limit);
            if (!(query.get(ORDER) instanceof Map<?, ?> order))
                return pool.pollBatch(group, matching(query, directory), limit);

            var hard = new LinkedHashMap<>(query);
            hard.remove(ORDER);
            var qualified = matching(hard, directory);
            Set<String> preferred = Set.of();
            if (order.get("preferred") instanceof Map<?, ?> attributes) {
                var equalities = new HashMap<String, List<String>>();
                attributes.forEach((name, value) -> equalities.put((String) name, List.of((String) value)));
                preferred = buckets.matchingKeys(equalities, directory);
            }
            return order.containsKey("random")
                    ? pool.pollRandomBatch(group, qualified, preferred, limit)
                    : pool.pollBatch(group, qualified, preferred, limit);
        });
    }

    @SuppressWarnings("unchecked") // Normalization leaves only IN lists after removing the optional order.
    private Set<String> matching(Map<?, ?> hard, Map<String, List<Set<String>>> directory) {
        return buckets.matchingKeys((Map<String, List<String>>) hard, directory);
    }
}
