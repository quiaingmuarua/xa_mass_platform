package com.xa.mass.serverboot;

import com.xa.mass.shortsse.ChatScenarioConfiguration;
import com.xa.mass.worker.javase.BuiltInChatHost;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost;
import com.xa.mass.worker.javase.OfficialQuotas;
import com.xa.mass.shortsse.ChatResources;
import com.xa.mass.shortsse.SupplyPolicy;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import java.util.List;
import java.nio.file.Path;
import com.xa.mass.worker.javase.SupplyDefinitions;
import com.xa.mass.worker.javase.Consumption;
import com.xa.mass.server.user.UserDirectory;
import org.springframework.beans.factory.ObjectProvider;
import java.time.Duration;
import org.springframework.boot.context.properties.bind.DefaultValue;
import com.xa.mass.server.assembly.pacer.KernelPacerProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "xa.mass.scenarios.llm", name = "enabled", havingValue = "true")
@Import({ChatScenarioConfiguration.class, BuiltInChatHost.class})
@EnableConfigurationProperties(ChatConfiguration.Settings.class)
public class ChatConfiguration {
    @ConfigurationProperties(prefix = "xa.mass.scenarios.llm", ignoreUnknownFields = false)
    record Settings(boolean enabled, List<ChatResources.Declaration> previewModels,
                    @DefaultValue("32") int candidateCount, @DefaultValue("64") int maxActiveSessions,
                    @DefaultValue("" + ChatResources.DEFAULT_REQUEST_BYTES) int maxRequestBytes,
                    @DefaultValue("" + ChatResources.DEFAULT_INFLIGHT_INPUT_BYTES) int maxInflightInputBytes,
                    @DefaultValue("" + ChatResources.DEFAULT_QUEUED_OUTPUT_BYTES) int maxQueuedOutputBytes,
                    @DefaultValue(ChatResources.DEFAULT_CHANNEL) String channelId,
                    @DefaultValue("true") boolean usageEnabled, @DefaultValue Usage usage,
                    @DefaultValue("false") boolean memberCreationEnabled, String builtInHostFile, ManagedSupply managedSupply,
                    Definitions definitions, PersonalConsumption consumption, @DefaultValue ChatResources.Rotation taskRotation,
                    @DefaultValue SupplyPolicy supplyPolicy, boolean remoteManagementEnabled) {
        Settings {
            // The bare Preview may publish a catalog with no executable supply.
            if (consumption != null && consumption.enabled() || managedSupply != null && managedSupply.enabled()
                    || builtInHostFile != null || remoteManagementEnabled) {
                if (previewModels != null) throw new IllegalArgumentException("Preview data cannot be used for execution");
                if (consumption == null || !consumption.enabled())
                    throw new IllegalArgumentException("XA LLM execution requires personal consumption");
                if (definitions == null || !definitions.enabled() || consumption == null || consumption.directory() == null
                        || !Path.of(consumption.directory()).isAbsolute())
                    throw new IllegalArgumentException("Consumption requires definitions and an absolute private directory");
                var path = Path.of(consumption.directory()).normalize();
                for (String other : new String[]{ definitions.directory(),
                        managedSupply != null && managedSupply.enabled() ? managedSupply.directory() : null }) {
                    if (other == null) continue;
                    var reserved = Path.of(other).toAbsolutePath().normalize();
                    if (reserved.startsWith(path) || path.startsWith(reserved))
                        throw new IllegalArgumentException("Consumption requires a separate private directory");
                }
            }
            if (definitions != null && definitions.enabled()) {
                if (definitions.directory() == null || !Path.of(definitions.directory()).isAbsolute())
                    throw new IllegalArgumentException("Expected an absolute XA LLM definitions directory");
                if (managedSupply != null && managedSupply.enabled() && managedSupply.directory() != null) {
                    var a = Path.of(definitions.directory()).normalize();
                    var b = Path.of(managedSupply.directory()).normalize();
                    if (a.startsWith(b) || b.startsWith(a))
                        throw new IllegalArgumentException("Choose separate XA LLM definitions and managed-supply directories");
                }
            }
        }
    }

    record Usage(String databasePath, @DefaultValue("Asia/Shanghai") String reportingZone) {}

    @Bean com.xa.mass.shortsse.UsageStore llmUsageStore(Settings settings,
            org.springframework.core.env.Environment environment) {
        if (!settings.usageEnabled()) return null;
        var config = settings.usage();
        Path defaults = settings.consumption() != null && settings.consumption().enabled()
                ? Path.of(settings.consumption().directory()).normalize().resolveSibling("usage") : Path.of("data/xa-llm/usage");
        var file = (config.databasePath() == null ? defaults.resolve("xa-llm-usage.sqlite")
                : Path.of(config.databasePath())).toAbsolutePath().normalize();
        if (file.getParent() == null || file.getParent().getParent() == null || file.toString().contains("?")
                || !file.toString().endsWith(".sqlite"))
            throw new IllegalArgumentException("Expected dedicated Usage SQLite location");
        for (String reserved : new String[]{
                settings.definitions() == null ? null : settings.definitions().directory(),
                settings.consumption() == null ? null : settings.consumption().directory(),
                settings.managedSupply() == null ? null : settings.managedSupply().directory(),
                environment.getProperty("xa.mass.control-plane.database-path"),
                environment.getProperty("xa.mass.task-retention.database-path","./data/task-history.sqlite")}) {
            if (reserved == null || reserved.isBlank()) continue;
            var other = Path.of(reserved).toAbsolutePath().normalize();
            if (file.startsWith(other) || other.startsWith(file.getParent()))
                throw new IllegalArgumentException("Usage needs a separate private directory");
        }
        return new com.xa.mass.shortsse.UsageStore(file,java.time.ZoneId.of(config.reportingZone()));
    }

    record Definitions(boolean enabled, String directory) {}
    record PersonalConsumption(boolean enabled, String directory) {}

    @Bean
    @ConditionalOnProperty(prefix = "xa.mass.scenarios.llm.definitions", name = "enabled", havingValue = "true")
    SupplyDefinitions definitions(Settings settings) {
        return new SupplyDefinitions(Path.of(settings.definitions().directory()), true);
    }

    @Bean
    @ConditionalOnProperty(prefix = "xa.mass.scenarios.llm.consumption", name = "enabled", havingValue = "true")
    Consumption consumption(Settings settings, SupplyDefinitions definitions,
                            ObjectProvider<UserDirectory> users) {
        return new Consumption(Path.of(settings.consumption().directory()), definitions, users::getObject);
    }

    record ManagedSupply(boolean enabled, String hostKey, String directory,
                         @DefaultValue("public-only") ManagedBuiltInChatHost.UpstreamAccess upstreamAccess) {}

    @Bean
    @ConditionalOnProperty(prefix = "xa.mass.scenarios.llm.managed-supply", name = "enabled", havingValue = "true")
    ManagedBuiltInChatHost managedHost(Settings settings, ChatResources resources,
                                       ObjectProvider<Consumption> consumption, OfficialQuotas quotas) {
        if (settings.builtInHostFile() != null)
            throw new IllegalArgumentException("Choose either managed-supply or built-in-host-file");
        var supply = settings.managedSupply();
        return new ManagedBuiltInChatHost(resources, supply.hostKey(), supply.directory(), consumption.getIfAvailable(),
                quotas, supply.upstreamAccess());
    }

    @Bean SupplyPolicy llmSupplyPolicy(Settings settings) { return settings.supplyPolicy(); }

    @Bean ChatResources.Rotation llmTaskRotation(Settings settings) { return settings.taskRotation(); }

    @Bean ChatResources llmResources(Settings settings, KernelPacerProperties pacer) {
        var lease = pacer.executionLeaseByGroup().getOrDefault("chat-workers", Duration.ofSeconds(5));
        var demo = settings.previewModels() == null ? List.<ChatResources.Declaration>of() : settings.previewModels();
        return ChatResources.declare(demo.isEmpty() ? "" : demo.getFirst().id(), demo, settings.candidateCount(),
                settings.maxActiveSessions(), settings.maxRequestBytes(), settings.maxInflightInputBytes(),
                settings.maxQueuedOutputBytes(), lease.toMillis(),
                settings.channelId(), settings.usageEnabled());
    }
}
