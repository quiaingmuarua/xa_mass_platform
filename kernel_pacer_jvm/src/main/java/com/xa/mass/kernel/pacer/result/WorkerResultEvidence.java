package com.xa.mass.kernel.pacer.result;

import com.xa.mass.kernel.worker.WorkerLeaseReference;
import org.jspecify.annotations.Nullable;

record WorkerResultEvidence(
        String workerId,
        WorkerLeaseReference workerLease,
        @Nullable String messageEventName
) {
}
