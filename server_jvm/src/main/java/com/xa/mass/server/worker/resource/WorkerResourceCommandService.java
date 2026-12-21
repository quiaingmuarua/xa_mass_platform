package com.xa.mass.server.worker.resource;

import com.xa.mass.server.api.v1.contract.ActionOutcome;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.worker.scheduling.WorkerSchedulingService;
import com.xa.mass.workermatching.WorkerProperties;
import com.xa.mass.workermatching.WorkerProperties.MutationResult;
import java.util.Map;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

@Service
public final class WorkerResourceCommandService {

    private static final String PATCH_OPERATION =
            "workerResource.patchPlatformProperties";

    private final WorkerProperties workerProperties;
    private final WorkerSchedulingService scheduling;

    public WorkerResourceCommandService(
            WorkerProperties workerProperties,
            WorkerSchedulingService scheduling
    ) {
        this.workerProperties = Objects.requireNonNull(
                workerProperties,
                "workerProperties"
        );
        this.scheduling = Objects.requireNonNull(scheduling, "scheduling");
    }

    public ActionOutcome patchPlatformProperties(
            String workerGroupId,
            String workerId,
            Map<String, @Nullable Object> properties
    ) {
        ActionOutcome change = patchFacts(workerGroupId, workerId, properties);
        if (change.status() == ActionOutcome.Status.APPLIED)
            scheduling.invalidateCandidates(workerGroupId, List.of(workerId));
        return change;
    }

    public record PatchReport(int applied, int unchanged, int failed, int unconfirmed) {}

    /** Bounded independent updates. An explicit repeat also repairs an unconfirmed invalidation. */
    public PatchReport patchSelection(String group, List<String> ids, String property, @Nullable Long value) {
        if (ids.isEmpty() || ids.size() > WorkerProperties.MAX_BATCH_SIZE
                || ids.stream().distinct().count() != ids.size()) throw new IllegalArgumentException("Invalid selection");
        var patch = java.util.Collections.singletonMap(property, (Object) value);
        var accepted = new java.util.ArrayList<String>();
        int applied = 0;
        for (String id : ids) {
            try {
                var change = patchFacts(group, id, patch);
                if (change.status() == ActionOutcome.Status.APPLIED) applied++;
                accepted.add(id);
            } catch (ServerException unavailable) {
                // The caller gets the unresolved count. Successful writes stay committed.
            }
        }
        boolean confirmed = accepted.isEmpty() || scheduling.invalidateCandidates(group, accepted);
        return new PatchReport(applied, accepted.size() - applied, ids.size() - accepted.size(),
                confirmed ? 0 : accepted.size());
    }

    private ActionOutcome patchFacts(String workerGroupId, String workerId, Map<String, @Nullable Object> properties) {
        requireNonBlank(workerGroupId, "workerGroupId");
        requireNonBlank(workerId, "workerId");
        if (properties == null) {
            throw failure(ServerErrorCode.INVALID_WORKER_RESOURCE_REQUEST);
        }
        MutationResult result;
        try {
            result = workerProperties.patchWorkerPlatformProperties(
                    workerGroupId,
                    workerId,
                    properties
            );
        } catch (RuntimeException error) {
            throw new ServerException(
                    ServerErrorCode.WORKER_RESOURCE_UNAVAILABLE,
                    PATCH_OPERATION,
                    null,
                    error
            );
        }
        if (result == null) {
            throw failure(ServerErrorCode.WORKER_RESOURCE_UNAVAILABLE);
        }
        return switch (result.status()) {
            case APPLIED -> ActionOutcome.applied();
            case UNCHANGED -> ActionOutcome.unchanged();
            case NOT_FOUND -> throw failure(
                    ServerErrorCode.WORKER_RESOURCE_NOT_FOUND
            );
            case INVALID -> throw failure(
                    ServerErrorCode.INVALID_WORKER_RESOURCE_REQUEST
            );
            case CONFLICT -> throw failure(
                    ServerErrorCode.WORKER_RESOURCE_STATE_CONFLICT
            );
        };
    }

    private static void requireNonBlank(String value, String name) {
        if (value == null || value.isBlank()) {
            throw failure(ServerErrorCode.INVALID_WORKER_RESOURCE_REQUEST);
        }
    }

    private static ServerException failure(ServerErrorCode code) {
        return new ServerException(code, PATCH_OPERATION, null, null);
    }

}
