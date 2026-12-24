package com.xa.mass.scenario.batchchecks;

import com.xa.mass.workerdelivery.json.Jsons;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.file.AtomicMoveNotSupportedException;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.*;

class BatchCheckConfigurationStoreTest {
    @Test @SuppressWarnings("unchecked")
    void groupingIsNormalizedAndCheckedAgainstTheSelectedContractBeforeSaving() {
        var input = Jsons.parseObject(BatchCheckTestSettings.seed());
        var checks = (Map<String, Map<String,Object>>) input.get("checks");
        var execution = (Map<String,Object>) checks.get("md5-prefix").get("execution");
        execution.remove("seedsPerItem");
        assertThat(BatchCheckSettings.parse(input, BatchCheckTestSettings.contracts()).requireCheck("md5-prefix").execution().toMap())
                .containsEntry("seedsPerItem", 1);
        for (Object invalid : List.of(0, -1, 101, 1.5, "10", 4294967297L)) {
            execution.put("seedsPerItem", invalid);
            assertThatThrownBy(() -> BatchCheckSettings.parse(input, BatchCheckTestSettings.contracts())).isInstanceOf(IllegalArgumentException.class);
        }
        execution.put("seedsPerItem", 100);
        assertThat(BatchCheckSettings.parse(input, BatchCheckTestSettings.contracts()).requireCheck("md5-prefix").execution().seedsPerItem()).isEqualTo(100);
        var single = (Map<String,Object>) checks.get("uint32-prime").get("execution");
        single.put("seedsPerItem", 2);
        assertThatThrownBy(() -> BatchCheckSettings.parse(input, BatchCheckTestSettings.contracts())).hasMessageContaining("seedsPerItem");
        { var store = open();
            assertThatThrownBy(() -> store.save(initialFingerprint(), input)).isInstanceOf(BatchCheckConfigurationException.class);
            assertThat(fingerprint(store.view())).isEqualTo(initialFingerprint());
        }
    }
    @TempDir Path directory;
    private com.xa.mass.server.assembly.controlplane.RuntimeDatabase database;

    static BatchCheckConfigurationStore initialized(com.xa.mass.server.assembly.controlplane.RuntimeDatabase db) {
        try {
            db.inTransaction(c -> {
                BatchCheckConfigurationStore.initialize(c,BatchCheckTestSettings.seed(),BatchCheckTestSettings.contracts());
                return null;
            });
            return new BatchCheckConfigurationStore(db,BatchCheckTestSettings.contracts());
        } catch (java.sql.SQLException failure) { throw new AssertionError(failure); }
    }

    BatchCheckConfigurationStore open() {
        if (database == null) {
            database = com.xa.mass.server.assembly.controlplane.PgFixture.open(directory);
            return initialized(database);
        }
        try { return new BatchCheckConfigurationStore(database,BatchCheckTestSettings.contracts()); }
        catch (java.sql.SQLException failure) { throw new AssertionError(failure); }
    }

    @org.junit.jupiter.api.AfterEach void release() throws Exception {
        if (database != null) database.close();
    }

    private String saved() throws Exception {
        try (var connection = database.connection(); var s = connection.createStatement();
             var r = s.executeQuery("SELECT document,revision FROM batch_checks.configuration")) {
            assertThat(r.next()).isTrue();
            return r.getString(1)+r.getLong(2);
        }
    }

    BatchCheckSettings changed(String label) {
        var original = BatchCheckTestSettings.settings();
        var apps = new HashMap<>(original.checks());
        apps.put("app-a-registration", BatchCheckTestSettings.simulated(label, "app-a-sim"));
        return new BatchCheckSettings(original.typeDefaults(), apps);
    }
    String fingerprint(Map<String, Object> view) { return (String) ((Map<?, ?>) view.get("saved")).get("fingerprint"); }
    String fingerprint(BatchCheckSettings settings) { return new BatchCheckConfigurationStore.Snapshot(settings).fingerprint(); }
    String initialFingerprint() { return fingerprint(BatchCheckTestSettings.settings()); }

    @Test void databasePersistsAndSeedIsNotReadAgainWhileEffectiveSnapshotStaysFrozen() throws Exception {
        var target = changed("Renamed A");
        { var store = open();
            assertThat(fingerprint(store.save(initialFingerprint(), BatchCheckTestSettings.settings().toMap()))).isEqualTo(initialFingerprint());
            var updated = store.save(initialFingerprint(), target.toMap());
            assertThat(updated).containsEntry("restartRequired", true);
            assertThat(fingerprint(updated)).isEqualTo(fingerprint(target));
            assertThat(store.effective().configuration().requireCheck("app-a-registration").label()).isEqualTo("App A 模拟注册");
            assertThat(fingerprint(store.save(fingerprint(target), target.toMap()))).isEqualTo(fingerprint(target));
            assertThatThrownBy(() -> store.save(initialFingerprint(), target.toMap())).isInstanceOfSatisfying(BatchCheckConfigurationException.class,
                    failure -> assertThat(failure.status).isEqualTo(409));
        }
        { var restored = open();
            assertThat(restored.effective().configuration()).isEqualTo(target);
            assertThat(restored.view()).containsEntry("restartRequired", false);
        }
    }

    @Test void concurrentWholeConfigurationWritesHaveOneWinnerAndNoPartialMerge() throws Exception {
        var store = open();
        try (var executor = Executors.newFixedThreadPool(2)) {
            var gate = new CountDownLatch(1);
            var targets = List.of(changed("first"), changed("second"));
            var results = new ArrayList<Future<Integer>>();
            for (int i = 0; i < 2; i++) {
                final int index = i;
                results.add(executor.submit(() -> {
                    gate.await();
                    try { store.save(initialFingerprint(), targets.get(index).toMap()); return 200; }
                    catch (BatchCheckConfigurationException failure) { return failure.status; }
                }));
            }
            gate.countDown();
            assertThat(List.of(results.get(0).get(5, TimeUnit.SECONDS), results.get(1).get(5, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
            assertThat(fingerprint(store.view())).isIn(fingerprint(targets.get(0)), fingerprint(targets.get(1)));
        }
    }

    @Test void completeReplacementAllowsRemovalRenameRebindingAndTypeChangesOnlyForNextStartup() {
        var initial = BatchCheckTestSettings.settings();
        var checks = new HashMap<>(initial.checks());
        checks.remove("app-b-registration");
        checks.put("renamed-md5", checks.remove("md5-prefix"));
        var original = checks.get("app-a-registration");
        checks.put("app-a-registration", new BatchCheckSettings.Check("New registration", "external-group",
                original.execution(), BatchCheckContracts.REGISTRATION, Map.of(), 1L));
        var replacement = new BatchCheckSettings(initial.typeDefaults(), checks);
        { var store = open();
            var update = store.save(initialFingerprint(), replacement.toMap());
            assertThat(update).containsEntry("restartRequired", true);
            assertThat(store.effective().configuration()).isEqualTo(initial);
            assertThat(((Map<?, ?>) update.get("saved")).get("configuration")).isEqualTo(replacement.toMap());
        }
        { var restored = open();
            assertThat(restored.effective().configuration()).isEqualTo(replacement);
            assertThat(restored.view()).containsEntry("restartRequired", false);
            assertThat(restored.effective().configuration().checks()).doesNotContainKeys("app-b-registration", "md5-prefix");
        }
    }

    @Test @SuppressWarnings("unchecked")
    void invalidReplacementNeverChangesTheSavedDocument() throws Exception {
        { var store = open();
            String original = saved();
            for (String kind : List.of("empty", "unknown", "parameters", "grouping")) {
                var document = Jsons.parseObject(BatchCheckTestSettings.seed());
                var checks = (Map<String, Map<String,Object>>) document.get("checks");
                var check = checks.get("app-a-registration");
                switch (kind) {
                    case "empty" -> checks.clear();
                    case "unknown" -> check.put("checkType", "missing-contract");
                    case "parameters" -> { check.put("checkType", BatchCheckContracts.REGISTRATION); check.put("parameters", Map.of("ranges", Map.of())); }
                    case "grouping" -> ((Map<String,Object>) check.get("execution")).put("seedsPerItem", 10);
                    default -> throw new AssertionError(kind);
                }
                assertThatThrownBy(() -> store.save(initialFingerprint(), document))
                        .isInstanceOfSatisfying(BatchCheckConfigurationException.class, failure -> assertThat(failure.status).isEqualTo(400));
                assertThat(saved()).isEqualTo(original);
                assertThat(fingerprint(store.view())).isEqualTo(initialFingerprint());
            }
        }
    }

    @Test void corruptedDocumentDoesNotChangeTheEffectiveSnapshotOrReseed() throws Exception {
        var store = open();
        var before = store.effective();
        database.inTransaction(c -> c.createStatement().executeUpdate("UPDATE batch_checks.configuration SET document='{}'"));
        assertThatThrownBy(store::view).isInstanceOf(BatchCheckConfigurationException.class);
        assertThat(store.effective()).isSameAs(before);
        assertThatThrownBy(() -> new BatchCheckConfigurationStore(database,BatchCheckTestSettings.contracts()))
                .isInstanceOfAny(IllegalArgumentException.class,java.sql.SQLException.class);
        assertThat(saved()).startsWith("{}");
    }

    @Test void identicalContentDoesNotAdvanceRevisionAndFailedCommitLeavesState() throws Exception {
        var store = open();
        var before = saved();
        store.save(initialFingerprint(),BatchCheckTestSettings.settings().toMap());
        assertThat(saved()).isEqualTo(before);
        try (var blocker = database.connection(); var lock = blocker.createStatement()) {
            blocker.setAutoCommit(false);
            lock.execute("LOCK TABLE batch_checks.configuration IN SHARE MODE");
            assertThatThrownBy(() -> store.save(initialFingerprint(),changed("X").toMap()))
                    .isInstanceOf(BatchCheckConfigurationException.class);
            blocker.rollback();
        }
        assertThat(saved()).isEqualTo(before);
    }

    @Test void strictModelRejectsOldResourceConfigurationAndAllowsSharedGroups() {
        var input = new HashMap<String, Object>(Jsons.parseObject(BatchCheckTestSettings.seed()));
        input.put("priority", 99);
        assertThatThrownBy(() -> BatchCheckSettings.parse(input, BatchCheckTestSettings.contracts())).hasMessageContaining("未知字段");
        input.remove("priority"); input.put("poolGroups", Map.of());
        assertThatThrownBy(() -> BatchCheckSettings.parse(input, BatchCheckTestSettings.contracts())).hasMessageContaining("未知字段");
        var initial = BatchCheckTestSettings.settings();
        var duplicate = new HashMap<>(initial.checks());
        duplicate.put("same-group-check", initial.requireCheck("app-a-registration"));
        assertThat(new BatchCheckSettings(initial.typeDefaults(), duplicate).workerGroupIds())
                .containsExactly("app-a-sim", "app-b-sim", "demo-sim");

    }

    @Test void contentFingerprintIgnoresFormattingObjectOrderAndEquivalentNumericSpelling() {
        var original = BatchCheckTestSettings.settings();
        var reordered = new LinkedHashMap<>(original.toMap());
        var entries = new ArrayList<>(original.checks().entrySet()); Collections.reverse(entries);
        var checks = new LinkedHashMap<String,Object>(); entries.forEach(entry -> checks.put(entry.getKey(), entry.getValue().toMap()));
        reordered.put("checks", checks);
        String json = Jsons.toJson(reordered).replace("1000", "1000.0").replace(",", ",\n");
        { var store = open();
            var view = store.save(initialFingerprint(), Jsons.parseObject(json));
            assertThat(fingerprint(view)).matches("[0-9a-f]{64}").isEqualTo(initialFingerprint());
            assertThat(view).containsEntry("restartRequired", false);
            assertThat(store.effective().configuration().checks().keySet()).containsExactly("app-a-registration", "app-b-registration", "md5-prefix", "original-carrier", "uint32-prime");
            var changed = store.save(initialFingerprint(), changed("Rename").toMap());
            // Content guard, not edit history: returning to identical content restores the same token.
            var reverted = store.save(fingerprint(changed), original.toMap());
            assertThat(fingerprint(reverted)).isEqualTo(initialFingerprint());
            assertThat(reverted).containsEntry("restartRequired", false);
            assertThatThrownBy(() -> store.save("not-a-fingerprint", original.toMap()))
                    .isInstanceOfSatisfying(BatchCheckConfigurationException.class, error -> assertThat(error.status).isEqualTo(400));
        }
    }

    @Test void checkIdsOnlyExistAsKeysAndOldArrayOrRedundantIdsAreRejected() {
        var original = BatchCheckTestSettings.settings();
        var document = new HashMap<String, Object>(original.toMap());
        document.put("checks", List.of(original.requireCheck("app-a-registration").toMap()));
        assertThatThrownBy(() -> BatchCheckSettings.parse(document, BatchCheckTestSettings.contracts())).hasMessageContaining("checks: 必须是对象");
        var redundant = new HashMap<>(original.requireCheck("app-a-registration").toMap());
        redundant.put("checkId", "app-a-registration");
        document.put("checks", Map.of("app-a-registration", redundant));
        assertThatThrownBy(() -> BatchCheckSettings.parse(document, BatchCheckTestSettings.contracts())).hasMessageContaining("checks.app-a-registration.checkId: 未知字段");
        document.put("checks", Map.of(" ", original.requireCheck("app-a-registration").toMap()));
        assertThatThrownBy(() -> BatchCheckSettings.parse(document, BatchCheckTestSettings.contracts())).hasMessageContaining("checks: 无效键");
    }

    @Test void storageClosureCannotInvalidateTheIndependentEffectiveSettings() throws Exception {
        var store = open();
        var snapshot = store.effective();
        release();
        assertThatThrownBy(store::view).isInstanceOfSatisfying(BatchCheckConfigurationException.class,
                failure -> assertThat(failure.status).isEqualTo(503));
        assertThat(snapshot.configuration().requireCheck("app-a-registration").workerGroupId()).isEqualTo("app-a-sim");
    }

    @Test void activateSwapsEffectiveAtomicallyOnMatchingFingerprintAndRejectsStaleOrUnsatisfiedDependencies() throws Exception {
        var updated = changed("Hot Activated A");
        var updatedGroups = new ArrayList<List<String>>();
        { var store = open();
            var savedView = store.save(initialFingerprint(), updated.toMap());
            String newFp = fingerprint(savedView);
            assertThat(savedView).containsEntry("restartRequired", true);

            var updatedSettings = new ArrayList<BatchCheckSettings>();
            // Stale fingerprint rejected with 409 without invoking validator
            assertThatThrownBy(() -> store.activate(initialFingerprint(),
                    ignored -> { throw new AssertionError("validator must not run on stale fingerprint"); },
                    updatedSettings::add))
                    .isInstanceOfSatisfying(BatchCheckConfigurationException.class,
                            failure -> assertThat(failure.status).isEqualTo(409));

            // Unsatisfied host dependency returns 400 and preserves previous effective snapshot
            assertThatThrownBy(() -> store.activate(newFp,
                    ignored -> { throw new IllegalArgumentException("missing event"); },
                    updatedSettings::add))
                    .isInstanceOfSatisfying(BatchCheckConfigurationException.class, failure -> {
                        assertThat(failure.status).isEqualTo(400);
                        assertThat(failure.code).isEqualTo(BatchCheckConfigurationException.Code.ACTIVATION_DEPENDENCY_UNSATISFIED);
                    });
            assertThat(store.effective().fingerprint()).isEqualTo(initialFingerprint());
            assertThat(updatedSettings).isEmpty();

            // Transient host read error returns 503 and preserves effective snapshot
            assertThatThrownBy(() -> store.activate(newFp,
                    ignored -> { throw new IllegalStateException("redis unavailable"); },
                    updatedSettings::add))
                    .isInstanceOfSatisfying(BatchCheckConfigurationException.class,
                            failure -> assertThat(failure.status).isEqualTo(503));
            assertThat(store.effective().fingerprint()).isEqualTo(initialFingerprint());

            // Valid activation updates ProjectDirectory bindings and swaps effective snapshot atomically
            var activated = store.activate(newFp, ignored -> {}, updatedSettings::add);
            assertThat(activated).containsEntry("restartRequired", false);
            assertThat(store.effective().fingerprint()).isEqualTo(newFp);
            assertThat(store.effective().configuration().requireCheck("app-a-registration").label())
                    .isEqualTo("Hot Activated A");
            assertThat(updatedSettings).extracting(BatchCheckSettings::workerGroupIds)
                    .containsExactly(updated.workerGroupIds());

            // Repeated activation with same fingerprint is idempotent and does not re-run validator
            var idempotent = store.activate(newFp,
                    ignored -> { throw new AssertionError("already active"); },
                    ignored -> { throw new AssertionError("already active"); });
            assertThat(idempotent).containsEntry("restartRequired", false);
        }
    }
}
