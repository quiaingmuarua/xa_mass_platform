package com.xa.mass.shortsse;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import tools.jackson.databind.ObjectMapper;
import static org.mockito.Mockito.mock;

/** Export the product controller's real annotated contract without starting its Redis-backed workload. */
@TestConfiguration(proxyBeanMethods = false)
public class ChatApiExportConfiguration {
    @Bean MessagesController messagesApiDocumentation(ObjectMapper mapper) {
        return new MessagesController(mock(ChatChannel.class), mock(ShortSseService.class), mapper);
    }

    @Bean ChatController chatApiDocumentation(ObjectMapper mapper) {
        return new ChatController(mock(ChatChannel.class), mock(ShortSseService.class), mock(ShortSseSessions.class), mapper);
    }
}
