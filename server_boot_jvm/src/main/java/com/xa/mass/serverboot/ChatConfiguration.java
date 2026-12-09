package com.xa.mass.serverboot;

import com.xa.mass.shortsse.ChatScenarioConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "xa.mass.scenarios.chat", name = "enabled", havingValue = "true")
@Import(ChatScenarioConfiguration.class)
public class ChatConfiguration {}
