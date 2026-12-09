package com.xa.mass.shortsse;

import com.xa.mass.workerdelivery.adapter.application.VerifiedRouteExtension;
import com.xa.mass.server.task.TaskDataService;
import com.xa.mass.server.task.call.TaskCallSubmissionService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

/** Imported exclusively on the short SSE source workload's classpath. */
@Configuration(proxyBeanMethods = false)
public class ShortSseConfiguration {
    @Bean
    ShortSseSessions shortSseSessions() { return new ShortSseSessions(); }

    @Bean
    VerifiedRouteExtension shortSseRoutes(ExecutionStreamIngress ingress) {
        return new ShortSseRoutes(ingress);
    }

    @Bean
    ShortSseService shortSseService(ShortSseSessions sessions, TaskCallSubmissionService submissions,
            TaskDataService taskData, ObjectMapper mapper) {
        return new ShortSseService(sessions, submissions, taskData, mapper);
    }

    @Bean
    ShortSseController shortSseController(ShortSseService service, ShortSseSessions sessions,
            ObjectProvider<ShortSseWriteGate> writer, ObjectMapper mapper) {
        return new ShortSseController(service, sessions, writer.getIfAvailable(() -> (id, seq) -> {}), mapper);
    }
}
