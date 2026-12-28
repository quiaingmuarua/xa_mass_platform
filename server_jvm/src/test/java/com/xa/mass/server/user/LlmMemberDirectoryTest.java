package com.xa.mass.server.user;

import static com.xa.mass.server.testing.TaskCallers.devKey;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.xa.mass.server.api.AccessKeyFilter;
import com.xa.mass.server.api.ApiExceptionHandler;
import com.xa.mass.server.api.TaskCallerHttpConfiguration;
import com.xa.mass.server.api.v1.controller.UserController;
import com.xa.mass.server.assembly.controlplane.RuntimeDatabase;
import com.xa.mass.server.assembly.controlplane.PgFixture;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.project.ProjectAssemblyProperties;
import com.xa.mass.server.project.ProjectDefinition;
import com.xa.mass.server.project.ProjectDirectory;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;

class LlmMemberDirectoryTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final ClassPathResource SEED = new ClassPathResource("users/development-directory.json");
    private static final UserDirectory.EnrollmentPolicy ENABLED = presets(true);
    private static UserDirectory.EnrollmentPolicy presets(boolean enabled) {
        return new UserDirectory.EnrollmentPolicy("chat", "chat.use", "chat.members.create", "/llm/",
                enabled, enabled, Set.of("reserved"), (connection, id, supply) -> id.equals("fixed"));
    }
    private static final List<String> CHAT = List.of("chat");
    private final ProjectDirectory projects = new ProjectDirectory(new ProjectAssemblyProperties(List.of(
            ProjectDefinition.targeted("chat", List.of("g"), null))), List.of());
    @TempDir Path temp;

    private UserDirectory open(Path file, RuntimeDatabase db, boolean enabled) throws IOException {
        return new UserDirectory(projects,new PostgresUserDirectoryStore(db, JSON),Map.of(),presets(enabled));
    }

    @Test
    void upgradesOnceAndPublishesOnlyOneCredential() throws Exception {
        var file = Files.write(temp.resolve("seed.json"), SEED.getContentAsByteArray());
        var backup = Files.readAllBytes(file);
        String newKey;
        try (var db = PgFixture.open(temp.resolve("control-plane.sqlite"), file)) {
            try (var old = open(file, db, false)) {
                assertThat(old.roles()).hasSize(4);
                assertThat(old.authenticate(devKey("1001")).role()).isEqualTo("operator");
            }
            Files.delete(file);
            try (var users = open(file, db, true)) {
                assertThat(users.roles()).hasSize(5);
                var admin = users.authenticate(devKey("1000"));
                users.createRole(admin, new UserDirectory.NewRole("member-issuer","委托开户",List.of("chat.use","chat.members.create"),null));
                users.create(admin, new UserDirectory.User("owner", "Owner", "member-issuer", CHAT));
                var owner = users.authenticate(users.issueAccessKey(admin, "owner").accessKey());
                for (var bad : List.of(new UserDirectory.User("test1","X","member",List.of()),
                        new UserDirectory.User("test1","X","member",CHAT,List.of("supply")),
                        new UserDirectory.User("test1","X","member-issuer",List.of("chat","messages"))))
                    assertThatThrownBy(() -> users.create(admin, bad)).isInstanceOf(ServerException.class);
                assertThatThrownBy(() -> users.createMember(owner, "reserved", "Alice",connection -> null, () -> {}))
                        .isInstanceOf(ServerException.class);
                assertThatThrownBy(() -> users.createMember(owner, "1000", "Admin",connection -> null, () -> {}))
                        .isInstanceOf(ServerException.class);
                assertThatThrownBy(() -> users.issueAccessKey(owner, "1000")).isInstanceOf(ServerException.class);
                try (var pool = Executors.newFixedThreadPool(4)) {
                    var futures = java.util.stream.IntStream.range(0, 8).mapToObj(i -> pool.submit(() -> {
                        try { return users.createMember(owner, "alice", "Alice",connection -> null, () -> {}).accessKey(); }
                        catch (ServerException e) {
                            assertThat(e.errorCode()).isEqualTo(ServerErrorCode.USER_ID_UNAVAILABLE);
                            return null;
                        }
                    })).toList();
                    var keys = new java.util.ArrayList<String>();
                    for (var future : futures) {
                        var secret = future.get();
                        if (secret != null) keys.add(secret);
                    }
                    assertThat(keys).hasSize(1);
                    newKey = keys.getFirst();
                }
                var member = users.authenticate(newKey);
                assertThat(member.role()).isEqualTo("member");
                assertThat(member.workerProvider()).isFalse();
                assertThatThrownBy(() -> users.createMember(member, "bob1", "Bob",connection -> null, () -> {})).isInstanceOf(ServerException.class);
                assertThatThrownBy(() -> users.update(member, "alice", new UserDirectory.UpdateUser("Alice","member-issuer",CHAT)))
                        .isInstanceOf(ServerException.class);
                assertThatThrownBy(() -> users.createMember(owner, "alice", "Duplicate",connection -> null, () -> {})).isInstanceOf(ServerException.class);
            }
            try (var reopened = open(file, db, true)) {
                assertThat(reopened.roles()).hasSize(6);
                assertThat(reopened.authenticate(newKey).userId()).isEqualTo("alice");
            }
            try (var users = open(file, db, false)) {
                var admin = users.authenticate(devKey("1000"));
                assertThat(users.canCreateMember(admin)).isFalse();
                var client = MockMvcBuilders.standaloneSetup(new UserController(users))
                        .setControllerAdvice(new ApiExceptionHandler())
                        .addInterceptors(TaskCallerHttpConfiguration.admission())
                        .setCustomArgumentResolvers(TaskCallerHttpConfiguration.resolver())
                        .addFilters(new AccessKeyFilter(users, JSON)).build();
                String auth = "Bearer " + newKey;
                client.perform(get("/api/v1/me").header("Authorization",auth)).andExpect(status().isOk());
                for (var uri : List.of("users","roles","me;ignored"))
                    client.perform(get("/api/v1/" + uri).header("Authorization",auth)).andExpect(status().isForbidden());
                for (var uri : List.of("projects","worker-groups","me/","llm/catalogue","llm/configuration","llm/usage/other","unknown"))
                    client.perform(get("/api/v1/" + uri).header("Authorization",auth)).andExpect(status().is4xxClientError());
                client.perform(post("/api/v1/llm/members").header("Authorization",auth)).andExpect(status().is4xxClientError());
                users.setEnabled(admin,"alice", false);
                assertThatThrownBy(() -> users.authenticate(newKey)).isInstanceOf(ServerException.class);
                assertThatThrownBy(() -> users.create(admin, new UserDirectory.User("test1","X","member-issuer",CHAT)))
                        .isInstanceOf(ServerException.class);
            }
            try (var users = open(file, db, true)) {
                var admin = users.authenticate(devKey("1000"));
                users.update(admin, "alice", new UserDirectory.UpdateUser("Alice","member-issuer",CHAT));
                assertThat(users.authenticate(users.issueAccessKey(admin,"alice").accessKey()).role()).isEqualTo("member-issuer");
            }
        }
        Files.write(file, backup);
        try (var db = PgFixture.open(file,file); var restored = open(file, db, false)) {
            assertThat(restored.roles()).hasSize(4);
            assertThat(restored.containsUser("alice")).isFalse();
            assertThat(restored.authenticate(devKey("1000")).role()).isEqualTo("admin");
        }
    }

    @Test void projectScopedAgentCannotConsumeOrChangeOwnership() throws Exception {
        var file = Files.write(temp.resolve("seed.json"), SEED.getContentAsByteArray());
        try (var db = PgFixture.open(temp.resolve("agent-db"),file)) {
            try (var prior = open(file,db,true)) {
                assertThat(prior.roles()).hasSize(5);
            }
            String active;
            try (var users = open(file,db,true)) {
                var admin = users.authenticate(devKey("1000"));
                assertThat(users.roles()).hasSize(5);
                users.create(admin,new UserDirectory.User("alpha","Partner A","agent",List.of("chat")));
                var first = users.issueAccessKey(admin,"alpha");
                var agent = users.authenticate(first.accessKey());
                assertThat(agent.hasPermission("chat.customers.view")).isTrue();
                for (var permission : List.of("platform.use","chat.use","chat.members.create","runtime.view","users.manage","console.view"))
                    assertThat(agent.hasPermission(permission)).isFalse();
                assertThat(users.findUser("alpha").projectIds()).containsExactly("chat");
                assertThatThrownBy(() -> agent.requireProject("other")).isInstanceOf(ServerException.class);
                assertThatThrownBy(() -> users.create(agent,new UserDirectory.User("agentb","B","agent",List.of("chat")))).isInstanceOf(ServerException.class);
                assertThatThrownBy(() -> users.create(admin,new UserDirectory.User("alpha","Again","agent",List.of("chat")))).isInstanceOf(ServerException.class);
                users.createRole(admin,new UserDirectory.NewRole("member-issuer","委托开户",List.of("chat.use","chat.members.create"),null));
                users.create(admin, new UserDirectory.User("other","Other","agent",List.of()));
                assertThat(users.findCaller("other").allowed("customers.create","chat")).isFalse();
                assertThatThrownBy(() -> users.createRole(admin, new UserDirectory.NewRole("mixed","Custom",
                        List.of("chat.use","chat.customers.view"),null))).isInstanceOf(ServerException.class);
                var key = users.createMember(admin,"fixed","Client",c -> null,() -> {});
                users.setEnabled(admin,"alpha", false);
                assertThatThrownBy(() -> users.authenticate(first.accessKey())).isInstanceOf(ServerException.class);
                assertThat(users.authenticate(key.accessKey()).userId()).isEqualTo("fixed");
                var update = new UserDirectory.UpdateUser("New role","member-issuer",CHAT);
                assertThatThrownBy(() -> users.update(admin,"alpha",update)).isInstanceOf(ServerException.class);
                users.setEnabled(admin,"fixed", false);
                assertThatThrownBy(() -> users.update(admin,"fixed",update)).isInstanceOf(ServerException.class);
                assertThat(users.findUser("fixed").role()).isEqualTo("member");
                active = users.issueAccessKey(admin,"alpha").accessKey();
            }
            try (var users = open(file,db,false)) {
                assertThat(users.authenticate(active).role()).isEqualTo("agent");
                assertThat(users.findUser("fixed").role()).isEqualTo("member");
            }
        }
    }

    @Test void readOnlyAndMalformedDirectoriesFailClosed() throws Exception {
        assertThatThrownBy(() -> new UserDirectory(projects, UserDirectoryStore.readOnly(JSON,SEED),Map.of(),ENABLED))
                .isInstanceOf(IllegalArgumentException.class);
        var file = Files.write(temp.resolve("users.json"), SEED.getContentAsByteArray());
        try (var db = PgFixture.open(file,file); var users = open(file,db,true)) {
            assertThat(users.roles()).hasSize(5);
            assertThatThrownBy(() -> new UserDirectory(projects, new PostgresUserDirectoryStore(db,JSON),
                    Map.of("member",List.of("users.manage")),ENABLED)).isInstanceOf(IllegalArgumentException.class);
            db.inTransaction(c -> {
                try (var q = c.createStatement()) { q.execute("UPDATE platform.roles SET permissions_json='[]' WHERE role_id='member'"); }
                return null;
            });
            assertThatThrownBy(() -> open(file,db,true)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void arbitraryRolesAreAtomicAndCannotEscapeTheirScope() throws Exception {
        Path file = Files.write(temp.resolve("directory.json"), SEED.getContentAsByteArray());
        try (var db = PgFixture.open(temp.resolve("directory.sqlite"), file)) {
            String key;
            try (var users = open(file, db, true)) {
                var admin = users.authenticate(devKey("1000"));
                var lead = new UserDirectory.NewRole("team-lead", "Leader", List.of("chat.use", "chat.members.create"), null);
                var observer = new UserDirectory.NewRole("ops-view", "Operator", List.of("runtime.view"), null);
                assertThat(admin.hasPermission("platform.use")).isTrue();
                assertThatThrownBy(() -> users.createRole(users.authenticate(devKey("1001")), lead))
                        .isInstanceOf(ServerException.class);
                try (var executor = Executors.newFixedThreadPool(4)) {
                    var writes = java.util.stream.IntStream.range(0, 8).mapToObj(i -> executor.submit(() -> {
                        try { users.createRole(admin, lead); return 1; }
                        catch (ServerException conflict) {
                            assertThat(conflict.errorCode()).isEqualTo(ServerErrorCode.USER_DIRECTORY_CONFLICT);
                            return 0;
                        }
                    })).toList();
                    int successes = 0;
                    for (var write : writes) successes += write.get();
                    assertThat(successes).isOne();
                }
                var role = users.createRole(admin, observer);
                assertThat(role.permissions()).containsExactly("runtime.view", "console.view");
                assertThat(role.home()).isEqualTo("/runtime/workers");
                users.create(admin, new UserDirectory.User("lead1", "Lead", lead.id(), CHAT));
                key = users.issueAccessKey(admin, "lead1").accessKey();
                var caller = users.authenticate(key);
                assertThat(caller.hasPermission("platform.use")).isFalse();
                assertThat(users.canCreateMember(caller)).isTrue();
                var issued = users.createMember(caller, "team1", "Member",connection -> null, () -> {});
                assertThat(users.authenticate(issued.accessKey()).role()).isEqualTo("member");
                assertThatThrownBy(() -> users.createRole(caller, observer)).isInstanceOf(ServerException.class);
                for (var bad : List.of(new UserDirectory.User("test1","X",lead.id(),List.of()),
                        new UserDirectory.User("test1","X",observer.id(),CHAT),
                        new UserDirectory.User("test1","X",observer.id(),List.of(),List.of("supply"))))
                    assertThatThrownBy(() -> users.create(admin, bad)).isInstanceOf(ServerException.class);
                assertThatThrownBy(() -> users.update(caller,"lead1",new UserDirectory.UpdateUser("L",observer.id(),List.of())))
                        .isInstanceOf(ServerException.class);
            }
            Files.delete(file);
            try (var users = open(file, db, false)) {
                var admin = users.authenticate(devKey("1000"));
                assertThat(users.authenticate(key).role()).isEqualTo("team-lead");
                assertThat(users.canCreateMember(users.authenticate(key))).isFalse();
                users.setEnabled(admin,"lead1", false);
                users.update(admin,"lead1",new UserDirectory.UpdateUser("L","ops-view",List.of()));
                assertThatThrownBy(() -> users.authenticate(key)).isInstanceOf(ServerException.class);
                var current = users.authenticate(users.issueAccessKey(admin,"lead1").accessKey());
                assertThat(current.hasPermission("runtime.view")).isTrue();
                assertThat(current.hasPermission("chat.use")).isFalse();
            }
        }
    }

    @Test void roleAdmissionUsesCapabilitiesAndDeniesUnmarkedOperations() throws Exception {
        var file = Files.write(temp.resolve("users.json"), SEED.getContentAsByteArray());
        try (var db=PgFixture.open(file,file); var users = open(file,db,true)) {
            var mvc = MockMvcBuilders.standaloneSetup(new UserController(users)).setControllerAdvice(new ApiExceptionHandler())
                    .addInterceptors(TaskCallerHttpConfiguration.admission())
                    .setCustomArgumentResolvers(TaskCallerHttpConfiguration.resolver())
                    .addFilters(new AccessKeyFilter(users,JSON)).build();
            String auth = "Bearer " + devKey("1000");
            for (String field : List.of("roles", "permissions", "workerGroupIds")) {
                var input = new java.util.HashMap<String, Object>();
                input.put("userId", "extra");
                input.put("displayName", "Extra");
                input.put("role", "operator");
                input.put("projectIds", List.of());
                input.put(field, List.of("admin"));
                mvc.perform(post("/api/v1/users").header("Authorization", auth).contentType("application/json")
                        .content(JSON.writeValueAsBytes(input))).andExpect(status().isBadRequest());
                assertThat(users.containsUser("extra")).isFalse();
            }
            String path = "/api/v1/roles";
            var body = Map.of("id","model-reviewer","label","Review","permissions",List.of("chat.use","runtime.view"));
            for (String route : List.of(path,"/api/v1/users"))
                mvc.perform(get(route).header("Authorization","Bearer "+devKey("1001"))).andExpect(status().isForbidden());
            mvc.perform(post(path).contentType("application/json").content(JSON.writeValueAsBytes(body)))
                    .andExpect(status().isUnauthorized());
            for (String bad : List.of("users.manage","credits.manage","platform.use","console.view","invalid",
                    "chat.members.create")) {
                var data = Map.of("id","abuse","label","Abuse","permissions",List.of(bad));
                mvc.perform(post(path).header("Authorization",auth).contentType("application/json")
                        .content(JSON.writeValueAsBytes(data))).andExpect(status().isBadRequest());
            }
            for (String bad : List.of("projectScope","workerProvider","taskScope","unexpected","home")) {
                var data = new java.util.HashMap<String,Object>(body);
                data.put(bad,"//example.com");
                mvc.perform(post(path).header("Authorization",auth).contentType("application/json")
                        .content(JSON.writeValueAsBytes(data))).andExpect(status().isBadRequest());
            }
            mvc.perform(post(path).header("Authorization",auth).contentType("application/json")
                    .content(JSON.writeValueAsBytes(body))).andExpect(status().isCreated())
                    .andExpect(jsonPath("$.permissions[2]").value("console.view"))
                    .andExpect(jsonPath("$.home").value("/llm/")).andExpect(header().string("Cache-Control","no-store"));
            mvc.perform(post(path).header("Authorization",auth).contentType("application/json")
                    .content(JSON.writeValueAsBytes(body))).andExpect(status().isConflict());
            var admin = users.authenticate(devKey("1000"));
            users.create(admin,new UserDirectory.User("test1","Review","model-reviewer",CHAT));
            var review = "Bearer "+users.issueAccessKey(admin,"test1").accessKey();
            mvc.perform(get("/api/v1/me").header("Authorization",review)).andExpect(status().isOk());
            mvc.perform(get(path).header("Authorization",review)).andExpect(status().isForbidden());
            mvc.perform(post(path).header("Authorization",review).contentType("application/json").content("{}"))
                    .andExpect(status().isForbidden());
            mvc.perform(head("/api/v1/me").header("Authorization",review)).andExpect(status().isForbidden());
            db.close();
            assertThatThrownBy(() -> users.createRole(admin,new UserDirectory.NewRole("stale","Stale",List.of("chat.use"),null)))
                    .isInstanceOfSatisfying(ServerException.class, e -> assertThat(e.errorCode()).isEqualTo(ServerErrorCode.USER_DIRECTORY_UNAVAILABLE));
            assertThat(users.roles()).extracting(UserDirectory.Role::id).doesNotContain("stale");
        }
    }

    @Test void failedGroupWriteRollsBackAccountAndCredential() throws Exception {
        try (var db = PgFixture.open(temp); var users = open(temp,db,true)) {
            var admin = users.authenticate(devKey("1000"));
            var observed = new java.util.concurrent.atomic.AtomicBoolean();
            assertThatThrownBy(() -> users.createMember(admin,"alice","Alice",connection -> {
                try (var q = connection.createStatement();
                     var r = q.executeQuery("SELECT access_key_sha256 FROM platform.users WHERE user_id='alice'")) {
                    observed.set(r.next() && r.getString(1) != null);
                }
                throw new java.sql.SQLException("Group insert failed");
            }, () -> { throw new AssertionError("Uncommitted account published"); })).isInstanceOf(ServerException.class);
            assertThat(observed.get()).isTrue();
            assertThat(users.containsUser("alice")).isFalse();
            try (var reopened = open(temp,db,true)) {
                assertThat(reopened.containsUser("alice")).isFalse();
            }
        }
    }
}
