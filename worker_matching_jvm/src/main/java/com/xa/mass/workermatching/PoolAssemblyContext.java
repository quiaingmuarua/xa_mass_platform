package com.xa.mass.workermatching;

import com.xa.mass.workermatching.WorkerProperties.WorkerFacts;
import com.xa.mass.workermatching.index.PropertyIndex;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.LongSupplier;

/**
 * Controlled capability facade passed to {@link PoolRegistration} during startup assembly.
 * Exposes only bounded read-only facts readers, the shared clock, approved lease state,
 * and shared exact property indexes—never write ports, raw Redis access, or private budgets.
 */
public interface PoolAssemblyContext {
    LongSupplier clock();

    BiFunction<String, List<String>, Map<String, Map<String, Object>>> workerFactsReader();

    BiFunction<String, List<String>, Map<String, WorkerFacts>> factsSnapshotReader();

    PlatformLeaseState platformLeases();

    PropertyIndex propertyIndex(String propertyName);
}
