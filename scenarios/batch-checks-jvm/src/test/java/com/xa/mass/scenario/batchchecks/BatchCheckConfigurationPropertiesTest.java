package com.xa.mass.scenario.batchchecks;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import static org.assertj.core.api.Assertions.*;

class BatchCheckConfigurationPropertiesTest {
    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(BatchCheckConfigurationProperties.class)
    static class Binding { }
    final ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(Binding.class);

    @Test void pathAndSeedAreRequiredAndOldOrUnknownFieldsAreRejected() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(BatchCheckConfigurationProperties.class).enabled()).isFalse();
        });
        runner.withPropertyValues("xa.mass.scenarios.batch-checks.enabled=true").run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("xa.mass.scenarios.batch-checks.enabled=unknown").run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("xa.mass.scenarios.batch-checks.extra=true").run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("xa.mass.scenarios.batch-checks.configuration.path=./data/configuration.json")
                .run(context -> assertThat(context).hasFailed());
        var configured = runner.withPropertyValues("xa.mass.scenarios.batch-checks.enabled=true", "xa.mass.scenarios.batch-checks.configuration.path=./data/configuration.json",
                "xa.mass.scenarios.batch-checks.configuration.seed=classpath:batch-checks/preview-configuration.json");
        configured.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(BatchCheckConfigurationProperties.class).configuration().path()).isEqualTo("./data/configuration.json");
        });
        configured.withPropertyValues("xa.mass.scenarios.batch-checks.configuration.extra=true")
                .run(context -> assertThat(context).hasFailed());
        configured.withPropertyValues("xa.mass.scenarios.batch-checks.storage.path=./data/old-database")
                .run(context -> assertThat(context).hasFailed());
        configured.withPropertyValues("xa.mass.scenarios.batch-checks.configuration.path=${MISSING_BATCH_CHECKS_TEST_PATH}")
                .run(context -> assertThat(context).hasFailed());
    }
}
