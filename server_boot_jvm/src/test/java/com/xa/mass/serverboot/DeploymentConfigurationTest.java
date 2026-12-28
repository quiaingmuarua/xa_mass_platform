package com.xa.mass.serverboot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.xa.mass.server.api.AccessKeyFilter;
import com.xa.mass.server.assembly.pacer.KernelPacerProperties;
import com.xa.mass.server.assembly.redis.XaMassRedisProperties;
import com.xa.mass.server.assembly.runtime.ServerWorkerAssemblyProperties;
import com.xa.mass.server.delivery.adapter.ServerWorkerDeliveryAdapterProperties;
import com.xa.mass.server.delivery.directcall.DirectCallProperties;
import com.xa.mass.server.task.TaskItemOutcomeProperties;
import com.xa.mass.server.task.call.TaskRpcProperties;
import com.xa.mass.server.task.retention.TaskRetentionProperties;
import java.time.Duration;
import com.xa.mass.server.worker.endpoint.WorkerEndpointDirectory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.web.server.autoconfigure.ServerProperties;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

class DeploymentConfigurationTest {
    @TempDir Path temporary;

    @Test void entryDependsOnLaunchCoordinatesNotTheSpringProfile() throws Exception {
        var server = new ServerProperties();
        server.setAddress(java.net.InetAddress.getByName("127.0.0.1"));
        server.setPort(18500);
        server.setForwardHeadersStrategy(ServerProperties.ForwardHeadersStrategy.NONE);
        var env = new MockEnvironment();
        var launcher = new DefaultApplicationArguments("--xa-local-preview-port=18500");
        var standard = new DefaultApplicationArguments();
        var keys = org.mockito.Mockito.mock(AccessKeyFilter.class);
        var boot = new ServerBootConfiguration();
        env.setActiveProfiles("preview");
        assertThat(boot.httpIngress(keys, server, env, standard).isEnabled()).isFalse();
        env.setActiveProfiles("default");
        assertThat(boot.httpIngress(keys, server, env, launcher).isEnabled()).isTrue();
        env.setProperty("xa.mass.scenarios.llm.enabled", "true");
        assertThat(boot.httpIngress(keys, server, env, standard).isEnabled()).isTrue();
        assertThatThrownBy(() -> boot.httpIngress(keys, server, env,
                new DefaultApplicationArguments("--xa-local-preview-port=18501"))).isInstanceOf(IllegalArgumentException.class);
        env.setProperty("xa.mass.ingress.portal-origin", "http://console.example");
        assertThatThrownBy(() -> boot.httpIngress(keys, server, env, standard)).isInstanceOf(IllegalArgumentException.class);
        env.setProperty("xa.mass.ingress.portal-origin", "https://console.example");
        assertThatThrownBy(() -> boot.httpIngress(keys, server, env, launcher)).isInstanceOf(IllegalArgumentException.class);
        assertThat(boot.httpIngress(keys, server, env, standard).isEnabled()).isTrue();
        env.setProperty("xa.mass.ingress.portal-origin", "https://localhost:4443");
        server.setForwardHeadersStrategy(ServerProperties.ForwardHeadersStrategy.FRAMEWORK);
        assertThatThrownBy(() -> boot.httpIngress(keys, server, env, launcher)).isInstanceOf(IllegalArgumentException.class);
        server.setForwardHeadersStrategy(ServerProperties.ForwardHeadersStrategy.NONE);
        var valve = new MockEnvironment().withProperty("server.tomcat.remoteip.protocol-header", "X-Forwarded-Proto");
        assertThatThrownBy(() -> boot.httpIngress(keys, server, valve, launcher)).isInstanceOf(IllegalArgumentException.class);
        for (String address : List.of("0.0.0.0", "192.0.2.2")) {
            server.setAddress(java.net.InetAddress.getByName(address));
            assertThatThrownBy(() -> boot.httpIngress(keys, server, env, launcher)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties({KernelPacerProperties.class, XaMassRedisProperties.class,
            ServerWorkerAssemblyProperties.class, ServerWorkerDeliveryAdapterProperties.class,
            WorkerEndpointDirectory.class, TaskRpcProperties.class, DirectCallProperties.class,
            TaskItemOutcomeProperties.class, TaskRetentionProperties.class, com.xa.mass.server.project.ProjectAssemblyProperties.class})
    @org.springframework.context.annotation.Import(com.xa.mass.server.task.call.RefillTargetConfigurationConverter.class)
    static class BoundConfiguration {}

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(ChatConfiguration.Settings.class)
    static class LlmSettings {
        @org.springframework.context.annotation.Bean
        com.xa.mass.shortsse.ChatResources declaration(ChatConfiguration.Settings settings, KernelPacerProperties pacer) {
            return new ChatConfiguration().llmResources(settings, pacer);
        }
    }

    @Test void supplyProtectionIsOptInAndStrictlyBound() {
        var runner = configuration("preview", Map.of("XA_MASS_REDIS_SCOPE", "test_llm_policy"))
                .withUserConfiguration(LlmSettings.class);
        String prefix = "xa.mass.scenarios.llm.supply-policy.";
        runner.run(ctx -> assertThat(ctx.getBean(ChatConfiguration.Settings.class).supplyPolicy().enabled()).isFalse());
        var enabled = runner.withPropertyValues(prefix + "enabled=true");
        enabled.run(ctx -> assertThat(ctx).hasFailed());
        String origin = prefix + "magpie-origins[0]=";
        enabled.withPropertyValues(origin + "https://MAGPIE.example.com:443/").run(ctx -> {
            var policy = ctx.getBean(ChatConfiguration.Settings.class).supplyPolicy();
            assertThat(policy.magpieOrigins()).containsExactly("https://magpie.example.com");
            assertThat(policy.officialEnabled()).isFalse();
        });
        for (String bad : java.util.List.of("http://example.com", "https://127.0.0.1", "https://example.com/path",
                "https://example.com:444", "https://example.com?k=x", "https://user@example.com"))
            enabled.withPropertyValues(origin + bad).run(ctx -> assertThat(ctx).hasFailed());
        enabled.withPropertyValues(origin + "https://magpie.example.com", prefix + "check-interval=59s")
                .run(ctx -> assertThat(ctx).hasFailed());
        enabled.withPropertyValues(prefix + "official-enabled=true")
                .run(ctx -> assertThat(ctx.getBean(ChatConfiguration.Settings.class).supplyPolicy().officialEnabled()).isTrue());
        enabled.withPropertyValues(prefix + "official-enabled=true", prefix + "check-interval=59s")
                .run(ctx -> assertThat(ctx).hasFailed());
        var configured = enabled.withPropertyValues(prefix + "instances[0].host-key=lab",
                prefix + "instances[0].provider-id=one", prefix + "instances[0].provider-user-id=test1",
                prefix + "instances[0].quota-file=" + java.nio.file.Path.of("absent.json").toAbsolutePath());
        configured.run(ctx -> {
            var policy = ctx.getBean(ChatConfiguration.Settings.class).supplyPolicy();
            assertThat(policy.checkInterval()).isEqualTo(java.time.Duration.ofMinutes(1));
            assertThat(policy.instances().getFirst().providerUserId()).isEqualTo("test1");
            assertThat(policy.thresholds()).hasSize(2);
        });
        for (String bad : List.of("check-interval=0s", "instances[0].quota-file=relative", "instances[0].built-in=true",
                "instances[0].quota-files=extra", "thresholds[0].capacity-percent=100"))
            configured.withPropertyValues(prefix + bad).run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test void bindsManagedUpstreamAccessOnlyFromTheDeployment() {
        String prefix = "xa.mass.scenarios.llm.managed-supply.";
        var managed = configuration("consumer", Map.of("XA_MASS_REDIS_SCOPE", "test_llm_access"))
                .withUserConfiguration(LlmSettings.class)
                .withPropertyValues("xa.mass.scenarios.llm.enabled=true", prefix + "enabled=true", prefix + "host-key=local",
                        "xa.mass.scenarios.llm.encryption.key-file=" + temporary.resolve("master.key"));
        managed.run(ctx -> assertThat(ctx).hasFailed());
        var runner = managed.withPropertyValues(
                "xa.mass.scenarios.llm.definitions.enabled=true",
                "xa.mass.scenarios.llm.consumption.enabled=true");
        runner.withPropertyValues("xa.mass.scenarios.llm.preview-models[0].id=demo").run(ctx -> assertThat(ctx).hasFailed());
        runner.run(ctx -> assertThat(ctx.getBean(com.xa.mass.shortsse.ChatResources.class).models()).isEmpty());
        runner.run(ctx -> assertThat(ctx.getBean(ChatConfiguration.Settings.class).managedSupply().upstreamAccess())
                .isEqualTo(com.xa.mass.worker.javase.ManagedBuiltInChatHost.UpstreamAccess.PUBLIC_ONLY));
        for (var access : com.xa.mass.worker.javase.ManagedBuiltInChatHost.UpstreamAccess.values()) {
            String setting = access.name().toLowerCase(java.util.Locale.ROOT).replace('_', '-');
            runner.withPropertyValues(prefix + "upstream-access=" + setting).run(ctx ->
                    assertThat(ctx.getBean(ChatConfiguration.Settings.class).managedSupply().upstreamAccess()).isEqualTo(access));
        }
        runner.withPropertyValues(prefix + "upstream-access=any").run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test void usageRetainsZoneAndRejectsLegacyStorage() {
        var runner = configuration("consumer", Map.of("XA_MASS_REDIS_SCOPE", "test_usage"))
                .withUserConfiguration(LlmSettings.class);
        runner.withPropertyValues("xa.mass.scenarios.llm.usage-enabled=false").run(ctx -> {
            var settings = ctx.getBean(ChatConfiguration.Settings.class);
            assertThat(settings.usage().reportingZone()).isEqualTo("Asia/Shanghai");
            assertThat(new ChatConfiguration().llmUsageStore(settings,null,null)).isNull();
        });
        runner.withPropertyValues("xa.mass.scenarios.llm.usage.database-path=old.sqlite")
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test void bindsIndependentLlmSessionQuota() {
        var runner = configuration("consumer", Map.of("XA_MASS_REDIS_SCOPE", "test_llm_config"))
                .withUserConfiguration(LlmSettings.class);
        runner.run(ctx -> {
            var config = ctx.getBean(com.xa.mass.shortsse.ChatResources.class);
            assertThat(config.usageEnabled()).isTrue();
            assertThat(config.maxActiveSessions()).isEqualTo(64);
            assertThat(config.maxRequestBytes()).isEqualTo(4_194_304);
            assertThat(config.maxInflightInputBytes()).isEqualTo(33_554_432);
            assertThat(config.channelId()).isEqualTo("project-rpc-llm-inference");
        });
        String prefix = "xa.mass.scenarios.llm.";
        runner.run(ctx -> {
            var settings = ctx.getBean(ChatConfiguration.Settings.class);
            assertThat(settings.memberCreationEnabled()).isFalse();
            assertThat(settings.encryption()).isNull();
        });
        var privatePath = java.nio.file.Path.of("private-llm").toAbsolutePath();
        runner.withPropertyValues(prefix + "definitions.enabled=true")
                .run(ctx -> {
                    var settings = ctx.getBean(ChatConfiguration.Settings.class);
                    assertThat(settings.definitions().enabled()).isTrue();
                    assertThat(settings.managedSupply()).isNull();
                });
        runner.withPropertyValues(prefix + "definitions.enabled=true", prefix + "definitions.directory=" + privatePath,
                prefix + "managed-supply.enabled=true", prefix + "managed-supply.directory=" + privatePath.resolve("nested"))
                .run(ctx -> assertThat(ctx).hasFailed());
        runner.withPropertyValues(prefix + "built-in-host-file=host.json").run(ctx -> assertThat(ctx).hasFailed());
        runner.withPropertyValues(prefix + "remote-management-enabled=true").run(ctx -> assertThat(ctx).hasFailed());
        runner.withPropertyValues(prefix + "built-in-host-file=host.json",
                prefix + "definitions.enabled=true", prefix + "definitions.directory=" + temporary.resolve("definitions"),
                prefix + "consumption.enabled=true", prefix + "consumption.directory=" + temporary.resolve("personal")).run(ctx ->
                assertThat(ctx).hasFailed());
        runner.withPropertyValues(prefix + "built-in-host-files=typo").run(ctx -> assertThat(ctx).hasFailed());
        new ApplicationContextRunner().withUserConfiguration(ChatConfiguration.class)
                .withPropertyValues(prefix + "enabled=false", prefix + "built-in-host-file=missing.json")
                .run(ctx -> assertThat(ctx).hasNotFailed().doesNotHaveBean(ChatConfiguration.class));
        runner.withPropertyValues(prefix + "member-creation-enabled=true")
                .run(ctx -> assertThat(ctx.getBean(ChatConfiguration.Settings.class).memberCreationEnabled()).isTrue());
        runner.withPropertyValues(prefix + "member-creation-enabled=maybe")
                .run(ctx -> assertThat(ctx).hasFailed());
        runner.withPropertyValues(prefix + "usage-enabled=false").run(ctx ->
                assertThat(ctx.getBean(com.xa.mass.shortsse.ChatResources.class).usageEnabled()).isFalse());
        runner.withPropertyValues(prefix + "usage-enabled=maybe").run(ctx -> assertThat(ctx).hasFailed());
        for (String legacy : List.of("models[0].id=actual", "default-model=actual", "models[0].allowed-user-ids[0]=1000"))
            runner.withPropertyValues(prefix + legacy).run(ctx -> assertThat(ctx).hasFailed());
        var aliasRunner = runner.withPropertyValues(prefix + "preview-models[0].id=actual",
                prefix + "preview-models[0].aliases[0]=claude-sonnet-5");
        aliasRunner.run(ctx -> assertThat(ctx.getBean(com.xa.mass.shortsse.ChatResources.class)
                .models().getFirst().aliases()).containsExactly("claude-sonnet-5"));
        aliasRunner.withPropertyValues(prefix + "preview-models[0].model-provider=maker")
                .run(ctx -> assertThat(ctx.getBean(com.xa.mass.shortsse.ChatResources.class)
                        .models().getFirst().modelProvider()).isEqualTo("maker"));
        aliasRunner.withPropertyValues(prefix + "preview-models[0].model-provider=bad/name")
                .run(ctx -> assertThat(ctx).hasFailed());
        aliasRunner.withPropertyValues(prefix + "preview-models[1].id=claude-sonnet-5")
                .run(ctx -> assertThat(ctx).hasFailed());
        runner.withPropertyValues(prefix + "channel-id=project-rpc-llm-staging",
                prefix + "candidate-count=256").run(ctx -> {
            var config = ctx.getBean(com.xa.mass.shortsse.ChatResources.class);
            assertThat(config.channelId()).isEqualTo("project-rpc-llm-staging");
            assertThat(config.candidateCount()).isEqualTo(256);
            assertThat(config.maxQueuedOutputBytes()).isEqualTo(262144);
            assertThat(config.maxActiveSessions()).isEqualTo(64);
        });
        for (String id : List.of("other-task", "project-rpc-llm-", "project-rpc-llm-x/y",
                "project-rpc-llm-" + "x".repeat(49)))
            runner.withPropertyValues(prefix + "channel-id=" + id).run(ctx -> assertThat(ctx).hasFailed());
        runner.withPropertyValues(prefix + "max-request-bytes=2097152", prefix + "max-inflight-input-bytes=33554432").run(ctx -> {
            var config = ctx.getBean(com.xa.mass.shortsse.ChatResources.class);
            assertThat(config.maxRequestBytes()).isEqualTo(2097152);
            assertThat(config.maxInflightInputBytes()).isEqualTo(33554432);
        });
        runner.withPropertyValues(prefix + "max-request-bytes=33554432").run(ctx ->
                assertThat(ctx.getBean(com.xa.mass.shortsse.ChatResources.class).maxRequestBytes()).isEqualTo(33_554_432));
        for (String size : List.of("4194304", "8388608"))
            runner.withPropertyValues(prefix + "max-queued-output-bytes=" + size).run(ctx ->
                    assertThat(ctx.getBean(com.xa.mass.shortsse.ChatResources.class).maxQueuedOutputBytes())
                            .isEqualTo(Integer.parseInt(size)));
        for (var bad : java.util.List.of("max-queued-output-bytes=262143", "max-queued-output-bytes=8388609",
                "max-request-bytes=0", "max-request-bytes=33554433",
                "max-inflight-input-bytes=4194303",
                "max-inflight-input-bytes=10", "max-inflight-input-bytes=268435457", "max-request-byte=2048"))
            runner.withPropertyValues(prefix + bad).run(ctx -> assertThat(ctx).hasFailed());
        for (var limit : java.util.List.of("1", "256", "4096")) {
            runner.withPropertyValues("xa.mass.scenarios.llm.max-active-sessions=" + limit).run(ctx ->
                    assertThat(ctx.getBean(com.xa.mass.shortsse.ChatResources.class).maxActiveSessions())
                            .isEqualTo(Integer.parseInt(limit)));
        }
        for (var bad : java.util.List.of("0", "4097", "1.5", "many")) {
            runner.withPropertyValues("xa.mass.scenarios.llm.max-active-sessions=" + bad)
                    .run(ctx -> assertThat(ctx).hasFailed());
        }
    }

    private ApplicationContextRunner configuration(String profile, Map<String, Object> environment) {
        var runner = new ApplicationContextRunner()
                .withUserConfiguration(BoundConfiguration.class)
                .withInitializer(context -> {
                    var sources = context.getEnvironment().getPropertySources();
                    sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
                    sources.replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                            new SystemEnvironmentPropertySource(
                                    StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, environment));
                })
                .withInitializer(new ConfigDataApplicationContextInitializer());
        if (profile.equals("platform-proof")) return runner.withPropertyValues(
                "spring.config.additional-location=" + Path.of(System.getProperty("xa.mass.repository.root"))
                    .resolve("integrations/worker_proof_support/platform-runtime.yaml").toUri());
        return profile.equals("default") ? runner : runner.withPropertyValues("spring.profiles.active=" + profile);
    }

    @ParameterizedTest
    @ValueSource(strings = {"default", "platform-proof", "consumer", "preview"})
    void productionProfilesAndExternalFixtureBindCompleteDeployments(String profile) {
        configuration(profile, profile.equals("preview") ? Map.of("XA_MASS_REDIS_SCOPE", "test_preview_config") : Map.of())
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    var environment = context.getEnvironment();
                    var adapters = context.getBean(ServerWorkerDeliveryAdapterProperties.class).instances();
                    var groups = context.getBean(ServerWorkerAssemblyProperties.class).groupConfigJson();
                    assertThat(environment.getProperty("server.port", Integer.class)).isEqualTo(switch (profile) {
                        case "consumer" -> 18182;
                        case "preview" -> 18500;
                        default -> 18082;
                    });
                    assertThat(context.getBean(ServerWorkerDeliveryAdapterProperties.class).remoteBaseUrl().getPort())
                            .isEqualTo(environment.getProperty("server.port", Integer.class));
                    assertThat(context.getBean(KernelPacerProperties.class).preset().name())
                            .isEqualTo(profile.equals("platform-proof") ? "SCENARIO_LAB" : "DEFAULT");
                    assertThat(context.getBean(KernelPacerProperties.class).enabled()).isTrue();
                    assertThat(context.getBean(XaMassRedisProperties.class).scope()).isEqualTo(switch (profile) {
                        case "platform-proof" -> "profile_scenario_workers";
                        case "consumer" -> "profile_consumer";
                        case "preview" -> "test_preview_config";
                        default -> "profile_default";
                    });
                    assertThat(environment.containsProperty("xa.mass.users.seed")).isFalse();
                    assertThat(environment.containsProperty("xa.mass.users.require-configured-seed")).isFalse();
                    assertThat(environment.getProperty("spring.jackson.deserialization.fail-on-unknown-properties", Boolean.class)).isTrue();
                    assertThat(environment.getProperty("management.endpoints.web.exposure.include")).isEqualTo("health,prometheus");
                    assertThat(environment.getProperty("springdoc.paths-to-match")).isEqualTo("/api/v1/**");
                    assertThat(environment.getProperty("scalar.path")).isEqualTo("/scalar");
                    assertThat(context.getBean(TaskRpcProperties.class).maxWaitTimeoutMillis()).isEqualTo(60000);
                    var retention = context.getBean(TaskRetentionProperties.class);
                    assertThat(retention.enabled()).isTrue();
                    assertThat(retention.grace()).isEqualTo(Duration.ofHours(1));
                    assertThat(retention.retention()).isEqualTo(Duration.ofDays(7));
                    assertThat(retention.historyRetention()).isEqualTo(Duration.ofDays(30));
                    assertThat(retention.interval()).isEqualTo(Duration.ofHours(1));
                    assertThat(retention.rpcItemRetentionEnabled()).isFalse();
                    assertThat(retention.rpcInputRetention()).isEqualTo(Duration.ofHours(1));
                    assertThat(retention.rpcTerminalRetention()).isEqualTo(Duration.ofHours(24));
                    assertThat(context.getBean(DirectCallProperties.class).maxPendingCalls()).isEqualTo(10000);
                    assertThat(context.getBean(WorkerEndpointDirectory.class).endpoints()).containsKey("system-polling");
                    if (profile.equals("default")) assertThat(adapters).isEmpty();
                    else assertThat(adapters).containsOnlyKeys(switch (profile) {
                        case "platform-proof" -> "scenario-websocket";
                        case "consumer" -> "runtime-websocket";
                        default -> "products-websocket";
                    });
                    if (profile.equals("platform-proof")) {
                        assertThat(groups).contains("scenario-phone-number-workers", "scenario-string-utils-workers", "android-demo-workers");
                        assertThat(context.getBean(TaskItemOutcomeProperties.class).names())
                                .containsEntry(7, "delivered").containsEntry(8, "read").containsEntry(9, "replied");
                    } else if (profile.equals("preview")) assertThat(groups).contains("demo-sim", "extension.worker.message.send");
                    else assertThat(groups).isEqualTo("{}");
                });
    }

    @Test
    void previewRequiresItsScope() {
        configuration("preview", Map.of()).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(IllegalArgumentException.class)
                    .hasStackTraceContaining("Redis scope must match");
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"default", "consumer", "preview"})
    void inheritedRetentionFollowsPacerAndRetainsEnvironmentOverrides(String profile) {
        configuration(profile, Map.of("XA_MASS_REDIS_SCOPE", "test_retention_config",
                "XA_MASS_KERNEL_PACER_ENABLED", "false")).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(TaskRetentionProperties.class).enabled()).isFalse();
        });
        var database = temporary.resolve("history.sqlite");
        configuration(profile, Map.of("XA_MASS_REDIS_SCOPE", "test_retention_config",
                "XA_MASS_KERNEL_PACER_ENABLED", "false", "XA_MASS_TASK_RETENTION_ENABLED", "true",
                "XA_MASS_TASK_HISTORY_DATABASE", database.toString())).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(KernelPacerProperties.class).enabled()).isFalse();
            var retention = context.getBean(TaskRetentionProperties.class);
            assertThat(retention.enabled()).isTrue();
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"default", "consumer", "preview"})
    void adapterRemoteUrlFollowsResolvedServerPort(String profile) {
        var runner = configuration(profile, Map.of("XA_MASS_REDIS_SCOPE", "test_port_config",
                "SERVER_PORT", "19182", "PREVIEW_SERVER_PORT", "19182"));
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(ServerWorkerDeliveryAdapterProperties.class).remoteBaseUrl().getPort())
                    .isEqualTo(19182);
        });
        runner.withPropertyValues("server.port=19282").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(ServerWorkerDeliveryAdapterProperties.class).remoteBaseUrl().getPort())
                    .isEqualTo(19282);
        });
        runner.withPropertyValues("server.port=19282",
                "xa.mass.worker-delivery.adapter.remote-base-url=http://127.0.0.1:19382").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(ServerWorkerDeliveryAdapterProperties.class).remoteBaseUrl().getPort())
                    .isEqualTo(19382);
        });
    }

    @Test
    void environmentAndExplicitPropertiesRetainTheirOverrides() {
        configuration("consumer", Map.of("SERVER_PORT", "19182",
                "XA_MASS_ADAPTER_PORT", "19183", "XA_MASS_REDIS_SCOPE", "test_environment",
                "XA_MASS_REDIS_URL", "redis://127.0.0.1:6391/15"))
                .withPropertyValues("server.port=19282")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getEnvironment().getProperty("server.port")).isEqualTo("19282");
                    assertThat(context.getBean(XaMassRedisProperties.class).scope()).isEqualTo("test_environment");
                    assertThat(context.getBean(XaMassRedisProperties.class).url().getPort()).isEqualTo(6391);
                    assertThat(context.getBean(ServerWorkerDeliveryAdapterProperties.class).instances()
                            .get("runtime-websocket").listenPort()).isEqualTo(19183);
                    assertThat(context.getBean(WorkerEndpointDirectory.class).find("runtime-websocket")
                            .publicUri().getPort()).isEqualTo(19183);
                });
    }

    @Test
    void externalProfileOverridesOnlySuppliedFields() throws Exception {
        Files.writeString(temporary.resolve("application-consumer.yaml"), """
                server:
                  port: 19382
                xa:
                  mass:
                    worker-delivery:
                      adapter:
                        instances:
                          runtime-websocket:
                            report-queue-capacity: 2345
                """);
        configuration("consumer", Map.of())
                .withPropertyValues("spring.config.additional-location=" + temporary.toUri())
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getEnvironment().getProperty("server.port")).isEqualTo("19382");
                    var adapter = context.getBean(ServerWorkerDeliveryAdapterProperties.class).instances().get("runtime-websocket");
                    assertThat(adapter.reportQueueCapacity()).isEqualTo(2345);
                    assertThat(adapter.listenPort()).isEqualTo(18183);
                    assertThat(adapter.commandRetryCapacity()).isEqualTo(1000);
                });
    }

    @Test void deploymentProjectListReplacesInheritedTopology() {
        configuration("platform-proof", Map.of()).withPropertyValues(
                "xa.mass.project-assembly.projects[0].project-id=proof",
                "xa.mass.project-assembly.projects[0].pool-bindings[0].pool-name=any",
                "xa.mass.project-assembly.projects[0].pool-bindings[0].worker-group-ids[0]=one-group").run(context -> {
            assertThat(context).hasNotFailed();
            var projects = context.getBean(com.xa.mass.server.project.ProjectAssemblyProperties.class).projects();
            assertThat(projects).hasSize(1);
            assertThat(projects.getFirst().projectId()).isEqualTo("proof");
            assertThat(projects.getFirst().poolBindings()).containsExactly(
                    com.xa.mass.server.project.ProjectDefinition.PoolBinding.forGroups("any", java.util.List.of("one-group")));
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"xa.mass.kernel-pacer.preset=INVALID",
            "xa.mass.worker-delivery.adapter.instances.runtime-websocket.report-queue-capacity=0",
            "xa.mass.task-retention.rpc-input-retention=0ms",
            "xa.mass.task-retention.rpc-input-retention=24h",
            "xa.mass.task-retention.rpc-terminal-retention=30m"})
    void invalidDeploymentInputStillFailsBinding(String override) {
        configuration("consumer", Map.of()).withPropertyValues(override)
                .run(context -> assertThat(context).hasFailed());
    }

    @Test void managementEndpointExposureCanBeOverriddenByEnvironment() {
        configuration("consumer", Map.of("MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE", "health"))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getEnvironment().getProperty("management.endpoints.web.exposure.include"))
                            .isEqualTo("health");
                });
    }

    @Test void refusesRemoteDatabaseWithoutServerIdentityVerification() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                new com.xa.mass.server.assembly.controlplane.DatabaseProperties(
                        "jdbc:postgresql://remote/test","app",temporary.resolve("secret"),"test",12,null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void rpcItemRetentionRequiresAnExplicitOptInAndRetainsParentEnablement() {
        configuration("consumer", Map.of()).withPropertyValues(
                "xa.mass.task-retention.rpc-item-retention-enabled=true",
                "xa.mass.task-retention.rpc-input-retention=2h",
                "xa.mass.task-retention.rpc-terminal-retention=12h",
                "xa.mass.task-retention.enabled=false").run(context -> {
            assertThat(context).hasNotFailed();
            var retention = context.getBean(TaskRetentionProperties.class);
            assertThat(retention.rpcItemRetentionEnabled()).isTrue();
            assertThat(retention.enabled()).isFalse();
            assertThat(retention.rpcInputRetention()).isEqualTo(Duration.ofHours(2));
            assertThat(retention.rpcTerminalRetention()).isEqualTo(Duration.ofHours(12));
        });
    }
}
