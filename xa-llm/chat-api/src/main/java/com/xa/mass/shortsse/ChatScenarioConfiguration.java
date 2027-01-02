package com.xa.mass.shortsse;

import com.xa.mass.worker.javase.Consumption;
import com.xa.mass.worker.javase.ApiProviderConfig;
import com.xa.mass.worker.javase.HostManagement;
import com.xa.mass.server.pool.ManagedRefillService;
import com.xa.mass.server.project.ProjectDirectory;
import com.xa.mass.server.worker.preparation.WorkerProviderAdmission;

import com.xa.mass.server.project.ProjectDefinition;
import com.xa.mass.server.project.ProjectWorkerRequirements;
import com.xa.mass.server.project.TargetPoolAdmissionService;
import com.xa.mass.server.project.TargetPoolAdmissionService.Dimension;
import com.xa.mass.server.task.call.ServiceTaskRotation;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.api.v1.contract.task.TaskRpcPrepareRequest;
import com.xa.mass.server.task.call.TaskRpcStreamConfiguration;
import com.xa.mass.server.task.call.TaskRpcStreamService;
import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.worker.javase.SupplySummary;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost;
import com.xa.mass.worker.javase.OfficialQuotas;
import com.xa.mass.worker.javase.SupplyDefinitions;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.ObjectMapper;

@Configuration(proxyBeanMethods = false)
@Import({TaskRpcStreamConfiguration.class, ModelController.SupplySchema.class})
public class ChatScenarioConfiguration {
    public static UserDirectory.EnrollmentPolicy enrollment(boolean enabled) {
        return enrollment(enabled, enabled);
    }

    public static UserDirectory.EnrollmentPolicy enrollment(boolean enabled, boolean agentEnrollment) {
        return new UserDirectory.EnrollmentPolicy(ChatChannel.PROJECT,
                "chat.use", "chat.members.create", "/llm/", enabled, agentEnrollment, Set.of(), Consumption::assignedCustomer);
    }

    @Bean Map<String, Set<String>> observableWorkerProperties() {
        if (consumption != null)
            return Map.of(ChatChannel.GROUP, Set.of("chat.models", ApiProviderConfig.MESSAGES_MODELS, ApiProviderConfig.RESPONSES_MODELS, "llm.hostKey", "llm.providerId", "llm.replica",
                    "llm.apiProvider", "llm.usageType", Consumption.PROPERTY));
        return Map.of(ChatChannel.GROUP, Set.of("chat.models", ApiProviderConfig.MESSAGES_MODELS, ApiProviderConfig.RESPONSES_MODELS, "llm.hostKey", "llm.providerId", "llm.replica",
                "llm.apiProvider", "llm.usageType"));
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private Consumption consumption;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private VideoLimits video = VideoLimits.DEFAULT;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ChatResources.Rotation rotation = new ChatResources.Rotation(false, Duration.ofHours(6));

    private final ChatResources resources;
    private final InMemoryCallObserver usage;

    ChatScenarioConfiguration(ChatResources resources) {
        this.resources = resources;
        usage = resources.usageEnabled() ? new InMemoryCallObserver() : null;
    }

    @org.springframework.beans.factory.annotation.Value("${xa.mass.scenarios.llm.remote-management-enabled:false}")
    private boolean remoteManagement;

    @Bean static ProjectDirectory.ServiceGroup llmManagerGroup() {
        return new ProjectDirectory.ServiceGroup(ChatChannel.PROJECT, HostManagement.GROUP, HostManagement.EVENT);
    }

    @Bean ManagedRefillService inferenceRefill(java.util.Optional<SupplyDefinitions> definitions) {
        if (consumption == null || definitions.isEmpty()) return null;
        return new ManagedRefillService(ChatChannel.PROJECT, ChatChannel.GROUP, "XA LLM 推理服务",
                "chat.use", resources.refill().getFirst(), () -> {
                    var directory = definitions.get().routing();
                    var channels = new java.util.TreeMap<String, String>();
                    var models = new java.util.TreeMap<String, String>();
                    var mappings = new java.util.TreeMap<String, Set<String>>();
                    directory.apiProviders().forEach((id, channel) -> {
                        channels.put(id, channel.displayName());
                        mappings.put(id, channel.modelIds());
                    });
                    directory.actualModels().forEach((id, model) -> models.put(id, model.displayName() == null ? id : model.displayName()));
                    return new ManagedRefillService.Options("apiProvider", "model", channels, models, mappings);
                });
    }

    @Bean ProjectDefinition chatProject() {
        return new ProjectDefinition(ChatChannel.PROJECT,
                List.of(ProjectDefinition.PoolBinding.forGroups(resources.poolName(), List.of(ChatChannel.GROUP))),
                remoteManagement ? List.of(new ProjectDefinition.TargetedBinding(
                        List.of(HostManagement.GROUP), List.of("workerId"))) : List.of(), ChatChannel.PROJECT);
    }

    @Bean ProjectWorkerRequirements chatWorkerRequirements() {
        var groups = new java.util.HashMap<String, ProjectWorkerRequirements.Resources>();
        groups.put(ChatChannel.GROUP, new ProjectWorkerRequirements.Resources(Set.of(ChatChannel.EVENT),
                Set.of(resources.poolName()), Set.of(ChatResources.QUERY_FUNCTION)));
        if (remoteManagement) groups.put(HostManagement.GROUP, new ProjectWorkerRequirements.Resources(
                Set.of(HostManagement.EVENT), Set.of(), Set.of("workerId")));
        return new ProjectWorkerRequirements(ChatChannel.PROJECT, groups);
    }

    @Bean TaskRpcStreamService.Definition inferenceStream() {
        return new TaskRpcStreamService.Definition(ChatChannel.EVENT, ChatChannel.GROUP, true,
                resources.maxActiveSessions(), Duration.ofSeconds(5), null, consumption, resources.maxQueuedOutputBytes());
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
            ServiceTaskRotation rotations, TargetPoolAdmissionService targets) {
        String group = resources.workerGroupId();
        String function = ChatResources.QUERY_FUNCTION;
        String context = "XA LLM group=" + group + " function=" + function
                + " expects xa.mass.worker-assembly.target-pools.pools." + resources.poolName();
        var pool = targets.targetPoolForFunction(group, function)
                .orElseThrow(() -> new IllegalArgumentException(context + " to be enabled for this Group and function"));
        if (!resources.poolName().equals(pool.poolName()))
            throw new IllegalArgumentException(context + ", but the function is bound to " + pool.poolName());

        var dimensions = pool.dimensions();
        requireDimension(context, dimensions, "model", "chat.models", true);
        if (consumption != null) requireDimension(context, dimensions, "apiProvider", Consumption.PROPERTY, false);
        boolean split = dimensions.stream().anyMatch(d -> d.name().equals("messagesModel") || d.name().equals("responsesModel"));
        if (split) {
            requireDimension(context, dimensions, "messagesModel", ApiProviderConfig.MESSAGES_MODELS, false, true);
            requireDimension(context, dimensions, "responsesModel", ApiProviderConfig.RESPONSES_MODELS, false, true);
        }
        boolean affinity = dimensions.stream().anyMatch(d -> d.name().equals("host") || d.name().equals("provider"));
        if (affinity) {
            requireDimension(context, dimensions, "host", "llm.hostKey", false);
            requireDimension(context, dimensions, "provider", "llm.providerId", false);
        }
        if (consumption != null)
            consumption.validateQueries(query -> targets.normalizeQuery(group, query));
        // Exercise the actual declarations without preparing the lazy Task or sampling supply.
        for (var model : resources.models()) {
            try {
                targets.normalizeQuery(group, model.selector(null, consumption == null ? null : "channel"));
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException(context + " to accept the model query for " + model.modelId()
                        + ". Keep $order available for candidate selection.", invalid);
            }
        }
        try {
            targets.normalizeRefill(group, resources.refill());
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException(context + " to accept the empty target for shared refill", invalid);
        }
        var request = new TaskRpcPrepareRequest(ChatChannel.PROJECT, group, null, Map.of(), resources.refill());
        var tasks = rotations.bind(TaskCaller.forProjectService(project), resources.channelId(), request,
                rotation.enabled(), rotation.interval());
        var channel = new ChatChannel(tasks, project, resources, affinity, consumption);
        if (affinity && consumption!=null && resources.usageEnabled()) {
            targets.normalizeQuery(group, VideoExchange.selector("model", "channel", "host", Set.of("account")));
        }
        channel.video = video;
        if (remoteManagement) {
            var control = new TaskRpcPrepareRequest(ChatChannel.PROJECT, HostManagement.GROUP, null,
                    Map.of(), List.of());
            channel.management = rotations.bindGroup(channel.service, "project-rpc-llm-host-management", control,
                    true, Duration.ofHours(6));
        }
        return channel;
    }

    private static void requireDimension(String context, List<Dimension> dimensions, String name,
                                         String property, boolean multiValue) {
        requireDimension(context, dimensions, name, property, true, multiValue);
    }

    private static void requireDimension(String context, List<Dimension> dimensions, String name,
                                         String property, boolean required, boolean multiValue) {
        var actual = dimensions.stream().filter(d -> d.name().equals(name)).findFirst().orElse(null);
        var expected = new Dimension(name, "worker", property, required, multiValue);
        if (expected.equals(actual)) return;
        String found = actual == null ? "missing" : "source=" + actual.source()
                + " property-key=" + (actual.propertyKey().matches("[A-Za-z0-9_.-]{1,128}") ? actual.propertyKey() : "<redacted>")
                + " required=" + actual.required() + " multi-value=" + actual.multiValue();
        throw new IllegalArgumentException(context + ".dimensions to include " + name
                + " source=worker property-key=" + property + " required=" + required + " multi-value=" + multiValue
                + ", found " + found);
    }

    // The independent Host uses Gson. Keep the same v1 channel shape when Boot serializes a declaration.
    @Bean org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer supplySummaryJson() {
        return builder -> builder.addMixIn(SupplySummary.SupplyChannel.class, OptionalReference.class)
                .addMixIn(com.xa.mass.worker.javase.ChannelReview.class, OptionalReference.class);
    }

    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private interface OptionalReference {}

    @Bean ModelController modelController(ChatChannel channel, UserDirectory directory,
                                          java.util.Optional<SupplySummary> supply,
                                          java.util.Optional<ManagedBuiltInChatHost> managed,
                                          java.util.Optional<SupplyDefinitions> definitions, ModelReference reference) {
        return new ModelController(channel, directory, managed.isPresent() ? managed.get()::effective : () -> supply, definitions, reference);
    }

    @Bean OfficialQuotas officialQuotas(java.util.Optional<SupplyPolicy> policy) {
        return new OfficialQuotas(policy.orElse(null));
    }

    @Bean InstanceCooldowns instanceCooldowns(TargetPoolAdmissionService targets,
            com.xa.mass.server.worker.resource.WorkerPropertyQuery query,
            com.xa.mass.server.worker.resource.WorkerResourceCommandService resources,
            java.util.Optional<SupplyPolicy> policy, OfficialQuotas official) {
        return new InstanceCooldowns(targets, query, resources, java.time.Clock.systemUTC(),
                policy.orElse(null), ProviderQuotaSource.Local::new, official);
    }

    @Bean HostController llmHosts(ChatChannel channel, WorkerProviderAdmission admission,
            com.xa.mass.server.worker.resource.ServiceWorkers workers,
            com.xa.mass.server.task.call.TaskRpcCallService calls, ObjectMapper mapper) {
        if (remoteManagement && (!admission.accepts(HostManagement.GROUP) || !admission.accepts(ChatChannel.GROUP)))
            throw new IllegalArgumentException("Remote Host management requires Provider authentication on both groups");
        return new HostController(channel, workers, calls, mapper);
    }

    @Bean InstanceCooldownController instanceCooldownController(InstanceCooldowns controls) {
        return new InstanceCooldownController(controls);
    }

    @Bean SupplyController supplyController(java.util.Optional<ManagedBuiltInChatHost> managed,
                                          java.util.Optional<SupplyDefinitions> definitions,
                                          com.xa.mass.server.worker.resource.WorkerPropertyQuery properties) {
        if (consumption != null) consumption.inspectLegacyHosts(id -> {
            try {
                return List.copyOf(properties.missingProperties(resources.workerGroupId(),
                        Map.of("llm.definitionId",id), Map.of(Consumption.PROPERTY, id), Set.of(ApiProviderConfig.MESSAGES_MODELS,
                                ApiProviderConfig.RESPONSES_MODELS), "llm.hostKey"));
            } catch (com.xa.mass.server.error.ServerException unavailable) {
                throw new ManagedBuiltInChatHost.Failure(503, "host_observation_unavailable");
            }
        });
        return new SupplyController(managed, resources, definitions, consumption);
    }

    @Bean ConsumptionController consumptionController(ModelReference reference) {
        return new ConsumptionController(consumption, reference);
    }

    @Bean MemberController memberController(UserDirectory directory, ObjectMapper mapper) {
        return new MemberController(directory, mapper, consumption);
    }

    @Bean InvitationController invitationController(UserDirectory directory, ModelReference reference,
            com.xa.mass.server.user.BrowserLogin login, com.xa.mass.server.user.Enrollments enrollments,
            com.xa.mass.server.credits.PlatformWallet wallets) {
        var service = new com.xa.mass.worker.javase.Invitations(consumption,directory,wallets,
                (maker,id) -> UsagePricing.free(reference.price(maker,id)),!login.providers().isEmpty());
        return new InvitationController(service,login,enrollments);
    }

    @Bean AgentController agentController(UserDirectory directory, java.util.Optional<UsageStore> store) {
        return new AgentController(directory, consumption,store.orElse(null));
    }

    @Bean ModelReference modelReference(
            @org.springframework.beans.factory.annotation.Value("${xa.mass.scenarios.llm.reference-file:}") String path)
            throws java.io.IOException {
        return ModelReference.load(path);
    }

    @Bean MessagesController messagesController(InferenceGateway gateway) { return new MessagesController(gateway); }

    @Bean ResponsesController responsesController(InferenceGateway gateway) { return new ResponsesController(gateway); }

    @Bean InferenceGateway inferenceGateway(ChatChannel channel, TaskRpcStreamService streams, ObjectMapper mapper,
            java.util.Optional<UsageStore> store, ModelReference reference) {
        if (consumption != null && usage != null) consumption.observeActivity(usage::checkFirstJoin);
        return new InferenceGateway(channel, streams, mapper, usage == null ? CallObserver.NOOP :
                store.<CallObserver>map(s -> s.observing(usage, reference)).orElse(usage));
    }

    @Bean UsageHistoryController usageHistoryController(java.util.Optional<UsageStore> store,
            ModelReference reference, UserDirectory users) {
        return new UsageHistoryController(store.orElse(null),reference,users,consumption);
    }

    @Bean VideoController videoController(ChatChannel channel, TaskRpcStreamService streams,
            java.util.Optional<com.xa.mass.server.assembly.controlplane.RuntimeDatabase> database,
            java.util.Optional<ManagedBuiltInChatHost> host, java.util.Optional<UsageStore> store) {
        if (!channel.providerAffinity || channel.consumption==null || database.isEmpty() || host.isEmpty() ||
                store.isEmpty() || store.get().wallet()==null) return new VideoController(null);
        var tasks=new VideoTasks(channel,streams,host.get(),database.get(),store.get());
        channel.videoAvailable=true;
        return new VideoController(tasks);
    }

    @Bean UsageController usageController(ChatChannel channel) {
        return new UsageController(channel, usage);
    }
}
