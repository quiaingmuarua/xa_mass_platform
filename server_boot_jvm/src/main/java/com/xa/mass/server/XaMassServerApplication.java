package com.xa.mass.server;

import com.xa.mass.serverboot.ServerBootConfiguration;
import org.springframework.boot.SpringApplication;

/** The sole executable Server entry; preview adds three business scenarios. */
public final class XaMassServerApplication {
    private XaMassServerApplication() {}

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("deployment-input")) {
            // Use Boot's packaged parser offline before creating any application beans.
            var options = new org.yaml.snakeyaml.LoaderOptions();
            options.setAllowDuplicateKeys(false);
            options.setMaxAliasesForCollections(0);
            var yaml = new org.yaml.snakeyaml.Yaml(new org.yaml.snakeyaml.constructor.SafeConstructor(options));
            try {
                Object input = yaml.load(System.in);
                if (!(input instanceof java.util.Map)) throw new IllegalArgumentException();
                System.out.println(new tools.jackson.databind.ObjectMapper().writeValueAsString(java.util.Map.of(
                        "runtimeContract", com.xa.mass.server.assembly.controlplane.DatabaseCommand.runtimeContract(),
                        "config", input)));
            } catch (RuntimeException invalid) {
                throw new IllegalArgumentException("Invalid deployment YAML");
            }
            return;
        }
        if (args.length > 0 && args[0].equals("db")) {
            boolean enrollment = switch (System.getenv().getOrDefault("XA_MASS_TARGET_MEMBER_CREATION_ENABLED", "false")) {
                case "true" -> true;
                case "false" -> false;
                default -> throw new IllegalArgumentException("Expected true or false for XA_MASS_TARGET_MEMBER_CREATION_ENABLED");
            };
            com.xa.mass.server.assembly.controlplane.DatabaseCommand.run(args, connection -> {
                if (args.length != 4) return;
                String batch;
                if (args[3].equals("preview")) {
                    try (var stream = XaMassServerApplication.class.getResourceAsStream("/batch-checks/preview-configuration.json")) {
                        batch = new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                    }
                } else batch = java.nio.file.Files.readString(java.nio.file.Path.of(args[3]));
                com.xa.mass.scenario.batchchecks.BatchCheckScenarioConfiguration.initialize(connection, batch);
            }, System.getenv(), com.xa.mass.shortsse.ChatScenarioConfiguration.enrollment(enrollment),
                    com.xa.mass.scenario.batchchecks.BatchCheckScenarioConfiguration::migratePrices);
            return;
        }
        SpringApplication.run(ServerBootConfiguration.class, args);
    }
}
