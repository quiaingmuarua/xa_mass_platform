package com.xa.mass.shortsse;

import com.xa.mass.server.project.ProjectDefinition;
import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.server.project.ProjectWorkerRequirements;
import com.xa.mass.server.task.call.TaskRpcStreamConfiguration;
import com.xa.mass.server.task.call.TaskRpcStreamService;
import com.xa.mass.server.task.call.TaskRpcPreparationService;
import com.xa.mass.workermatching.WorkerMatchingCatalog;
import com.xa.mass.workermatching.buckets.TupleBuckets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.ObjectMapper;

@Configuration(proxyBeanMethods = false)
@Import(TaskRpcStreamConfiguration.class)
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

    @Bean TaskRpcStreamService.Definition inferenceStream() {
        return new TaskRpcStreamService.Definition(ChatChannel.EVENT, ChatChannel.GROUP, true,
                resources.maxActiveSessions(), Duration.ofSeconds(5), null);
    }

    /** The capacity study reads this opt-in log. Production owns no sampling thread. */
    @Bean AutoCloseable capacityStudy(TaskRpcStreamService streams) {
        if (!Boolean.getBoolean("xa.llm.measureSessions")) return () -> {};
        var timer = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().daemon().name("llm-capacity-study").factory());
        var logger = System.getLogger(ChatScenarioConfiguration.class.getName());
        timer.scheduleWithFixedDelay(() -> logger.log(System.Logger.Level.INFO,
                "LLM sessions " + streams.sample()), 0, 1, TimeUnit.SECONDS);
        return timer::shutdownNow;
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

    @Bean MessagesController messagesController(ChatChannel channel, TaskRpcStreamService streams, ObjectMapper mapper) {
        return new MessagesController(channel, streams, mapper, usage == null ? CallObserver.NOOP : usage);
    }

    @Bean UsageController usageController(ChatChannel channel) {
        return new UsageController(channel, usage);
    }
}
