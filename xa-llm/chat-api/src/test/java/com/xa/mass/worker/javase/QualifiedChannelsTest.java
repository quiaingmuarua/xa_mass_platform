package com.xa.mass.worker.javase;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static com.xa.mass.worker.javase.ManagedBuiltInChatHost.Operation.*;

import com.google.gson.Gson;
import com.xa.mass.server.delivery.adapter.builtin.BuiltInWorkerHost;
import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.shortsse.ChatResources;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class QualifiedChannelsTest {
    @TempDir Path root;
    private LlmTestDatabase fixture;
    private LlmTestDatabase pg() {
        if (fixture==null) fixture = new LlmTestDatabase(root);
        return fixture;
    }
    @org.junit.jupiter.api.AfterEach void closeDatabase() { if (fixture!=null) fixture.close(); }
    final ChatResources resources = ChatResources.declare("flash", List.of(
            new ChatResources.Declaration("flash", null),
            new ChatResources.Declaration("pro", null)), 32, 64, 60000);
    final UserDirectory users = mock(UserDirectory.class);
    static final String ADDRESS = "https://private.example.org/v1/messages";
    static final String KEY = "synthetic-provider-key";
    static final Map<String,String> FIRST = Map.of("flash","vendor/f");
    static final Map<String,String> SECOND = Map.of("flash","vendor/f","pro","vendor/p");

    private SupplyDefinitions definitions() {
        var d = pg().definitions();
        d.change(SupplyDefinitions.Kind.MAKER, Map.of("operation","create","revision",0L,"id","maker","displayName","Maker"));
        for (var id : List.of("flash", "pro"))
            d.change(SupplyDefinitions.Kind.MODEL, Map.of("operation","create","revision",d.read().revision(),"id",id,"modelProvider","maker"));
        update(d, FIRST);
        return d;
    }

    private void update(SupplyDefinitions d, Map<String,String> models) {
        var v = d.read();
        d.change(SupplyDefinitions.Kind.CHANNEL, Map.of("operation", v.apiProviders().isEmpty() ? "create":"update",
                "revision", v.revision(), "id","gateway","displayName","Gateway","addressMode","fixed",
                "endpoint",ADDRESS,"authentication","bearer","modelMapping",models));
    }

    private Consumption open(SupplyDefinitions d) {
        return pg().consumption(d,users);
    }

    private ManagedBuiltInChatHost host(Consumption access) {
        return pg().host(resources,"local",access,
                new OfficialQuotas(null),ManagedSupplyTest.network());
    }

    @Test void responsesIsImmutableAndCannotUseAMessagesApprovalOrInstance() throws Exception {
        try (var definitions = definitions(); var access = open(definitions)) {
            var input = new HashMap<String,Object>(Map.of("id","responses","operation","create",
                    "revision",definitions.read().revision(),"displayName","Codex","addressMode","host",
                    "authentication","bearer","modelMapping", FIRST,"protocol","openai_responses"));
            definitions.change(SupplyDefinitions.Kind.CHANNEL, input);
            input.put("revision",definitions.read().revision());
            input.put("operation","update");
            input.put("protocol","anthropic_messages");
            assertThatThrownBy(()->definitions.change(SupplyDefinitions.Kind.CHANNEL,input)).hasMessageContaining("fixed_target");
            var ref = new HashMap<String,Object>(Map.of("definitionId","responses","definitionRevision",1L,"endpoint",ADDRESS));
            assertThatThrownBy(()->definitions.reference("local",ref,null)).isInstanceOf(IllegalArgumentException.class);
            var wrong = new ApiProviderConfig("local",URI.create(ADDRESS),"bearer",FIRST,"responses",1L,true);
            var old = new MessagesProvider(List.of("flash"),wrong,KEY,"h","p",null);
            assertThat(access.trusted(old)).isFalse();
            assertThat(access.qualify(true,null,old.properties("p",1))).isNull();
            for(String path:List.of("/responses","/v1/responses","/gateway/v1/responses")) {
                ref.put("endpoint","https://private.example.org"+path);
                var selected = definitions.reference("local",ref,null);
                var current = new MessagesProvider(List.of("flash"),selected,KEY,"h","p",null);
                assertThat(access.trusted(current)).isTrue();
                assertThat(access.qualify(true,null,current.properties("p",1))).isNotNull();
            }
        }
        try (var restored=pg().definitions()) {
            assertThat(restored.read().apiProviders().get("responses").protocols().keySet()).containsExactly("openai_responses");
            assertThat(restored.read().apiProviders().get("gateway").protocols().keySet()).containsExactly("anthropic_messages");
        }
    }

    private Map<String,Object> dual(SupplyDefinitions d) {
        var messages = Map.of("addressMode","fixed","endpoint",ADDRESS,"authentication","bearer","modelMapping",FIRST);
        var responses = Map.of("addressMode","fixed","endpoint","https://other.example.org/responses",
                "authentication","bearer","modelMapping",Map.of("flash","codex/f","pro","codex/p"));
        return new HashMap<>(Map.of("revision",d.read().revision(),"operation","update","id","gateway",
                "displayName","Gateway","protocols",Map.of("anthropic_messages",messages,"openai_responses",responses)));
    }

    @Test void expandSelectedModelOnlyAfterReviewAndKeepOldApprovalsNarrow() throws Exception {
        when(users.canSupply("supplier")).thenReturn(true);
        String key;
        try (var d = definitions(); var c = open(d)) {
            var old = d.reference("local",Map.of("definitionId","gateway","definitionRevision",1L),null);
            var p = new MessagesProvider(List.of("flash"),old,KEY,"h","p",null);
            var facts = p.properties("worker",1);
            var legacy = new HashMap<>(facts);
            legacy.remove(ApiProviderConfig.MESSAGES_MODELS);
            var body = new HashMap<String,Object>(Map.of("revision",0L,"providerUserId","supplier","hostKey","h",
                    "apiProvider","local","definitionId","gateway","review",ProviderConfig.object(new Gson().toJson(old.review))));
            c.approve(body,false);
            var grant = c.qualify(false,"supplier",legacy);
            assertThat(grant).isNotNull();
            key = PersonalTestAccess.assign(c, users,"user","gateway",List.of("flash"));
            var request = dual(d);
            var prior = c.new Selection("user",c.scope("user",key),"flash");
            assertThat(prior.accepts(grant)).isTrue();
            var impact = c.expansion(request);
            assertThat(impact.addedByProtocol()).containsExactly(entry("openai_responses",List.of("flash","pro")));
            assertThat(impact.groups()).containsExactly("Lab");
            assertThat(impact.members()).isOne();
            assertThat(impact.keys()).isOne();
            assertThat(impact.reviewHosts()).containsExactly("h");
            assertThatThrownBy(()->c.extend(request)).hasMessageContaining("revision_conflict");
            request.put("confirmation",impact.confirmation());
            c.inspectLegacyHosts(id -> List.of("h"));
            assertThatThrownBy(()->c.extend(request)).hasMessageContaining("host_upgrade_required");
            c.inspectLegacyHosts(id -> List.of());
            c.extend(request);
            assertThat(prior.accepts(grant)).isFalse();
            assertThat(c.qualify(false,"supplier",legacy)).isNull();
            var reused = c.qualify(false,"supplier",facts);
            assertThat(prior.accepts(reused)).isTrue();
            var code = c.new Selection("user",c.scope("user",key),"flash",true,"openai_responses");
            assertThat(code.accepts(reused)).isFalse();
            assertThatThrownBy(()->c.new Selection("user",c.scope("user",key),"pro",true,"openai_responses"))
                    .hasMessageContaining("channel_denied");
            assertThat(c.modelsByProtocol("user", d.read())).containsExactlyInAnyOrderEntriesOf(Map.of(
                    "anthropic_messages",List.of("flash"),"openai_responses",List.of("flash")));
            var forged = new HashMap<>(facts);
            forged.put(ApiProviderConfig.RESPONSES_MODELS,facts.get("chat.models"));
            assertThat(c.qualify(false,"supplier",forged)).isNull();
            var next = d.reference("local",Map.of("definitionId","gateway","definitionRevision",2L),old);
            var updated = ProviderConfig.configured("h","p",Map.of("apiProvider","local","maxParallel",1L),
                    Map.of("local",next),0,KEY).upstream().properties("worker",1);
            assertThat(c.qualify(false,"supplier",updated)).isNull();
            body.remove("review");
            body.put("revision",1L);
            c.approve(body,true);
            var json = new Gson().toJson(next.review);
            body.put("revision",2L);
            body.put("review",ProviderConfig.object(json.replace("codex/f","codex/wrong")));
            assertThatThrownBy(()->c.approve(body,false)).hasMessageContaining("invalid_review");
            body.put("review",ProviderConfig.object(json));
            c.approve(body,false);
            assertThat(prior.accepts(reused)).isFalse();
            var renewed = c.qualify(false,"supplier",updated);
            assertThat(code.accepts(renewed)).isTrue();
            assertThat(prior.accepts(renewed)).isTrue();
            updated.put(ApiProviderConfig.MESSAGES_MODELS,updated.get("chat.models"));
            assertThat(c.qualify(false,"supplier",updated)).isNull();
            assertThatThrownBy(()->update(d,FIRST)).hasMessageContaining("fixed_target");
        }
        try (var restored = pg().definitions(); var c = open(restored)) {
            assertThat(c.approvals().approvals().getFirst().review().fingerprint()).startsWith("v3:");
            assertThat(c.new Selection("user",c.scope("user",key),"flash",true,"openai_responses").shared).isTrue();
        }
    }

    @Test void aTemplateCanOfferAllRoutesButOneInstanceCannotChangeAccountKind() throws Exception {
        when(users.canSupply("supplier")).thenReturn(true);
        var adapter = mock(BuiltInWorkerHost.Routes.class);
        when(adapter.observe(anyString())).thenReturn(BuiltInWorkerHost.Observation.ABSENT);
        try (var d = definitions(); var c = open(d); var managed = host(c)) {
            managed.started(adapter);
            var text = dual(d);
            text.put("confirmation", c.expansion(text).confirmation());
            c.extend(text);
            d.change(SupplyDefinitions.Kind.MODEL, Map.of("id","film","kind","video","operation","create",
                    "modelProvider","maker","revision",d.read().revision()));
            var routes = new HashMap<Object,Object>((Map<?,?>)text.get("protocols"));
            var update = new HashMap<>(Map.<String,Object>of("id","gateway","displayName","Gateway",
                    "operation","update","revision",d.read().revision(),"protocols",routes));
            var video = new HashMap<>(Map.<String,Object>of("authentication","bearer","addressMode","fixed",
                    "endpoint","https://video.example.org/api/v3/contents/generations/tasks", "modelMapping",FIRST));
            routes.put("seedance",video);
            assertThatThrownBy(() -> c.expansion(update)).isInstanceOf(IllegalArgumentException.class);
            video.put("modelMapping", Map.of("film","upstream-video"));
            var expansion = c.expansion(update);
            assertThat(expansion.addedByProtocol()).containsOnly(entry("seedance",List.of("film")));
            assertThatThrownBy(() -> c.extend(update)).hasMessageContaining("revision_conflict");
            update.put("confirmation", expansion.confirmation());
            c.extend(update);
            var group = new ModelGroups.Group("text","Text only","",true,1L,
                    Map.of("gateway",new ModelGroups.Grant("all",Set.of())),Map.of());
            assertThat(group.covers("gateway","film",d.read())).isFalse();
            assertThat(group.choices(d.read()).get("gateway").modelsByProtocol())
                    .containsOnlyKeys("anthropic_messages","openai_responses");
            var reference = Map.<String,Object>of("id","local","revision",0L,"definitionId","gateway","definitionRevision",3L);
            managed.apply(REFERENCE,null,reference,d);
            var instance = new HashMap<>(Map.<String,Object>of("revision",1L,"id","a","apiProvider","local",
                    "apiKey",KEY,"maxParallel",1L));
            var mixed = Map.of("seedance",List.of("film"),"anthropic_messages",List.of("flash"));
            assertThatThrownBy(() -> managed.apply(CREATE,null,instance)).isInstanceOf(IllegalArgumentException.class);
            instance.put("modelsByProtocol",mixed);
            assertThatThrownBy(() -> managed.apply(CREATE,null,instance)).isInstanceOf(IllegalArgumentException.class);
            assertThat(managed.view().revision()).isOne();
            instance.put("modelsByProtocol",Map.of("openai_responses",List.of("pro")));
            managed.apply(CREATE,null,instance);
            var film = Map.of("seedance",List.of("film"));
            assertThatThrownBy(() -> managed.apply(CONFIGURE,"a",Map.of("revision",2L,"modelsByProtocol",film)))
                    .hasMessageContaining("immutable_instance");
            managed.apply(CREATE,null,Map.of("revision",2L,"id","b","apiProvider","local","apiKey","separate",
                    "modelsByProtocol",film,"maxParallel",2L));
            assertThat(managed.view().providers().get("a").video()).isNull();
            assertThat(managed.view().providers().get("b").video()).isNotNull();
            assertThatThrownBy(() -> managed.apply(CONFIGURE,"b",Map.of("revision",3L,"apiKey","change")))
                    .hasMessageContaining("video_account_immutable");
            var installed = d.reference("local",reference,null);
            var remote = new HashMap<>(Map.<String,Object>of("revision",0L,"providerUserId","supplier","hostKey","h",
                    "apiProvider","local","definitionId","gateway","review",ProviderConfig.object(new Gson().toJson(installed.review))));
            assertThatThrownBy(() -> c.approve(remote,false)).hasMessageContaining("invalid_review");
            var selected = new HashMap<>(installed.protocols);
            selected.remove(ApiProviderConfig.VIDEO);
            var textOnly = new ApiProviderConfig("local",selected,"gateway",3L);
            remote.put("review",ProviderConfig.object(new Gson().toJson(textOnly.review)));
            c.approve(remote,false);
            var p = new MessagesProvider(Map.of("openai_responses",List.of("pro")),textOnly,KEY,"h","p",null);
            var facts = new HashMap<>(p.properties("p",1));
            assertThat(c.qualify(false,"supplier",facts)).isNotNull();
            facts.remove(ApiProviderConfig.RESPONSES_MODELS);
            facts.put("chat.models","[\"film\"]");
            assertThat(c.qualify(false,"supplier",facts)).isNull();
        }
    }

    @Test void adoptedRoutesAndInstanceScopeSurviveResizeAndRestart() throws Exception {
        var routes = mock(BuiltInWorkerHost.Routes.class);
        when(routes.observe(anyString())).thenReturn(BuiltInWorkerHost.Observation.ABSENT);
        try (var d = definitions(); var c = open(d)) {
            try (var h = host(c)) {
                h.started(routes);
                h.apply(REFERENCE,null,Map.of("id","local","revision",0L,"definitionId","gateway","definitionRevision",1L),d);
                h.apply(CREATE,null,Map.of("revision",1L,"id","p","apiProvider","local","apiKey",KEY,"maxParallel",3L));
                var update = dual(d);
                update.put("confirmation",c.expansion(update).confirmation());
                c.extend(update);
                h.apply(ADOPT,"local",Map.of("revision",2L,"definitionId","gateway","definitionRevision",2L,
                        "currentDefinitionRevision",1L),d);
                assertThat(h.view().providers().get("p").modelsByProtocol()).containsOnlyKeys("anthropic_messages");
                h.apply(CONFIGURE,"p",Map.of("revision",3L,"modelsByProtocol",Map.of(
                        "anthropic_messages",List.of("flash"),"openai_responses",List.of("pro"))));
                h.apply(CONFIGURE,"p",Map.of("revision",4L,"maxParallel",5L));
            }
            try (var restored = host(c)) {
                var instance = restored.view().providers().get("p");
                assertThat(instance.maxParallel()).isEqualTo(5);
                assertThat(instance.credentialConfigured()).isTrue();
                assertThat(instance.modelsByProtocol()).containsExactlyInAnyOrderEntriesOf(Map.of(
                        "anthropic_messages",List.of("flash"),"openai_responses",List.of("pro")));
                assertThat(pg().count("instance_credentials")).isOne();
            }
        }
    }

    @Test void immutableRouteAndRetirementSurviveRestart() throws Exception {
        var routes = mock(BuiltInWorkerHost.Routes.class);
        when(routes.observe(anyString())).thenReturn(BuiltInWorkerHost.Observation.ABSENT);
        try (var d = definitions(); var access = open(d)) {
            assertThat(d.read().makersLocked()).isTrue();
            var request = Map.<String,Object>of("revision",1L,"id","p1","apiProvider","first","models",List.of("flash"),
                    "maxParallel",1000L,"apiKey",KEY,"usageType","subscription");
            try (var h = host(access)) {
                h.started(routes);
                h.apply(REFERENCE,null,Map.of("id","first","revision",0L,"definitionId","gateway","definitionRevision",1L),d);
                h.apply(CREATE,null,request);
                assertThatThrownBy(()->update(d, Map.of("flash","other"))).hasMessageContaining("append_only");
                assertThatThrownBy(()->update(d, Map.of("pro","vendor/p"))).hasMessageContaining("append_only");
                update(d, SECOND);
                assertThatThrownBy(()->h.apply(ADOPT,"first",Map.of("revision",2L),d)).hasMessageContaining("immutable");
                for (var field : List.of("models","apiProvider","usageType"))
                    assertThatThrownBy(()->h.apply(CONFIGURE,"p1",Map.of("revision",2L,field,"other","maxParallel",2L)))
                            .hasMessageContaining("immutable");
                h.apply(CONFIGURE,"p1",Map.of("revision",2L,"maxParallel",200L));
                h.apply(CONFIGURE,"p1",Map.of("revision",3L,"apiKey",KEY+"-rotated"));
                var first = h.view().providers().get("p1");
                assertThat(first.models()).containsExactly("flash");
                assertThat(first.maxParallel()).isEqualTo(200);
                assertThat(first.enabled()).isFalse();
                assertThat(h.view().apiProviders().get("first").definitionRevision()).isEqualTo(1);
                var retire = Map.<String,Object>of("revision",4L,"confirmation","p1");
                assertThatThrownBy(() -> h.apply(REMOVE_CHANNEL,"first",Map.of("revision",4L,"confirmation","first")))
                        .hasMessageContaining("channel_not_empty");
                when(routes.observe(anyString())).thenReturn(new BuiltInWorkerHost.Observation(0,1,true));
                assertThatThrownBy(()->h.apply(RETIRE,"p1",retire)).hasMessageContaining("busy");
                when(routes.observe(anyString())).thenReturn(BuiltInWorkerHost.Observation.ABSENT);
                assertThatThrownBy(()->h.apply(RETIRE,"p1",Map.of("revision",4L,"confirmation","p2")))
                        .isInstanceOf(IllegalArgumentException.class);
                h.apply(RETIRE,"p1",retire);
                assertThat(h.view().providers()).isEmpty();
                assertThatThrownBy(()->h.apply(RETIRE,"p1",retire)).hasMessageContaining("revision_conflict");
            }
            assertThat(pg().count("instance_credentials")).isZero();
            assertThat(pg().count("retired_instances")).isOne();
            try (var h = host(access)) {
                h.started(routes);
                assertThat(h.view().retiredIds()).containsExactly("p1");
                var next = new HashMap<>(request);
                next.put("revision",5L);
                assertThatThrownBy(()->h.apply(CREATE,null,next)).hasMessageContaining("retired");
                h.apply(REFERENCE,null,Map.of("id","latest","revision",5L,"definitionId","gateway","definitionRevision",2L),d);
                next.put("revision",6L);
                next.put("id","p2");
                next.put("apiProvider","latest");
                next.put("models",List.of("flash","pro"));
                next.put("maxParallel",15000L);
                h.apply(CREATE,null,next);
                assertThat(h.view().providers()).containsOnlyKeys("p2");
                assertThatThrownBy(() -> h.apply(REMOVE_CHANNEL,"first",Map.of("revision",6L,"confirmation","first")))
                        .hasMessageContaining("revision_conflict");
                h.apply(REMOVE_CHANNEL,"first",Map.of("revision",7L,"confirmation","first"));
                assertThat(h.view().apiProviders()).containsOnlyKeys("latest");
                assertThat(d.read().apiProviders()).containsKey("gateway");
                verify(routes,never()).install(any(),any());
            }
            try (var h = host(access)) {
                h.started(routes);
                assertThat(h.view().apiProviders()).containsOnlyKeys("latest");
                assertThat(h.view().providers()).containsOnlyKeys("p2");
                assertThat(h.view().retiredIds()).contains("p1");
            }
        }
    }

    @Test void priorApprovalsStayVisibleButDoNotAuthorizeStrictRoutes() throws Exception {
        when(users.canSupply("supplier")).thenReturn(true);
        try (var d = definitions()) {
            pg().database.inTransaction(c -> LlmRows.update(c,
                    "INSERT INTO llm.remote_approvals VALUES('supplier','lab','local','gateway',NULL)"));
            var ch = new ApiProviderConfig("local", URI.create(ADDRESS), "bearer", FIRST, "gateway", 1L);
            var upstream = new MessagesProvider(List.of("flash"), ch, KEY, "lab", "p1", "subscription");
            try (var strict = open(d)) {
                assertThat(strict.approvals().approvals().getFirst().review()).isNull();
                assertThat(strict.qualify(false, "supplier", upstream.properties("replica", 1))).isNull();
            }
        }
    }

    @Test void reviewUsesExactDestinationAndSortedCompleteMapping() {
        var original = new ApiProviderConfig("local", URI.create(ADDRESS), "bearer", SECOND, "gateway", 2L);
        var order = new LinkedHashMap<String, String>();
        order.put("pro", "vendor/p");
        order.put("flash", "vendor/f");
        var other = URI.create(ADDRESS.replace("private", "other"));
        assertThat(original.review.fingerprint())
                .isEqualTo(new ApiProviderConfig("elsewhere", URI.create(ADDRESS), "bearer", order, "gateway", 2L).review.fingerprint())
                .isNotEqualTo(new ApiProviderConfig("local", other, "bearer", SECOND, "gateway", 2L).review.fingerprint())
                .isNotEqualTo(new ApiProviderConfig("local", URI.create(ADDRESS), "x-api-key", SECOND, "gateway", 2L).review.fingerprint())
                .isNotEqualTo(new ApiProviderConfig("local", URI.create(ADDRESS), "bearer", FIRST, "gateway", 2L).review.fingerprint());
    }

    @Test void fingerprintIsChannelScopedAndWithdrawalFencesOldGrant() throws Exception {
        when(users.canSupply("supplier")).thenReturn(true);
        var ch = new ApiProviderConfig("local",URI.create(ADDRESS),"bearer",FIRST,"gateway",1L);
        var upstream = new MessagesProvider(List.of("flash"),ch,KEY,"lab","p1","subscription");
        var facts = new HashMap<>(upstream.properties("replica",1));
        assertThat(upstream.withKey("rotated").properties("replica",2).get(ChannelReview.PROPERTY))
                .isSameAs(facts.get(ChannelReview.PROPERTY));
        var json = new Gson().toJson(ch.review);
        assertThat(json).doesNotContain(ADDRESS,KEY);
        var body = new HashMap<String,Object>(Map.of("revision",0L,"hostKey","lab","apiProvider","local",
                "definitionId","gateway","providerUserId","supplier"));
        try (var d = definitions()) {
            try (var c = open(d)) {
                assertThatThrownBy(()->c.approve(body,false)).isInstanceOf(IllegalArgumentException.class);
                body.put("review", ProviderConfig.object(json.replace("vendor/f","vendor/wrong")));
                assertThatThrownBy(()->c.approve(body,false)).hasMessageContaining("invalid_review");
                body.put("review",ProviderConfig.object(json));
                c.approve(body,false);
                assertThat(c.qualify(false,null,facts)).isNull();
                assertThat(c.qualify(false,"other",facts)).isNull();
                var id = PersonalTestAccess.assign(c, users, "user", "gateway", List.of("flash"));
                var selection = c.new Selection("user",c.scope("user",id),"flash");
                var grant = c.qualify(false,"supplier",facts);
                assertThat(selection.accepts(grant)).isTrue();
                update(d, SECOND);
                assertThat(selection.accepts(grant)).isTrue();
                for (var field : List.of("llm.hostKey","llm.apiProvider","llm.definitionId","llm.definitionRevision",
                        ChannelReview.PROPERTY,"chat.models")) {
                    var wrong = new HashMap<>(facts);
                    wrong.put(field,field.equals("chat.models") ? "[\"pro\"]" : "wrong");
                    assertThat(c.qualify(false,"supplier",wrong)).isNull();
                }
                body.remove("review");
                body.put("revision",1L);
                c.approve(body,true);
                body.put("review",ProviderConfig.object(json));
                body.put("revision",2L);
                c.approve(body,false);
                assertThat(selection.accepts(grant)).isFalse();
            }
            try (var c = open(d)) {
                var guard = c.new Selection("user",c.scope("user",c.keys("user").getFirst().keyId()),"flash");
                var route = c.qualify(false,"supplier",facts);
                assertThat(guard.accepts(route)).isTrue();
                guard.delivered(route);
                assertThat(guard.actualChannel()).isEqualTo("gateway");
                // User grants are consulted only at registration, not on each model call.
                when(users.canSupply("supplier")).thenReturn(false);
                assertThat(guard.accepts(route)).isTrue();
                c.close();
                assertThatThrownBy(c::approvals).hasMessageContaining("unavailable");
                assertThat(guard.accepts(route)).isFalse();
            }
        }
    }
}
