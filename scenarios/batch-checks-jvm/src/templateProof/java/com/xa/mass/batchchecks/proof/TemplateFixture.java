package com.xa.mass.batchchecks.proof;

import static com.xa.mass.batchchecks.proof.ProofSupport.*;
import java.util.*;

/** Intent is declared before reading generated configuration, never inferred from its output. */
final class TemplateFixture {
    static final int WORKERS = 1000;
    static final long WINDOW = 30_000, LIMIT = 4, COOLDOWN = 30_000;
    static final String REGISTRATION = "extension.worker.app.registration.check", MD5 = "extension.worker.string.md5.batch";
    record Cohort(String country, String device) { }
    static Cohort cohort(int index) {
        require(index >= 0 && index < WORKERS, "worker-index");
        return index < 400 ? new Cohort("US", "android") : index < 700 ? new Cohort("US", "ios")
                : index < 999 ? new Cohort("CN", "android") : new Cohort("GB", "android");
    }
    record Check(String id, String type, String event, int size, Map<String,Object> parameters, Map<String,Object> pinned) {
        Map<String,Object> intent(String pool) {
            return Map.of("checkId", id, "label", "Template " + id, "checkType", type, "eventCode", event,
                    "poolName", pool, "seedsPerItem", size, "parameters", parameters, "pinned", pinned);
        }
        Map<String,Object> execution(String pool, String function, Map<String,Object> target) {
            var merged = new TreeMap<>(pinned); merged.putAll(target);
            return Map.of("eventCode", event, "seedsPerItem", size,
                    "refill", List.of(Map.of("poolName", pool, "target", merged, "count", 100)),
                    "workerSelector", Map.of("executorName", function, "input", merged));
        }
    }
    static Map<String,Object> simulation(String mode) {
        int a = mode.equals("mixed") ? 500 : 0, b = mode.equals("failed") ? 0 : 1000;
        return Map.of("ranges", Map.of("registered", List.of(0, a), "unregistered", List.of(a, b), "failed", List.of(b, 1000)),
                "delayMs", mode.equals("mixed") ? List.of(10, 50) : List.of(1000, 1000));
    }
    static List<Check> checks() {
        return List.of(new Check("template-md5", "md5-prefix-demo-batch-v1", MD5, 10, Map.of(), Map.of("device", List.of("android"))),
                new Check("template-registration", "simulated-registration-v1", REGISTRATION, 1, simulation("mixed"), Map.of("country", List.of("US"))),
                new Check("template-failed", "simulated-registration-v1", REGISTRATION, 1, simulation("failed"), Map.of("country", List.of("GB"), "device", List.of("android"))),
                new Check("template-negative", "simulated-registration-v1", REGISTRATION, 1, simulation("negative"), Map.of("country", List.of("GB"), "device", List.of("android"))));
    }
}
