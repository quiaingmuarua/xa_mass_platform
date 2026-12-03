package com.xa.mass.kernel.worker;

import java.util.Map;
import java.util.Set;

/** Semantic Mechanism port for bounded Worker execution result events. */
public interface WorkerExecutionResultEvents {

    /** Returns the subset of Worker IDs whose active lease transitioned on success. */
    Set<String> onTaskSucceeded(
            String workerGroupId,
            Map<String, WorkerLeaseReference> leasesByWorkerId,
            long observedAtMillis
    );

    /** Returns the subset of Worker IDs whose active lease transitioned on failure. */
    Set<String> onTaskFailed(
            String workerGroupId,
            Map<String, WorkerLeaseReference> leasesByWorkerId,
            long observedAtMillis
    );
}
