package com.xa.mass.server.user;

import com.xa.mass.server.assembly.controlplane.RuntimeDatabase;
import java.util.List;

/** The Project owns the list of grantable offers and the business side of activation. */
public interface ProjectEnrollment {
    record Offer(String id, String name, int models, String revision) {}
    String projectId();
    /** Check eligibility on the Server's request or confirmation transaction. */
    RuntimeDatabase.SqlTransaction<Void> checkExisting(String userId);
    List<Offer> offers(String agentId);

    /** Lock and validate the selected offer, call commit exactly once and publish only after commit. */
    UserDirectory.IssuedAccessKey activate(String agentId, String userId, boolean existing, Offer offer, Commit commit);

    @FunctionalInterface
    interface Commit {
        UserDirectory.IssuedAccessKey apply(RuntimeDatabase.SqlTransaction<Void> membership, Runnable publish);
    }
}
