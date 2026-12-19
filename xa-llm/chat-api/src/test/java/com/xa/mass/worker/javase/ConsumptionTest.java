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
    @Test void exactDesktopMethodsAndNoCredentialEscapes() {
        try (var definitions = definitions(); var c = open(definitions)) {
            String root = "/api/v1/llm/desktop/";
            assertThat(c.admits("POST", root+"maker-1/v1/messages")).isTrue();
            assertThat(c.admits("GET", root+"Maker_B/v1/models")).isTrue();
            for (var id : List.of("", "x/y", "..", "x%2fy", "%41", "x;y", "x.y", "x".repeat(65))) {
                assertThat(c.admits("POST", root+id+"/v1/messages")).isFalse();
                assertThat(c.admits("GET", root+id+"/v1/models")).isFalse();
            }
            assertThat(c.admits("POST", root+"one/v1/models")).isFalse();
            assertThat(c.admits("GET", root+"one/v1/messages")).isFalse();
            assertThat(c.admits("GET", root+"one/v1/models/")).isFalse();
            assertThat(c.admits("POST", "/api/v1/llm/keys/ref/revoke")).isFalse();
        }
    }

    @Test void revocationFencesPendingPrivateDeliveryAndSurvivesRestart() {
        String lost, retained;
        try (var definitions = definitions(); var c = open(definitions)) {
            configure(definitions);
            c.grant("alice", Map.of("revision",0L,"channels",List.of("direct")));
            var input = Map.<String,Object>of("name","Editor","assignments",Map.of("one","direct"));
            var first = c.issue("alice",null,input);
            var second = c.issue("alice",null,input);
            String id = first.key().keyId();
            lost = first.token();
            retained = second.token();
            var selection = c.new Selection("alice", c.scope("alice",id), "flash");
            var route = c.qualify(true,null,Map.of("llm.definitionId","direct",
                    "llm.definitionRevision","1","chat.models","[\"flash\"]"));
            assertThat(selection.accepts(route)).isTrue();
            assertThatThrownBy(() -> c.revoke("bobby",id,Map.of("revision",1L))).hasMessageContaining("key_required");
            assertThatThrownBy(() -> c.revoke("alice",id,Map.of("revision",2L))).hasMessageContaining("revision_conflict");
            assertThat(c.resolve(first.token())).isNotNull();
            c.revoke("alice",id,Map.of("revision",1L));
            assertThat(selection.accepts(route)).isFalse();
            assertThatThrownBy(selection::requireActive).hasMessageContaining("channel_denied");
            assertThat(c.resolve(lost)).isNull();
            assertThat(c.keys("alice")).containsExactly(second.key());
            assertThatThrownBy(() -> c.issue("alice",id,Map.of("revision",1L,"name","revive",
                    "assignments",Map.of("one","direct")))).hasMessageContaining("key_required");
        }
        try (var definitions = definitions(); var c = open(definitions)) {
            c.grant("alice",Map.of("revision",1L,"channels",List.of()));
            c.grant("alice",Map.of("revision",2L,"channels",List.of("direct")));
            assertThat(c.resolve(lost)).isNull();
            assertThat(c.resolve(retained)).isNotNull();
        }
    }

    @Test void v1MigrationIsExplicitAndDesktopMappingOrderOwnershipAndConfirmationSurviveRestart() {
        try (var defs = definitions()) {
            configure(defs);
            assertThat(defs.read().schemaVersion()).isEqualTo(1);
            var models = new java.util.LinkedHashMap<String,String>();
            models.put("z","flash");
            models.put("a","pro");
            models.put("also-flash","flash");
            var before = defs.read().revision();
            var next = defs.desktop("one",Map.of("revision",before,"enabled",true,"models",models));
            assertThat(next.schemaVersion()).isEqualTo(2);
            assertThatThrownBy(() -> defs.desktop("one",Map.of("revision",before,"enabled",false,
                    "models",models,"confirmChange",true))).hasMessageContaining("revision_conflict");
            for (var target : List.of("code","alias","missing")) {
                assertThatThrownBy(() -> defs.desktop("one",Map.of("revision",next.revision(),"enabled",true,
                        "models",Map.of("a",target),"confirmChange",true))).isInstanceOf(IllegalArgumentException.class);
            }
            assertThatThrownBy(() -> defs.desktop("one",Map.of("revision",next.revision(),"enabled",false,
                    "models",models))).hasMessageContaining("confirm_desktop_change");
            assertThatThrownBy(() -> defs.desktop("one",Map.of("revision",next.revision(),"enabled",true,
                    "models",Map.of("z","pro")))).hasMessageContaining("confirm_desktop_change");
            assertThatThrownBy(() -> defs.change(SupplyDefinitions.Kind.MODEL,Map.of("revision",next.revision(),
                    "operation","update","id","flash","modelProvider","two"))).isInstanceOf(IllegalArgumentException.class);
            assertThat(defs.read()).isEqualTo(next);
            defs.desktop("two",Map.of("revision",next.revision(),"enabled",true,"models",Map.of("z","code")));
        }
        try (var defs = definitions(); var c = open(defs)) {
            var after = defs.read();
            assertThat(after.schemaVersion()).isEqualTo(2);
            assertThat(after.desktopMappings().get("one").models().keySet()).containsExactly("z","a","also-flash");
            assertThat(after.desktopMappings().get("two").models().get("z")).isEqualTo("code");
            var disabled = defs.desktop("one",Map.of("revision",after.revision(),"enabled",false,
                    "confirmChange",true,"models",Map.of("z","pro")));
            assertThat(disabled.desktopMappings().get("one").enabled()).isFalse();
            assertThat(defs.desktop("one",Map.of("revision",disabled.revision(),"enabled",false,
                    "confirmChange",true,"models",Map.of())).desktopMappings()).containsOnlyKeys("two");
            assertThat(c.channels("alice")).isEmpty();
        }
    }

    @Test void onlyActiveKeysOccupyThePerOwnerLimit() {
        try (var definitions = definitions(); var c = open(definitions)) {
            configure(definitions);
            c.grant("alice", Map.of("revision",0L,"channels",List.of("direct")));
            var form = Map.<String,Object>of("name","Test","assignments",Map.of("one","direct"));
            var first = c.issue("alice",null,form);
            for (int n=1; n<32; n++) c.issue("alice",null,form);
            assertThatThrownBy(() -> c.issue("alice",null,form)).hasMessageContaining("key_limit");
            c.revoke("alice",first.key().keyId(),Map.of("revision",1L));
            assertThat(c.issue("alice",null,form).key().keyId()).isNotEqualTo(first.key().keyId());
            assertThat(c.keys("alice")).hasSize(32);
        }
    }
}
