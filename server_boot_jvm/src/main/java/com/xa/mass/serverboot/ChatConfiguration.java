package com.xa.mass.serverboot;

import com.xa.mass.shortsse.ChatScenarioConfiguration;
import com.xa.mass.server.assembly.controlplane.RuntimeDatabase;
import com.xa.mass.server.assembly.controlplane.DatabaseProperties;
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
@Import(ChatScenarioConfiguration.class)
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
                    @DefaultValue("false") boolean memberCreationEnabled, Encryption encryption, ManagedSupply managedSupply,
                    Definitions definitions, PersonalConsumption consumption, @DefaultValue ChatResources.Rotation taskRotation,
                    @DefaultValue SupplyPolicy supplyPolicy, boolean remoteManagementEnabled, Path referenceFile, Video video) {
        Settings {
            // The bare Preview may publish a catalog with no executable supply.
            if (consumption != null && consumption.enabled() || managedSupply != null && managedSupply.enabled()
                    || remoteManagementEnabled) {
                if (previewModels != null) throw new IllegalArgumentException("Preview data cannot be used for execution");
                if (consumption == null || !consumption.enabled())
                    throw new IllegalArgumentException("XA LLM execution requires personal consumption");
                if (definitions == null || !definitions.enabled())
                    throw new IllegalArgumentException("Consumption requires definitions");
                if (managedSupply != null && managedSupply.enabled() && encryption == null)
                    throw new IllegalArgumentException("Managed supply requires an independent master key");
            }
        }
    }

    // Old deployment documents may still bind users. It grants no authority.
    record Video(java.util.Set<String> users, @DefaultValue("32") int maxPending,
                 @DefaultValue("4194304") int maxRequestBytes) {}

    @Bean com.xa.mass.shortsse.VideoLimits videoLimits(Settings settings) {
        var config = settings.video();
        return config == null ? com.xa.mass.shortsse.VideoLimits.DEFAULT :
                new com.xa.mass.shortsse.VideoLimits(config.maxPending(), config.maxRequestBytes());
    }

    record Encryption(Path keyFile) {}
    record Usage(@DefaultValue("Asia/Shanghai") String reportingZone) {}

    @Bean com.xa.mass.shortsse.UsageStore llmUsageStore(Settings settings,
            com.xa.mass.server.assembly.controlplane.RuntimeDatabase database, com.xa.mass.server.credits.PlatformWallet credits) {
        if (!settings.usageEnabled()) return null;
        return new com.xa.mass.shortsse.UsageStore(database, java.time.ZoneId.of(settings.usage().reportingZone()),credits);
    }

    record Definitions(boolean enabled) {}
    record PersonalConsumption(boolean enabled) {}

    @Bean
    @ConditionalOnProperty(prefix = "xa.mass.scenarios.llm.definitions", name = "enabled", havingValue = "true")
    SupplyDefinitions definitions(RuntimeDatabase database) throws java.sql.SQLException {
        return new SupplyDefinitions(database);
    }

    @Bean
    @ConditionalOnProperty(prefix = "xa.mass.scenarios.llm.consumption", name = "enabled", havingValue = "true")
    Consumption consumption(RuntimeDatabase database, SupplyDefinitions definitions,
                            ObjectProvider<UserDirectory> users, Settings settings) throws java.sql.SQLException {
        return new Consumption(database, definitions, users::getObject,
                java.time.Clock.system(java.time.ZoneId.of(settings.usage().reportingZone())));
    }

    record ManagedSupply(boolean enabled, String hostKey,
                         @DefaultValue("public-only") ManagedBuiltInChatHost.UpstreamAccess upstreamAccess) {}

    @Bean
    @ConditionalOnProperty(prefix = "xa.mass.scenarios.llm.managed-supply", name = "enabled", havingValue = "true")
    ManagedBuiltInChatHost managedHost(Settings settings, ChatResources resources,
                                       Consumption consumption, OfficialQuotas quotas,
                                       RuntimeDatabase database, DatabaseProperties properties)
            throws java.io.IOException, java.sql.SQLException {
        var supply = settings.managedSupply();
        return new ManagedBuiltInChatHost(resources, supply.hostKey(), database, settings.encryption().keyFile(),
                properties.deploymentId(), consumption, quotas, supply.upstreamAccess());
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
