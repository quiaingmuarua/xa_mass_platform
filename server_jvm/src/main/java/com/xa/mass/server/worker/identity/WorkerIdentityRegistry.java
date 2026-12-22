package com.xa.mass.server.worker.identity;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

interface WorkerIdentityRegistry {
    /** Returns one UUID per registration key, in input order, in one bounded operation. */
    List<String> registerAll(String workerGroupId, List<String> registrationKeys);

    List<String> registerAll(String workerGroupId, List<String> registrationKeys, String providerUserId);

    CompletableFuture<Map<String, String>> providerOwners(String group, List<String> workerIds);

    default boolean matches(String group, String user, String coordinate, String worker) { return false; }

    /** Removes the persisted identity mapping HASH for a deleted WorkerGroup. */
    default void deleteGroup(String workerGroupId) {}
}
