package com.xa.mass.server.api.v1.contract.runtimeview;

import java.time.Instant;
import java.util.List;

public record WorkerPoolSummaryResponse(
        Instant observedAt,
        boolean processLocal,
        long candidateTtlMillis,
        CandidateBudgetView budget,
        List<WorkerPoolSummaryEntry> pools
) {
    public WorkerPoolSummaryResponse {
        pools = List.copyOf(pools);
    }
}
