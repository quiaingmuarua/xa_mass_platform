package com.xa.mass.shortsse;

import com.xa.mass.server.project.ProjectDefinition;
import com.xa.mass.server.project.ProjectWorkerRequirements;
import com.xa.mass.server.task.TaskDataService;
import com.xa.mass.server.task.call.TaskCallSubmissionService;
import com.xa.mass.server.task.call.TaskRpcPreparationService;
import com.xa.mass.workerdelivery.adapter.application.VerifiedRouteExtension;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

@Configuration(proxyBeanMethods = false)
public class ChatScenarioConfiguration {
    private final ChatResources resources;

    ChatScenarioConfiguration(@Value("${xa.mass.scenarios.chat.reference-workload:false}") boolean referenceWorkload) {
        this.resources = ChatResources.forMode(referenceWorkload);
    }

    @Bean ProjectDefinition chatProject() {
        return new ProjectDefinition(ChatChannel.PROJECT,
                List.of(ProjectDefinition.PoolBinding.forGroups(resources.poolName(), List.of(ChatChannel.GROUP))),
                List.of(), ChatChannel.PROJECT);
    }

    @Bean ProjectWorkerRequirements chatWorkerRequirements() {
        return new ProjectWorkerRequirements(ChatChannel.PROJECT, Map.of(ChatChannel.GROUP,
                new ProjectWorkerRequirements.Resources(Set.of(ChatChannel.EVENT), Set.of(resources.poolName()),
                        resources.models().stream().map(ChatResources.Model::queryFunction).collect(java.util.stream.Collectors.toSet()))));
    }

    @Bean ShortSseSessions chatStreamSessions() { return new ShortSseSessions(); }

    @Bean VerifiedRouteExtension chatStreamRoutes(ShortSseSessions sessions) {
        return new ShortSseRoutes(sessions, ChatChannel.EVENT);
    }

    @Bean ShortSseService llmExecution(ShortSseSessions sessions, TaskCallSubmissionService submissions,
            TaskDataService taskData, ObjectMapper mapper) {
        return new ShortSseService(sessions, submissions, taskData, mapper);
    }

    @Bean MessagesController messagesController(@Qualifier("chatProject") ProjectDefinition project,
            @Value("${xa.mass.scenarios.chat.messages.models:}") List<String> models,
            @Value("${xa.mass.scenarios.chat.messages.refill-count:1}") int refill,
            TaskRpcPreparationService preparations, ShortSseService streams, ObjectMapper mapper) {
        var channel = models.isEmpty() ? null : new ChatChannel(preparations, project, resources.messages(models, refill));
        return new MessagesController(channel, streams, mapper);
    }

    @Bean ChatController chatController(@Qualifier("chatProject") ProjectDefinition project,
            TaskRpcPreparationService preparations, ShortSseService streams,
            ShortSseSessions sessions, ObjectMapper mapper) {
        return new ChatController(new ChatChannel(preparations, project, resources),
                streams, sessions, mapper);
    }
}
