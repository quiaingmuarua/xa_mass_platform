package com.xa.mass.server.user;

import com.xa.mass.server.api.AccessKeyFilter;
import com.xa.mass.server.api.ApiExceptionHandler;
import com.xa.mass.server.api.TaskCallerHttpConfiguration;
import com.xa.mass.server.api.v1.controller.UserController;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.project.ProjectAssemblyProperties;
import com.xa.mass.server.project.ProjectDefinition;
import com.xa.mass.server.project.ProjectDirectory;
import com.xa.mass.server.testing.TaskCallers;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;
import static com.xa.mass.server.testing.TaskCallers.devKey;
import com.xa.mass.server.task.access.TaskCaller;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class UserDirectoryTest {
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    @TempDir Path temp;

    private static ProjectDirectory projects() {
        return new ProjectDirectory(new ProjectAssemblyProperties(List.of(
                ProjectDefinition.targeted("messages", List.of("g"), null),
                ProjectDefinition.targeted("batch-checks", List.of("g"), null))), List.of());
    }
    private UserDirectory writable() { return TaskCallers.writableDevelopmentDirectory(temp, projects()); }
    private static UserDirectory builtIn() throws IOException {
        return new UserDirectory(MAPPER, new ClassPathResource("users/development-directory.json"), projects());
    }
    private static MockMvc client(UserDirectory directory) {
        return MockMvcBuilders.standaloneSetup(new UserController(directory)).setControllerAdvice(new ApiExceptionHandler())
                .setCustomArgumentResolvers(TaskCallerHttpConfiguration.resolver())
                .addFilters(new AccessKeyFilter(directory, MAPPER)).build();
    }
    private static String bearer(String userId) { return "Bearer " + devKey(userId); }
    private static ServerErrorCode code(Throwable error) { return ((ServerException) error).errorCode(); }

    @Test void httpProofSeedAndFocusedFixturesProduceTheSameRoleSnapshot() throws Exception {
        var proof = new UserDirectory(MAPPER, new ClassPathResource("users/proof-directory.json"),
                new ProjectDirectory(new ProjectAssemblyProperties(List.of()), List.of()));
        assertThat(proof.roles()).isEqualTo(builtIn().roles());
        // Fault-injection matchers compare the admitted value, including its immutable grants.
        assertThat(proof.authenticate(devKey("proof"))).isEqualTo(TaskCallers.caller("proof", "admin"));
    }

    @Test void writesArePersistedForTheNextServerAndReturnOnlyKeyPresence() throws Exception {
        try (var state = writable()) {
            var client = client(state);
            for (String route : List.of("me", "users", "roles", "worker-provider-groups")) {
                client.perform(get("/api/v1/" + route).header("Authorization", bearer("1000")))
                        .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"));
            }
            client.perform(post("/api/v1/users").header("Authorization", bearer("1000"))
                            .contentType(MediaType.APPLICATION_JSON).content("""
                            {"userId":"userc","displayName":"User C","role":"operator","projectIds":["messages"]}
                            """))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.userId").value("userc"))
                    .andExpect(jsonPath("$.workerProvider").value(false))
                    .andExpect(jsonPath("$.hasAccessKey").value(false));
            client.perform(put("/api/v1/users/userc").header("Authorization", bearer("1000"))
                            .contentType(MediaType.APPLICATION_JSON).content("""
                            {"displayName":"User C updated","role":"operator","projectIds":["batch-checks"]}
                            """))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.projectIds[0]").value("batch-checks"));
            client.perform(get("/api/v1/users").header("Authorization", bearer("1000")))
                    .andExpect(status().isOk()).andExpect(jsonPath("$[3].displayName").value("User C updated"))
                    .andExpect(jsonPath("$[0].hasAccessKey").value(true))
                    .andExpect(jsonPath("$[0].accessKeySha256").doesNotExist());
            client.perform(get("/api/v1/roles").header("Authorization", bearer("1000")))
                    .andExpect(jsonPath("$[1].permissions").value(org.hamcrest.Matchers.hasItem("messages.use")));
        }
        try (var restarted = TestDirectory.open(temp.resolve("users.json"),projects())) {
            assertThat(restarted.users()).extracting(UserDirectory.UserView::displayName).contains("User C updated");
        }
    }

    @Test void meReturnsTheDirectoryRecordAndRejectsMissingOrUnknownKeys() throws Exception {
        var client = client(builtIn());
        client.perform(get("/api/v1/me").header("Authorization", bearer("1001")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.userId").value("1001"))
                .andExpect(jsonPath("$.role.id").value("operator"))
                .andExpect(jsonPath("$.workerProvider").value(false))
                .andExpect(jsonPath("$.role.permissions").value(org.hamcrest.Matchers.hasItem("batch-checks.tasks")))
                .andExpect(jsonPath("$.projectIds[0]").value("batch-checks"));
        for (var header : List.of("", "Bearer ", "Bearer xak_dev_missing", "Basic eGFrX2Rldl8xMDAw", "Bearer not-a-key"))
            client.perform(header.isEmpty() ? get("/api/v1/me") : get("/api/v1/me").header("Authorization", header))
                    .andExpect(status().isUnauthorized()).andExpect(header().string("WWW-Authenticate", "Bearer"))
                    .andExpect(jsonPath("$.code").value(ServerErrorCode.UNAUTHENTICATED.code()));
        client.perform(get("/api/v1/me").header("Authorization", bearer("1000")).header("Authorization", bearer("1001")))
                .andExpect(status().isUnauthorized());
    }

    @Test void rejectsUnauthorizedInvalidSelfAndReadOnlyChangesWithoutChangingTheDirectory() throws Exception {
        try (var state = writable()) {
            var client = client(state);
            String valid = """
                    {"userId":"userc","displayName":"User C","role":"operator","projectIds":["messages"]}
                    """;
            client.perform(post("/api/v1/users").header("Authorization", bearer("1001"))
                    .contentType(MediaType.APPLICATION_JSON).content(valid)).andExpect(status().isForbidden());
            client.perform(post("/api/v1/users/1002/access-key").header("Authorization", bearer("1001")))
                    .andExpect(status().isForbidden());
            for (String invalid : List.of(valid.replace("userc", "1001"), valid.replace("operator", "service"),
                    valid.replace("messages", "unknown"), valid.replace("userc", "INVALID")))
                client.perform(post("/api/v1/users").header("Authorization", bearer("1000"))
                        .contentType(MediaType.APPLICATION_JSON).content(invalid)).andExpect(status().isBadRequest());
            for (var self : List.of(post("/api/v1/users/1000/access-key"), delete("/api/v1/users/1000/access-key")))
                client.perform(self.header("Authorization", bearer("1000"))).andExpect(status().isBadRequest());
            assertThat(state.users()).hasSize(3);
            var admin = state.authenticate(devKey("1000"));
            var granted = new java.util.ArrayList<>(List.of("messages"));
            var user = state.create(admin, new UserDirectory.User("userc", "C", "operator", granted));
            granted.add("batch-checks");
            assertThat(user.projectIds()).containsExactly("messages");
            assertThatThrownBy(() -> user.projectIds().add("example")).isInstanceOf(UnsupportedOperationException.class);
        }
        var readOnly = builtIn();
        client(readOnly).perform(post("/api/v1/users/1001/access-key").header("Authorization", bearer("1000")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value(ServerErrorCode.USER_DIRECTORY_CONFLICT.code()));
        assertThat(readOnly.authenticate(devKey("1001")).userId()).isEqualTo("1001");
    }

    @Test void providerGrantSurvivesLegacyEditsFileRestartAndKeyRotation() throws Exception {
        String key;
        try (var state = writable()) {
            var mvc = client(state);
            var update = put("/api/v1/users/1002").contentType(MediaType.APPLICATION_JSON);
            String base = """
                    {"displayName":"External supplier","role":"supplier","projectIds":[]}
                    """.strip();
            String grant = base.replace("[]", "[],\"workerProvider\":true");
            mvc.perform(put("/api/v1/users/1002").header("Authorization", bearer("1001"))
                    .contentType(MediaType.APPLICATION_JSON).content(grant)).andExpect(status().isForbidden());
            mvc.perform(update.header("Authorization", bearer("1000")).content(grant))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(18022));
            var admin = state.findCaller("1000");
            assertThatThrownBy(() -> state.replaceWorkerGroups(admin,"1002",List.of("supply"))).isInstanceOf(ServerException.class);
            state.setEnabled(admin,"1002", false);
            state.update(admin,"1002",new UserDirectory.UpdateUser("Provider","supplier",List.of()));
            String path = "/api/v1/users/1002/worker-groups";
            mvc.perform(get("/api/v1/worker-provider-groups").header("Authorization", bearer("1000")))
                    .andExpect(status().isOk()).andExpect(jsonPath("$[0]").value("supply"));
            for (var invalid : List.of("{}", "{\"workerGroupIds\":[\"closed\"]}", "{\"workerGroupIds\":[\"supply\",\"supply\"]}"))
                mvc.perform(put(path).header("Authorization", bearer("1000"))
                        .contentType(MediaType.APPLICATION_JSON).content(invalid)).andExpect(status().isBadRequest());
            mvc.perform(put(path).header("Authorization", bearer("1000"))
                    .contentType(MediaType.APPLICATION_JSON).content("{\"workerGroupIds\":[\"supply\"]}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.workerProvider").value(true));
            mvc.perform(put("/api/v1/users/1002").header("Authorization", bearer("1000"))
                    .contentType(MediaType.APPLICATION_JSON).content(base)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.workerProvider").value(true));
            key = state.issueAccessKey(state.authenticate(devKey("1000")), "1002").accessKey();
        }
        try (var restarted = TestDirectory.open(temp.resolve("users.json"),projects())) {
            var provider = restarted.authenticate(key);
            assertThat(provider.workerGroupIds()).containsExactly("supply");
            assertThatThrownBy(() -> provider.requireProject("messages")).isInstanceOf(ServerException.class);
            client(restarted).perform(get("/api/v1/me").header("Authorization", "Bearer " + key))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.workerProvider").value(true));
            restarted.replaceWorkerGroups(restarted.authenticate(devKey("1000")), "1002", List.of());
            assertThat(restarted.authenticate(key).workerGroupIds()).isEmpty();
        }
    }

    @Test void issuedKeysAreShownOnceReplacePreviousKeysAndSurviveRestart() throws Exception {
        String issued;
        try (var state = writable()) {
            var client = client(state);
            var body = client.perform(post("/api/v1/users/1001/access-key").header("Authorization", bearer("1000")))
                    .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.userId").value("1001")).andReturn().getResponse().getContentAsString();
            issued = MAPPER.readTree(body).get("accessKey").asString();
            assertThat(issued).matches("xak_[A-Za-z0-9_-]{43}");
            assertThatThrownBy(() -> state.authenticate(devKey("1001")))
                    .satisfies(error -> assertThat(code(error)).isEqualTo(ServerErrorCode.UNAUTHENTICATED));
            client.perform(get("/api/v1/me").header("Authorization", "Bearer " + issued))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.userId").value("1001"));
            assertThat(Files.readString(temp.resolve("users.json"), StandardCharsets.UTF_8))
                    .doesNotContain(issued, UserDirectory.hash(issued));
        }
        try (var database = com.xa.mass.server.assembly.controlplane.PgFixture.open(temp.resolve("users.json"));
             var conn = database.connection(); var q = conn.createStatement();
             var row = q.executeQuery("SELECT access_key_sha256 FROM platform.users WHERE user_id='1001'")) {
            assertThat(row.next()).isTrue();
            assertThat(row.getString(1)).isEqualTo(UserDirectory.hash(issued));
        }
        try (var restarted = TestDirectory.open(temp.resolve("users.json"),projects())) {
            assertThat(restarted.authenticate(issued).userId()).isEqualTo("1001");
            var cleared = restarted.setEnabled(restarted.authenticate(devKey("1000")), "1001", false);
            assertThat(cleared.hasAccessKey()).isFalse();
            assertThatThrownBy(() -> restarted.authenticate(issued))
                    .satisfies(error -> assertThat(code(error)).isEqualTo(ServerErrorCode.UNAUTHENTICATED));
        }
    }

    @Test void roleAndProjectsComeFromTheCurrentRecordWhileAdmittedCallersKeepTheirSnapshot() throws Exception {
        try (var state = writable()) {
            var admin = state.authenticate(devKey("1000"));
            var actor = state.authenticate(devKey("1001"));
            actor.requireProject("messages");
            assertThatThrownBy(() -> actor.requireProject("other")).isInstanceOf(ServerException.class);
            assertThatThrownBy(() -> actor.selectUser("1002")).isInstanceOf(ServerException.class);
            state.update(admin, "1001", new UserDirectory.UpdateUser("A", "operator", List.of("batch-checks")));
            actor.requireProject("messages");
            assertThatThrownBy(() -> state.authenticate(devKey("1001")).requireProject("messages")).isInstanceOf(ServerException.class);
            var promote = new UserDirectory.UpdateUser("A","admin",List.of(),null,true);
            assertThatThrownBy(() -> state.clearAccessKey(admin, "1001")).isInstanceOf(ServerException.class);
            assertThat(state.update(admin, "1001", promote).enabled()).isFalse();
            assertThatThrownBy(() -> state.authenticate(devKey("1001"))).isInstanceOf(ServerException.class);
            var promoted = state.authenticate(state.issueAccessKey(admin,"1001").accessKey());
            assertThat(promoted.role()).isEqualTo("admin");
            assertThat(promoted.identityKey()).isEqualTo(actor.identityKey());
            promoted.requirePermission("users.manage");
            state.setEnabled(admin,"1001", false);
            state.update(admin, "1001", new UserDirectory.UpdateUser("A", "operator", List.of("messages")));
            promoted.requirePermission("users.manage");
            assertThatThrownBy(() -> state.authenticate(devKey("1001")).requirePermission("users.manage")).isInstanceOf(ServerException.class);
        }
    }

    @Test void deploymentRoleGrantsApplyToAdmissionAndMeWithoutPersistingTheGrant() throws Exception {
        Path file = temp.resolve("legacy-users.json");
        try (var input = new ClassPathResource("users/development-directory.json").getInputStream()) {
            Files.writeString(file, new String(input.readAllBytes(), StandardCharsets.UTF_8)
                    .replace("\"chat.use\", ", ""));
        }
        try (var db=com.xa.mass.server.assembly.controlplane.PgFixture.open(file,file);
             var state = new UserDirectory(projects(), new PostgresUserDirectoryStore(db,MAPPER),
                Map.of("admin", List.of("chat.use")))) {
            var admin = state.authenticate(devKey("1000"));
            admin.requirePermission("chat.use");
            admin.requirePermission("users.manage");
            assertThatThrownBy(() -> state.authenticate(devKey("1001")).requirePermission("chat.use"))
                    .isInstanceOf(ServerException.class);
            client(state).perform(get("/api/v1/me").header("Authorization", bearer("1000")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.role.permissions").value(org.hamcrest.Matchers.hasItem("chat.use")));
            state.update(admin, "1001", new UserDirectory.UpdateUser("Changed", "operator", List.of("messages")));
        }
        try (var reopened = TestDirectory.open(file,projects())) {
            assertThatThrownBy(() -> reopened.authenticate(devKey("1000")).requirePermission("chat.use"))
                    .isInstanceOf(ServerException.class);
            assertThat(reopened.users()).extracting(UserDirectory.UserView::displayName).contains("Changed");
        }
    }

    @Test void duplicateConcurrentCreatesHaveOneWinner() throws Exception {
        try (var state = writable(); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var admin = state.authenticate(devKey("1000"));
            var results = executor.invokeAll(java.util.stream.IntStream.range(0, 8).mapToObj(index -> (java.util.concurrent.Callable<Boolean>) () -> {
                try { state.create(admin, new UserDirectory.User("userc", "C", "operator", List.of("messages"))); return true; }
                catch (ServerException conflict) { return false; }
            }).toList());
            int winners = 0;
            for (var result : results) if (result.get()) winners++;
            assertThat(winners).isEqualTo(1);
            assertThat(state.users()).hasSize(4);
        }
    }

    @Test void admittedBusinessWorkDoesNotHoldTheDirectoryGateOrChangeIdentityMidOperation() throws Exception {
        try (var state = writable(); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var admitted = new java.util.concurrent.CountDownLatch(1);
            var release = new java.util.concurrent.CountDownLatch(1);
            var work = executor.submit(() -> {
                var caller = state.authenticate(devKey("1001"));
                admitted.countDown();
                if (!release.await(5, java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("Business gate timed out");
                caller.requireProject("messages");
                return caller.identityKey();
            });
            try {
                assertThat(admitted.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                executor.submit(() -> state.update(state.authenticate(devKey("1000")), "1001",
                        new UserDirectory.UpdateUser("A changed", "operator", List.of())))
                        .get(5, java.util.concurrent.TimeUnit.SECONDS);
                assertThatThrownBy(() -> state.authenticate(devKey("1001")).requireProject("messages")).isInstanceOf(ServerException.class);
            } finally { release.countDown(); }
            assertThat(work.get(5, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo("user:1001");
        }
    }

    @Test void loadRejectsMalformedDuplicateAndUnknownKeyFields() throws Exception {
        String base = new String(new ClassPathResource("users/development-directory.json").getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        String devAdminHash = UserDirectory.hash(devKey("1000"));
        for (String invalid : List.of(
                base.replace(devAdminHash, "ABC"),
                base.replace(UserDirectory.hash(devKey("1001")), devAdminHash),
                base.replace("\"accessKeySha256\"", "\"accessKey\""))) {
            Path file = Files.writeString(temp.resolve("invalid-" + Integer.toHexString(invalid.hashCode()) + ".json"), invalid);
            assertThatThrownBy(() -> new UserDirectory(MAPPER, new org.springframework.core.io.FileSystemResource(file), projects())).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test void accessUsesTheSeedRolePolicyRatherThanRoleNameBranches() throws Exception {
        var roles = builtIn().roles().stream().map(role -> role.id().equals("operator")
                ? new UserDirectory.Role(role.id(), role.label(), List.of("platform.use", "runtime.view", "users.manage"), "all", "assigned", role.home())
                : role.id().equals("admin") ? new UserDirectory.Role(role.id(), role.label(), List.of("platform.use","platform.manage","users.manage"), role.taskScope(), role.projectScope(), role.home()) : role).toList();
        var users = builtIn().users().stream().map(user -> new UserDirectory.SeedUser(user.userId(), user.displayName(), user.role(),
                user.projectIds(), UserDirectory.hash(devKey(user.userId())),List.of(),user.allProjects())).toList();
        var state = new UserDirectory(MAPPER, new org.springframework.core.io.ByteArrayResource(
                MAPPER.writeValueAsBytes(new UserDirectory.Seed(roles, users))),
                new ProjectDirectory(new ProjectAssemblyProperties(List.of()), List.of()));
        var operator = state.authenticate(devKey("1001"));
        operator.requirePermission("runtime.view");
        assertThatThrownBy(() -> state.create(operator, new UserDirectory.User("hostb", "Host B", "operator", List.of(), List.of("supply"))))
                .satisfies(error -> assertThat(code(error)).isEqualTo(ServerErrorCode.TASK_ACCESS_DENIED));
        assertThat(operator.canRead("1002")).isTrue();
        assertThat(operator.selectUser("1002")).isEqualTo("1002");
        assertThatThrownBy(() -> operator.requireProject("unassigned")).isInstanceOf(ServerException.class);
        assertThatThrownBy(() -> state.authenticate(devKey("1000")).requirePermission("runtime.view")).isInstanceOf(ServerException.class);
    }

    @Test void identicalRoleCanBeBoundToThePlatformOrOnlyAnExplicitProject() throws Exception {
        try (var state = writable()) {
            var admin = state.authenticate(devKey("1000"));
            state.create(admin,new UserDirectory.User("local","Local","admin",List.of("messages")));
            var local=state.authenticate(state.issueAccessKey(admin,"local").accessKey());
            local.require("projects.manage","messages");
            assertThatThrownBy(() -> local.require("projects.manage","batch-checks")).isInstanceOf(ServerException.class);
            for (String permission : List.of("users.manage","runtime.view","platform.use","platform.manage",
                    "workers.provide","credits.manage","customers.create"))
                assertThat(local.hasPermission(permission)).isFalse();
            assertThatThrownBy(() -> state.create(local,new UserDirectory.User("more","More","operator",List.of())))
                    .isInstanceOf(ServerException.class);
            state.update(admin,"local",new UserDirectory.UpdateUser("Local","admin",List.of()));
            var empty=state.findCaller("local");
            assertThat(empty.allowed("projects.manage","messages")).isFalse();
            assertThatThrownBy(empty::requirePlatformManagement).isInstanceOf(ServerException.class);
            assertThat(state.current(empty).role().projectScope()).isEqualTo("assigned");
            assertThatThrownBy(() -> state.create(admin,new UserDirectory.User("bad1","Bad","operator",List.of(),List.of(),true)))
                    .isInstanceOf(ServerException.class);
        }
    }

    @Test void businessChecksNeverUseRoleNames() {
        for (String name : List.of("operator","admin","renamed")) {
            var user = new UserDirectory.User("usera","A",name,List.of("messages"));
            var allowed=TaskCaller.fromDirectory(user,new UserDirectory.Role(name,"any",
                    List.of("projects.manage"),"own","assigned","/"));
            allowed.require("projects.manage","messages");
            assertThatThrownBy(allowed::requirePlatformManagement).isInstanceOf(ServerException.class);
            var denied=TaskCaller.fromDirectory(user,new UserDirectory.Role(name,"any",
                    List.of(),"own","assigned","/"));
            assertThatThrownBy(() -> denied.require("projects.manage","messages")).isInstanceOf(ServerException.class);
        }
    }
}
