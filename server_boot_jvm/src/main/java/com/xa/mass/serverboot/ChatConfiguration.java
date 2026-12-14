package com.xa.mass.serverboot;

import com.xa.mass.shortsse.ChatScenarioConfiguration;
import com.xa.mass.shortsse.ChatResources;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "xa.mass.scenarios.llm", name = "enabled", havingValue = "true")
@Import(ChatScenarioConfiguration.class)
@EnableConfigurationProperties(ChatConfiguration.Settings.class)
public class ChatConfiguration {
    @ConfigurationProperties(prefix = "xa.mass.scenarios.llm", ignoreUnknownFields = false)
    record Settings(boolean enabled, String defaultModel, List<ChatResources.Declaration> models) {}

    @Bean ChatResources llmResources(Settings settings) {
        return ChatResources.declare(settings.defaultModel(), settings.models());
    }
}
