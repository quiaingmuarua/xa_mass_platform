package com.xa.mass.scenario.batchchecks;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "xa.mass.scenarios.batch-checks", ignoreUnknownFields = false)
public record BatchCheckConfigurationProperties(boolean enabled) {}
