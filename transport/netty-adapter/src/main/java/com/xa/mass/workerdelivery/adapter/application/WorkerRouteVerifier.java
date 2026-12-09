package com.xa.mass.workerdelivery.adapter.application;

import java.util.concurrent.CompletionStage;
import java.util.Objects;

/** Asynchronous Server-owned verification port for one claimed Worker route. */
@FunctionalInterface
public interface WorkerRouteVerifier {

    CompletionStage<Decision> verify(String adapterId, String workerId);

    /** Provider identity is authenticated by the trusted ingress on this physical upgrade. */
    default CompletionStage<Decision> verify(String adapterId, String workerId, String providerUserId) {
        return providerUserId == null ? verify(adapterId, workerId)
                : java.util.concurrent.CompletableFuture.completedFuture(Decision.REJECTED);
    }

    record Decision(Status status, Long cooldownUntilMillis, String verifiedGroupId) {
        public static final Decision VERIFIED = new Decision(Status.VERIFIED, null, null);
        public static final Decision REJECTED = new Decision(Status.REJECTED, null, null);

        public Decision {
            Objects.requireNonNull(status, "status");
            if (verifiedGroupId != null && (status != Status.VERIFIED || verifiedGroupId.isBlank()))
                throw new IllegalArgumentException("Only a verified decision can identify a Group");
            if ((status == Status.COOLDOWN) != (cooldownUntilMillis != null)
                    || (cooldownUntilMillis != null && cooldownUntilMillis <= 0)) {
                throw new IllegalArgumentException("Cooldown requires a positive deadline only");
            }
        }

        public static Decision verified(String group) {
            return new Decision(Status.VERIFIED, null, Objects.requireNonNull(group));
        }

        public static Decision cooldown(long untilMillis) {
            return new Decision(Status.COOLDOWN, untilMillis, null);
        }
    }

    enum Status {
        VERIFIED, REJECTED, COOLDOWN
    }
}
