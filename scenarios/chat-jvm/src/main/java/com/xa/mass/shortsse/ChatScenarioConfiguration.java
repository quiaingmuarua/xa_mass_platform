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
    private final boolean referenceWorkload;

    ChatScenarioConfiguration(@Value("${xa.mass.scenarios.chat.reference-workload:false}") boolean referenceWorkload) {
        this.referenceWorkload = referenceWorkload;
    }

    @Bean ProjectDefinition chatProject() {
        return new ProjectDefinition(ChatChannel.PROJECT,
                List.of(ProjectDefinition.PoolBinding.forGroups(pool(), List.of(ChatChannel.GROUP))),
                List.of(), ChatChannel.PROJECT);
    }

    @Bean ProjectWorkerRequirements chatWorkerRequirements() {
        return new ProjectWorkerRequirements(ChatChannel.PROJECT, Map.of(ChatChannel.GROUP,
                new ProjectWorkerRequirements.Resources(Set.of(ChatChannel.EVENT), Set.of(pool()),
                        Set.of(referenceWorkload ? ChatChannel.MODEL_QUERY : "worker.any"))));
    }

    private String pool() { return referenceWorkload ? ChatChannel.MODEL_POOL : "any"; }

    @Bean ShortSseSessions chatStreamSessions() { return new ShortSseSessions(); }

    @Bean VerifiedRouteExtension chatStreamRoutes(ShortSseSessions sessions) {
        return new ShortSseRoutes(sessions, ChatChannel.EVENT);
    }

    @Bean ChatController chatController(@Qualifier("chatProject") ProjectDefinition project,
            TaskRpcPreparationService preparations, TaskCallSubmissionService submissions, TaskDataService taskData,
            ShortSseSessions sessions, ObjectMapper mapper) {
        return new ChatController(new ChatChannel(preparations, project, referenceWorkload),
                new ShortSseService(sessions, submissions, taskData, mapper), sessions, mapper);
    }
}
