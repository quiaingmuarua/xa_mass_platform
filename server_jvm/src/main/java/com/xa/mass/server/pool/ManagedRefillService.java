package com.xa.mass.server.pool;

import com.xa.mass.kernel.assignment.RefillTarget;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/** Startup opt-in for one Project service. Only the management plane reads the application catalog. */
public record ManagedRefillService(String project, String group, String displayName, String permission,
                                   RefillTarget original, Supplier<Options> options) {
    @io.swagger.v3.oas.annotations.media.Schema(name = "PoolRefillOptions")
    public record Options(String primaryDimension, String secondaryDimension,
                          Map<String, String> primary, Map<String, String> secondary,
                          Map<String, Set<String>> supported) {}
}
