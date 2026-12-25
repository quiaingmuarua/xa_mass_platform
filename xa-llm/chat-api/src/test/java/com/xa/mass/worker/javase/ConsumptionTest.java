package com.xa.mass.worker.javase;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConsumptionTest {
    @TempDir Path root;
    private LlmTestDatabase fixture;
    private LlmTestDatabase pg() {
        if (fixture==null) fixture = new LlmTestDatabase(root);
        return fixture;
    }
    @org.junit.jupiter.api.AfterEach void closeDatabase() { if (fixture!=null) fixture.close(); }
    private final UserDirectory users = mock(UserDirectory.class);

    private SupplyDefinitions definitions() { return pg().definitions(); }
    private Consumption open(SupplyDefinitions definitions) {
        return pg().consumption(definitions,users);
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

    private Map<String,Object> input(Consumption c, Map<String,Object> edit) {
        var policy = c.policy();
        var input = new java.util.HashMap<>(edit);
        input.put("revision", policy.revision());
        input.put("definitionRevision", policy.definitionRevision());
        return input;
    }

    private Consumption.Review apply(Consumption c, Map<String,Object> edit) {
        var body = input(c, edit);
        var review = c.change(body, false);
        body.put("confirmation", review.confirmation());
        return c.change(body, true);
    }

    private Map<String,Object> draft(String id, String channel, long revision, boolean enabled, List<String> models) {
        var selected = new java.util.ArrayList<>(models);
        if (channel.equals("gateway")) selected.add("code");
        var channels = new java.util.HashMap<String,Object>();
        channels.put(channel,Map.of("scope","selected","models",selected));
        if (!channel.equals("gateway")) channels.put("gateway",Map.of("scope","selected","models",List.of("code")));
        return Map.of("group", Map.of("id",id,"name",id,"description","","enabled",enabled,
                "recommended",false,"revision",revision, "channels",channels,"defaults",Map.of()));
    }

    private Consumption.Issued issue(Consumption c, Map<String,Object> form) {
        return c.issue("alice",null,Map.of("name",form.get("name"),"authorization",c.access("alice").authorization(),
                "assignments",Map.of("one","direct","two","gateway")));
    }

    private void assign(Consumption c, String channel) {
        if (!channel.isEmpty() && c.policy().groups().stream().noneMatch(g -> g.id().equals(channel)))
            apply(c,draft(channel, channel, 0L, true, List.of("flash")));
        apply(c, Map.of("userId","alice","groupId",channel));
    }

    @Test void deleteGroupRequiresOnlyEmptyMembershipAndCurrentReview() {
        try (var defs = definitions(); var c = open(defs)) {
            configure(defs);
            var initial = draft("direct","direct",0L,true,List.of("flash"));
            var recommended = new java.util.HashMap<Object,Object>((Map<?,?>) initial.get("group"));
            recommended.put("recommended",true);
            apply(c,Map.of("group", recommended));
            var delete = Map.<String,Object>of("deleteGroupId","direct");
            var reviewed = input(c,delete);
            reviewed.put("confirmation",c.change(reviewed,false).confirmation());
            assign(c,"direct");
            assertThatThrownBy(() -> c.change(reviewed,true)).hasMessageContaining("revision_conflict");
            assertThatThrownBy(() -> c.change(input(c,delete),false)).hasMessageContaining("group_not_empty");
            assertThat(c.access("alice").enabled()).isTrue();
            assign(c,"");
            assertThatThrownBy(() -> c.change(input(c,delete),true)).hasMessageContaining("revision_conflict");
            assertThat(apply(c,delete).recommended()).isEmpty();
            apply(c,draft("spare","direct",0L,false,List.of("flash")));
            apply(c,Map.of("deleteGroupId","spare"));
            assertThat(c.policy().groups()).isEmpty();
        }
        try (var defs = definitions(); var c = open(defs)) {
            assertThat(c.policy().groups()).isEmpty();
            assertThat(c.policy().recommended()).isEmpty();
            assertThat(defs.read().apiProviders()).containsKeys("direct","gateway");
        }
    }

    @Test void deleteUnusedModelClearsAliasesAndDefaultButPreservesRoutesAcrossRestart() {
        var kind = SupplyDefinitions.Kind.MODEL;
        try (var defs = definitions()) {
            configure(defs);
            var added = defs.change(kind,Map.of("operation","create","id","vendor/unused","modelProvider","one",
                    "aliases",List.of("alias"),"defaultModel",true,"revision",defs.read().revision()));
            assertThatThrownBy(() -> defs.change(kind, Map.of("revision",added.revision(),"operation","delete",
                    "id","flash"))).hasMessageContaining("model_in_channel");
            var mapped = defs.desktop("one",Map.of("revision",added.revision(),"enabled",false,
                    "models",Map.of("compat","vendor/unused")));
            assertThatThrownBy(() -> defs.change(kind,Map.of("revision",mapped.revision(),"operation","delete",
                    "id","vendor/unused"))).hasMessageContaining("model_in_desktop");
            var cleared = defs.desktop("one",Map.of("revision",mapped.revision(),"enabled",false,
                    "models",Map.of(),"confirmChange",true));
            assertThatThrownBy(() -> defs.change(kind,Map.of("revision",added.revision(),"operation","delete",
                    "id","vendor/unused"))).hasMessageContaining("revision_conflict");
            defs.change(kind,Map.of("revision",cleared.revision(),"operation","delete","id","vendor/unused"));
            assertThat(defs.catalog().names()).doesNotContainKeys("vendor/unused","alias");
        }
        try (var defs = definitions()) {
            assertThat(defs.read().defaultModel()).isEmpty();
            assertThat(defs.catalog().names()).doesNotContainKeys("vendor/unused","alias").containsKey("flash");
        }
    }

    @Test void ownershipIntersectionOverlappingChannelsAndRestart() throws Exception {
        String token, id;
        try (var defs = definitions(); var c = open(defs)) {
            configure(defs);
            var form = Map.<String,Object>of("name","Coding");
            assertThat(c.access("alice").channels()).isEmpty();
            assertThatThrownBy(() -> issue(c,form)).isInstanceOf(Failure.class);
            assign(c,"direct");
            assertThat(c.access("alice").channels().get("gateway").models()).containsOnlyKeys("code");
            var issued = issue(c,form);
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
            var update = Map.<String,Object>of("revision",1L,"name","Shared");
            assertThat(c.issue("alice", id, update).token()).isNull();
            assertThatThrownBy(() -> c.issue("alice", id, update)).isInstanceOf(Failure.class);
            assertThat(c.scope("alice", id).channel("pro")).isNull();
            assign(c,"");
            assertThat(c.scope("alice", id).channel("flash")).isNull();
        }
        try (var defs = definitions()) {
            assertThatThrownBy(() -> defs.change(SupplyDefinitions.Kind.MODEL, Map.of("id","flash",
                    "revision",defs.read().revision(),"operation","update","modelProvider","two")))
                    .isInstanceOf(Failure.class).hasMessageContaining("model_provider_locked");
            try (var c = open(defs)) {
                assertThat(c.resolve(token).keyId()).isEqualTo(id);
                assign(c,"gateway");
                assertThat(c.scope("alice", id).channel("flash")).isNull();
                c.close();
                assertThatThrownBy(() -> c.keys("alice")).isInstanceOf(Failure.class);
                assertThatThrownBy(() -> c.resolve(token)).isInstanceOf(IllegalStateException.class);
            }
        }
    }

    @Test void verifiedOwnerHostAndLocalNameFenceOldRemoteRoutes() {
        try (var defs = definitions(); var c = open(defs)) {
            configure(defs);
            assign(c,"direct");
            var key = issue(c,Map.of("name","First")).key();
            var select = c.new Selection("alice",c.scope("alice",key.keyId()),"flash");
            var channel = new ApiProviderConfig("shared", java.net.URI.create("http://127.0.0.1:8080/v1/messages"),
                    "none", Map.of("flash", "flash", "pro", "pro"), "direct", 1L, true);
            var facts = new MessagesProvider(List.of("flash"), channel, null, "lab", "seat", null).properties("w",1);
            assertThat(c.qualify(false,"supplier",facts)).isNull();
            var approval = new java.util.HashMap<String,Object>(Map.of("providerUserId","supplier",
                    "hostKey","lab","apiProvider","shared","definitionId","direct","revision",0L));
            var review = ProviderConfig.object(new com.google.gson.Gson().toJson(channel.review));
            approval.put("review", review);
            c.approve(approval,false);
            assertThat(c.qualify(false,null,facts)).isNull();
            assertThat(c.qualify(false,"other",facts)).isNull();
            var remote = c.qualify(false,"supplier",facts);
            assertThat(select.accepts(remote)).isTrue();
            assertThat(select.actualChannel()).isNull();
            select.delivered(remote);
            assertThat(select.actualChannel()).isEqualTo("direct");
            approval.put("revision",1L);
            approval.remove("review");
            c.approve(approval,true);
            assertThat(select.accepts(remote)).isFalse();
            approval.put("review",review);
            approval.put("revision",2L);
            c.approve(approval,false);
            assertThat(select.accepts(remote)).isFalse();
            assertThat(select.accepts(c.qualify(false,"supplier",facts))).isTrue();
            assign(c,"gateway");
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
            assign(c,"direct");
            var input = Map.<String,Object>of("name","Editor");
            var first = issue(c,input);
            var second = issue(c,input);
            String id = first.key().keyId();
            lost = first.token();
            retained = second.token();
            var selection = c.new Selection("alice", c.scope("alice",id), "flash");
            var route = c.qualify(true,null,Map.of("llm.definitionId","direct", ChannelReview.PROPERTY,"local",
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
            assertThatThrownBy(() -> c.issue("alice",id,Map.of("revision",1L,"name","revive"))).hasMessageContaining("key_required");
        }
        try (var definitions = definitions(); var c = open(definitions)) {
            assign(c,"");
            assign(c,"direct");
            assertThat(c.resolve(lost)).isNull();
            assertThat(c.resolve(retained)).isNotNull();
        }
    }

    @Test void desktopMappingOrderOwnershipAndConfirmationSurviveRestart() {
        try (var defs = definitions()) {
            configure(defs);
            assertThat(defs.read().schemaVersion()).isEqualTo(3);
            var models = new java.util.LinkedHashMap<String,String>();
            models.put("z","flash");
            models.put("a","pro");
            models.put("also-flash","flash");
            var before = defs.read().revision();
            var next = defs.desktop("one",Map.of("revision",before,"enabled",true,"models",models));
            assertThat(next.schemaVersion()).isEqualTo(3);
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
            assertThat(after.schemaVersion()).isEqualTo(3);
            assertThat(after.desktopMappings().get("one").models().keySet()).containsExactly("z","a","also-flash");
            assertThat(after.desktopMappings().get("two").models().get("z")).isEqualTo("code");
            var disabled = defs.desktop("one",Map.of("revision",after.revision(),"enabled",false,
                    "confirmChange",true,"models",Map.of("z","pro")));
            assertThat(disabled.desktopMappings().get("one").enabled()).isFalse();
            assertThat(defs.desktop("one",Map.of("revision",disabled.revision(),"enabled",false,
                    "confirmChange",true,"models",Map.of())).desktopMappings()).containsOnlyKeys("two");
            assertThat(c.access("alice").channels()).isEmpty();
        }
    }

    @Test void exactSubsetReviewAndRouteChangesFencePendingDelivery() {
        try (var defs = definitions(); var c = open(defs)) {
            configure(defs);
            assign(c,"direct");
            var key = issue(c,Map.of("name","K")).key();
            assertThatThrownBy(() -> c.issue("alice",null,Map.of("name","K","authorization",c.access("alice").authorization(),"assignments",Map.of("one","gateway"))))
                    .isInstanceOf(Failure.class);
            var scope = c.scope("alice",key.keyId());
            assertThat(scope.channel("pro")).isNull();
            assertThat(c.allowedModels("alice",defs.routing())).containsExactlyInAnyOrder("flash","code");
            assertThatThrownBy(() -> apply(c,draft("direct","gateway",1,true,List.of("flash","pro"))))
                    .hasMessageContaining("invalid_group_mapping");
            var pending = c.new Selection("alice",scope,"flash");
            var update = draft("direct","gateway",1,true,List.of("flash","hidden","future"));
            var body = input(c,update);
            var review = c.change(body,false);
            assertThat(review.users()).containsExactly("alice");
            assertThat(review.keys()).isOne();
            assertThat(c.scope("alice",key.keyId()).channel("flash")).isEqualTo("direct");
            assertThatThrownBy(()->c.change(body,true)).hasMessageContaining("revision_conflict");
            body.put("confirmation",review.confirmation());
            issue(c,Map.of("name","other"));
            assertThatThrownBy(()->c.change(body,true)).hasMessageContaining("revision_conflict");
            apply(c,update);
            assertThatThrownBy(pending::requireActive).hasMessageContaining("channel_denied");
            for (String id : List.of("direct","gateway"))
                assertThat(pending.accepts(c.qualify(true,null,Map.of("llm.definitionId",id,
                        "llm.definitionRevision","1","chat.models","[\"flash\"]")))).isFalse();
            assertThat(c.keys("alice")).allMatch(k->c.scope("alice",k.keyId()).channel("flash")==null && k.unavailable().contains("one"));
            assertThat(c.access("alice").channels().get("gateway").models()).containsOnlyKeys("flash","code","hidden","future");
            c.issue("alice",key.keyId(),Map.of("name","K","revision",2L,"authorization",c.access("alice").authorization(),"assignments",Map.of("one","gateway")));
            apply(c,draft("direct","gateway",2,false,List.of("flash")));
            assertThat(c.allowedModels("alice",defs.routing())).isEmpty();
            assertThat(c.access("alice").enabled()).isFalse();
            assertThat(c.keyAccess("alice")).allMatch(k -> k.effectiveAssignments().isEmpty());
            apply(c,draft("direct","gateway",3,true,List.of("flash")));
            assertThat(c.scope("alice",key.keyId()).channel("flash")).isEqualTo("gateway");
        }
    }

    @Test void multipleChannelsPerMakerAndOnlineModelRegistration() {
        try (var d = definitions(); var c = open(d)) {
            configure(d);
            var both = Map.of("direct",Map.of("scope","all"),"gateway",Map.of("scope","selected","models",List.of("flash")));
            apply(c,Map.of("group",Map.of("name","Team","id","team","revision",0L,"description","","enabled",true,
                    "recommended",false,"channels",both,"defaults",Map.of("one","direct"))));
            apply(c,Map.of("userId","alice","groupId","team"));
            var access = c.access("alice");
            assertThat(access.channels()).containsOnlyKeys("direct","gateway");
            var keys = new java.util.HashMap<String,String>();
            for (var ch : both.keySet()) {
                var key = c.issue("alice",null,Map.of("name",ch,"authorization",access.authorization(),"assignments",Map.of("one",ch)));
                keys.put(ch,key.key().keyId());
                assertThat(c.scope("alice",key.key().keyId()).channel("flash")).isEqualTo(ch);
            }
            d.change(SupplyDefinitions.Kind.MODEL,Map.of("operation","create","id","new","modelProvider","one",
                    "revision",d.read().revision(),"aliases",List.of("new-alias")));
            var append = new java.util.HashMap<String,Object>(Map.of("operation","update","id","direct","revision",d.read().revision(),
                    "displayName","Direct","addressMode","host","authentication","none",
                    "modelMapping",Map.of("flash","flash","pro","pro","new","upstream")));
            var impact = c.expansion(append);
            assertThat(impact.keys()).isOne();
            assertThat(impact.members()).isOne();
            assertThat(impact.groups()).containsExactly("Team");
            assertThat(impact.added()).containsExactly("new");
            assertThatThrownBy(() -> c.extend(append)).hasMessageContaining("revision_conflict");
            append.put("confirmation",impact.confirmation());
            c.extend(append);
            assertThat(c.catalog().names().get("new-alias").modelId()).isEqualTo("new");
            assertThat(c.scope("alice",keys.get("direct")).channel("new")).isEqualTo("direct");
            assertThat(c.scope("alice",keys.get("gateway")).channel("new")).isNull();
            assertThatThrownBy(() -> c.issue("alice",null,Map.of("name","stale","authorization",access.authorization(),
                    "assignments",Map.of("one","direct")))).hasMessageContaining("revision_conflict");
        }
    }

    @Test void delegatedEnrollmentChecksScopeBeforeCreationAndDoesNotIssueAKeyOnFailure() {
        try (var d = definitions(); var c = open(d)) {
            configure(d);
            assign(c, "direct");
            apply(c, draft("other", "gateway", 0L, true, List.of("flash")));
            var actor = mock(com.xa.mass.server.task.access.TaskCaller.class);
            when(actor.userId()).thenReturn("alice");
            when(actor.role()).thenReturn("llm-admin");
            when(users.canCreateMember(actor)).thenReturn(true);
            assertThat(c.enrollmentGroups(actor)).extracting(Consumption.EnrollmentGroup::id).containsExactly("direct");
            var stamp = c.enrollmentGroups(actor).getFirst().authorization();
            assertThatThrownBy(() -> c.enroll(actor,"bobby","Bob","other",stamp)).hasMessageContaining("group_denied");
            assertThatThrownBy(() -> c.enroll(actor,"bobby","Bob","direct","old")).hasMessageContaining("revision_conflict");
            verify(users, never()).createMember(any(),any(),any(),any(),any());
            when(users.createMember(eq(actor),eq("bobby"),eq("Bob"),any(),any())).thenAnswer(invocation -> {
                pg().database.inTransaction(invocation.getArgument(3));
                invocation.<Runnable>getArgument(4).run();
                return new UserDirectory.IssuedAccessKey("bobby","initial");
            });
            assertThat(c.enroll(actor,"bobby","Bob","direct",stamp).accessKey()).isEqualTo("initial");
            assertThat(c.access("bobby").enabled()).isTrue();
            when(users.createMember(eq(actor),eq("carol"),eq("Carol"),any(),any())).thenThrow(new IllegalStateException());
            assertThatThrownBy(() -> c.enroll(actor,"carol","Carol","direct",stamp)).isInstanceOf(IllegalStateException.class);
            assertThat(c.access("carol").enabled()).isFalse();
        }
    }

    @Test void wholeSnapshotWithdrawalOnlyInvalidatesTheSelectedChannel() throws Exception {
        var keys = new java.util.TreeMap<String, Object>();
        var members = new java.util.TreeMap<String, String>();
        for (int i = 0; i < 256; i++) {
            String owner = "user" + i;
            members.put(owner, "team");
            for (int n = 0; n < 4; n++) {
                var id = java.util.UUID.randomUUID().toString();
                var key = new Consumption.PersonalKey(id, "Client " + n, 1, "2026-12-20T00:00:00Z",
                        Map.of("one", n % 2 == 0 ? "direct" : "gateway"), java.util.Set.of());
                keys.put(id, Map.of("owner", owner, "key", key, "hash", String.format("%064x", i * 4 + n)));
            }
        }
        var all = new ModelGroups.Grant("all", java.util.Set.of());
        var team = new ModelGroups.Group("team", "Team", "", true, 1,
                Map.of("direct", all, "gateway", all), Map.of());
        var initial = new com.google.gson.Gson().toJson(Map.of("schemaVersion", 4, "revision", 0,
                "policy", new ModelGroups(Map.of("team", team), members, ""), "keys", keys,
                "remote", new Consumption.Approvals(0, List.of())));
        try (var defs = definitions()) {
            configure(defs);
            pg().database.inTransaction(connection -> {
                LlmRows.update(connection,"""
                    INSERT INTO platform.users(user_id,ordinal,role_id,display_name)
                    SELECT 'user'||n,100+n,'operator','User'||n FROM generate_series(0,255) n
                    """);
                var target = DefinitionRows.JSON.fromJson(initial,Consumption.State.class);
                ConsumptionRows.save(connection,ConsumptionRows.load(connection),target);
                return null;
            });
            try (var c = open(defs)) {
                var draft = input(c, Map.of("group", Map.of("id","team","revision",1L,"enabled",true,
                        "name","Team","description","","recommended",false,"defaults",Map.of(),
                        "channels",Map.of("gateway",Map.of("scope","all")))));
                var memory = java.lang.management.ManagementFactory.getPlatformMXBean(com.sun.management.ThreadMXBean.class);
                long before = memory == null ? -1 : memory.getCurrentThreadAllocatedBytes();
                long start = System.nanoTime();
                var review = c.change(draft, false);
                long reviewed = System.nanoTime();
                draft.put("confirmation", review.confirmation());
                c.change(draft, true);
                long written = System.nanoTime();
                long allocated = before < 0 ? -1 : memory.getCurrentThreadAllocatedBytes() - before;
                System.out.printf("1024 keys, input bytes=%d persisted keys=%d, review=%.2f ms apply=%.2f ms allocated=%d%n",
                        initial.getBytes(java.nio.charset.StandardCharsets.UTF_8).length,
                        pg().count("personal_keys"), (reviewed-start)/1e6, (written-reviewed)/1e6, allocated);
                assertThat(review.bound()).isEqualTo(256);
                assertThat(review.boundKeys()).isEqualTo(1024);
                assertThat(review.keys()).isEqualTo(512);
            }
            try (var restored = open(defs)) {
                for (String owner : members.keySet())
                    assertThat(restored.keyAccess(owner)).filteredOn(k -> !k.effectiveAssignments().isEmpty())
                            .hasSize(2).allMatch(k -> k.effectiveAssignments().equals(Map.of("one","gateway")));
            }
        }
    }

    @Test void onlyActiveKeysOccupyThePerOwnerLimit() {
        try (var definitions = definitions(); var c = open(definitions)) {
            configure(definitions);
            assign(c,"direct");
            var form = Map.<String,Object>of("name","Test");
            var first = issue(c,form);
            for (int n=1; n<32; n++) issue(c,form);
            assertThatThrownBy(() -> issue(c,form)).hasMessageContaining("key_limit");
            c.revoke("alice",first.key().keyId(),Map.of("revision",1L));
            assertThat(issue(c,form).key().keyId()).isNotEqualTo(first.key().keyId());
            assertThat(c.keys("alice")).hasSize(32);
        }
    }
}
