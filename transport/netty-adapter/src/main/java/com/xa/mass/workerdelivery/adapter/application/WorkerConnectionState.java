package com.xa.mass.workerdelivery.adapter.application;

/**
 * Best-effort point-in-time projection of one Worker route on a remote connection or local binding.
 *
 * <p>This is neither Worker lifecycle truth nor scheduling eligibility.
 */
public enum WorkerConnectionState {
    UNKNOWN,
    CONNECTED,
    DISCONNECTED
}
