package com.xa.mass.shortsse;

import com.xa.mass.server.project.ProjectDefinition;
import com.xa.mass.server.user.UserDirectory;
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
    private final InMemoryCallObserver usage;

    ChatScenarioConfiguration(ChatResources resources) {
        this.resources = resources;
        usage = resources.usageEnabled() ? new InMemoryCallObserver() : null;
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
        var meta = catalog.targetPoolMeta(resources.poolName());
        return new ChatChannel(preparations, project, resources,
                meta != null && providerAffinity(meta.dimensions()));
    }

    static boolean providerAffinity(List<TupleBuckets.Dimension> dimensions) {
        var host = new TupleBuckets.Dimension("host", TupleBuckets.Source.WORKER, "llm.hostKey", true);
        var provider = new TupleBuckets.Dimension("provider", TupleBuckets.Source.WORKER, "llm.providerId", true);
        if (dimensions.stream().noneMatch(d -> d.name().equals("host") || d.name().equals("provider")))
            return false;
        if (!dimensions.contains(host) || !dimensions.contains(provider))
            throw new IllegalArgumentException("LLM affinity requires the host and provider Worker scalars");
        return true;
    }

    @Bean ModelController modelController(ChatChannel channel, UserDirectory directory) {
        return new ModelController(channel, directory);
    }

    @Bean MemberController memberController(UserDirectory directory, ObjectMapper mapper) {
        return new MemberController(directory, mapper);
    }

    @Bean MessagesController messagesController(ChatChannel channel, ShortSseService streams, ObjectMapper mapper) {
        return new MessagesController(channel, streams, mapper, usage == null ? CallObserver.NOOP : usage);
    }

    @Bean UsageController usageController(ChatChannel channel) {
        return new UsageController(channel, usage);
    }
}
