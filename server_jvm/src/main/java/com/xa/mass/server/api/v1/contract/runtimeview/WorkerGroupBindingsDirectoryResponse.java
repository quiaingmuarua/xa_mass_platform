package com.xa.mass.server.api.v1.contract.runtimeview;

import com.xa.mass.server.project.ProjectDirectory;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** Group IDs from startup Matching configuration and current Projects, with startup Pool options and current targeted capabilities. */
public record WorkerGroupBindingsDirectoryResponse(
        List<String> workerGroupIds,
        List<ProjectTopology> projects,
        List<PoolOption> availablePools,
        List<GroupTargetedCapabilities> groupTargetedCapabilities,
        boolean projectDirectoryWritable,
        Instant readAt
) {
    public WorkerGroupBindingsDirectoryResponse {
        workerGroupIds = workerGroupIds == null ? List.of() : List.copyOf(workerGroupIds);
        projects = projects == null ? List.of() : List.copyOf(projects);
        availablePools = availablePools == null ? List.of() : List.copyOf(availablePools);
        groupTargetedCapabilities = groupTargetedCapabilities == null ? List.of() : List.copyOf(groupTargetedCapabilities);
    }

    public WorkerGroupBindingsDirectoryResponse(List<String> workerGroupIds, Instant readAt) {
        this(workerGroupIds, List.of(), List.of(), List.of(), false, readAt);
    }

    @Schema(name = "ProjectResourceTopology")
    public record ProjectTopology(
            String projectId,
            List<String> workerGroupIds,
            List<ProjectDirectory.PoolBindingView> poolBindings,
            List<ProjectDirectory.TargetedBindingView> targetedBindings,
            @Schema(nullable = true) @Nullable String exclusiveInputOwner,
            String source,
            boolean editable
    ) {
        public ProjectTopology {
            workerGroupIds = workerGroupIds == null ? List.of() : List.copyOf(workerGroupIds);
            poolBindings = poolBindings == null ? List.of() : List.copyOf(poolBindings);
            targetedBindings = targetedBindings == null ? List.of() : List.copyOf(targetedBindings);
            source = source == null ? "config" : source;
        }
    }

    @Schema(name = "MatchingPoolOption")
    public record PoolOption(
            String poolName,
            List<String> workerGroupIds
    ) {
        public PoolOption {
            workerGroupIds = workerGroupIds == null ? List.of() : List.copyOf(workerGroupIds);
        }
    }

    @Schema(name = "GroupTargetedCapabilities")
    public record GroupTargetedCapabilities(
            String workerGroupId,
            List<String> functions
    ) {
        public GroupTargetedCapabilities {
            functions = functions == null ? List.of() : List.copyOf(functions);
        }
    }
}
