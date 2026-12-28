package com.xa.mass.server.worker.preparation;

import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.task.access.TaskCaller;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.Bindable;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Component;

/** Deployment-wide entry groups for external Providers. Empty leaves the trusted Host routes in place. */
@Component
public final class WorkerProviderAdmission {
    private final Set<String> groups;

    @Autowired
    public WorkerProviderAdmission(Environment environment) {
        this(environment.getProperty("xa.mass.worker-provider.group-id", ""),
                Binder.get(environment).bind("xa.mass.worker-provider.group-ids", Bindable.listOf(String.class)).orElse(List.of()));
    }

    public WorkerProviderAdmission(String groupId) { this(groupId, List.of()); }

    WorkerProviderAdmission(String groupId, List<String> ids) {
        if (!groupId.isEmpty() && !ids.isEmpty() && !ids.equals(List.of(groupId)))
            throw new IllegalArgumentException("Conflicting Worker Provider groups");
        if (!groupId.isEmpty()) ids = List.of(groupId);
        this.groups = Set.copyOf(ids);
        if (groups.size() != ids.size() || groups.size() > 100 ||
                groups.stream().anyMatch(group -> !group.matches("[A-Za-z0-9_.:-]+")))
            throw new IllegalArgumentException("Invalid Worker Provider group ID");
    }

    public List<String> groups() { return groups.stream().sorted().toList(); }

    public boolean accepts(String group) { return group != null && groups.contains(group); }

    public boolean requiresKey(String path) {
        return groups.stream().anyMatch(groupId -> path.equals("/api/v1/worker-groups/" + groupId + "/workers:prepare")
                || path.equals("/api/v1/worker-groups/" + groupId + "/workers:prepare-batch"));
    }

    public String requireUser(@Nullable TaskCaller caller, String group) {
        String id = requireUser(caller);
        if (!accepts(group) || !caller.workerGroupIds().contains(group))
            throw new ServerException(ServerErrorCode.TASK_ACCESS_DENIED, "workerProvider.prepare", null, null);
        return id;
    }

    // WSS authenticates the owner of a prior registration. Group grants govern Prepare only.
    public String requireUser(@Nullable TaskCaller caller) {
        if (caller == null) throw new ServerException(ServerErrorCode.UNAUTHENTICATED, "workerProvider.admit", null, null);
        caller.requirePermission("workers.provide");
        if (groups.isEmpty() || caller.userId() == null)
            throw new ServerException(ServerErrorCode.TASK_ACCESS_DENIED, "workerProvider.admit", null, null);
        return caller.userId();
    }
}
