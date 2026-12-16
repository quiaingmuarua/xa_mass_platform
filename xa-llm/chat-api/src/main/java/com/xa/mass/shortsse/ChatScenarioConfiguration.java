package com.xa.mass.shortsse;

import com.xa.mass.server.project.ProjectDefinition;
import com.xa.mass.server.project.ProjectWorkerRequirements;
import com.xa.mass.server.task.call.TaskRpcCallService;
import com.xa.mass.server.task.call.TaskRpcPreparationService;
import com.xa.mass.workerdelivery.adapter.application.VerifiedRouteExtension;
import com.xa.mass.workermatching.WorkerMatchingCatalog;
import com.xa.mass.workermatching.buckets.TupleBuckets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

@Configuration(proxyBeanMethods = false)
public class ChatScenarioConfiguration {
    private final ChatResources resources;

    ChatScenarioConfiguration(ChatResources resources) {
        this.resources = resources;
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

    @Bean ShortSseSessions chatStreamSessions() { return new ShortSseSessions(resources.maxActiveSessions()); }

    @Bean VerifiedRouteExtension chatStreamRoutes(ShortSseSessions sessions) {
        return new ShortSseRoutes(sessions, ChatChannel.EVENT);
    }

    @Bean ShortSseService llmExecution(ShortSseSessions sessions, TaskRpcCallService calls, ObjectMapper mapper) {
        return new ShortSseService(sessions, calls, mapper);
    }

    @Bean ChatChannel llmChannel(@Qualifier("chatProject") ProjectDefinition project,
            TaskRpcPreparationService preparations, WorkerMatchingCatalog catalog) {
        if (resources.models().stream().anyMatch(m -> m.sources() != null && !m.sources().isEmpty())) {
            var meta = catalog.targetPoolMeta(resources.poolName());
            var source = new TupleBuckets.Dimension("source", TupleBuckets.Source.WORKER, "llm.source", false);
            if (meta == null || !meta.dimensions().contains(source))
                throw new IllegalArgumentException("LLM allowed-source-ids requires optional scalar source from worker llm.source");
        }
        return new ChatChannel(preparations, project, resources);
    }

    @Bean ModelController modelController(ChatChannel channel) {
        return new ModelController(channel);
    }

    @Bean MessagesController messagesController(ChatChannel channel, ShortSseService streams, ObjectMapper mapper) {
        return new MessagesController(channel, streams, mapper);
    }
}
