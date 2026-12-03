package com.xa.mass.scenario.batchchecks;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "xa.mass.scenarios.batch-checks", ignoreUnknownFields = false)
public record BatchCheckConfigurationProperties(boolean enabled, Configuration configuration) {
    public BatchCheckConfigurationProperties {
        if (enabled && configuration == null) throw new IllegalArgumentException("Enabled Batch Checks configuration must be configured");
    }
    public record Configuration(String path, String seed) {
        public Configuration {
            if (path == null || path.isBlank() || path.contains("${")
                    || seed == null || seed.isBlank() || seed.contains("${"))
                throw new IllegalArgumentException("Batch Checks configuration.path and configuration.seed must be explicit");
        }
    }
}
