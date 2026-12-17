package com.xa.mass.serverboot;

import com.xa.mass.server.XaMassServerConfiguration;
import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.shortsse.ChatResources;
import com.xa.mass.shortsse.ChatScenarioConfiguration;
import org.jspecify.annotations.Nullable;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import com.xa.mass.scenario.batchchecks.BatchCheckConfigurationProperties;
import com.xa.mass.scenario.messages.MessageScenarioProperties;

/** Explicit executable composition; platform and scenarios retain their own services. */
@SpringBootConfiguration
@EnableAutoConfiguration
@EnableConfigurationProperties({BatchCheckConfigurationProperties.class, MessageScenarioProperties.class})
@Import({XaMassServerConfiguration.class, BatchChecksConfiguration.class, MessagesConfiguration.class, ChatConfiguration.class, ConsoleFrontendConfiguration.class})
public class ServerBootConfiguration {
    // Keep protected definitions available when the site is disabled and old identities still exist.
    @Bean UserDirectory.ApplicationRoles applicationRoles(ChatConfiguration.@Nullable Settings settings,
                                                         @Nullable ChatResources resources) {
        return ChatScenarioConfiguration.roles(settings != null && settings.memberCreationEnabled(), resources);
    }
}
