package com.xa.mass.shortsse;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.xa.mass.server.api.AccessKeyFilter;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.task.call.TaskRpcStreamService;
import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.worker.javase.Consumption;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import com.xa.mass.worker.javase.SupplyDefinitions;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.ObjectMapper;

class DesktopTest {
    private final ChatResources resources = ChatResources.declare("flash", List.of(
            new ChatResources.Declaration("flash", List.of("native","retired")),
            new ChatResources.Declaration("hidden", null),
            new ChatResources.Declaration("unsupported", null),
            new ChatResources.Declaration("coding", null)),32,64,60000);
    private final TaskCaller caller = TaskCaller.fromDirectory(
            new UserDirectory.User("alice","Test","llm-member",List.of("chat")),
            new UserDirectory.Role("llm-member","Test",List.of("chat.use"),"own","assigned","/llm"));
    private final Consumption access = mock(Consumption.class);
    private final ChatChannel channel = new ChatChannel(null,new ChatScenarioConfiguration(resources).chatProject(),
            resources,false,access);
    private final UserDirectory users = mock(UserDirectory.class);
    private final SupplyDefinitions definitions = mock(SupplyDefinitions.class);
    private final ModelController catalog = new ModelController(channel,users,Optional::empty,Optional.of(definitions));
    private final MockHttpServletRequest request = new MockHttpServletRequest();
    private final MockHttpServletResponse response = new MockHttpServletResponse();

    private void assigned() {
        var mappings = new LinkedHashMap<String,String>();
        mappings.put("z","flash");
        mappings.put("not-listed","retired");
        mappings.put("private","hidden");
        mappings.put("no-route","unsupported");
        mappings.put("dev","coding");
        mappings.put("a","flash");
        var registered = new HashMap<String,SupplyDefinitions.ActualModel>();
        for (String target : mappings.values())
            registered.put(target,new SupplyDefinitions.ActualModel(null,"maker",List.of()));
        var directory = new SupplyDefinitions.Directory(3,1L,Map.of("maker",new SupplyDefinitions.Maker("Maker")),
                registered,Map.of("global",new SupplyDefinitions.ApiProvider("G",Map.of("anthropic_messages",
                new com.xa.mass.worker.javase.ApiProviderConfig.Route("host",null,"none",
                        Map.of("flash","a","coding","b","hidden","c","retired","d"))),1L)),true,
                Map.of("maker",new SupplyDefinitions.DesktopMapping(true,mappings)), "flash", 0);
        var names = new HashMap<String,ChatResources.Model>();
        resources.models().forEach(m -> {names.put(m.modelId(),m);m.aliases().forEach(a -> names.put(a,m));});
        var dynamic = new SupplyDefinitions.Catalog(directory,names,resources.models());
        when(access.catalog()).thenReturn(dynamic);
        when(definitions.presentation()).thenReturn(directory);
        var scope=new Consumption.Scope(
                new Consumption.PersonalKey("key","Test",1L,"",Map.of("maker","global"), Set.of()),
                new com.xa.mass.worker.javase.ModelGroups.Group("team","Team","",true,1L,
                        Map.of("global",new com.xa.mass.worker.javase.ModelGroups.Grant("selected",Set.of("flash","coding"))),Map.of()),dynamic);
        when(access.scope(eq("alice"),eq("key"),isNull(),any())).thenAnswer(invocation -> {
            java.util.function.Consumer<Consumption.PersonalKey> verified=invocation.getArgument(3);
            if (verified!=null) verified.accept(scope.key());
            return scope;
        });
        when(access.modelsByProtocol("alice", directory)).thenReturn(Map.of(
                "anthropic_messages", List.of("flash", "coding"),
                "openai_responses", List.of("flash"), "seedance", List.of("video-offline")));
        request.setAttribute(AccessKeyFilter.APPLICATION_KEY,"key");
    }

    @Test void discoveryFiltersBeforePagingWithoutConsultingSupplyOrResolvingANativeAlias() {
        assigned();
        var first = catalog.desktopModels("maker",caller,request,response,1,null,null);
        assertThat(first.data()).extracting(ModelController.ModelInfo::id).containsExactly("z");
        var second = catalog.desktopModels("maker",caller,request,response,1,"z",null);
        assertThat(second.data()).extracting(ModelController.ModelInfo::id).containsExactly("dev");
        var last = catalog.desktopModels("maker",caller,request,response,1,"dev",null);
        assertThat(last.data()).extracting(ModelController.ModelInfo::id).containsExactly("a");
        assertThat(catalog.models(caller,request,response,100,null,null).data())
                .extracting(ModelController.ModelInfo::id).containsExactly("flash","native","retired","coding");
        assertThat(catalog.catalog(caller).modelsByProtocol()).containsOnlyKeys("anthropic_messages", "openai_responses");
        assertThat(catalog.catalog(caller).desktopAliases()).doesNotContainKeys("hidden","retired");
        request.addHeader("User-Agent","claude-cli/1.0");
        request.addHeader("x-claude-code-session-id","session");
        assertThat(catalog.desktopModels("maker",caller,request,response,100,null,null).data())
                .extracting(ModelController.ModelInfo::id).containsExactly("z","dev","a");
        assertThatThrownBy(() -> catalog.desktopModels("other",caller,request,response,1,null,null))
                .isInstanceOfSatisfying(Failure.class,failure -> assertThat(failure.status).isEqualTo(404));
    }

    @Test void rawNamesAndUnauthorizedModelsFailBeforeSubmission() throws Exception {
        assigned();
        var executions = mock(TaskRpcStreamService.class);
        var calls = new ArrayList<CallObserver.Finished>();
        var controller = new MessagesController(new InferenceGateway(channel,executions,new ObjectMapper(),new CallObserver() {
            @Override public void onFinished(Finished call) { calls.add(call); }
        }));
        for (var name : List.of("native","flash","not-listed","private","no-route")) {
            var out = new MockHttpServletResponse();
            var input = new MockHttpServletRequest();
            input.setAttribute(AccessKeyFilter.APPLICATION_KEY,"key");
            input.setContent(("{\"model\":\""+name+"\",\"max_tokens\":4,\"messages\":[]}").getBytes());
            controller.desktop("maker",caller,input,out);
            var call = calls.getLast();
            assertThat(call.submitted()).isFalse();
            assertThat(call.workerId()).isNull();
            assertThat(call.model()).isNull();
            if (out.getStatus() == 403) {
                var reason = "model_not_granted";
                assertThat(out.getHeader("X-XA-Access-Reason")).isEqualTo(reason);
                assertThat(call.reason()).isEqualTo(reason);
                assertThat(call.requestedModel()).isEqualTo(name);
                assertThat(call.consumptionKeyId()).isEqualTo("key");
            } else {
                assertThat(call.requestedModel()).isNull();
            }
            assertThat(out.getStatus()).as(name).isEqualTo(List.of("native","flash","not-listed").contains(name)?400:403);
        }
        verifyNoInteractions(executions);
    }
}
