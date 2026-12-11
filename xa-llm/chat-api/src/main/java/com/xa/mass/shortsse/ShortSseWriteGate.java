package com.xa.mass.shortsse;

import java.util.UUID;

/** HTTP writer seam for the source-only workload's deterministic slow-reader witness. */
@FunctionalInterface
public interface ShortSseWriteGate {
    void beforeData(UUID callId, long sequence) throws InterruptedException;
}
