package com.xa.mass.server.project;

import com.xa.mass.kernel.worker.WorkerResourceCatalog;
import com.xa.mass.kernel.worker.WorkerResourceCatalog.WorkerGroupDescriptor;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.workermatching.WorkerMatchingCatalog;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.stereotype.Service;

/**
 * Read-only Server application capability verifying a Scenario's declared Group, Event, Pool
 * and query-function requirements against the running host without leaking Owner internals.
 */
@Service
public class ProjectWorkerRequirementsVerifier {
    private static final int GROUP_READ_BATCH_SIZE = 100;
    private final WorkerResourceCatalog workers;
    private final WorkerMatchingCatalog matching;

    public ProjectWorkerRequirementsVerifier(WorkerResourceCatalog workers, WorkerMatchingCatalog matching) {
        this.workers = Objects.requireNonNull(workers, "workers");
        this.matching = Objects.requireNonNull(matching, "matching");
    }

    /**
     * Verifies that every required Group is registered in the host catalog, declares all required
     * events, and has all required Matching Pools and query functions enabled.
     *
     * @throws IllegalArgumentException if any required host resource is missing
     * @throws ServerException with TASK_DATA_UNAVAILABLE if the host Group catalog cannot be read
     */
    public void verify(ProjectWorkerRequirements requirement) {
        Objects.requireNonNull(requirement, "requirement");
        for (var entry : requirement.requirementsByGroup().entrySet()) {
            String group = entry.getKey();
            var resources = entry.getValue();
            var available = matching.capabilities(group);
            requireSubset(group, "Pools", resources.pools(), available.pools());
            requireSubset(group, "functions", resources.functions(), available.functions().stream()
                    .map(WorkerMatchingCatalog.FunctionCapability::name).collect(java.util.stream.Collectors.toSet()));
        }
        var ids = List.copyOf(requirement.requirementsByGroup().keySet());
        for (int start = 0; start < ids.size(); start += GROUP_READ_BATCH_SIZE) {
            var batch = ids.subList(start, Math.min(start + GROUP_READ_BATCH_SIZE, ids.size()));
            Map<String, WorkerGroupDescriptor> descriptors;
            try {
                descriptors = Objects.requireNonNull(workers.getWorkerGroupDescriptors(batch));
            } catch (RuntimeException unavailable) {
                throw new ServerException(ServerErrorCode.TASK_DATA_UNAVAILABLE,
                        "project.dependencies.verify", "宿主 WorkerGroup 目录读取不可用，请稍后重试", unavailable);
            }
            for (String group : batch) {
                var descriptor = descriptors.get(group);
                if (descriptor == null) {
                    throw new IllegalArgumentException("宿主 WorkerGroup 未注册：" + group);
                }
                requireSubset(group, "events",
                        requirement.requirementsByGroup().get(group).eventCodes(),
                        descriptor.eventCodes());
            }
        }
    }

    private static void requireSubset(String group, String kind, Set<String> required, Set<String> available) {
        var missing = new TreeSet<>(required);
        missing.removeAll(available);
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException("WorkerGroup " + group + " 缺少已启用的 " + kind + "：" + missing);
        }
    }
}
