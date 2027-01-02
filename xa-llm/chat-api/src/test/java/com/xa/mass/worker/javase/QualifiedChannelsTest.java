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
            assertThat(restored.read().apiProviders().get("responses").protocol()).isEqualTo("openai_responses");
            assertThat(restored.read().apiProviders().get("gateway").protocol()).isEqualTo("anthropic_messages");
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
