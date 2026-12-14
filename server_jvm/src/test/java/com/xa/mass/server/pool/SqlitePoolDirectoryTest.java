package com.xa.mass.server.pool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.xa.mass.kernel.redis.RedisKeyspace;
import com.xa.mass.server.assembly.controlplane.ControlPlaneDatabase;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.pool.PoolInstanceDirectory.CreatePoolRequest;
import com.xa.mass.server.project.ProjectAssemblyProperties;
import com.xa.mass.server.project.ProjectDirectory;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.testing.TaskCallers;
import com.xa.mass.workermatching.MatchingComposition;
import com.xa.mass.workermatching.MatchingGroup;
import com.xa.mass.workermatching.PoolRegistrations;
import com.xa.mass.workermatching.storage.FactsIndexStore;
import io.lettuce.core.RedisClient;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

class SqlitePoolDirectoryTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TaskCaller ADMIN = TaskCallers.caller("1000", "admin");
    private static final RedisKeyspace KEYSPACE = new RedisKeyspace("test_sqlite_pool_dir");

    @TempDir Path temp;

    private static MatchingComposition newComposition() {
        var client = mock(RedisClient.class);
        var store = new FactsIndexStore(client, KEYSPACE, Map.of());
        var groups = Map.of("g1", new MatchingGroup(Set.of("any"), Set.of("worker.any")));
        return new MatchingComposition(store, groups, () -> 1_700_000_000_000L, PoolRegistrations.builtins());
    }

    @Test
    void persistsAnyWindowAndTargetPoolsAcrossRestartAndResolvesBoundProjects() throws Exception {
        Path dbPath = temp.resolve("control-plane.sqlite");
        try (var db = ControlPlaneDatabase.open(dbPath);
             var composition = newComposition()) {
            var pools = new PoolInstanceDirectory(composition, db, MAPPER, groups -> {}, poolName -> {});
            var projects = new ProjectDirectory(
                    new ProjectAssemblyProperties(List.of()), List.of(), composition.catalog(), db, MAPPER);

            var anyView = pools.create(ADMIN, new CreatePoolRequest(
                    "general-workers", "ANY", null, List.of("g1", "g-dyn"), Map.of()));
            assertThat(anyView.poolName()).isEqualTo("general-workers");
            assertThat(anyView.functionName()).isEqualTo("pool.general-workers");
            assertThat(anyView.deletable()).isTrue();
            assertThat(composition.catalog().groupsForPool("general-workers")).containsExactly("g-dyn", "g1");

            var winView = pools.create(ADMIN, new CreatePoolRequest(
                    "reg-window", "WINDOW", "pool.reg-window", List.of("g1"),
                    Map.of("timestampProperty", "regAt", "countProperty", "regCnt",
                            "windowMillis", 60_000L, "maxCount", 5L)));
            assertThat(winView.type()).isEqualTo("WINDOW");
            assertThat(pools.windowView("g1", "reg-window")).isNotNull();

            var qualityView = pools.create(ADMIN, new CreatePoolRequest(
                    "high-quality", "QUALITY", null, List.of("g1"),
                    Map.of("scoreProperty", "qualityScore", "minScore", 80, "maxScore", 100)));
            assertThat(qualityView.type()).isEqualTo("QUALITY");
            assertThat(qualityView.functionName()).isEqualTo("pool.high-quality");

            var targetView = pools.create(ADMIN, new CreatePoolRequest(
                    "cn-target", "TARGET", null, List.of("g-dyn"),
                    Map.of(
                            "dimensions", List.of(Map.of(
                                    "name", "country", "source", "worker", "propertyKey", "country", "required", true, "multiValue", true)),
                            "quality", Map.of("scoreProperty", "qualityScore", "minScore", 85),
                            "cooldownUntilProperty", "cdUntil")));
            assertThat(targetView.type()).isEqualTo("TARGET");
            assertThat(pools.targetView("g-dyn", "cn-target").dimensions().getFirst().multiValue()).isTrue();
            assertThat(composition.catalog().targetPoolMeta("cn-target").dimensions().getFirst().multiValue()).isTrue();
            assertThat(pools.poolsForWorkerGroup("g-dyn")).containsExactly("cn-target", "general-workers");

            // A runtime Project can immediately bind to the dynamic TARGET pool.
            projects.create(ADMIN, new ProjectDirectory.CreateProjectRequest(
                    "ops-target",
                    List.of(new ProjectDirectory.PoolBindingInput("cn-target", List.of("g-dyn"), false)),
                    List.of()));
        }

        // Restart from the same SQLite file: dynamic Pools replay into MatchingComposition BEFORE ProjectDirectory loads!
        try (var reopened = ControlPlaneDatabase.open(dbPath);
             var composition = newComposition()) {
            var pools = new PoolInstanceDirectory(composition, reopened, MAPPER, groups -> {}, poolName -> {});
            var projects = new ProjectDirectory(
                    new ProjectAssemblyProperties(List.of()), List.of(), composition.catalog(), reopened, MAPPER);

            assertThat(composition.catalog().groupsForPool("general-workers")).containsExactly("g-dyn", "g1");
            assertThat(composition.catalog().groupsForPool("reg-window")).containsExactly("g1");
            assertThat(composition.catalog().groupsForPool("high-quality")).containsExactly("g1");
            assertThat(composition.catalog().groupsForPool("cn-target")).containsExactly("g-dyn");
            assertThat(projects.require("ops-target").workerGroupIds()).containsExactly("g-dyn");

            var listed = pools.list(ADMIN);
            assertThat(listed.supportedTypes()).containsExactly("ANY", "WINDOW", "TARGET", "QUALITY");
            assertThat(listed.writable()).isTrue();
            assertThat(listed.pools().stream().map(PoolInstanceDirectory.PoolInstanceView::poolName))
                    .contains("any", "general-workers", "reg-window", "high-quality", "cn-target");
        }
    }

    @Test
    void enforcesDeleteGuardsProtectsStaticPoolsAndIsIdempotentWhenAbsent() throws Exception {
        Path dbPath = temp.resolve("guards.sqlite");
        var inUse = new AtomicBoolean(true);
        try (var db = ControlPlaneDatabase.open(dbPath);
             var composition = newComposition()) {
            var pools = new PoolInstanceDirectory(
                    composition, db, MAPPER,
                    groups -> {},
                    poolName -> {
                        if (inUse.get()) {
                            throw new ServerException(ServerErrorCode.POOL_IN_USE, "pool.delete", "bound", null);
                        }
                    });

            pools.create(ADMIN, new CreatePoolRequest("temp-any", "ANY", null, List.of("g1"), Map.of()));

            // Static pool cannot be deleted.
            assertThatThrownBy(() -> pools.delete(ADMIN, "any"))
                    .isInstanceOf(ServerException.class)
                    .extracting("errorCode")
                    .isEqualTo(ServerErrorCode.POOL_DIRECTORY_CONFLICT);

            // In-use dynamic pool is blocked.
            assertThatThrownBy(() -> pools.delete(ADMIN, "temp-any"))
                    .isInstanceOf(ServerException.class)
                    .extracting("errorCode")
                    .isEqualTo(ServerErrorCode.POOL_IN_USE);
            assertThat(composition.catalog().groupsForPool("temp-any")).containsExactly("g1");

            // Once unused, deletion removes from SQLite and MatchingComposition, and second delete is idempotent.
            inUse.set(false);
            pools.delete(ADMIN, "temp-any");
            assertThat(composition.catalog().groupsForPool("temp-any")).isEmpty();
            assertThat(pools.poolsForWorkerGroup("g1")).isEmpty();
            pools.delete(ADMIN, "temp-any");
        }
    }

    @Test
    void readOnlyModeBlocksCreateAndDeleteWhileListingStartupPools() {
        try (var composition = newComposition()) {
            var pools = new PoolInstanceDirectory(
                    composition, ControlPlaneDatabase.disabled(), MAPPER, groups -> {}, poolName -> {});
            assertThat(pools.isWritable()).isFalse();
            var listed = pools.list(ADMIN);
            assertThat(listed.writable()).isFalse();
            assertThat(listed.pools()).hasSize(1);
            assertThat(listed.pools().getFirst().poolName()).isEqualTo("any");
            assertThat(listed.pools().getFirst().deletable()).isFalse();

            assertThatThrownBy(() -> pools.create(ADMIN, new CreatePoolRequest("x", "ANY", null, List.of("g1"), Map.of())))
                    .isInstanceOf(ServerException.class)
                    .extracting("errorCode")
                    .isEqualTo(ServerErrorCode.POOL_DIRECTORY_CONFLICT);
            assertThatThrownBy(() -> pools.delete(ADMIN, "x"))
                    .isInstanceOf(ServerException.class)
                    .extracting("errorCode")
                    .isEqualTo(ServerErrorCode.POOL_DIRECTORY_CONFLICT);
        }
    }
}
