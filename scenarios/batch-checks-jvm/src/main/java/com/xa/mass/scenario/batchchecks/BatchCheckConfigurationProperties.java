package com.xa.mass.scenario.batchchecks;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "xa.mass.scenarios.batch-checks", ignoreUnknownFields = false)
public record BatchCheckConfigurationProperties(boolean enabled, Configuration configuration) {
    public record Configuration(String seed) {
        public Configuration {
            if (seed == null || !seed.startsWith("classpath:"))
                throw new IllegalArgumentException("Use xa-mass-db import for external Batch Checks configuration");
        }
    }
}
