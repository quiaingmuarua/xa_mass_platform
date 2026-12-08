package com.xa.mass.server.project;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.xa.mass.server.assembly.controlplane.ControlPlaneDatabase;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.project.ProjectDefinition.PoolBinding;
import com.xa.mass.server.project.ProjectDefinition.TargetedBinding;
import com.xa.mass.server.project.ProjectDirectory.CreateProjectRequest;
import com.xa.mass.server.project.ProjectDirectory.PoolBindingInput;
import com.xa.mass.server.project.ProjectDirectory.TargetedBindingInput;
import com.xa.mass.server.project.ProjectDirectory.UpdateProjectRequest;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.testing.TaskCallers;
import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.workermatching.WorkerMatchingCatalog;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import tools.jackson.databind.ObjectMapper;

class SqliteProjectDirectoryTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TaskCaller ADMIN = TaskCallers.caller("1000", "admin");
    private static final TaskCaller OPERATOR = TaskCallers.caller("1001", "operator");

    @TempDir Path temp;

    private static WorkerMatchingCatalog matchingCatalog() {
        var matching = mock(WorkerMatchingCatalog.class);
        when(matching.groupsForPool("any")).thenReturn(Set.of("g1", "g2"));
        when(matching.groupsForPool("target-pool")).thenReturn(Set.of("g1"));
        when(matching.groupsForPool("empty-pool")).thenReturn(Set.of());
        when(matching.capabilities("g1")).thenReturn(new WorkerMatchingCatalog.Capabilities(
                Set.of("any", "target-pool"),
                List.of(
                        new WorkerMatchingCatalog.FunctionCapability("workerId", null),
                        new WorkerMatchingCatalog.FunctionCapability("worker.phone", null),
                        new WorkerMatchingCatalog.FunctionCapability("worker.any", "any"),
                        new WorkerMatchingCatalog.FunctionCapability("worker.target", "target-pool"))));
        when(matching.capabilities("g2")).thenReturn(new WorkerMatchingCatalog.Capabilities(
                Set.of("any"),
                List.of(
                        new WorkerMatchingCatalog.FunctionCapability("workerId", null),
                        new WorkerMatchingCatalog.FunctionCapability("worker.any", "any"))));
        when(matching.capabilities("runtime-group")).thenReturn(new WorkerMatchingCatalog.Capabilities(
                Set.of(),
                List.of(new WorkerMatchingCatalog.FunctionCapability("workerId", null))));
        return matching;
    }

    @Test
    void bootstrapsHostProjectsOncePersistsCreateAndUpdateAcrossRestartsAndFeedsUserDirectory() throws Exception {
        Path dbPath = temp.resolve("control-plane.sqlite");
        var matching = matchingCatalog();
        var hostSeed = new ProjectAssemblyProperties(List.of(
                new ProjectDefinition(
                        "host-rpc",
                        List.of(PoolBinding.forGroups("any", List.of("g1"))),
                        List.of(TargetedBinding.of(List.of("g1"), List.of("workerId"))),
                        null)));
        var moduleBean = ProjectDefinition.pooled(
                "batch-checks",
                List.of(PoolBinding.forGroups("target-pool", List.of("g1"))),
                "batch-checks");

        try (var db = ControlPlaneDatabase.open(dbPath)) {
            var directory = new ProjectDirectory(hostSeed, List.of(moduleBean), matching, db, MAPPER);
            assertThat(directory.isWritable()).isTrue();
            assertThat(directory.sourceOf("host-rpc")).isEqualTo("control-plane");
            assertThat(directory.isEditable("host-rpc")).isTrue();
            assertThat(directory.sourceOf("batch-checks")).isEqualTo("module");
            assertThat(directory.isEditable("batch-checks")).isFalse();

            // Create a new Project combining allPoolGroups + targeted scheduling on a runtime-registered Group
            var created = directory.create(ADMIN, new CreateProjectRequest(
                    "new-explorer",
                    List.of(new PoolBindingInput("any", List.of(), true)),
                    List.of(new TargetedBindingInput(List.of("g1", "runtime-group"), List.of("workerId")))));
            assertThat(created.projectId()).isEqualTo("new-explorer");
            assertThat(created.workerGroupIds()).containsExactlyInAnyOrder("g1", "g2", "runtime-group");
            assertThat(created.allowsPool("g2", "any")).isTrue();
            assertThat(created.allowsTargetedFunction("runtime-group", "workerId")).isTrue();
            assertThat(directory.sourceOf("new-explorer")).isEqualTo("control-plane");
            assertThat(directory.isEditable("new-explorer")).isTrue();

            // Update the bootstrapped host Project
            var updated = directory.update(ADMIN, "host-rpc", new UpdateProjectRequest(
                    List.of(new PoolBindingInput("target-pool", List.of("g1"), false)),
                    List.of(new TargetedBindingInput(List.of("g1"), List.of("workerId", "worker.phone")))));
            assertThat(updated.allowsPool("g1", "target-pool")).isTrue();
            assertThat(updated.allowsPool("g1", "any")).isFalse();
            assertThat(updated.allowsTargetedFunction("g1", "worker.phone")).isTrue();

            // Newly created Project is immediately grantable in UserDirectory without restart
            var users = new UserDirectory(MAPPER, db, new ClassPathResource("users/development-directory.json"), false, directory);
            var granted = users.update(ADMIN, "1001", new UserDirectory.UpdateUser(
                    "用户 A", "operator", List.of("batch-checks", "new-explorer")));
            assertThat(granted.projectIds()).containsExactly("batch-checks", "new-explorer");
        }

        // Reopen with empty host YAML — SQLite is authoritative and preserves create + edit!
        try (var reopened = ControlPlaneDatabase.open(dbPath)) {
            var reloaded = new ProjectDirectory(new ProjectAssemblyProperties(List.of()), List.of(moduleBean), matching, reopened, MAPPER);
            assertThat(reloaded.projects()).containsOnlyKeys("host-rpc", "new-explorer", "batch-checks");
            assertThat(reloaded.require("host-rpc").allowsPool("g1", "target-pool")).isTrue();
            assertThat(reloaded.require("host-rpc").allowsPool("g1", "any")).isFalse();
            assertThat(reloaded.require("new-explorer").allowsPool("g2", "any")).isTrue();
            assertThat(reloaded.require("new-explorer").allowsTargetedFunction("runtime-group", "workerId")).isTrue();
        }
    }

    @Test
    void enforcesAdminOnlyReadOnlyModuleProtectionAndValidationBoundaries() throws Exception {
        var matching = matchingCatalog();
        var hostSeed = new ProjectAssemblyProperties(List.of(
                ProjectDefinition.pooled("host-rpc", List.of(PoolBinding.forGroups("any", List.of("g1"))), null)));
        var moduleBean = ProjectDefinition.pooled(
                "messages", List.of(PoolBinding.forGroups("any", List.of("g2"))), null);

        // 1. Read-only mode when SQLite is not enabled
        var readOnly = new ProjectDirectory(hostSeed, List.of(moduleBean), matching);
        assertThat(readOnly.isWritable()).isFalse();
        assertThat(readOnly.sourceOf("host-rpc")).isEqualTo("config");
        assertThat(readOnly.isEditable("host-rpc")).isFalse();
        assertThatThrownBy(() -> readOnly.create(ADMIN, new CreateProjectRequest(
                "extra", List.of(new PoolBindingInput("any", List.of("g1"), false)), List.of())))
                .isInstanceOf(ServerException.class)
                .extracting(e -> ((ServerException) e).errorCode())
                .isEqualTo(ServerErrorCode.PROJECT_DIRECTORY_CONFLICT);
        assertThatThrownBy(() -> readOnly.update(ADMIN, "host-rpc", new UpdateProjectRequest(
                List.of(new PoolBindingInput("any", List.of("g2"), false)), List.of())))
                .isInstanceOf(ServerException.class)
                .extracting(e -> ((ServerException) e).errorCode())
                .isEqualTo(ServerErrorCode.PROJECT_DIRECTORY_CONFLICT);

        // 2. Writable SQLite mode boundaries
        try (var db = ControlPlaneDatabase.open(temp.resolve("boundaries.sqlite"))) {
            var directory = new ProjectDirectory(hostSeed, List.of(moduleBean), matching, db, MAPPER);

            // Non-admin rejected with 403
            assertThatThrownBy(() -> directory.create(OPERATOR, new CreateProjectRequest(
                    "op-proj", List.of(new PoolBindingInput("any", List.of("g1"), false)), List.of())))
                    .isInstanceOf(ServerException.class)
                    .extracting(e -> ((ServerException) e).errorCode())
                    .isEqualTo(ServerErrorCode.TASK_ACCESS_DENIED);
            assertThatThrownBy(() -> directory.update(OPERATOR, "host-rpc", new UpdateProjectRequest(
                    List.of(new PoolBindingInput("any", List.of("g1"), false)), List.of())))
                    .isInstanceOf(ServerException.class)
                    .extracting(e -> ((ServerException) e).errorCode())
                    .isEqualTo(ServerErrorCode.TASK_ACCESS_DENIED);

            // Module Bean is read-only (409)
            assertThatThrownBy(() -> directory.update(ADMIN, "messages", new UpdateProjectRequest(
                    List.of(new PoolBindingInput("any", List.of("g1"), false)), List.of())))
                    .isInstanceOf(ServerException.class)
                    .extracting(e -> ((ServerException) e).errorCode())
                    .isEqualTo(ServerErrorCode.PROJECT_DIRECTORY_CONFLICT);

            // Duplicate ID across host or module (409)
            assertThatThrownBy(() -> directory.create(ADMIN, new CreateProjectRequest(
                    "messages", List.of(new PoolBindingInput("any", List.of("g1"), false)), List.of())))
                    .isInstanceOf(ServerException.class)
                    .extracting(e -> ((ServerException) e).errorCode())
                    .isEqualTo(ServerErrorCode.PROJECT_DIRECTORY_CONFLICT);

            // Invalid IDs and invalid Matching bindings (400)
            for (String badId : List.of("", " ", "default", "BadUpper", "has space", "../escape")) {
                assertThatThrownBy(() -> directory.create(ADMIN, new CreateProjectRequest(
                        badId, List.of(new PoolBindingInput("any", List.of("g1"), false)), List.of())))
                        .isInstanceOf(ServerException.class)
                        .extracting(e -> ((ServerException) e).errorCode())
                        .isEqualTo(ServerErrorCode.INVALID_PROJECT_REQUEST);
            }
            assertThatThrownBy(() -> directory.create(ADMIN, new CreateProjectRequest(
                    "bad-pool", List.of(new PoolBindingInput("target-pool", List.of("g2"), false)), List.of())))
                    .isInstanceOf(ServerException.class)
                    .extracting(e -> ((ServerException) e).errorCode())
                    .isEqualTo(ServerErrorCode.INVALID_PROJECT_REQUEST);
            assertThatThrownBy(() -> directory.create(ADMIN, new CreateProjectRequest(
                    "bad-fn", List.of(), List.of(new TargetedBindingInput(List.of("g1"), List.of("worker.any"))))))
                    .isInstanceOf(ServerException.class)
                    .extracting(e -> ((ServerException) e).errorCode())
                    .isEqualTo(ServerErrorCode.INVALID_PROJECT_REQUEST);
            assertThatThrownBy(() -> directory.update(ADMIN, "missing-project", new UpdateProjectRequest(
                    List.of(new PoolBindingInput("any", List.of("g1"), false)), List.of())))
                    .isInstanceOf(ServerException.class)
                    .extracting(e -> ((ServerException) e).errorCode())
                    .isEqualTo(ServerErrorCode.INVALID_PROJECT_REQUEST);
        }
    }

    @Test
    void hotPathReadsNeverTouchSqliteAndWriteFailureKeepsSnapshotIntact() throws Exception {
        Path dbPath = temp.resolve("fault.sqlite");
        var matching = matchingCatalog();
        var hostSeed = new ProjectAssemblyProperties(List.of(
                ProjectDefinition.pooled("stable", List.of(PoolBinding.forGroups("any", List.of("g1"))), null)));

        // Hot-path read after closing SQLite proves zero SQLite I/O on reads
        ProjectDirectory directory;
        try (var db = ControlPlaneDatabase.open(dbPath)) {
            directory = new ProjectDirectory(hostSeed, List.of(), matching, db, MAPPER);
        }
        assertThat(directory.require("stable").allowsPool("g1", "any")).isTrue();
        // Write against closed DB fails 503 and keeps in-memory snapshot intact
        assertThatThrownBy(() -> directory.create(ADMIN, new CreateProjectRequest(
                "after-close", List.of(new PoolBindingInput("any", List.of("g1"), false)), List.of())))
                .isInstanceOf(ServerException.class)
                .extracting(e -> ((ServerException) e).errorCode())
                .isEqualTo(ServerErrorCode.PROJECT_DIRECTORY_UNAVAILABLE);
        assertThat(directory.projects()).containsOnlyKeys("stable");

        // Injected store failure on update leaves snapshot untouched
        var failingStore = new ProjectDirectoryStore() {
            @Override public boolean isWritable() { return true; }
            @Override public List<ProjectDefinition> load(List<ProjectDefinition> seed, UnaryOperator<List<ProjectDefinition>> validator) {
                return validator.apply(seed);
            }
            @Override public void createProject(ProjectDefinition definition) throws IOException {
                throw new IOException("disk full");
            }
            @Override public void updateProject(ProjectDefinition definition) throws IOException {
                throw new IOException("disk full");
            }
            @Override public void deleteProject(String projectId) throws IOException {
                throw new IOException("disk full");
            }
        };
        var resilient = new ProjectDirectory(hostSeed, List.of(), matching, failingStore);
        assertThatThrownBy(() -> resilient.update(ADMIN, "stable", new UpdateProjectRequest(
                List.of(new PoolBindingInput("any", List.of("g2"), false)), List.of())))
                .isInstanceOf(ServerException.class)
                .extracting(e -> ((ServerException) e).errorCode())
                .isEqualTo(ServerErrorCode.PROJECT_DIRECTORY_UNAVAILABLE);
        assertThat(resilient.require("stable").allowsPool("g1", "any")).isTrue();
        assertThat(resilient.require("stable").allowsPool("g2", "any")).isFalse();
        assertThatThrownBy(() -> resilient.delete(ADMIN, "stable"))
                .isInstanceOf(ServerException.class)
                .extracting(e -> ((ServerException) e).errorCode())
                .isEqualTo(ServerErrorCode.PROJECT_DIRECTORY_UNAVAILABLE);
        assertThat(resilient.projects()).containsKey("stable");
    }

    @Test
    void deletesEditableProjectsPersistsEmptyDirectoryAcrossRestartAndEnforcesDeleteGuard() throws Exception {
        Path dbPath = temp.resolve("delete.sqlite");
        var matching = matchingCatalog();
        var hostSeed = new ProjectAssemblyProperties(List.of(
                ProjectDefinition.pooled("host-only", List.of(PoolBinding.forGroups("any", List.of("g1"))), null)));
        var moduleBean = ProjectDefinition.pooled("messages", List.of(PoolBinding.forGroups("any", List.of("g1"))), "messages");

        var blocked = new java.util.concurrent.atomic.AtomicReference<ServerErrorCode>();
        try (var db = ControlPlaneDatabase.open(dbPath)) {
            var directory = new ProjectDirectory(hostSeed, List.of(moduleBean), matching, db, MAPPER, id -> {
                if (blocked.get() != null) {
                    throw new ServerException(blocked.get(), "project.delete", null, null);
                }
            });
            assertThatThrownBy(() -> directory.delete(OPERATOR, "host-only"))
                    .isInstanceOf(ServerException.class)
                    .extracting(e -> ((ServerException) e).errorCode())
                    .isEqualTo(ServerErrorCode.TASK_ACCESS_DENIED);
            assertThatThrownBy(() -> directory.delete(ADMIN, "messages"))
                    .isInstanceOf(ServerException.class)
                    .extracting(e -> ((ServerException) e).errorCode())
                    .isEqualTo(ServerErrorCode.PROJECT_DIRECTORY_CONFLICT);

            blocked.set(ServerErrorCode.PROJECT_HAS_GRANTS);
            assertThatThrownBy(() -> directory.delete(ADMIN, "host-only"))
                    .isInstanceOf(ServerException.class)
                    .extracting(e -> ((ServerException) e).errorCode())
                    .isEqualTo(ServerErrorCode.PROJECT_HAS_GRANTS);
            blocked.set(ServerErrorCode.PROJECT_HAS_TASKS);
            assertThatThrownBy(() -> directory.delete(ADMIN, "host-only"))
                    .isInstanceOf(ServerException.class)
                    .extracting(e -> ((ServerException) e).errorCode())
                    .isEqualTo(ServerErrorCode.PROJECT_HAS_TASKS);

            blocked.set(null);
            directory.delete(ADMIN, "host-only");
            directory.delete(ADMIN, "host-only"); // idempotent
            assertThat(directory.projects()).containsOnlyKeys("messages");
        }

        // Restarting with the original host YAML seed keeps the emptied SQLite directory empty.
        try (var db = ControlPlaneDatabase.open(dbPath)) {
            var reloaded = new ProjectDirectory(hostSeed, List.of(moduleBean), matching, db, MAPPER);
            assertThat(reloaded.projects()).containsOnlyKeys("messages");
        }
    }
}
