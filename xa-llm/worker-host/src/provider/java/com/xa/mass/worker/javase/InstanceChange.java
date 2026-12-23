package com.xa.mass.worker.javase;

import java.util.*;

import static com.xa.mass.worker.javase.ProviderConfig.*;

/** Shared mutations of an existing instance. Storage, intake and installation remain Host-owned. */
final class InstanceChange {
    private InstanceChange() {}

    static Map<String, Object> apply(Map<String, Object> prior, String operation, Map<String, Object> values) {
        var next = new LinkedHashMap<>(prior);
        switch (operation) {
            case "ENABLE", "DISABLE" -> next.put("enabled", operation.equals("ENABLE"));
            case "CONFIGURE", "RESIZE" -> {
                if ("RESIZE".equals(operation) && (!values.containsKey("maxParallel") || values.containsKey("models")))
                    throw invalid("resize");
                if (values.containsKey("models")) next.put("models", models(values.get("models")));
                if (values.containsKey("maxParallel")) {
                    if (!(values.get("maxParallel") instanceof Long n) || n < 1 || n > MAX_REPLICAS)
                        throw invalid("maxParallel");
                    next.put("maxParallel", n);
                }
            }
            default -> throw invalid("operation");
        }
        return next;
    }

    static String state(boolean enabled, int installed, int capacity, boolean draining, boolean starting) {
        if (draining) return "draining";
        if (!enabled) return "disabled";
        if (installed == capacity) return "enabled";
        return starting ? "enabling" : "failed";
    }
}
