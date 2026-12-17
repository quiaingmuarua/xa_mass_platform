package com.xa.mass.server.runtimeview;

import com.xa.mass.kernel.worker.WorkerResourceCatalog;
import com.xa.mass.server.api.v1.contract.runtimeview.WorkerGroupBindingsDirectoryResponse;
import com.xa.mass.server.api.v1.contract.runtimeview.WorkerGroupBindingsResponse;
import com.xa.mass.server.api.v1.contract.runtimeview.WorkerGroupView;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.project.ProjectDirectory;
import com.xa.mass.server.worker.observation.WorkerGroupBindings;
import com.xa.mass.workermatching.WorkerMatchingCatalog;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.springframework.stereotype.Service;

@Service
public final class WorkerGroupBindingsQueryService {
    private final WorkerResourceCatalog workers;
    private final WorkerMatchingCatalog matching;
    private final WorkerGroupBindings bindings;
    private final ProjectDirectory projects;

    public WorkerGroupBindingsQueryService(WorkerResourceCatalog workers, WorkerMatchingCatalog matching,
                                          WorkerGroupBindings bindings, ProjectDirectory projects) {
        this.workers = workers;
        this.matching = matching;
        this.bindings = bindings;
        this.projects = projects;
    }

    public WorkerGroupBindingsDirectoryResponse directory() {
        var groupIds = new TreeSet<>(bindings.matchingGroups().keySet());
        projects.projects().values().forEach(p -> groupIds.addAll(p.workerGroupIds()));

        var projectViews = projects.projects().values().stream()
                .sorted(Comparator.comparing(ProjectDirectory.ProjectView::projectId))
                .map(p -> new WorkerGroupBindingsDirectoryResponse.ProjectTopology(
                        p.projectId(),
                        p.workerGroupIds(),
                        p.poolBindings(),
                        p.targetedBindings(),
                        projects.exclusiveInputOwner(p.projectId()),
                        projects.sourceOf(p.projectId()),
                        projects.isEditable(p.projectId())))
                .toList();

        var groupsByPool = new TreeMap<String, Set<String>>();
        bindings.matchingGroups().forEach((groupId, group) -> {
            for (String pool : group.pools()) {
                groupsByPool.computeIfAbsent(pool, ignored -> new TreeSet<>()).add(groupId);
            }
        });
        var availablePools = groupsByPool.entrySet().stream()
                .map(entry -> new WorkerGroupBindingsDirectoryResponse.PoolOption(
                        entry.getKey(),
                        List.copyOf(entry.getValue())))
                .toList();

        var targetedCapabilities = groupIds.stream()
                .map(groupId -> {
                    var caps = matching.capabilities(groupId);
                    var fns = caps == null ? List.<String>of() : caps.functions().stream()
                            .filter(fn -> fn.poolName() == null)
                            .map(WorkerMatchingCatalog.FunctionCapability::name)
                            .toList();
                    return new WorkerGroupBindingsDirectoryResponse.GroupTargetedCapabilities(groupId, fns);
                })
                .toList();

        return new WorkerGroupBindingsDirectoryResponse(
                List.copyOf(groupIds),
                projectViews,
                availablePools,
                targetedCapabilities,
                projects.isWritable(),
                Instant.now());
    }

    public WorkerGroupBindingsResponse load(boolean platform, String groupId, String requestId) {
        if (groupId == null || groupId.isBlank()) throw new ServerException(ServerErrorCode.MALFORMED_REQUEST,
                "workerBindings.load", null, null);
        try {
            var descriptor = workers.getWorkerGroupDescriptors(List.of(groupId)).get(groupId);
            if (descriptor != null && !groupId.equals(descriptor.workerGroupId()))
                throw new IllegalStateException("WorkerGroup descriptor identity differs");
            var group = bindings.group(groupId);
            return new WorkerGroupBindingsResponse(groupId, descriptor == null ? null : new WorkerGroupView(groupId,
                    platform ? descriptor.attributes() : java.util.Map.of(), descriptor.eventCodes().stream().sorted().toList()), matching.capabilities(groupId),
                    group.fixedWindowPools(), group.targetPools(), group.feedbackProjections(), projects.projects().values().stream()
                            .filter(p -> p.workerGroupIds().contains(groupId))
                            .sorted(Comparator.comparing(ProjectDirectory.ProjectView::projectId))
                            .map(p -> new WorkerGroupBindingsResponse.Project(p.projectId())).toList(), Instant.now());
        } catch (RuntimeException failure) {
            throw RuntimeViewService.unavailable("workerBindings.load", groupId, requestId, failure);
        }
    }
}
