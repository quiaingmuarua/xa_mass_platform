package com.xa.mass.server.api.v1.controller;

import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.api.TaskCallerHttpConfiguration.Capability;

import com.xa.mass.server.api.ApiTags;
import com.xa.mass.server.api.v1.contract.ApiErrorResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import com.xa.mass.server.project.ProjectDirectory;
import com.xa.mass.server.project.ProjectTaskQueryService;
import com.xa.mass.server.project.ProjectWorkerGroupQueryService;
import java.util.List;
import io.swagger.v3.oas.annotations.Operation;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = ApiTags.TASKS)
@RequestMapping("/api/v1/projects")
@ApiResponses({
        @ApiResponse(responseCode = "400", description = "Project or limit is invalid",
                content = @Content(schema = @Schema(
                        implementation = ApiErrorResponse.class))),
        @ApiResponse(responseCode = "503", description = "Task Owner is unavailable",
                content = @Content(schema = @Schema(
                        implementation = ApiErrorResponse.class)))
})
public final class ProjectController {
    private final ProjectDirectory projects;
    private final ProjectTaskQueryService tasks;
    private final ProjectWorkerGroupQueryService groups;

    private final com.xa.mass.server.user.Enrollments enrollments;

    public ProjectController(ProjectDirectory projects, ProjectTaskQueryService tasks,
            ProjectWorkerGroupQueryService groups, com.xa.mass.server.user.Enrollments enrollments) {
        this.enrollments = enrollments;
        this.projects = projects;
        this.tasks = tasks;
        this.groups = groups;
    }

    @Operation(summary = "List visible Projects from the in-memory directory",
            description = "Requires platform.use or projects.observe. Returns assigned Projects in directory order. "
                    + "Platform managers and callers with both platform.use and runtime.view see all Projects. "
                    + "Only platform managers receive agentEnrollment. Visibility does not grant Task access.")
    @Capability({"platform.use","projects.observe"})
    @GetMapping
    @ApiResponse(responseCode = "200", description = "Configured Project directory")
    public List<ProjectDirectory.ProjectView> list(@io.swagger.v3.oas.annotations.Parameter(hidden = true) TaskCaller caller) {
        var visible = caller.projectDirectoryFilter();
        boolean manage = caller.managesPlatform();
        return projects.projects().values().stream()
                .filter(project -> visible.test(project.projectId()))
                .map(project -> manage && enrollments.available(project.projectId())
                        ? project.withAgentEnrollment() : project).toList();
    }

    @Operation(summary = "Create a new non-exclusive control-plane Project (administrator only, requires PostgreSQL)")
    @PostMapping
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Created Project",
                    content = @Content(schema = @Schema(implementation = ProjectDirectory.ProjectView.class))),
            @ApiResponse(responseCode = "403", description = "Platform management permission and platform-wide scope required",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "409", description = "Project directory is read-only or Project ID already exists",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
    })
    public ProjectDirectory.ProjectView create(
            @io.swagger.v3.oas.annotations.Parameter(hidden = true) TaskCaller caller,
            @RequestBody ProjectDirectory.CreateProjectRequest request) {
        return projects.create(caller, request);
    }

    @Operation(summary = "Replace Pool and Targeted bindings for an editable control-plane Project (administrator only)")
    @PutMapping("/{projectId}")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Updated Project",
                    content = @Content(schema = @Schema(implementation = ProjectDirectory.ProjectView.class))),
            @ApiResponse(responseCode = "403", description = "Platform management permission and platform-wide scope required",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "409", description = "Project directory is read-only or Project is managed by a Scenario module",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
    })
    public ProjectDirectory.ProjectView update(
            @io.swagger.v3.oas.annotations.Parameter(hidden = true) TaskCaller caller,
            @PathVariable String projectId,
            @RequestBody ProjectDirectory.UpdateProjectRequest request) {
        return projects.update(caller, projectId, request);
    }

    @Operation(summary = "Delete an unused editable control-plane Project (administrator only, idempotent when absent)")
    @DeleteMapping("/{projectId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @ApiResponses({
            @ApiResponse(responseCode = "204", description = "Project deleted or already absent"),
            @ApiResponse(responseCode = "403", description = "Platform management permission and platform-wide scope required",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class))),
            @ApiResponse(responseCode = "409", description = "Project directory is read-only, managed by a module, still granted to users, or still has hot Tasks",
                    content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
    })
    public void delete(
            @io.swagger.v3.oas.annotations.Parameter(hidden = true) TaskCaller caller,
            @PathVariable String projectId) {
        projects.delete(caller, projectId);
    }

    @Operation(summary = "Point-read a known Task in a configured Project")
    @Capability({"platform.use","projects.observe"})
    @GetMapping("/{projectId}/tasks/{taskId}")
    @ApiResponse(responseCode = "200", description = "Known Project Task")
    public ProjectTaskQueryService.Entry task(@io.swagger.v3.oas.annotations.Parameter(hidden = true) TaskCaller caller, @PathVariable String projectId, @PathVariable String taskId) {
        return tasks.get(caller, projectId, taskId);
    }

    @Operation(summary = "Read bound Groups and the Matching Pools and functions authorized for this Project",
            description = "Uses the same visibility as GET /api/v1/projects. Out-of-scope IDs return 403 before lookup. "
                    + "Only platform.use callers receive registered Group descriptors. Project observers without "
                    + "platform.use receive workerGroup=null and Project-scoped Matching capabilities.")
    @Capability({"platform.use","projects.observe"})
    @GetMapping("/{projectId}/worker-groups")
    @ApiResponse(responseCode = "200", description = "Group descriptors, when registered, and Project-authorized Matching capabilities")
    public List<ProjectWorkerGroupQueryService.ProjectWorkerGroup> groups(@io.swagger.v3.oas.annotations.Parameter(hidden = true) TaskCaller caller, @PathVariable String projectId) {
        return groups.list(caller, projectId);
    }

    @Operation(summary = "Read a Project's Pool bindings, targeted bindings and resolved WorkerGroups",
            description = "Uses the same visibility as GET /api/v1/projects. Out-of-scope IDs return 403 before lookup, "
                    + "including unknown IDs. An in-scope ID without a configured Project returns 400.")
    @Capability({"platform.use","projects.observe"})
    @GetMapping("/{projectId}")
    @ApiResponse(responseCode = "200", description = "Configured Project",
            content = @Content(schema = @Schema(
                    implementation = ProjectDirectory.ProjectView.class)))
    public ProjectDirectory.ProjectView get(@io.swagger.v3.oas.annotations.Parameter(hidden = true) TaskCaller caller, @PathVariable String projectId) {
        caller.requireProjectDefinition(projectId);
        return projects.require(projectId);
    }

    @Operation(summary = "Read a bounded Project or user Task batch, without pagination or Result reads")
    @Capability({"platform.use","projects.observe"})
    @GetMapping("/{projectId}/tasks")
    @ApiResponse(responseCode = "200", description = "Project Task window",
            content = @Content(schema = @Schema(
                    implementation = ProjectTaskQueryService.ProjectTasks.class)))
    public ProjectTaskQueryService.ProjectTasks tasks(@io.swagger.v3.oas.annotations.Parameter(hidden = true) TaskCaller caller, @PathVariable String projectId,
            @RequestParam(defaultValue = "100") int limit, @RequestParam(required = false) String userId) {
        return tasks.list(caller, projectId, limit, userId);
    }

    @Capability({"platform.use","projects.observe"})
    @org.springframework.web.bind.annotation.PostMapping("/{projectId}/tasks:stats")
    @Operation(summary = "Read bounded Task Item counts after validating every Project and caller identity")
    @ApiResponse(responseCode = "200", description = "Current Item counts keyed by requested Task ID")
    public java.util.Map<String, com.xa.mass.kernel.score.TaskItemScoreBandCore.TaskItemScoreCounts> stats(
            @io.swagger.v3.oas.annotations.Parameter(hidden = true) TaskCaller caller,
            @PathVariable String projectId,
            @org.springframework.web.bind.annotation.RequestBody
            @io.swagger.v3.oas.annotations.media.ArraySchema(minItems = 1, maxItems = 100,
                    schema = @Schema(type = "string", minLength = 1)) java.util.List<String> taskIds) {
        return tasks.stats(caller, projectId, taskIds);
    }
}
