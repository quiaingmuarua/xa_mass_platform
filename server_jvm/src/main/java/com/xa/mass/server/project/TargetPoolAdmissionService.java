package com.xa.mass.server.project;

import com.xa.mass.kernel.assignment.RefillTarget;
import com.xa.mass.kernel.assignment.WorkerQuery;
import com.xa.mass.workermatching.WorkerMatchingCatalog;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import org.springframework.stereotype.Service;

/**
 * Read-only Server application capability exposing current TargetPool dimension metadata
 * and Matching query/refill normalization to Scenarios without leaking Matching internals.
 */
@Service
public class TargetPoolAdmissionService {

    public record Dimension(String name, String source, String propertyKey, boolean required, boolean multiValue) {}

    public record TargetPool(String poolName, List<Dimension> dimensions, String cooldownUntilProperty) {
        public TargetPool {
            dimensions = List.copyOf(dimensions);
        }
    }

    private final WorkerMatchingCatalog matching;

    public TargetPoolAdmissionService(WorkerMatchingCatalog matching) {
        this.matching = Objects.requireNonNull(matching, "matching");
    }

    public Optional<TargetPool> targetPoolForFunction(String workerGroupId, String executorName) {
        if (workerGroupId == null || workerGroupId.isBlank() || executorName == null || executorName.isBlank()) {
            return Optional.empty();
        }
        var capabilities = matching.capabilities(workerGroupId);
        if (capabilities == null) {
            return Optional.empty();
        }
        String poolName = null;
        for (var fn : capabilities.functions()) {
            if (fn.name().equals(executorName)) {
                poolName = fn.poolName();
                break;
            }
        }
        if (poolName == null) {
            return Optional.empty();
        }
        var meta = matching.targetPoolMeta(poolName);
        if (meta == null) {
            return Optional.empty();
        }
        var dimensions = meta.dimensions().stream()
                .map(d -> new Dimension(
                        d.name(),
                        d.source().name().toLowerCase(Locale.ROOT),
                        d.propertyKey(),
                        d.required(), d.multiValue()))
                .toList();
        return Optional.of(new TargetPool(poolName, dimensions, meta.cooldownUntilProperty()));
    }

    public WorkerQuery normalizeQuery(String workerGroupId, WorkerQuery query) {
        return matching.normalizeQuery(workerGroupId, query);
    }

    public List<RefillTarget> normalizeRefill(String workerGroupId, List<RefillTarget> declarations) {
        return matching.normalizeRefill(workerGroupId, declarations);
    }
}
