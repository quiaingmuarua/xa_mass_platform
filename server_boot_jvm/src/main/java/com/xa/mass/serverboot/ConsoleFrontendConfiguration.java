package com.xa.mass.serverboot;

import java.time.Duration;
import java.util.Arrays;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.autoconfigure.web.WebProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.CacheControl;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Distribution page composition; product APIs and jobs remain profile-owned. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class ConsoleFrontendConfiguration implements WebMvcConfigurer {
    private final WebProperties web;

    public ConsoleFrontendConfiguration(WebProperties web) {
        this.web = web;
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        // Only Vite's versioned filenames can be reused across release switches.
        var resources = web.getResources();
        if (!resources.isAddMappings()) return;
        for (String type : new String[]{"js", "css"}) {
            String directory = "static/" + type + "/";
            String[] locations = Arrays.stream(resources.getStaticLocations())
                    .map(root -> root + directory).toArray(String[]::new);
            registry.addResourceHandler("/" + directory + "{file:.+-[A-Za-z0-9_-]{8}\\." + type + "}")
                    .addResourceLocations(locations)
                    .setUseLastModified(false)
                    .setCacheControl(CacheControl.maxAge(Duration.ofDays(365)).cachePublic().immutable());
        }
    }

    @Override
    public void addViewControllers(ViewControllerRegistry registry) {
        for (String path : new String[]{"/docs", "/docs/"}) {
            registry.addViewController(path).setViewName("forward:/docs/index.html");
        }
        for (String path : new String[]{"/llm", "/llm/", "/chat", "/chat/", "/llm/login", "/llm/invite", "/llm/playground",
                "/llm/usage", "/llm/guide", "/llm/keys", "/llm/members", "/llm/agents", "/llm/customers",
                "/llm/providers", "/llm/scheduling", "/llm/configuration"}) {
            registry.addViewController(path).setViewName("forward:/llm/index.html");
        }
        for (String path : new String[]{"/messages", "/messages/",
                "/messages/tasks/{taskId}", "/messages/tasks/{taskId}/",
                "/batch-checks", "/batch-checks/", "/batch-checks/tasks/{taskId}", "/batch-checks/tasks/{taskId}/"}) {
            registry.addViewController(path).setViewName("forward:/index.html");
        }
    }
}
