package com.xa.mass.serverboot;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Distribution page composition; product APIs and jobs remain profile-owned. */
@Configuration(proxyBeanMethods = false)
public class ConsoleFrontendConfiguration implements WebMvcConfigurer {
    @Override
    public void addViewControllers(ViewControllerRegistry registry) {
        for (String path : new String[]{"/docs", "/docs/"}) {
            registry.addViewController(path).setViewName("forward:/docs/index.html");
        }
        for (String path : new String[]{"/llm", "/llm/", "/chat", "/chat/", "/llm/login", "/llm/playground",
                "/llm/usage", "/llm/guide", "/llm/keys", "/llm/members", "/llm/providers", "/llm/scheduling", "/llm/configuration"}) {
            registry.addViewController(path).setViewName("forward:/llm/index.html");
        }
        for (String path : new String[]{"/messages", "/messages/",
                "/messages/tasks/{taskId}", "/messages/tasks/{taskId}/",
                "/batch-checks", "/batch-checks/", "/batch-checks/tasks/{taskId}", "/batch-checks/tasks/{taskId}/"}) {
            registry.addViewController(path).setViewName("forward:/index.html");
        }
    }
}
