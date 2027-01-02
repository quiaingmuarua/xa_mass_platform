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
        when(users.findUser("alice")).thenReturn(new UserDirectory.UserView("alice","Alice","member",
                List.of("chat"),false,List.of(),false,false,true,List.of("github"),List.of("chat.use")));
        when(users.allowed("alice","chat.use","chat")).thenReturn(true);
        when(users.canSupply("supplier")).thenReturn(true);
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

    private Map<String,Object> priced(String id, long revision, Object direct, Object gateway) {
        var channels = new java.util.HashMap<String,Object>();
        if (direct != null) channels.put("direct", Map.of("scope","selected","models",List.of("flash"),"multiplier",direct));
        channels.put("gateway", Map.of("scope","all","multiplier",gateway));
        return Map.of("group", Map.of("id",id,"name",id,"description","","enabled",true,"recommended",false,
                "revision",revision,"channels",channels,"defaults",Map.of("one","gateway")));
    }

    private Map<String,String> writtenRows() throws Exception {
        return pg().database.inTransaction(c -> {
            var rows = new java.util.TreeMap<String,String>();
            for (String table : List.of("user_groups","group_channels","group_channel_models","group_defaults",
                    "personal_keys","key_assignments","key_spend","group_members")) {
                try (var s = c.createStatement(); var r = s.executeQuery("SELECT xmin,ctid,"+
                        (table.equals("group_channels") ? "provider" : "''")+" FROM llm."+table)) {
                    while (r.next()) rows.put(table+r.getString(3)+r.getString(2),r.getString(1));
                }
            }
            return rows;
        });
    }

    @Test void profileChangesKeepExistingGrantsAndPendingKeyFormsValid() {
        try (var defs = definitions(); var c = open(defs)) {
            configure(defs);
            assign(c,"direct");
            var key = issue(c,Map.of("name","active")).key();
            var pending = c.access("alice");
            var selection = c.new Selection("alice",c.scope("alice",key.keyId()),"flash");
            var terms = selection.requireActive();
            var before = defs.catalog();
            var body = new java.util.HashMap<String,Object>();
            body.put("revision",before.directory().revision());
            body.put("profileRevision",before.directory().profileRevision());
            body.put("document",Map.of("schemaVersion",1L,"models",List.of(Map.of("id","flash",
                    "modelProvider","one","kind","chat","displayName","New title",
                    "profile",Map.of("capabilities",Map.of("reasoning",true))))));
            body.put("confirmation",defs.reviewLibrary(body).confirmation());
            var after = defs.applyLibrary(body);
            assertThat(after.revision()).isEqualTo(before.directory().revision());
            assertThat(after.apiProviders()).isEqualTo(before.directory().apiProviders());
            assertThat(defs.catalog().names()).isSameAs(before.names());
            assertThat(selection.requireActive()).isEqualTo(terms);
            assertThat(c.access("alice")).isEqualTo(pending);
            assertThat(c.issue("alice",null,Map.of("name","new","authorization",pending.authorization(),
                    "assignments",Map.of("one","direct"))).key().assignments()).containsEntry("one","direct");
        }
    }

    @Test void priceIsFrozenOnFinalAdmissionAndOnlyTheChangedGrantIsWritten() throws Exception {
        var model = "flash";
        try (var defs = definitions(); var c = open(defs)) {
            configure(defs);
            apply(c,priced("vip",0,"0.8","0.3"));
            assign(c,"vip");
            var key = issue(c,Map.of("name","K"));
            var access = c.access("alice");
            var revision = defs.read().revision();
            var approvals = c.approvals();
            var slowBody = c.scope("alice",key.key().keyId());
            var first = c.new Selection("alice",slowBody,model);
            var terms = first.requireActive();
            assertThat(terms.multiplierUnits()).isEqualTo(8000);
            var stale = input(c,priced("vip",1,"0.7","0.3"));
            stale.put("confirmation",c.change(stale,false).confirmation());
            var before = writtenRows();
            var review = apply(c,priced("vip",1,"0.5","0.3"));
            var after = writtenRows();
            before.keySet().removeIf(k -> k.startsWith("group_channelsdirect"));
            after.keySet().removeIf(k -> k.startsWith("group_channelsdirect"));
            assertThat(after).isEqualTo(before);
            assertThat(review.multipliers()).containsExactly(new Consumption.MultiplierChange("direct","0.8000","0.5000"));
            assertThat(review.priceKeys()).isOne();
            assertThat(review.changes()).isEmpty();
            assertThat(review.users()).isEmpty();
            assertThat(review.keys()).isZero();
            assertThat(review.reconfigureKeys()).isZero();
            assertThat(c.policy().groups().getFirst().revision()).isOne();
            assertThatThrownBy(() -> c.change(stale,true)).hasMessageContaining("revision_conflict");
            assertThat(c.keys("alice")).containsExactly(key.key());
            assertThat(c.resolve(key.token()).userId()).isEqualTo("alice");
            assertThat(c.approvals()).isEqualTo(approvals);
            assertThat(defs.read().revision()).isEqualTo(revision);
            assertThat(c.access("alice").authorization()).isEqualTo(access.authorization());
            assertThat(terms.multiplierUnits()).isEqualTo(8000);
            var second = c.new Selection("alice",slowBody,model);
            assertThat(second.requireActive().multiplierUnits()).isEqualTo(5000);
            assertThat(second.requireActive().groupIdentity()).isEqualTo(terms.groupIdentity());
            var other = c.issue("alice",null,Map.of("name","Second","authorization",access.authorization(),
                    "assignments",Map.of("one","gateway")));
            var gateway = c.new Selection("alice",c.scope("alice",other.key().keyId()),model);
            assertThat(gateway.requireActive().multiplierUnits()).isEqualTo(3000);
            var mixed = apply(c,priced("vip",1,null,"0"));
            assertThat(mixed.reconfigureKeys()).isOne();
            assertThat(mixed.priceKeys()).isEqualTo(2);
            assertThatThrownBy(second::requireActive).hasMessageContaining("channel_denied");
            assertThat(gateway.requireActive().multiplierUnits()).isZero();
            assertThat(c.keys("alice")).contains(other.key());
        }
        try (var defs = definitions(); var c = open(defs)) {
            assertThat(c.access("alice").channels().get("gateway").multiplier()).isEqualTo("0.0000");
            assertThat(c.keys("alice")).anyMatch(k -> k.unavailable().contains("one"));
        }
    }

    @Test void grantLifecycleAndRetainedAssignmentsDetermineTheCurrentPrice() {
        try (var defs = definitions(); var c = open(defs)) {
            configure(defs);
            assign(c,"direct");
            assertThat(c.access("alice").channels().get("direct").multiplier()).isEqualTo("1.0000");
            apply(c,priced("vip",0,"0.0001","100.0000"));
            var key = issue(c,Map.of("name","K"));
            var upload = c.new Selection("alice",c.scope("alice",key.key().keyId()),"flash");
            var swap = apply(c,Map.of("userId","alice","groupId","vip"));
            assertThat(swap.priceKeys()).isOne();
            var original = upload.requireActive();
            assertThat(original.groupId()).isEqualTo("vip");
            assertThat(original.multiplierUnits()).isOne();
            apply(c,draft("vip","direct",1,false,List.of("flash")));
            assertThatThrownBy(upload::requireActive).hasMessageContaining("channel_denied");
            apply(c,draft("vip","direct",2,true,List.of("flash")));
            assertThat(upload.requireActive()).isEqualTo(original);
            assertThat(c.access("alice").channels().get("gateway").multiplier()).isEqualTo("100.0000");
            apply(c,draft("vip","gateway",3,true,List.of("flash")));
            apply(c,draft("vip","direct",4,true,List.of("flash")));
            assertThat(c.access("alice").channels().get("direct").multiplier()).isEqualTo("1.0000");
            assign(c,"");
            apply(c,Map.of("deleteGroupId","vip"));
            apply(c,priced("vip",0,"0.0001","100"));
            assertThat(c.policy().groups()).noneMatch(g -> g.groupIdentity().equals(original.groupIdentity()));
        }
    }

    @Test void invalidPricesAndFailedTransactionsNeverPublishNewTerms() throws Exception {
        try (var defs = definitions(); var c = open(defs)) {
            configure(defs);
            apply(c,priced("vip",0,"0.6","0.3"));
            assign(c,"vip");
            var initial = c.policy();
            for (Object invalid : List.of("", " ", "-1", "1e0", "0.12345", "100.01", "101", ".5", " 1", "1.", 1L, true))
                assertThatThrownBy(() -> apply(c,priced("vip",1,invalid,"0.3"))).isInstanceOf(IllegalArgumentException.class);
            // Simulate a competing committed revision so the database CAS fails after the review.
            pg().database.inTransaction(db -> LlmRows.update(db,"UPDATE llm.settings SET consumption_revision=consumption_revision+1"));
            assertThatThrownBy(() -> apply(c,priced("vip",1,"0","0.3"))).hasMessageContaining("save_failed");
            assertThat(c.policy()).isEqualTo(initial);
            assertThat(c.access("alice").channels().get("direct").multiplier()).isEqualTo("0.6000");
        }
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
            assertThat(c.modelsByProtocol("alice",defs.routing()).get("anthropic_messages")).containsExactlyInAnyOrder("flash","code");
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
            assertThat(c.modelsByProtocol("alice",defs.routing())).isEmpty();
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
            when(users.canCreateMember(actor)).thenReturn(true);
            assertThat(c.enrollmentGroups(actor)).extracting(Consumption.EnrollmentGroup::id).containsExactly("direct");
            var stamp = c.enrollmentGroups(actor).getFirst().authorization();
            assertThatThrownBy(() -> c.enroll(actor,"bobby","Bob","other",stamp,null)).hasMessageContaining("group_denied");
            assertThatThrownBy(() -> c.enroll(actor,"bobby","Bob","direct","old",null)).hasMessageContaining("revision_conflict");
            verify(users, never()).createMember(any(),any(),any(),any(),any());
            when(users.createMember(eq(actor),eq("bobby"),eq("Bob"),any(),any())).thenAnswer(invocation -> {
                pg().database.inTransaction(invocation.getArgument(3));
                invocation.<Runnable>getArgument(4).run();
                return new UserDirectory.IssuedAccessKey("bobby","initial");
            });
            assertThat(c.enroll(actor,"bobby","Bob","direct",stamp,null).accessKey()).isEqualTo("initial");
            assertThat(c.access("bobby").enabled()).isTrue();
            when(users.createMember(eq(actor),eq("carol"),eq("Carol"),any(),any())).thenThrow(new IllegalStateException());
            assertThatThrownBy(() -> c.enroll(actor,"carol","Carol","direct",stamp,null)).isInstanceOf(IllegalStateException.class);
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
                    SELECT 'user'||n,100+n,'member','User'||n FROM generate_series(0,255) n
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

    @Test void aPersonalEditWritesOnlyItsRowAndAStaleWithdrawalCannotDeleteANewerKey() throws Exception {
        try (var defs = definitions(); var c = open(defs)) {
            configure(defs);
            assign(c,"direct");
            var a = issue(c,Map.of("name","Agent"));
            var b = issue(c,Map.of("name","Other"));
            var id = a.key().keyId();
            var before = writtenRows();
            var edited = c.issue("alice",id,Map.of("revision",1L,"name","Build")).key();
            var after = writtenRows();
            assertThat(after).hasSameSizeAs(before);
            after.entrySet().removeAll(before.entrySet());
            assertThat(after.keySet()).singleElement().asString().startsWith("personal_keys");
            assertThat(c.keys("alice")).containsExactlyInAnyOrder(edited,b.key());
            assertThat(c.resolve(a.token()).keyId()).isEqualTo(id);

            // A competing change to this specific row must roll back the settings write too.
            pg().database.inTransaction(db -> LlmRows.update(db,
                    "UPDATE llm.personal_keys SET revision=revision+1 WHERE id=?",id));
            var revision = c.policy().revision();
            assertThatThrownBy(() -> c.revoke("alice",id,Map.of("revision",edited.revision())))
                    .hasMessageContaining("save_failed");
            assertThat(c.resolve(a.token()).keyId()).isEqualTo(id);
            try (var restored = open(defs)) {
                assertThat(restored.policy().revision()).isEqualTo(revision);
                assertThat(restored.keys("alice")).hasSize(2);
                restored.revoke("alice",id,Map.of("revision",edited.revision()+1));
                assertThat(restored.resolve(a.token())).isNull();
                assertThat(restored.keys("alice")).containsExactly(b.key());
                assertThat(restored.resolve(b.token()).keyId()).isEqualTo(b.key().keyId());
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

    @Test void lifecycleAndCostSurviveResetAndChangingGroups() throws Exception {
        try (var defs=definitions(); var c=open(defs)) {
            configure(defs);
            assign(c,"direct");
            var issued=issue(c,Map.of("name","agent"));
            var id=issued.key().keyId();
            var other=issue(c,Map.of("name","other"));
            var key=c.issue("alice",id,Map.of("revision",1L,"dailyLimitPoints","10","totalLimitPoints","30",
                    "maxConcurrency",2L,"expiresAt","2099-01-01T00:00:00Z")).key();
            assertThat(key.assignments()).isEqualTo(issued.key().assignments());
            var scope=c.scope("alice",id);
            var first=c.new Selection("alice",scope,"flash");
            var second=c.new Selection("alice",scope,"flash");
            var slow=c.new Selection("alice",scope,"flash");
            var terms=first.requireActive();
            first.admit(terms,true,()->{});
            second.admit(terms,true,()->{});
            assertThatThrownBy(()->slow.admit(terms,false,()->{})).hasMessageContaining("key_concurrency_exceeded");
            assertThatThrownBy(()->c.reset("bob",id,Map.of("revision",2L))).isInstanceOf(Failure.class);
            var reset=c.reset("alice",id,Map.of("revision",2L));
            assertThat(reset.key().secretRevision()).isEqualTo(2);
            assertThat(reset.key().revision()).isEqualTo(3);
            assertThat(c.resolve(issued.token())).isNull();
            assertThat(c.resolve(reset.token()).keyId()).isEqualTo(id);
            assertThatThrownBy(()->c.reset("alice",id,Map.of("revision",2L))).hasMessageContaining("revision_conflict");
            assertThatThrownBy(()->slow.admit(terms,true,()->{})).hasMessageContaining("key_invalid");
            var pending=c.new Selection("alice",c.scope("alice",id),"flash");
            assertThatThrownBy(()->pending.admit(terms,true,()->{})).hasMessageContaining("key_concurrency_exceeded");
            assertThat(c.enable("alice",id,Map.of("revision",3L,"enabled",false)).enabled()).isFalse();
            assertThatThrownBy(()->c.scope("alice",id)).hasMessageContaining("key_paused");
            assertThatThrownBy(()->pending.admit(terms,false,()->{})).hasMessageContaining("key_paused");
            first.debit(System.currentTimeMillis(),KeySpend.units("8"));
            first.release();
            second.debit(System.currentTimeMillis(),KeySpend.units("2.30"));
            second.release();
            var paused=c.reset("alice",id,Map.of("revision",4L));
            assertThat(paused.key().enabled()).isFalse();
            assertThat(c.resolve(reset.token())).isNull();
            c.enable("alice",id,Map.of("revision",5L,"enabled",true));
            // A platform login selected the stable id, never the old Secret.
            var playground=c.new Selection("alice",scope,"flash",false);
            playground.admit(terms,false,()->{});
            playground.release();
            var next=c.new Selection("alice",c.scope("alice",id),"flash");
            assertThatThrownBy(()->next.admit(terms,true,()->{})).hasMessageContaining("key_daily_limit_reached");
            next.admit(terms,false,()->{});
            next.release();
            var b=c.new Selection("alice",c.scope("alice",other.key().keyId()),"flash");
            b.admit(terms,true,()->{});
            b.release();
            var changes=new java.util.HashMap<String,Object>();
            changes.put("dailyLimitPoints",null);
            changes.put("totalLimitPoints","10.3");
            changes.put("revision",6L);
            c.issue("alice",id,changes);
            assertThatThrownBy(()->next.admit(terms,true,()->{})).hasMessageContaining("key_total_limit_reached");
            assertThatThrownBy(()->c.issue("alice",id,Map.of("revision",7L,"totalLimitPoints","0.0000001")))
                    .isInstanceOf(IllegalArgumentException.class);
            c.issue("alice",id,Map.of("revision",7L,"expiresAt","2000-01-01T00:00:00Z"));
            assertThatThrownBy(()->c.scope("alice",id)).hasMessageContaining("key_expired");
            var expired=c.reset("alice",id,Map.of("revision",8L));
            assertThatThrownBy(()->c.scope("alice",id)).hasMessageContaining("key_expired");
            assign(c,"gateway");
            var changed=c.keyAccess("alice").stream().filter(k->k.key().keyId().equals(id)).findFirst().orElseThrow();
            assertThat(changed.key().unavailable()).contains("one");
            assertThat(changed.key().maxConcurrency()).isEqualTo(2);
            assertThat(changed.spend().totalPoints()).isEqualTo("10.3");
            assertThat(changed.spend().activeCalls()).isZero();
            try(var reopened=open(defs)){
                assertThat(reopened.resolve(expired.token())).isNotNull();
                assertThat(reopened.resolve(paused.token())).isNull();
                assertThat(reopened.keyAccess("alice")).anySatisfy(k->{
                    assertThat(k.key()).isEqualTo(changed.key());
                    assertThat(k.expired()).isTrue();
                });
            }
        }
    }

    @Test void rebuildsOnlyTheNewReportingDayAndNeverTreatsAnUnknownMeterAsZero() throws Exception {
        var clock=java.time.Clock.fixed(java.time.Instant.parse("2026-12-31T18:00:00Z"),java.time.ZoneId.of("Asia/Shanghai"));
        try (var defs=definitions(); var c=open(defs)) {
            configure(defs);
            assign(c,"direct");
            var issued=issue(c,Map.of("name","zone"));
            var id=issued.key().keyId();
            var db=pg().database;
            db.inTransaction(conn -> {
                LlmRows.update(conn,"""
                        UPDATE llm.key_spend SET tracking_since=?,total_debited=30000000000000000,
                            reporting_zone='UTC',reporting_day='2026-12-31',day_debited=30000000000000000 WHERE key_id=?
                        """,clock.millis()-90_000,id);
                for(long ago:new long[]{30_000,120_000}) LlmRows.update(conn,"""
                        INSERT INTO llm.usage_calls(call_id,user_id,key_id,started,finished,duration,outcome,pricing,debited)
                        VALUES(gen_random_uuid(),'alice',?,1,?,2,'completed','estimated',10000000000000000)
                        """,id,clock.millis()-ago);
                return null;
            });
            try(var restored=new Consumption(db,defs,()->users,clock)){
                var view=restored.keyAccess("alice").getFirst().spend();
                assertThat(view.reportingDay()).isEqualTo("2027-01-01");
                assertThat(view.dailyPoints()).isEqualTo("1");
                assertThat(view.totalPoints()).isEqualTo("3");
                assertThat(view.lastUsedAt()).isNull();
            }
            db.inTransaction(conn->LlmRows.update(conn,"DELETE FROM llm.key_spend WHERE key_id=?",id));
            try(var broken=new Consumption(db,defs,()->users,clock)){
                var view=broken.keyAccess("alice").getFirst().spend();
                assertThat(view.available()).isFalse();
                assertThat(view.totalPoints()).isNull();
                var call=broken.new Selection("alice",broken.scope("alice",id),"flash");
                assertThatThrownBy(()->call.admit(call.requireActive(),true,()->{})).hasMessageContaining("key_spend_unavailable");
                call.admit(call.requireActive(),false,()->{});
                call.release();
            }
        }
    }

    @Test void videoOccupancyFollowsTheKeyAcrossMidnightWithoutDoubleCountingText() throws Exception {
        var clock=mock(java.time.Clock.class);
        var before=java.time.Instant.parse("2026-12-31T15:59:59Z");
        var after=before.plusSeconds(2);
        when(clock.getZone()).thenReturn(java.time.ZoneId.of("Asia/Shanghai"));
        when(clock.instant()).thenReturn(before);
        when(clock.millis()).thenAnswer(invocation->clock.instant().toEpochMilli());
        try(var defs=definitions();var c=new Consumption(pg().database,defs,()->users,clock)) {
            configure(defs);
            assign(c,"direct");
            var id=issue(c,Map.of("name","shared")).key().keyId();
            c.issue("alice",id,Map.of("revision",1L,"dailyLimitPoints","10","totalLimitPoints","30"));
            var scope=c.scope("alice",id);
            var text=c.new Selection("alice",scope,"flash");
            var video=c.new Selection("alice",scope,"flash");
            var terms=text.requireActive();
            text.admit(terms,true,()->{});
            text.debit(clock.millis(),KeySpend.units("8"));
            text.release();
            video.admitVideo(terms,KeySpend.units("5"));
            video.release();
            var spend=c.keyAccess("alice").getFirst().spend();
            assertThat(spend.dailyPoints()).isEqualTo("8");
            assertThat(spend.reservedPoints()).isEqualTo("5");
            assertThat(spend.activeCalls()).isZero();
            assertThatThrownBy(()->text.admit(terms,true,()->{})).hasMessageContaining("key_daily_limit_reached");
            assertThatThrownBy(()->video.admitVideo(terms,KeySpend.units("1"))).hasMessageContaining("key_daily_limit_reached");
            text.admit(terms,false,()->{});
            text.release();
            c.resolveVideo("alice",id,KeySpend.units("5"),KeySpend.units("1"),clock.millis());
            assertThat(c.keyAccess("alice").getFirst().spend().dailyPoints()).isEqualTo("9");
            video.admitVideo(terms,KeySpend.units("11"));
            video.release();
            when(clock.instant()).thenReturn(after);
            assertThat(c.keyAccess("alice").getFirst().spend().dailyPoints()).isEqualTo("0");
            assertThatThrownBy(()->text.admit(terms,true,()->{})).hasMessageContaining("key_daily_limit_reached");
            c.resolveVideo("alice",id,KeySpend.units("11"),KeySpend.units("1"),before.toEpochMilli());
            text.admit(terms,true,()->{});
            text.release();
            spend=c.keyAccess("alice").getFirst().spend();
            assertThat(spend.dailyPoints()).isEqualTo("0");
            assertThat(spend.totalPoints()).isEqualTo("10");
            assertThat(spend.reservedPoints()).isEqualTo("0");
            video.admitVideo(terms,KeySpend.units("20"));
            video.release();
            assertThatThrownBy(()->text.admit(terms,true,()->{})).hasMessageContaining("key_total_limit_reached");
            c.revoke("alice",id,Map.of("revision",2L));
            c.resolveVideo("alice",id,KeySpend.units("20"),KeySpend.units("22"),clock.millis());
            assertThat(c.keyAccess("alice")).isEmpty();
        }
    }

    @Test void midnightAndLateDebitsNeverResetTheLifetimeLimit() throws Exception {
        var clock=mock(java.time.Clock.class);
        when(clock.getZone()).thenReturn(java.time.ZoneId.of("Asia/Shanghai"));
        var before=java.time.Instant.parse("2026-12-30T15:59:59Z");
        var after=before.plusSeconds(2);
        when(clock.instant()).thenReturn(before);
        when(clock.millis()).thenAnswer(invocation->clock.instant().toEpochMilli());
        try (var defs=definitions(); var c=new Consumption(pg().database,defs,()->users,clock)) {
            configure(defs);
            assign(c,"direct");
            var id=issue(c,Map.of("name","budget")).key().keyId();
            c.issue("alice",id,Map.of("revision",1L,"dailyLimitPoints","10","totalLimitPoints","30"));
            var scope=c.scope("alice",id);
            var early=c.new Selection("alice",scope,"flash");
            var crossing=c.new Selection("alice",scope,"flash");
            var late=c.new Selection("alice",scope,"flash");
            var terms=early.requireActive();
            for(var call:List.of(early,crossing,late))call.admit(terms,true,()->{});
            early.debit(before.toEpochMilli(),KeySpend.units("10.3"));
            early.release();
            assertThatThrownBy(()->early.admit(terms,true,()->{})).hasMessageContaining("key_daily_limit_reached");
            when(clock.instant()).thenReturn(after);
            early.admit(terms,true,()->{});
            crossing.debit(after.toEpochMilli(),KeySpend.units("2"));
            crossing.release();
            late.debit(before.toEpochMilli(),KeySpend.units("0.1"));
            late.release();
            assertThat(c.keyAccess("alice").getFirst().spend().dailyPoints()).isEqualTo("2");
            early.debit(after.toEpochMilli(),KeySpend.units("17.6"));
            early.release();
            when(clock.instant()).thenReturn(after.plusSeconds(86400));
            assertThat(c.keyAccess("alice").getFirst().spend().dailyPoints()).isEqualTo("0");
            assertThatThrownBy(()->early.admit(terms,true,()->{})).hasMessageContaining("key_total_limit_reached");
        }
    }

    @Test void concurrentAdmissionAndFailedReservationsDoNotLeakSeats() throws Exception {
        try(var defs=definitions(); var c=open(defs); var pool=java.util.concurrent.Executors.newFixedThreadPool(10)){
            configure(defs);
            assign(c,"direct");
            var id=issue(c,Map.of("name","A")).key().keyId();
            c.issue("alice",id,Map.of("revision",1L,"maxConcurrency",2L));
            var scope=c.scope("alice",id);
            var pending=c.new Selection("alice",scope,"flash");
            assertThatThrownBy(()->pending.admit(pending.requireActive(),false,()->{throw new Failure(503,"offline");}))
                    .hasMessageContaining("offline");
            var barrier=new java.util.concurrent.CyclicBarrier(10);
            var seats=new java.util.concurrent.ConcurrentLinkedQueue<Consumption.Selection>();
            var calls=java.util.stream.IntStream.range(0,10).mapToObj(n->pool.submit(()->{
                var selected=c.new Selection("alice",scope,"flash");
                var terms=selected.requireActive();
                barrier.await(5,java.util.concurrent.TimeUnit.SECONDS);
                try {selected.admit(terms,false,()->{});seats.add(selected);}
                catch (Failure failure){assertThat(failure.reason).isEqualTo("key_concurrency_exceeded");}
                return true;
            })).toList();
            for(var call:calls) call.get();
            assertThat(seats).hasSize(2);
            c.issue("alice",id,Map.of("revision",2L,"maxConcurrency",1L));
            var released=seats.remove();
            released.release();
            released.release();
            assertThatThrownBy(()->pending.admit(pending.requireActive(),false,()->{}))
                    .hasMessageContaining("key_concurrency_exceeded");
            seats.remove().release();
            pending.admit(pending.requireActive(),false,()->{});
            c.revoke("alice",id,Map.of("revision",3L));
            pending.release();
            assertThat(c.keyAccess("alice")).isEmpty();
        }
    }
}
