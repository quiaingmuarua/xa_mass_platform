package com.xa.mass.worker.javase;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.shortsse.ChatResources;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConsumptionTest {
    @TempDir Path root;
    private final ChatResources resources = ChatResources.declare("flash", List.of(
            new ChatResources.Declaration("flash", null, false, List.of("alias")),
            new ChatResources.Declaration("pro", null, false, null),
            new ChatResources.Declaration("code", null, true, null),
            new ChatResources.Declaration("hidden", List.of("bobby"), false, null)), 32, 64, 60000);
    private final UserDirectory users = mock(UserDirectory.class);

    private SupplyDefinitions definitions() { return new SupplyDefinitions(resources, root.resolve("definitions")); }
    private Consumption open(SupplyDefinitions definitions) {
        return new Consumption(root.resolve("keys"), definitions, resources, () -> users);
    }

    private void configure(SupplyDefinitions defs) {
        when(users.containsUser("alice")).thenReturn(true);
        when(users.activeProvider("supplier")).thenReturn(true);
        for (String id : List.of("one", "two"))
            defs.change(SupplyDefinitions.Kind.MAKER, Map.of("operation","create","id",id,
                    "displayName",id,"revision",defs.read().revision()));
        for (String id : List.of("flash","pro","code","hidden","future"))
            defs.change(SupplyDefinitions.Kind.MODEL, Map.of("operation","create","id",id,
                    "modelProvider",id.equals("code") ? "two" : "one","revision",defs.read().revision()));
        for (String id : List.of("direct","gateway"))
            defs.change(SupplyDefinitions.Kind.CHANNEL, Map.of("operation","create","id",id,
                    "revision",defs.read().revision(),"displayName",id,"addressMode","host","authentication","none",
                    "modelMapping",id.equals("direct") ? Map.of("flash","flash","pro","pro") :
                            Map.of("flash","vendor/flash","code","code","future","future","hidden","hidden")));
    }

    @Test void ownershipIntersectionOverlappingChannelsAndRestart() throws Exception {
        String token, id;
        try (var defs = definitions(); var c = open(defs)) {
            configure(defs);
            var form = Map.<String,Object>of("name","Coding","assignments",Map.of("one","direct","two","gateway"));
            assertThat(c.channels("alice")).isEmpty();
            assertThatThrownBy(() -> c.issue("alice", null, form)).isInstanceOf(Failure.class);
            c.grant("alice", Map.of("revision",0L,"channels",List.of("direct","gateway")));
            assertThat(c.channels("alice").get("gateway").models()).containsOnlyKeys("flash","code");
            var issued = c.issue("alice", null, form);
            token = issued.token();
            id = issued.key().keyId();
            assertThat(token).matches("xllm_[a-zA-Z0-9_-]{43}");
            assertThat(issued.toString()).doesNotContain(token);
            assertThat(c.resolve(token).userId()).isEqualTo("alice");
            assertThat(c.resolve(token+"x")).isNull();
            assertThat(c.admits("GET","/api/v1/llm/v1/models")).isTrue();
            assertThat(c.admits("POST","/api/v1/llm/v1/messages")).isTrue();
            for (var path : List.of("/keys", "/catalog", "/usage", "/playground/messages", "/supply", "/v1/messages/"))
                assertThat(c.admits("POST","/api/v1/llm"+path)).isFalse();
            assertThatThrownBy(() -> ManagedBuiltInChatHost.parse("""
                    {"assignments":{"one":"direct","one":"gateway"}}
                    """)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> c.scope("bobby", issued.key().keyId())).isInstanceOf(Failure.class);
            assertThat(c.scope("alice", id).channel("flash")).isEqualTo("direct");
            assertThat(c.scope("alice", id).channel("code")).isEqualTo("gateway");
            assertThat(c.scope("alice", id).channel("alias")).isNull();
            var update = Map.<String,Object>of("revision",1L,"name","Shared","assignments",Map.of("one","gateway","two","gateway"));
            assertThat(c.issue("alice", id, update).token()).isNull();
            assertThatThrownBy(() -> c.issue("alice", id, update)).isInstanceOf(Failure.class);
            assertThat(c.scope("alice", id).channel("pro")).isNull();
            c.grant("alice",Map.of("revision",1L,"channels",List.of()));
            assertThat(c.scope("alice", id).channel("flash")).isNull();
        }
        try (var defs = definitions()) {
            assertThatThrownBy(() -> defs.change(SupplyDefinitions.Kind.MODEL, Map.of("id","flash",
                    "revision",defs.read().revision(),"operation","update","modelProvider","two")))
                    .isInstanceOf(Failure.class).hasMessageContaining("model_provider_locked");
            try (var c = open(defs)) {
                assertThat(c.resolve(token).keyId()).isEqualTo(id);
                c.grant("alice",Map.of("revision",2L,"channels",List.of("gateway")));
                assertThat(c.scope("alice", id).channel("flash")).isEqualTo("gateway");
                Files.delete(root.resolve("keys/consumption.enc"));
                assertThatThrownBy(() -> c.keys("alice")).isInstanceOf(Failure.class);
                assertThatThrownBy(() -> c.resolve(token)).isInstanceOf(IllegalStateException.class);
            }
        }
    }

    @Test void verifiedOwnerHostAndLocalNameFenceOldRemoteRoutes() {
        try (var defs = definitions(); var c = open(defs)) {
            configure(defs);
            c.grant("alice",Map.of("revision",0L,"channels",List.of("direct","gateway")));
            var key = c.issue("alice",null,Map.of("name","First","assignments",Map.of("one","direct"))).key();
            var select = c.new Selection("alice",c.scope("alice",key.keyId()),"flash");
            var facts = Map.of("llm.hostKey","lab","llm.apiProvider","shared","llm.definitionId","direct",
                    "llm.definitionRevision","1","chat.models","[\"flash\"]");
            assertThat(c.qualify(false,"supplier",facts)).isNull();
            var approval = new java.util.HashMap<String,Object>(Map.of("providerUserId","supplier",
                    "hostKey","lab","apiProvider","shared","definitionId","direct","revision",0L));
            c.approve(approval,false);
            assertThat(c.qualify(false,null,facts)).isNull();
            assertThat(c.qualify(false,"other",facts)).isNull();
            var remote = c.qualify(false,"supplier",facts);
            assertThat(select.accepts(remote)).isTrue();
            assertThat(select.actualChannel()).isNull();
            select.delivered(remote);
            assertThat(select.actualChannel()).isEqualTo("direct");
            approval.put("revision",1L);
            c.approve(approval,true);
            assertThat(select.accepts(remote)).isFalse();
            approval.put("revision",2L);
            c.approve(approval,false);
            assertThat(select.accepts(remote)).isFalse();
            assertThat(select.accepts(c.qualify(false,"supplier",facts))).isTrue();
            c.grant("alice",Map.of("revision",1L,"channels",List.of("gateway")));
            assertThat(select.accepts(c.qualify(true,null,facts))).isFalse();
        }
    }
}
