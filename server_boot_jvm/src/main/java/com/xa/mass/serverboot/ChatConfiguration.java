package com.xa.mass.serverboot;

import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.shortsse.ChatScenarioConfiguration;
import com.xa.mass.shortsse.ChatResources;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import java.util.List;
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
    record Settings(boolean enabled, String defaultModel, List<ChatResources.Declaration> models,
                    @DefaultValue("32") int candidateCount, @DefaultValue("64") int maxActiveSessions,
                    @DefaultValue("262144") int maxRequestBytes,
                    @DefaultValue("16777216") int maxInflightInputBytes,
                    @DefaultValue(ChatResources.DEFAULT_CHANNEL) String channelId,
                    @DefaultValue("true") boolean usageEnabled,
                    @DefaultValue("false") boolean memberCreationEnabled) {}

    @Bean UserDirectory.LlmMembers llmMembers(Settings settings, ChatResources resources) {
        if (!settings.memberCreationEnabled()) return new UserDirectory.LlmMembers(false, java.util.Set.of());
        var reserved = resources.models().stream().map(ChatResources.Model::allowedUserIds)
                .filter(java.util.Objects::nonNull).flatMap(java.util.Collection::stream)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        return new UserDirectory.LlmMembers(true, reserved);
    }

    @Bean ChatResources llmResources(Settings settings, KernelPacerProperties pacer) {
        var lease = pacer.executionLeaseByGroup().getOrDefault("chat-workers", Duration.ofSeconds(5));
        return ChatResources.declare(settings.defaultModel(), settings.models(), settings.candidateCount(),
                settings.maxActiveSessions(), settings.maxRequestBytes(), settings.maxInflightInputBytes(), lease.toMillis(),
                settings.channelId(), settings.usageEnabled());
    }
}
