package com.xa.mass.serverboot;

import com.xa.mass.workerdelivery.json.Jsons;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Per-deployment seed inputs and a direct check of the saved PostgreSQL document. */
public final class BatchCheckConfigurationFixture {
    static String saved(org.springframework.context.ApplicationContext context) throws java.sql.SQLException {
        var database = context.getBean(com.xa.mass.server.assembly.controlplane.RuntimeDatabase.class);
        try (var connection = database.connection(); var statement = connection.createStatement();
             var row = statement.executeQuery("SELECT document FROM batch_checks.configuration WHERE singleton")) {
            return row.next() ? row.getString(1) : null;
        }
    }

    public static Map<String, Object> properties(long maxCount) {
        return properties(maxCount, Map.of());
    }
    @SuppressWarnings("unchecked")
    static Map<String, Object> properties(long maxCount, Map<String, Object> parametersByCheck) {
        try {
            Path root = Path.of("build", "batch-check-config-fixtures", UUID.randomUUID().toString()).toAbsolutePath();
            Files.createDirectories(root);
            Map<String, Object> seed;
            try (var input = BatchCheckConfigurationFixture.class.getResourceAsStream("/batch-checks/preview-configuration.json")) {
                seed = Jsons.parseObject(new String(input.readAllBytes(), StandardCharsets.UTF_8));
            }
            ((Map<String, Map<String,Object>>) seed.get("checks")).forEach((checkId, app) -> {
                if (parametersByCheck.containsKey(checkId)) app.put("parameters", parametersByCheck.get(checkId));
            });
            Path file = root.resolve("seed.json"); Files.writeString(file, Jsons.toJson(seed));
            var props = new LinkedHashMap<String, Object>();
            props.put("xa.test.batch-identity", root.resolve("configuration.json").toString());
            props.put("xa.test.batch", file.toUri().toString());
            props.put("xa.mass.worker-assembly.target-pools.pools.batch-check-target.fixed-window.max-count", maxCount);
            if (maxCount >= 100) {
                for (String group : List.of("app-a-sim", "app-b-sim")) {
                    String fc = "xa.mass.worker-assembly.feedback-projections.groups." + group + ".failure-cooldowns[0]";
                    props.put(fc + ".streak-property", "batchCheckConsecutiveFailures");
                    props.put(fc + ".cooldown-until-property", "batchCheckCooldownUntil");
                    props.put(fc + ".failure-threshold", maxCount);
                    props.put(fc + ".cooldown-millis", 30000L);
                    props.put(fc + ".message-events[0]", "extension.worker.app.registration.check");
                }
            }
            return Collections.unmodifiableMap(props);
        } catch (java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
    }
    static String[] arguments(long maxCount, String... arguments) {
        var result = new ArrayList<>(List.of(arguments));
        properties(maxCount).forEach((key, value) -> result.add("--" + key + "=" + value));
        return result.toArray(String[]::new);
    }
}
