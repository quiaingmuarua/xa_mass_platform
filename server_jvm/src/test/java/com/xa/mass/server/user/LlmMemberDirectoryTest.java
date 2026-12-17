package com.xa.mass.server.user;

import static com.xa.mass.server.testing.TaskCallers.devKey;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.xa.mass.server.api.AccessKeyFilter;
import com.xa.mass.server.api.ApiExceptionHandler;
import com.xa.mass.server.api.TaskCallerHttpConfiguration;
import com.xa.mass.server.api.v1.controller.UserController;
import com.xa.mass.server.assembly.controlplane.ControlPlaneDatabase;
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
    private static final UserDirectory.LlmMembers ENABLED = new UserDirectory.LlmMembers(true, Set.of("reserved"));
    private static final List<String> CHAT = List.of("chat");
    private final ProjectDirectory projects = new ProjectDirectory(new ProjectAssemblyProperties(List.of(
            ProjectDefinition.targeted("chat", List.of("g"), null))), List.of());
    @TempDir Path temp;

    private UserDirectory open(Path file, ControlPlaneDatabase db, boolean enabled) throws IOException {
        UserDirectoryStore store = db == null ? new FileUserDirectoryStore(JSON, file)
                : new SqliteUserDirectoryStore(db, JSON, () -> Files.readAllBytes(file));
        return new UserDirectory(projects, store, Map.of(), enabled ? ENABLED : null);
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void upgradesOnceAndPublishesOnlyOneCredential(boolean sqlite) throws Exception {
        var file = Files.write(temp.resolve("seed.json"), SEED.getContentAsByteArray());
        var backup = Files.readAllBytes(file);
        String newKey;
        try (var db = sqlite ? ControlPlaneDatabase.open(temp.resolve("control-plane.sqlite")) : null) {
            try (var old = open(file, db, false)) {
                assertThat(old.roles()).hasSize(2);
                assertThat(old.authenticate(devKey("1001")).role()).isEqualTo("operator");
            }
            if (sqlite) Files.delete(file);
            try (var users = open(file, db, true)) {
                assertThat(users.roles()).hasSize(4);
                var admin = users.authenticate(devKey("1000"));
                users.create(admin, new UserDirectory.User("owner", "Owner", "llm-admin", CHAT));
                var owner = users.authenticate(users.issueAccessKey(admin, "owner").accessKey());
                for (var bad : List.of(new UserDirectory.User("test1","X","llm-member",List.of()),
                        new UserDirectory.User("test1","X","llm-member",CHAT,true),
                        new UserDirectory.User("test1","X","llm-admin",List.of("chat","messages"))))
                    assertThatThrownBy(() -> users.create(admin, bad)).isInstanceOf(ServerException.class);
                assertThatThrownBy(() -> users.createLlmMember(owner, "reserved", "Alice"))
                        .isInstanceOf(ServerException.class);
                assertThatThrownBy(() -> users.createLlmMember(owner, "1000", "Admin"))
                        .isInstanceOf(ServerException.class);
                assertThatThrownBy(() -> users.issueAccessKey(owner, "1000")).isInstanceOf(ServerException.class);
                try (var pool = Executors.newFixedThreadPool(4)) {
                    var futures = java.util.stream.IntStream.range(0, 8).mapToObj(i -> pool.submit(() -> {
                        try { return users.createLlmMember(owner, "alice", "Alice").accessKey(); }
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
                if (!sqlite) assertThat(Files.readString(file)).doesNotContain(newKey);
                var member = users.authenticate(newKey);
                assertThat(member.role()).isEqualTo("llm-member");
                assertThat(member.workerProvider()).isFalse();
                assertThatThrownBy(() -> users.createLlmMember(member, "bob1", "Bob")).isInstanceOf(ServerException.class);
                assertThatThrownBy(() -> users.update(admin, "alice", new UserDirectory.UpdateUser("Alice","llm-admin",CHAT)))
                        .isInstanceOf(ServerException.class);
                assertThatThrownBy(() -> users.createLlmMember(owner, "alice", "Duplicate")).isInstanceOf(ServerException.class);
            }
            try (var reopened = open(file, db, true)) {
                assertThat(reopened.roles()).hasSize(4);
                assertThat(reopened.authenticate(newKey).userId()).isEqualTo("alice");
            }
            try (var users = open(file, db, false)) {
                var admin = users.authenticate(devKey("1000"));
                assertThat(users.canCreateLlmMember(admin)).isFalse();
                var client = MockMvcBuilders.standaloneSetup(new UserController(users))
                        .setControllerAdvice(new ApiExceptionHandler())
                        .setCustomArgumentResolvers(TaskCallerHttpConfiguration.resolver())
                        .addFilters(new AccessKeyFilter(users, JSON)).build();
                String auth = "Bearer " + newKey;
                client.perform(get("/api/v1/me").header("Authorization",auth)).andExpect(status().isOk());
                for (var uri : List.of("users","roles","projects","worker-groups","me/","me;ignored",
                        "llm/catalogue","llm/configuration","llm/usage/other","unknown"))
                    client.perform(get("/api/v1/" + uri).header("Authorization",auth)).andExpect(status().isForbidden());
                client.perform(post("/api/v1/llm/members").header("Authorization",auth)).andExpect(status().isForbidden());
                users.clearAccessKey(admin,"alice");
                assertThatThrownBy(() -> users.authenticate(newKey)).isInstanceOf(ServerException.class);
                assertThatThrownBy(() -> users.create(admin, new UserDirectory.User("test1","X","llm-admin",CHAT)))
                        .isInstanceOf(ServerException.class);
            }
            try (var users = open(file, db, true)) {
                var admin = users.authenticate(devKey("1000"));
                users.update(admin, "alice", new UserDirectory.UpdateUser("Alice","llm-admin",CHAT));
                assertThat(users.authenticate(users.issueAccessKey(admin,"alice").accessKey()).role()).isEqualTo("llm-admin");
            }
        }
        Files.write(file, backup);
        try (var restored = open(file, null, false)) {
            assertThat(restored.roles()).hasSize(2);
            assertThat(restored.containsUser("alice")).isFalse();
            assertThat(restored.authenticate(devKey("1000")).role()).isEqualTo("admin");
        }
    }

    @Test void readOnlyAndMalformedDirectoriesFailClosed() throws Exception {
        assertThatThrownBy(() -> new UserDirectory(projects, UserDirectoryStore.readOnly(JSON,SEED),Map.of(),ENABLED))
                .isInstanceOf(IllegalArgumentException.class);
        var file = Files.write(temp.resolve("users.json"), SEED.getContentAsByteArray());
        try (var users = open(file, null, true)) { assertThat(users.roles()).hasSize(4); }
        assertThatThrownBy(() -> new UserDirectory(projects, new FileUserDirectoryStore(JSON,file),
                Map.of("llm-member",List.of("users.manage")),ENABLED)).isInstanceOf(IllegalArgumentException.class);
        var seed = UserDirectoryStore.parseSeed(JSON,Files.readAllBytes(file));
        Files.write(file,UserDirectoryStore.renderSeed(JSON, new UserDirectory.Seed(seed.roles().subList(0,3),seed.users())));
        assertThatThrownBy(() -> open(file,null,true)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void failedPublicationLeavesNoAccount() throws Exception {
        var file = Files.write(temp.resolve("users.json"), SEED.getContentAsByteArray());
        try (var users = open(file, null, true)) { assertThat(users.roles()).hasSize(4); }
        var failing = new FileUserDirectoryStore.FilePublication() {
            @Override void write(Path pending, byte[] document) throws IOException { throw new IOException("fault"); }
        };
        try (var users = new UserDirectory(projects,new FileUserDirectoryStore(JSON,file,failing),Map.of(),ENABLED)) {
            assertThatThrownBy(() -> users.createLlmMember(users.authenticate(devKey("1000")),"alice","Alice"))
                    .isInstanceOfSatisfying(ServerException.class,
                            e -> assertThat(e.errorCode()).isEqualTo(ServerErrorCode.USER_DIRECTORY_UNAVAILABLE));
            assertThat(users.containsUser("alice")).isFalse();
        }
    }
}
