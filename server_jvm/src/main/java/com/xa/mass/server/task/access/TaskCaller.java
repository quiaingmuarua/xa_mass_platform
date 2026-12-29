package com.xa.mass.server.task.access;

import com.xa.mass.kernel.task.TaskRuntime.TaskDescriptor;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.project.ProjectDefinition;
import com.xa.mass.server.task.directory.TaskAttribution;
import com.xa.mass.server.task.directory.TaskUserId;
import com.xa.mass.server.user.UserDirectory;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import org.jspecify.annotations.Nullable;

/** Access-key authenticated directory caller; only assembly can supply an in-process Project identity. */
@io.swagger.v3.oas.annotations.media.Schema(hidden = true)
public final class TaskCaller {
    public static final String RAW_INPUT = "raw";
    public static final String INPUT_OWNER = "server.inputOwner";
    private final @Nullable String userId;
    private final String role;
    private final @Nullable String serviceProject;
    private final UserDirectory.@Nullable Role access;
    private final List<String> projectIds;
    private final List<String> workerGroupIds;

    private TaskCaller(UserDirectory.User user, UserDirectory.Role access) {
        this.userId = user.userId();
        this.role = user.role();
        if (!role.equals(access.id())) throw new IllegalArgumentException("Role differs from user directory");
        this.access = access;
        this.projectIds = List.copyOf(user.projectIds());
        this.workerGroupIds = user.workerGroupIds();
        this.serviceProject = null;
    }

    /** Called by the directory after admission; retains no mutable directory reference. */
    public static TaskCaller fromDirectory(UserDirectory.User user, UserDirectory.Role access) {
        return new TaskCaller(user, access);
    }

    private TaskCaller(ProjectDefinition project) {
        this.userId = null;
        this.role = "service";
        this.serviceProject = Objects.requireNonNull(project, "project").projectId();
        this.access = null;
        this.projectIds = List.of();
        this.workerGroupIds = List.of();
    }

    public static TaskCaller forProjectService(ProjectDefinition project) { return new TaskCaller(project); }

    public @Nullable String userId() { return userId; }
    public String role() { return role; }
    public String identityKey() { return serviceProject == null ? "user:" + userId : "service:" + serviceProject; }
    public boolean isService() { return serviceProject != null; }
    public List<String> workerGroupIds() { return workerGroupIds; }
    public boolean workerProvider() { return !workerGroupIds.isEmpty(); }
    public boolean managesPlatform() {
        return hasPermission("platform.manage") && "all".equals(access.projectScope());
    }
    public void requirePlatformManagement() { if (!managesPlatform()) throw forbidden(); }
    public boolean canAccessProject(String projectId) {
        return serviceProject != null ? serviceProject.equals(projectId)
                : "all".equals(access.projectScope()) || projectIds.contains(projectId);
    }

    // Directory visibility never authorizes a Task, a Project mutation or enrollment.
    private boolean seesAllProjectDefinitions() {
        return managesPlatform() || (hasPermission("platform.use") && hasPermission("runtime.view"));
    }

    public void requireProjectDefinition(String projectId) {
        if (!seesAllProjectDefinitions()) requireProject(projectId);
    }

    /** Index multiple grants once for a directory scan. Point reads and ordinary admissions need no index. */
    public Predicate<String> projectDirectoryFilter() {
        if (seesAllProjectDefinitions()) return id -> true;
        if (projectIds.size() <= 1) return this::canAccessProject;
        return Set.copyOf(projectIds)::contains;
    }

    public boolean allowed(String permission, String projectId) {
        return hasPermission(permission) && canAccessProject(projectId);
    }
    public void require(String permission, String projectId) {
        if (!allowed(permission, projectId)) throw forbidden();
    }
    public boolean hasPermission(String permission) {
        return access != null && access.permissions().contains(permission);
    }
    public void requirePermission(String permission) {
        if (!hasPermission(permission)) throw forbidden();
    }
    public void requireProject(String projectId) {
        if (!canAccessProject(projectId)) throw forbidden();
    }
    public boolean canRead(@Nullable String creator) {
        return access != null && (access.taskScope().equals("all") || userId.equals(creator));
    }
    public void requireOwner(@Nullable String creator) { if (!canRead(creator)) throw forbidden(); }
    public void requireTask(TaskDescriptor task) {
        final TaskAttribution attribution;
        try { attribution = TaskAttribution.read(task.metadata()); }
        catch (IllegalArgumentException corrupt) {
            throw new ServerException(ServerErrorCode.TASK_DATA_UNAVAILABLE, "taskAccess.require", null, corrupt);
        }
        if (attribution == null) { requirePlatformManagement(); return; }
        requireProject(attribution.projectId());
        // Results of private group services are consumed only by the application.
        if (!isService() && attribution.userId() == null && task.workerGroupId().equals(task.metadata().get("serviceGroup")))
            throw forbidden();
        if (!isService()) requireOwner(attribution.userId());
    }
    public @Nullable String selectUser(@Nullable String requested) {
        final String normalized;
        try { normalized = requested == null ? null : TaskUserId.normalize(requested); }
        catch (IllegalArgumentException invalid) { throw invalidCaller(invalid); }
        if (access != null && access.taskScope().equals("own")) {
            if (normalized != null) requireOwner(normalized);
            return userId;
        }
        return normalized;
    }
    public void requireInput(TaskDescriptor task, String inputOwner) {
        requireTask(task);
        if (!Objects.requireNonNull(inputOwner, "inputOwner").equals(task.metadata().get(INPUT_OWNER)))
            throw new ServerException(ServerErrorCode.TASK_OPERATION_NOT_SUPPORTED, "taskAccess.input", "Task input has another owner", null);
        if (serviceProject != null && !serviceProject.equals(inputOwner)) throw forbidden();
    }
    private static ServerException invalidCaller(@Nullable Throwable cause) {
        return new ServerException(ServerErrorCode.INVALID_TASK_DATA_REQUEST, "taskCaller.selectUser", null, cause);
    }
    @Override public boolean equals(Object other) {
        return other instanceof TaskCaller caller && Objects.equals(userId, caller.userId)
                && role.equals(caller.role) && Objects.equals(serviceProject, caller.serviceProject)
                && Objects.equals(access, caller.access) && projectIds.equals(caller.projectIds)
                && workerGroupIds.equals(caller.workerGroupIds);
    }
    @Override public int hashCode() { return Objects.hash(userId, role, serviceProject, access, projectIds, workerGroupIds); }
    private static ServerException forbidden() {
        return new ServerException(ServerErrorCode.TASK_ACCESS_DENIED, "taskAccess.require", null, null);
    }
}
