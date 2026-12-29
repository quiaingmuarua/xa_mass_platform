package com.xa.mass.server.project;

import com.xa.mass.kernel.worker.WorkerResourceCatalog;
import com.xa.mass.kernel.worker.WorkerResourceCatalog.WorkerGroupDescriptor;
import com.xa.mass.server.api.v1.contract.runtimeview.WorkerGroupView;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.workermatching.WorkerMatchingCatalog;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/** Project resource evidence by bounded point-reads of each Project's declared WorkerGroups. */
@Service
public final class ProjectWorkerGroupQueryService {
    private final ProjectDirectory projects;
    private final WorkerResourceCatalog workers;
    private final WorkerMatchingCatalog matching;

    public ProjectWorkerGroupQueryService(ProjectDirectory projects, WorkerResourceCatalog workers,
            WorkerMatchingCatalog matching) {
        this.projects = projects;
        this.workers = workers;
        this.matching = matching;
    }

    public List<ProjectWorkerGroup> list(TaskCaller caller, String projectId) {
        caller.requireProjectDefinition(projectId);
        var project = projects.require(projectId);
        var ids = project.workerGroupIds();
        try {
            if (!caller.hasPermission("platform.use"))
                return ids.stream().map(id -> view(project, id, null)).toList();

            var result = new ArrayList<ProjectWorkerGroup>(ids.size());
            for (int offset = 0; offset < ids.size(); offset += 100) {
                var batch = ids.subList(offset, Math.min(offset + 100, ids.size()));
                var descriptors = workers.getWorkerGroupDescriptors(batch);
                for (String id : batch) {
                    var descriptor = descriptors.get(id);
                    result.add(view(project, id, descriptor));
                }
            }
            return List.copyOf(result);
        } catch (RuntimeException error) {
            throw new ServerException(ServerErrorCode.TASK_DATA_UNAVAILABLE,
                    "project.listWorkerGroups", null, error);
        }
    }

    private ProjectWorkerGroup view(
            ProjectDirectory.ProjectView project, String id, @Nullable WorkerGroupDescriptor descriptor) {
        if (descriptor != null && !id.equals(descriptor.workerGroupId()))
            throw new IllegalStateException("WorkerGroup descriptor identity differs");
        var raw = matching.capabilities(id);
        var scoped = filterCapabilities(project, id, raw);
        return new ProjectWorkerGroup(id, descriptor == null ? null : new WorkerGroupView(id,
                descriptor.attributes(), descriptor.eventCodes().stream().sorted().toList()), scoped);
    }

    private static WorkerMatchingCatalog.Capabilities filterCapabilities(
            ProjectDirectory.ProjectView project, String groupId, WorkerMatchingCatalog.Capabilities raw) {
        var allowedPools = raw.pools().stream()
                .filter(pool -> project.allowsPool(groupId, pool))
                .collect(java.util.stream.Collectors.toCollection(java.util.TreeSet::new));
        var allowedFunctions = raw.functions().stream()
                .filter(fn -> fn.poolName() != null
                        ? project.allowsPool(groupId, fn.poolName())
                        : project.allowsTargetedFunction(groupId, fn.name()))
                .toList();
        return new WorkerMatchingCatalog.Capabilities(allowedPools, allowedFunctions);
    }

    public record ProjectWorkerGroup(String workerGroupId, @Nullable WorkerGroupView workerGroup,
            WorkerMatchingCatalog.Capabilities matching) {}
}
