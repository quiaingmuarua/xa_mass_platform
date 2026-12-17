package com.xa.mass.shortsse;

import com.xa.mass.server.task.call.TaskRpcStreamConfiguration;
import com.xa.mass.server.task.call.TaskRpcStreamService;
import java.time.Duration;
import org.springframework.context.annotation.Import;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

/** Imported exclusively on the short SSE source workload's classpath. */
@Configuration(proxyBeanMethods = false)
@Import(TaskRpcStreamConfiguration.class)
public class ShortSseConfiguration {
    static final String EVENT = "extension.worker.sse.proxy";

    @Bean
    TaskRpcStreamService.Definition proxyStream() {
        return new TaskRpcStreamService.Definition(EVENT, "short-sse-workers", false, 64,
                Duration.ofSeconds(10), Duration.ofSeconds(10));
    }

    @Bean
    ShortSseController shortSseController(TaskRpcStreamService service,
            ObjectProvider<ShortSseWriteGate> writer, ObjectMapper mapper) {
        return new ShortSseController(service, writer.getIfAvailable(() -> (id, seq) -> {}), mapper);
    }
}
