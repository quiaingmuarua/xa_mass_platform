package com.xa.mass.server.project;

import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/** Startup Project declarations with controlled snapshot refresh for exclusive-owner Scenarios. Reads never prepare Runtime resources. */
@Service
public final class ProjectDirectory {
    private volatile Map<String, ProjectView> projects;
    private final Map<String, String> inputOwners;

    public ProjectDirectory(ProjectAssemblyProperties properties, List<ProjectDefinition> declarations) {
        var definitions = new ArrayList<>(properties.projects());
        definitions.addAll(declarations.stream().sorted(Comparator.comparing(ProjectDefinition::projectId)).toList());
        var result = new LinkedHashMap<String, ProjectView>();
        var owners = new LinkedHashMap<String, String>();
        for (var project : definitions) {
            if (project.exclusiveInputOwner() != null) owners.put(project.projectId(), project.exclusiveInputOwner());
            if (result.putIfAbsent(project.projectId(), new ProjectView(project.projectId(), project.workerGroupIds(),
                    "default".equals(project.projectId()) ? "registered" : "declared")) != null)
                throw new IllegalArgumentException("Duplicate Project ID across startup declarations: " + project.projectId());
        }
        projects = Collections.unmodifiableMap(result);
        inputOwners = Map.copyOf(owners);
    }

    public Map<String, ProjectView> projects() { return projects; }

    public @org.jspecify.annotations.Nullable String exclusiveInputOwner(String projectId) {
        return inputOwners.get(projectId);
    }

    public void requireInputOwner(String projectId, String inputOwner) {
        require(projectId);
        if (inputOwners.containsKey(projectId) && !inputOwners.get(projectId).equals(inputOwner))
            throw new ServerException(ServerErrorCode.TASK_ACCESS_DENIED, "project.inputOwner", "Project requires its business input entry", null);
    }

    public ProjectView require(String projectId) {
        var project = projects.get(projectId);
        if (project == null) throw new ServerException(ServerErrorCode.INVALID_TASK_DATA_REQUEST,
                "project.require", "Project is not configured", null);
        return project;
    }

    public void requireWorkerGroup(String projectId, String workerGroupId) {
        if (workerGroupId == null || workerGroupId.isBlank() || !require(projectId).allowsWorkerGroup(workerGroupId))
            throw new ServerException(ServerErrorCode.INVALID_TASK_DATA_REQUEST,
                    "project.requireWorkerGroup", "WorkerGroup is not declared by Project", null);
    }

    /** Atomically replaces declared WorkerGroups for a Scenario-owned Project after live dependency verification. */
    public synchronized void replaceProjectWorkerGroups(
            String projectId, String expectedInputOwner, List<String> workerGroupIds) {
        var existing = require(projectId);
        if (!"declared".equals(existing.workerGroupSource())) {
            throw new ServerException(ServerErrorCode.INVALID_TASK_DATA_REQUEST,
                    "project.replaceWorkerGroups", "Only declared Projects can update WorkerGroups", null);
        }
        if (expectedInputOwner == null || !expectedInputOwner.equals(inputOwners.get(projectId))) {
            throw new ServerException(ServerErrorCode.TASK_ACCESS_DENIED,
                    "project.replaceWorkerGroups", "Caller does not own Project declarations", null);
        }
        var validated = new ProjectDefinition(projectId, workerGroupIds, expectedInputOwner);
        var updated = new LinkedHashMap<>(projects);
        updated.put(projectId, new ProjectView(projectId, validated.workerGroupIds(), existing.workerGroupSource()));
        projects = Collections.unmodifiableMap(updated);
    }

    public record ProjectView(String projectId, List<String> workerGroupIds, String workerGroupSource) {
        public ProjectView { workerGroupIds = List.copyOf(workerGroupIds); }
        /** Scope only; the operation must still point-read registration before writes. */
        public boolean allowsWorkerGroup(String group) {
            return "registered".equals(workerGroupSource) || workerGroupIds.contains(group);
        }
    }
}
