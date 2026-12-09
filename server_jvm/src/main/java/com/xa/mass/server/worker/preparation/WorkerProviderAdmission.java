package com.xa.mass.server.worker.preparation;

import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.task.access.TaskCaller;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Deployment-wide entry group for external Providers. Empty leaves the trusted Host routes in place. */
@Component
public final class WorkerProviderAdmission {
    private final String groupId;

    public WorkerProviderAdmission(@Value("${xa.mass.worker-provider.group-id:}") String groupId) {
        if (!groupId.isEmpty() && !groupId.matches("[A-Za-z0-9_.:-]+"))
            throw new IllegalArgumentException("Invalid Worker Provider group ID");
        this.groupId = groupId;
    }

    public boolean accepts(String group) { return !groupId.isEmpty() && groupId.equals(group); }

    public boolean requiresKey(String path) {
        return !groupId.isEmpty() && (path.equals("/api/v1/worker-groups/" + groupId + "/workers:prepare")
                || path.equals("/api/v1/worker-groups/" + groupId + "/workers:prepare-batch"));
    }

    public String requireUser(@Nullable TaskCaller caller) {
        if (caller == null) throw new ServerException(ServerErrorCode.UNAUTHENTICATED, "workerProvider.admit", null, null);
        caller.requireWorkerProvider();
        if (groupId.isEmpty() || caller.userId() == null)
            throw new ServerException(ServerErrorCode.TASK_ACCESS_DENIED, "workerProvider.admit", null, null);
        return caller.userId();
    }
}
