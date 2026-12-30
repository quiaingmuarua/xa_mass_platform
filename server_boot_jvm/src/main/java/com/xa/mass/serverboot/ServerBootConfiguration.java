package com.xa.mass.serverboot;

import com.xa.mass.scenario.batchchecks.BatchCheckConfigurationProperties;
import com.xa.mass.scenario.messages.MessageScenarioProperties;
import com.xa.mass.server.XaMassServerConfiguration;
import com.xa.mass.server.api.AccessKeyFilter;
import com.xa.mass.server.api.HttpIngressFilter;
import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.shortsse.ChatScenarioConfiguration;
import java.net.URI;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.web.server.autoconfigure.ServerProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.core.env.Environment;

/** Explicit executable composition; platform and scenarios retain their own services. */
@SpringBootConfiguration
@EnableAutoConfiguration
@EnableConfigurationProperties({BatchCheckConfigurationProperties.class, MessageScenarioProperties.class})
@Import({XaMassServerConfiguration.class, BatchChecksConfiguration.class, MessagesConfiguration.class, ChatConfiguration.class, ConsoleFrontendConfiguration.class})
public class ServerBootConfiguration {
    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    FilterRegistrationBean<HttpIngressFilter> httpIngress(AccessKeyFilter keys, ServerProperties server,
                                                         Environment env, ApplicationArguments args) {
        // Only the local launcher supplies this argument. Never inherit a Preview grant from YAML or a profile.
        var ports = args.getOptionValues("xa-local-preview-port");
        int local = 0;
        URI portal = portalOrigin(env.getProperty("xa.mass.ingress.portal-origin"));
        if (ports != null) {
            if (ports.size() != 1) throw new IllegalArgumentException("Expected one Preview port");
            local = Integer.parseInt(ports.getFirst());
            if (local < 1 || local > 65535
                    || !Integer.valueOf(local).equals(server.getPort())
                    || portal != null && !"localhost".equals(portal.getHost()))
                throw new IllegalArgumentException("Invalid local Preview listener or conflicting portal");
        }
        if ((local != 0 || portal != null)
                && (server.getAddress() == null || !"127.0.0.1".equals(server.getAddress().getHostAddress())))
            throw new IllegalArgumentException("Preview and portal backends must bind to 127.0.0.1");
        // An independently enabled LLM without either launcher must still require native TLS.
        boolean enabled = local != 0 || portal != null || env.getProperty("xa.mass.scenarios.llm.enabled", Boolean.class, false);
        // Tomcat can install RemoteIpValve for either legacy property even with the strategy set to NONE.
        var binder = Binder.get(env);
        if (enabled && (server.getForwardHeadersStrategy() != ServerProperties.ForwardHeadersStrategy.NONE
                || binder.bind("server.tomcat.remoteip.protocol-header", String.class).isBound()
                || binder.bind("server.tomcat.remoteip.remote-ip-header", String.class).isBound()))
            throw new IllegalArgumentException("HTTP ingress requires unmodified peer addresses and headers");
        var registration = new FilterRegistrationBean<>(new HttpIngressFilter(keys, portal, local));
        registration.setEnabled(enabled);
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 15);
        return registration;
    }

    private static @Nullable URI portalOrigin(@Nullable String configured) {
        if (configured == null) return null;
        URI portal = URI.create(configured);
        int port = portal.getPort();
        if (portal.getHost() == null || port == 0 || port == 443 || port > 65535
                || !configured.equals("https://" + portal.getHost() + (port < 0 ? "" : ":" + port)))
            throw new IllegalArgumentException("Expected a canonical HTTPS portal origin");
        return portal;
    }

    @Bean com.xa.mass.server.credits.PlatformWallet.InitialZone walletInitialZone(
            @org.springframework.beans.factory.annotation.Value("${xa.mass.scenarios.llm.usage.reporting-zone:Asia/Shanghai}") String zone) {
        return new com.xa.mass.server.credits.PlatformWallet.InitialZone(java.time.ZoneId.of(zone));
    }

    // Validate persisted accounts even when new enrollment is disabled.
    @Bean UserDirectory.EnrollmentPolicy enrollmentPolicy(ChatConfiguration.@Nullable Settings settings) {
        return ChatScenarioConfiguration.enrollment(settings != null && settings.memberCreationEnabled(),
                settings != null && settings.consumption() != null && settings.consumption().enabled());
    }
}
