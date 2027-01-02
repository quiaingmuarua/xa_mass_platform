package com.xa.mass.shortsse;

import com.xa.mass.server.task.call.TaskRpcStreamService;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import tools.jackson.databind.ObjectMapper;
import static org.mockito.Mockito.mock;

/** Export the product controller's real annotated contract without starting its Redis-backed workload. */
@TestConfiguration(proxyBeanMethods = false)
@org.springframework.context.annotation.Import(ModelController.SupplySchema.class)
public class ChatApiExportConfiguration {
    @Bean ResponsesController responsesDocumentation(InferenceGateway gateway) { return new ResponsesController(gateway); }

    @Bean MessagesController messagesApiDocumentation(InferenceGateway gateway) { return new MessagesController(gateway); }

    @Bean InferenceGateway documentationGateway(ObjectMapper mapper) {
        var resources = ChatResources.declare("example",
                java.util.List.of(new ChatResources.Declaration("example", null)), 32, 64, 60000);
        var channel = new ChatChannel(null, new ChatScenarioConfiguration(resources).chatProject(), resources, false);
        return new InferenceGateway(channel, mock(TaskRpcStreamService.class), mapper, CallObserver.NOOP);
    }

    @Bean VideoController videoDocumentation() { return new VideoController(null); }

    @Bean UsageHistoryController usageHistoryDocumentation() {
        return new UsageHistoryController(null, null, null, null);
    }

    @Bean InvitationController invitationDocumentation() {
        return new InvitationController(null,null,null);
    }

    @Bean AgentController agentDocumentation() {
        return new AgentController(null, null, null);
    }

    @Bean UsageController usageDocumentation() {
        return new UsageController(mock(ChatChannel.class), null);
    }

    @Bean ModelController modelDocumentation() {
        return new ModelController(mock(ChatChannel.class), mock(com.xa.mass.server.user.UserDirectory.class), java.util.Optional.empty());
    }

    @Bean ConsumptionController consumptionDocumentation() {
        return new ConsumptionController(null, null);
    }

    @Bean InstanceCooldownController cooldownDocumentation() {
        return new InstanceCooldownController(null);
    }

    @Bean HostController hostDocumentation(ObjectMapper mapper) {
        return new HostController(mock(ChatChannel.class), null, null, mapper);
    }

    @Bean SupplyController supplyDocumentation() {
        return new SupplyController(java.util.Optional.empty(), mock(ChatResources.class));
    }

    @Bean MemberController memberDocumentation(ObjectMapper mapper) {
        return new MemberController(mock(com.xa.mass.server.user.UserDirectory.class), mapper, null);
    }
}
