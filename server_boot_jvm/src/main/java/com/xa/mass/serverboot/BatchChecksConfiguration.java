package com.xa.mass.serverboot;

import com.xa.mass.scenario.batchchecks.BatchCheckScenarioConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/** Explicit business composition, independent of the consumer's Worker implementation. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "xa.mass.scenarios.batch-checks", name = "enabled", havingValue = "true")
@Import(BatchCheckScenarioConfiguration.class)
public class BatchChecksConfiguration { }
