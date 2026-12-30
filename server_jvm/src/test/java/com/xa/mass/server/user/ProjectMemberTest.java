package com.xa.mass.server.user;

import com.xa.mass.server.assembly.controlplane.PgFixture;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.project.ProjectAssemblyProperties;
import com.xa.mass.server.project.ProjectDefinition;
import com.xa.mass.server.project.ProjectDirectory;
import com.xa.mass.server.user.UserDirectory.UpdateUser;
import com.xa.mass.server.user.UserDirectory.User;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import tools.jackson.databind.ObjectMapper;
import static com.xa.mass.server.testing.TaskCallers.devKey;
import static org.assertj.core.api.Assertions.*;

class ProjectMemberTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final UserDirectory.EnrollmentPolicy CHAT = new UserDirectory.EnrollmentPolicy(
            "chat", "chat.use", "chat.members.create", "/llm/", true, true, Set.of(), (db, id, supply) -> false);
    private final ProjectDirectory projects = new ProjectDirectory(new ProjectAssemblyProperties(
            List.of("chat", "messages", "batch-checks", "raw").stream()
                    .map(id -> ProjectDefinition.targeted(id, List.of("g"), null)).toList()), List.of());
    @TempDir Path temp;

    private Path seed() throws Exception {
        return Files.write(temp.resolve("users.json"),
                new ClassPathResource("users/development-directory.json").getContentAsByteArray());
    }

    @Test void aSingleLoginFollowsGrantsWithoutReplacingTheAccountOrKey() throws Exception {
        var file = seed();
        try (var db = PgFixture.open(file, file);
             var directory = new UserDirectory(projects, new PostgresUserDirectoryStore(db, JSON), Map.of(), CHAT)) {
            var admin = directory.authenticate(devKey("1000"));
            directory.create(admin, new User("alice", "Alice", "member", List.of()));
            var key = directory.issueAccessKey(admin, "alice").accessKey();
            assertThat(directory.current(directory.authenticate(key)).role().permissions()).isEmpty();
            directory.checkJoin("chat", "alice");
            directory.update(admin, "alice", new UpdateUser("Alice", "member", List.of("messages")));
            var before = directory.authenticate(key);
            before.require("messages.use", "messages");
            assertThat(before.hasPermission("chat.use")).isFalse();
            directory.checkJoin("chat", "alice");
            directory.update(admin, "alice", new UpdateUser("Alice", "member", List.of("messages", "chat")));
            var mixed = directory.authenticate(key);
            mixed.require("messages.use", "messages");
            mixed.require("chat.use", "chat");
            assertThatThrownBy(() -> directory.checkJoin("chat", "alice")).isInstanceOf(ServerException.class);
            var current = directory.update(admin, "alice", new UpdateUser("Alice", "member", List.of("chat")));
            assertThat(current.hasAccessKey()).isTrue();
            var consumer = directory.current(directory.authenticate(key));
            assertThat(consumer.role().permissions()).containsExactly("chat.use");
            assertThat(consumer.role().home()).isEqualTo("/llm/");
            assertThat(mixed.allowed("messages.use", "messages")).isTrue();
            directory.update(admin, "alice", new UpdateUser("Alice", "member", List.of("batch-checks")));
            var batch = directory.authenticate(key);
            batch.require("batch-checks.tasks", "batch-checks");
            assertThat(batch.hasPermission("credits.view")).isTrue();
            assertThat(batch.hasPermission("messages.use")).isFalse();
            assertThat(batch.hasPermission("chat.use")).isFalse();
            assertThat(batch.hasPermission("runtime.view")).isFalse();
            assertThat(batch.canRead("1000")).isFalse();
            directory.update(admin, "alice", new UpdateUser("Alice", "member", List.of()));
            assertThat(directory.current(directory.authenticate(key)).role().permissions()).isEmpty();
        }
    }

    @Test void onlyTheNamedMemberReceivesOperationalGrantsAndOnlyWhileEligible() throws Exception {
        var file = seed();
        try (var db = PgFixture.open(file, file)) {
            var grants = Map.of("1001", List.of("runtime.view", "batch-checks.configuration", "batch-checks.diagnostics"));
            var store = new PostgresUserDirectoryStore(db, JSON);
            var providers = new com.xa.mass.server.worker.preparation.WorkerProviderAdmission("");
            try (var directory = new UserDirectory(projects, store, Map.of(), CHAT, providers, grants)) {
                var admin = directory.authenticate(devKey("1000"));
                var ops = directory.authenticate(devKey("1001"));
                ops.requireProjectDefinition("raw");
                assertThatThrownBy(() -> ops.requireProject("raw")).isInstanceOf(ServerException.class);
                assertThat(directory.findUser("1001").effectivePermissions())
                        .contains("runtime.view", "batch-checks.configuration", "batch-checks.diagnostics")
                        .isEqualTo(directory.current(ops).role().permissions());
                assertThat(directory.findUser("1002").effectivePermissions())
                        .doesNotContain("runtime.view", "batch-checks.configuration", "batch-checks.diagnostics");
                var limited = directory.update(admin, "1001", new UpdateUser("Ops", "member", List.of("messages")));
                assertThat(limited.effectivePermissions()).contains("runtime.view")
                        .doesNotContain("batch-checks.configuration", "batch-checks.diagnostics");
                assertThat(directory.update(admin, "1001", new UpdateUser("Ops", "member", List.of("chat")))
                        .effectivePermissions()).containsExactly("chat.use");
                directory.update(admin, "1001", new UpdateUser("Ops", "member", List.of("raw")));
            }
            try (var restored = new UserDirectory(projects, new PostgresUserDirectoryStore(db, JSON))) {
                assertThat(restored.authenticate(devKey("1001")).hasPermission("runtime.view")).isFalse();
            }
            for (var bad : List.of(Map.of("1001", List.of("users.manage")), Map.of("1000", List.of("runtime.view")),
                    Map.of("missing", List.of("runtime.view")), Map.of("1001", List.of("runtime.view", "runtime.view"))))
                assertThatThrownBy(() -> new UserDirectory(projects, new PostgresUserDirectoryStore(db, JSON),
                        Map.of(), CHAT, providers, bad)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test void namedGrantCannotLeaveACommittedRoleThatFailsOnRestart() throws Exception {
        var file = seed();
        var grants = Map.of("1001", List.of("runtime.view"));
        var providers = new com.xa.mass.server.worker.preparation.WorkerProviderAdmission("");
        var toSupply = new UpdateUser("Vendor", "supplier", List.of());
        try (var db = PgFixture.open(file, file)) {
            String key;
            try (var directory = new UserDirectory(projects, new PostgresUserDirectoryStore(db, JSON),
                    Map.of(), CHAT, providers, grants)) {
                var admin = directory.authenticate(devKey("1000"));
                directory.loginProviders(new LoginProviders(new org.springframework.mock.env.MockEnvironment()
                        .withProperty("xa.mass.ingress.portal-origin", "https://example.test")
                        .withProperty("xa.mass.authentication.public-origin", "https://example.test")
                        .withProperty("xa.mass.authentication.github.enabled", "true")
                        .withProperty("xa.mass.authentication.github.client-id", "fixture")
                        .withProperty("xa.mass.authentication.github.client-secret-file",
                                Files.writeString(temp.resolve("github"), "fixture").toString())));
                var identity = new UserDirectory.Identity("github", "fixture", 1, "Member");
                directory.identity("1001", "github", identity, () -> {});
                var browser = directory.login(identity, null);
                var before = directory.findUser("1001");
                assertThatThrownBy(() -> directory.update(admin, "1001", toSupply))
                        .isInstanceOfSatisfying(ServerException.class, failure -> assertThat(failure.errorCode().code()).isEqualTo(18031));
                assertThat(directory.findUser("1001")).isEqualTo(before);
                assertThat(directory.authenticate(devKey("1001")).hasPermission("runtime.view")).isTrue();
                assertThat(directory.sessions.lookup(browser.token())).isNotNull();
                assertThat(directory.clearAccessKey(admin, "1001").enabled()).isTrue();
                assertThatThrownBy(() -> directory.authenticate(devKey("1001"))).isInstanceOf(ServerException.class);

                var empty = directory.update(admin, "1001", new UpdateUser("Ops", "member", List.of()));
                assertThat(empty.effectivePermissions()).isEmpty();
                assertThat(directory.sessions.lookup(browser.token())).isNotNull();
                assertThat(directory.setEnabled(admin, "1001", false).enabled()).isFalse();
                assertThat(directory.sessions.lookup(browser.token())).isNull();
                assertThatThrownBy(() -> directory.applicationCaller("1001")).isInstanceOf(ServerException.class);
                // Even dormant grants must be removed before changing the account category.
                assertThatThrownBy(() -> directory.update(admin, "1001", toSupply))
                        .isInstanceOfSatisfying(ServerException.class, failure -> assertThat(failure.errorCode().code()).isEqualTo(18031));
            }
            try (var reopened = new UserDirectory(projects, new PostgresUserDirectoryStore(db, JSON),
                    Map.of(), CHAT, providers, grants)) {
                var admin = reopened.authenticate(devKey("1000"));
                assertThat(reopened.findUser("1001").enabled()).isFalse();
                assertThat(reopened.findUser("1001").projectIds()).isEmpty();
                reopened.update(admin, "1001", new UpdateUser("Ops", "member", List.of("messages")));
                key = reopened.issueAccessKey(admin, "1001").accessKey();
                assertThat(reopened.authenticate(key).hasPermission("runtime.view")).isTrue();
            }
            try (var removed = new UserDirectory(projects, new PostgresUserDirectoryStore(db, JSON),
                    Map.of(), CHAT, providers, Map.of())) {
                var admin = removed.authenticate(devKey("1000"));
                assertThat(removed.authenticate(key).hasPermission("runtime.view")).isFalse();
                var supplier = removed.update(admin, "1001", toSupply);
                assertThat(supplier.effectivePermissions()).containsExactly("workers.provide");
                assertThat(supplier.enabled()).isFalse();
                assertThatThrownBy(() -> removed.authenticate(key)).isInstanceOf(ServerException.class);
                var vendor = removed.authenticate(removed.issueAccessKey(admin, "1001").accessKey());
                assertThat(vendor.hasPermission("runtime.view")).isFalse();
                assertThatThrownBy(() -> removed.checkJoin("chat", "1001")).isInstanceOf(ServerException.class);
            }
        }
    }

    @Test void platformMembersExistWithoutApplicationEnrollmentAndTheRetiredIdCannotBeRecreated() throws Exception {
        var file = seed();
        try (var db = PgFixture.open(file, file);
             var directory = new UserDirectory(projects, new PostgresUserDirectoryStore(db, JSON))) {
            var admin = directory.authenticate(devKey("1000"));
            assertThat(directory.roles()).extracting(UserDirectory.Role::id)
                    .containsExactlyInAnyOrder("admin", "member", "supplier", "agent");
            directory.create(admin, new User("alice", "Alice", "member", List.of("raw")));
            var key = directory.issueAccessKey(admin, "alice").accessKey();
            var member = directory.authenticate(key);
            member.require("platform.use", "raw");
            assertThat(directory.users()).filteredOn(user -> user.userId().equals("alice")).singleElement()
                    .satisfies(user -> assertThat(user.effectivePermissions()).containsExactlyInAnyOrder(
                            "platform.use", "console.view", "credits.view"));
            assertThatThrownBy(() -> directory.createRole(admin, new UserDirectory.NewRole(
                    "operator", "Retired", List.of("runtime.view"), null))).isInstanceOf(ServerException.class);
            assertThatThrownBy(() -> directory.create(admin, new User("other", "Other", "operator", List.of())))
                    .isInstanceOf(ServerException.class);
            assertThatThrownBy(() -> directory.update(admin, "alice", new UpdateUser("Alice", "operator", List.of())))
                    .isInstanceOf(ServerException.class);
            assertThat(directory.authenticate(key)).isEqualTo(member);
        }
    }
}
