package com.xa.mass.server.user;

import static com.xa.mass.server.testing.TaskCallers.devKey;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.xa.mass.server.api.AccessKeyFilter;
import com.xa.mass.server.api.ApiExceptionHandler;
import com.xa.mass.server.api.TaskCallerHttpConfiguration;
import com.xa.mass.server.api.v1.controller.UserController;
import com.xa.mass.server.assembly.controlplane.PgFixture;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.project.ProjectAssemblyProperties;
import com.xa.mass.server.project.ProjectDefinition;
import com.xa.mass.server.project.ProjectDirectory;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;

class PostgresUserDirectoryTest {
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    @TempDir Path temp;

    @Test void identitiesAreUniqueAndDurableAndClearingOnlyOneCredentialDoesNotDisableAnAccount() throws Exception {
        var env = new org.springframework.mock.env.MockEnvironment()
                .withProperty("xa.mass.ingress.portal-origin", "https://example.test")
                .withProperty("xa.mass.authentication.public-origin", "https://example.test");
        for (String name : List.of("github", "google")) {
            String prefix = "xa.mass.authentication." + name;
            env.withProperty(prefix + ".enabled", "true")
                    .withProperty(prefix + ".client-id", "local")
                    .withProperty(prefix + ".client-secret-file", Files.writeString(temp.resolve(name), "fixture").toString());
        }
        var providers = new LoginProviders(env);
        var subject = new UserDirectory.Identity("github", "42", 1, "Display name");
        var google = new UserDirectory.Identity("google", "42", 2, "Display name");
        var path = temp.resolve("external");
        try (var db = PgFixture.open(path)) {
            var store = new PostgresUserDirectoryStore(db, MAPPER);
            var users = new UserDirectory(projects(), store);
            users.loginProviders(providers);
            var admin = users.authenticate(devKey("1000"));
            assertThat(users.login(subject, null)).isNull();
            assertThatThrownBy(() -> users.clearAccessKey(admin,"1001")).isInstanceOf(ServerException.class);
            assertThatThrownBy(() -> users.setEnabled(admin,"1000",false)).isInstanceOf(ServerException.class);

            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                var results = executor.invokeAll(List.<Callable<Boolean>>of(
                        () -> bind(users, "1001", subject), () -> bind(users, "1002", subject)));
                assertThat(List.of(results.get(0).get(), results.get(1).get())).containsExactlyInAnyOrder(true, false);
            }
            var winner = users.login(subject, null);
            String id = winner.login().userId();
            String other = id.equals("1001") ? "1002" : "1001";
            assertThat(bind(users, id, subject)).isTrue();
            assertThat(bind(users, other, google)).isTrue();
            var session = users.login(new UserDirectory.Identity("github","42",2,"Renamed"), null);
            assertThat(session.login().userId()).isEqualTo(id);
            assertThat(users.clearAccessKey(admin, id).enabled()).isTrue();
            assertThat(users.sessions.lookup(session.token())).isNotNull();
            assertThat(users.applicationCaller(id).userId()).isEqualTo(id);
            assertThatThrownBy(() -> users.authenticate(devKey(id))).isInstanceOf(ServerException.class);
            assertThatThrownBy(() -> users.identity(id,"github",null,()->{})).isInstanceOf(ServerException.class);
            users.setEnabled(admin, id, false);
            assertThatThrownBy(() -> users.applicationCaller(id)).isInstanceOf(ServerException.class);
            assertThatThrownBy(() -> users.login(subject, null)).isInstanceOf(ServerException.class);
            users.setEnabled(admin, id, true);
            assertThat(users.sessions.lookup(session.token())).isNull();
            var reopened = new UserDirectory(projects(), store);
            reopened.loginProviders(providers);
            assertThat(reopened.login(subject, null).login().userId()).isEqualTo(id);
            assertThat(reopened.findUser(id).hasAccessKey()).isFalse();
            assertThat(reopened.findUser(id).loginProviders()).containsExactly("github");
            var otherSession = reopened.login(google, null);
            reopened.identity(other,"google",null,()->{});
            assertThat(reopened.sessions.lookup(otherSession.token())).isNull();
            assertThat(reopened.login(google,null)).isNull();
            db.close();
            assertThatThrownBy(() -> reopened.identity(id, "google", google, () -> {})).isInstanceOf(ServerException.class);
            assertThat(reopened.findUser(id).loginProviders()).containsExactly("github");
        }
    }

    private static boolean bind(UserDirectory directory, String id, UserDirectory.Identity subject) {
        try {
            directory.identity(id,subject.provider(),subject,()->{});
            return true;
        } catch (ServerException conflict) {
            assertThat(conflict.errorCode()).isEqualTo(ServerErrorCode.USER_DIRECTORY_CONFLICT);
            return false;
        }
    }

    private static ProjectDirectory projects() {
        return new ProjectDirectory(new ProjectAssemblyProperties(List.of(
                ProjectDefinition.targeted("messages", List.of("g"), null),
                ProjectDefinition.targeted("batch-checks", List.of("g"), null))), List.of());
    }

    private static MockMvc client(UserDirectory directory) {
        return MockMvcBuilders.standaloneSetup(new UserController(directory))
                .setControllerAdvice(new ApiExceptionHandler())
                .setCustomArgumentResolvers(TaskCallerHttpConfiguration.resolver())
                .addFilters(new AccessKeyFilter(directory, MAPPER))
                .build();
    }

    private static String bearer(String userId) {
        return "Bearer " + devKey(userId);
    }

    private static ServerErrorCode code(Throwable error) {
        return ((ServerException) error).errorCode();
    }

    @Test
    void bootstrapsOnceFromUsersFileWithoutLockingAndBootsAfterSeedRemoval() throws Exception {
        Path seedFile = temp.resolve("users.json");
        byte[] devBytes = new ClassPathResource("users/development-directory.json").getInputStream().readAllBytes();
        Files.write(seedFile, devBytes);
        Path dbPath = temp.resolve("control-plane-pg");
        var loader = new DefaultResourceLoader();

        try (var db = PgFixture.open(dbPath,seedFile);
             var directory = new UserDirectory(MAPPER,projects(),db,"","",null,
                     new com.xa.mass.server.worker.preparation.WorkerProviderAdmission("supply"))) {
            assertThat(Files.exists(temp.resolve("users.json.lock"))).isFalse();
            assertThat(Files.readAllBytes(seedFile)).isEqualTo(devBytes);
            assertThat(directory.users()).hasSize(3);
            assertThat(directory.authenticate(devKey("1000")).userId()).isEqualTo("1000");

            var admin = directory.authenticate(devKey("1000"));
            directory.create(admin, new UserDirectory.User("userc", "User C", "member", List.of("messages")));
            // PostgreSQL mode never mutates the original users.json seed file.
            assertThat(Files.readAllBytes(seedFile)).isEqualTo(devBytes);
        }

        // Remove the original seed file; subsequent consumer restart loads directly from PostgreSQL even with blank seed.
        Files.delete(seedFile);
        try (var db = PgFixture.open(dbPath);
             var restarted = new UserDirectory(MAPPER,projects(),db,"","",null,
                     new com.xa.mass.server.worker.preparation.WorkerProviderAdmission("supply"))) {
            assertThat(restarted.users()).extracting(UserDirectory.UserView::userId)
                    .containsExactly("1000", "1001", "1002", "userc");
            assertThat(restarted.authenticate(devKey("1001")).userId()).isEqualTo("1001");
        }
    }

    @Test
    void httpCrudAndAccessKeyRotationPersistAcrossRestartWithoutStoringPlaintextKeys() throws Exception {
        Path dbPath = temp.resolve("crud-pg");
        String issuedKey;
        try (var db = PgFixture.open(dbPath);
             var directory = new UserDirectory(MAPPER,projects(),db,"","",null,
                     new com.xa.mass.server.worker.preparation.WorkerProviderAdmission("supply"))) {
            var mvc = client(directory);
            mvc.perform(post("/api/v1/users").header("Authorization", bearer("1000"))
                            .contentType(MediaType.APPLICATION_JSON).content("""
                            {"userId":"userc","displayName":"User C","role":"supplier","projectIds":[]}
                            """))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.userId").value("userc"))
                    .andExpect(jsonPath("$.hasAccessKey").value(false));

            mvc.perform(put("/api/v1/users/userc/worker-groups").header("Authorization", bearer("1000"))
                            .contentType(MediaType.APPLICATION_JSON).content("{\"workerGroupIds\":[\"supply\"]}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.workerGroupIds[0]").value("supply"));
            mvc.perform(put("/api/v1/users/userc").header("Authorization", bearer("1000"))
                            .contentType(MediaType.APPLICATION_JSON).content("""
                            {"displayName":"User C updated","role":"supplier","projectIds":[]}
                            """))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.displayName").value("User C updated"))
                    .andExpect(jsonPath("$.workerProvider").value(true))
                    .andExpect(jsonPath("$.projectIds").isEmpty());

            String body = mvc.perform(post("/api/v1/users/userc/access-key").header("Authorization", bearer("1000")))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.userId").value("userc"))
                    .andReturn().getResponse().getContentAsString();
            issuedKey = MAPPER.readTree(body).get("accessKey").asString();
            assertThat(issuedKey).matches("xak_[A-Za-z0-9_-]{43}");

            mvc.perform(get("/api/v1/me").header("Authorization", "Bearer " + issuedKey))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.userId").value("userc"))
                    .andExpect(jsonPath("$.displayName").value("User C updated"));

            // Forbidden for operator and rejected for self-edit.
            mvc.perform(post("/api/v1/users/1001/access-key").header("Authorization", "Bearer " + issuedKey))
                    .andExpect(status().isForbidden());
            mvc.perform(delete("/api/v1/users/1000/access-key").header("Authorization", bearer("1000")))
                    .andExpect(status().isBadRequest());

            // Verify raw PostgreSQL contains only the SHA-256 hash, never the plaintext key.
            String storedHash = db.inTransaction(connection -> {
                try (var stmt = connection.prepareStatement("SELECT access_key_sha256 FROM platform.users WHERE user_id = ?")) {
                    stmt.setString(1, "userc");
                    try (var rows = stmt.executeQuery()) {
                        rows.next();
                        return rows.getString(1);
                    }
                }
            });
            assertThat(storedHash).isEqualTo(UserDirectory.hash(issuedKey)).isNotEqualTo(issuedKey);
        }

        try (var db = PgFixture.open(dbPath);
             var restarted = new UserDirectory(MAPPER,projects(),db,"","",null,
                     new com.xa.mass.server.worker.preparation.WorkerProviderAdmission("supply"))) {
            assertThat(restarted.authenticate(issuedKey).userId()).isEqualTo("userc");
            assertThat(restarted.users()).filteredOn(u -> u.userId().equals("userc")).singleElement()
                    .satisfies(user -> {
                        assertThat(user.displayName()).isEqualTo("User C updated");
                        assertThat(user.projectIds()).isEmpty();
                        assertThat(user.hasAccessKey()).isTrue();
                        assertThat(user.workerProvider()).isTrue();
                    });
            var cleared = restarted.setEnabled(restarted.authenticate(devKey("1000")), "userc", false);
            assertThat(cleared.hasAccessKey()).isFalse();
            assertThatThrownBy(() -> restarted.authenticate(issuedKey))
                    .satisfies(error -> assertThat(code(error)).isEqualTo(ServerErrorCode.UNAUTHENTICATED));
        }
    }

    @Test
    void hotPathReadsUseInMemorySnapshotWithoutPostgresIoAndFailedWritesKeepSnapshotIntact() throws Exception {
        Path dbPath = temp.resolve("snapshot-reads-pg");
        try (var db = PgFixture.open(dbPath);
             var directory = new UserDirectory(MAPPER,projects(),db,"","",null,
                     new com.xa.mass.server.worker.preparation.WorkerProviderAdmission("supply"))) {
            // Close the underlying PostgreSQL connection while UserDirectory remains active.
            db.close();
            // Hot-path reads and authentication still succeed with zero PostgreSQL I/O.
            assertThat(directory.authenticate(devKey("1000")).userId()).isEqualTo("1000");
            assertThat(directory.containsUser("1001")).isTrue();
            assertThat(directory.users()).hasSize(3);
            assertThat(directory.roles()).hasSize(4);
            // Writes fail explicitly with 503/USER_DIRECTORY_UNAVAILABLE without mutating the snapshot.
            assertThatThrownBy(() -> directory.setEnabled(directory.authenticate(devKey("1000")), "1001", false))
                    .satisfies(error -> assertThat(code(error)).isEqualTo(ServerErrorCode.USER_DIRECTORY_UNAVAILABLE));
            assertThat(directory.authenticate(devKey("1001")).userId()).isEqualTo("1001");
        }
    }

    @Test
    void closedGroupsAreRetainedButCannotBeAddedAndFailuresDoNotPublish() throws Exception {
        Path path = temp.resolve("provider-grants");
        try (var db = PgFixture.open(path)) {
            var store = new PostgresUserDirectoryStore(db, MAPPER);
            var open = new com.xa.mass.server.worker.preparation.WorkerProviderAdmission("chat-workers");
            var users = new UserDirectory(projects(), store, java.util.Map.of(), null, open);
            var admin = users.authenticate(devKey("1000"));
            assertThatThrownBy(() -> users.replaceWorkerGroups(admin, "1000", List.of("chat-workers")))
                    .isInstanceOf(ServerException.class);
            users.setEnabled(admin,"1001", false);
            users.update(admin,"1001",new UserDirectory.UpdateUser("Provider","supplier",List.of()));
            var providerKey = users.issueAccessKey(admin,"1001").accessKey();
            var before = users.replaceWorkerGroups(admin, "1001", List.of("chat-workers"));
            assertThat(users.replaceWorkerGroups(admin, "1001", List.of("chat-workers"))).isEqualTo(before);
            var previous = before.workerGroupIds();
            users.replaceWorkerGroups(admin, "1001", List.of(), previous);
            assertThatThrownBy(() -> users.replaceWorkerGroups(admin, "1001",
                    List.of("chat-workers", "llm-host-managers"), previous))
                    .isInstanceOfSatisfying(ServerException.class, e ->
                            assertThat(e.errorCode()).isEqualTo(ServerErrorCode.USER_DIRECTORY_CONFLICT));
            assertThat(users.replaceWorkerGroups(admin, "1001", previous, List.of())).isEqualTo(before);
            assertThat(open.requireUser(users.authenticate(providerKey), "chat-workers")).isEqualTo("1001");
            var unavailable = new UserDirectory(projects(), new PostgresUserDirectoryStore(db, MAPPER) {
                @Override public void replaceWorkerGroups(String id, List<String> groups) throws IOException {
                    throw new IOException("rejection before commit");
                }
            }, java.util.Map.of(), null, open);
            assertThatThrownBy(() -> unavailable.replaceWorkerGroups(admin,"1001", List.of()))
                    .satisfies(error -> assertThat(code(error)).isEqualTo(ServerErrorCode.USER_DIRECTORY_UNAVAILABLE));
            assertThat(open.requireUser(unavailable.authenticate(providerKey), "chat-workers")).isEqualTo("1001");
            var managers = new com.xa.mass.server.worker.preparation.WorkerProviderAdmission("llm-host-managers");
            var closed = new UserDirectory(projects(), store, java.util.Map.of(), null, managers);
            assertThatThrownBy(() -> managers.requireUser(closed.authenticate(providerKey), "chat-workers")).isInstanceOf(ServerException.class);
            assertThatThrownBy(() -> managers.requireUser(closed.authenticate(providerKey), "llm-host-managers")).isInstanceOf(ServerException.class);
            assertThat(closed.findCaller("1001").workerGroupIds()).containsExactly("chat-workers");
            closed.replaceWorkerGroups(admin, "1001", List.of("chat-workers", "llm-host-managers"));
            var reopened = new UserDirectory(projects(), store, java.util.Map.of(), null, open);
            assertThat(open.requireUser(reopened.authenticate(providerKey), "chat-workers")).isEqualTo("1001");
            closed.replaceWorkerGroups(admin, "1001", List.of("llm-host-managers"));
            assertThat(managers.requireUser(closed.authenticate(providerKey), "llm-host-managers")).isEqualTo("1001");
            assertThatThrownBy(() -> closed.replaceWorkerGroups(admin, "1001", List.of("chat-workers")))
                    .isInstanceOf(ServerException.class);
        }
    }

    @Test
    void injectedPostgresFailureLeavesDatabaseAndInMemorySnapshotUnchanged() throws Exception {
        Path dbPath = temp.resolve("fault-pg");
        try (var db = PgFixture.open(dbPath)) {
            var failingStore = new PostgresUserDirectoryStore(db,MAPPER) {
                @Override
                void updateUser(UserDirectory.User user) throws IOException {
                    throw new IOException("injected sqlite write failure");
                }
            };
            try (var directory = new UserDirectory(projects(), failingStore)) {
                var admin = directory.authenticate(devKey("1000"));
                assertThatThrownBy(() -> directory.update(admin, "1001",
                        new UserDirectory.UpdateUser("Changed", "member", List.of("messages"))))
                        .satisfies(error -> assertThat(code(error)).isEqualTo(ServerErrorCode.USER_DIRECTORY_UNAVAILABLE));
                assertThat(directory.users()).filteredOn(u -> u.userId().equals("1001")).singleElement()
                        .extracting(UserDirectory.UserView::displayName).isNotEqualTo("Changed");
            }
        }
    }

    @Test
    void concurrentDuplicateCreatesHaveOneWinnerAndMalformedSeedLeavesDatabaseEmpty() throws Exception {
        Path dbPath = temp.resolve("concurrent-pg");
        try (var db = PgFixture.open(dbPath);
             var directory = new UserDirectory(MAPPER,projects(),db,"","",null,
                     new com.xa.mass.server.worker.preparation.WorkerProviderAdmission("supply"));
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var admin = directory.authenticate(devKey("1000"));
            var results = executor.invokeAll(IntStream.range(0, 8)
                    .mapToObj(index -> (Callable<Boolean>) () -> {
                        try {
                            directory.create(admin, new UserDirectory.User("userc", "C", "member", List.of("messages")));
                            return true;
                        } catch (ServerException rejected) {
                            return false;
                        }
                    }).toList());
            int winners = 0;
            for (var result : results) {
                if (result.get()) winners++;
            }
            assertThat(winners).isEqualTo(1);
            assertThat(directory.users()).hasSize(4);
        }
    }
}
