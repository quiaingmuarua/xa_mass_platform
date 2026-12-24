package com.xa.mass.server.assembly.controlplane;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;

/** Shared by Boot and Server test contexts only. The production migration and grants are mandatory. */
public final class TestDatabaseInitializer implements ApplicationContextInitializer<ConfigurableApplicationContext> {
    @Override public void initialize(ConfigurableApplicationContext context) {
        context.addBeanFactoryPostProcessor(factory -> {
            var env = context.getEnvironment();
            if (factory.getBeanNamesForType(RuntimeDatabase.class,false,false).length==0) return;
            var scope = env.getRequiredProperty("xa.mass.redis.scope");
            var users = env.getProperty("xa.test.users","classpath:users/development-directory.json");
            var batch = env.getProperty("xa.test.batch");
            var id = env.getProperty("xa.test.platform-identity","");
            if (id.isBlank()) id = env.getProperty("xa.test.database",env.getProperty("xa.test.batch-identity",UUID.randomUUID().toString()));
            var identity = Path.of(id);
            try {
                var seed = Files.createTempFile("test-pg-user",".json");
                DatabaseProperties config;
                try (var input = context.getResource(users).getInputStream()) {
                    Files.write(seed,input.readAllBytes());
                    config = PgFixture.initialize(identity,seed,scope,connection -> {
                        if (batch == null) return;
                        try (var stream = context.getResource(batch).getInputStream()) {
                            Class.forName("com.xa.mass.scenario.batchchecks.BatchCheckScenarioConfiguration")
                                .getMethod("initialize", java.sql.Connection.class,String.class)
                                .invoke(null,connection,new String(stream.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8));
                        }
                    });
                } finally { Files.deleteIfExists(seed); }
                env.getPropertySources().addFirst(new MapPropertySource("test-postgresql",Map.of(
                    "xa.mass.database.url",config.url(),
                    "xa.mass.database.username",config.username(),
                    "xa.mass.database.password-file",config.passwordFile().toString(),
                    "xa.mass.database.deployment-id",config.deploymentId())));
            } catch(Exception failure) {
                throw new IllegalStateException("Cannot initialize Runtime proof database",failure);
            }
        });
    }
}
