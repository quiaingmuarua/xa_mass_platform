package com.xa.mass.server.assembly.pacer;

import java.util.Map;

/** Read-only metrics view of the bounded Worker observation consumer. */
public interface WorkerObservationMetrics {
    long enqueuedBatches();
    long droppedBatches();
    long failedBatches();
    int queueSize();

    default long enqueuedBatches(String observationEventName) { return 0L; }
    default long droppedBatches(String observationEventName) { return 0L; }
    default Map<String, Long> enqueuedByObservationEvent() { return Map.of(); }
}
