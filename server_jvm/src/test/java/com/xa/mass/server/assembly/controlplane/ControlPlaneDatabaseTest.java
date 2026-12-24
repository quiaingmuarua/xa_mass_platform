package com.xa.mass.server.assembly.controlplane;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ControlPlaneDatabaseTest {
    @TempDir Path temp;

    @Test
    void disabledDatabaseCreatesNoFileAndRejectsTransactions() throws Exception {
        try (var db = ControlPlaneDatabase.disabled()) {
            assertThat(db.isEnabled()).isFalse();
            assertThat(db.databasePath()).isNull();
            assertThatThrownBy(() -> db.inTransaction(connection -> null))
                    .isInstanceOf(IllegalStateException.class);
        }
        var blank = new ControlPlaneProperties("   ");
        assertThat(blank.enabled()).isFalse();
        assertThat(blank.resolvedDatabasePath()).isNull();
    }

    @Test
    void initializesCurrentWalSchemaAndSurvivesReopen() throws Exception {
        Path dbPath = temp.resolve("nested/control-plane.sqlite");
        try (var db = ControlPlaneDatabase.open(dbPath)) {
            assertThat(db.isEnabled()).isTrue();
            assertThat(db.databasePath()).isEqualTo(dbPath.toAbsolutePath().normalize());
            assertThat(Files.exists(dbPath)).isTrue();
            db.inTransaction(connection -> {
                try (var stmt = connection.createStatement()) {
                    try (var version = stmt.executeQuery("PRAGMA user_version")) {
                        assertThat(version.next()).isTrue();
                        assertThat(version.getInt(1)).isEqualTo(ControlPlaneDatabase.SCHEMA_VERSION);
                    }
                    try (var mode = stmt.executeQuery("PRAGMA journal_mode")) {
                        assertThat(mode.next()).isTrue();
                        assertThat(mode.getString(1)).isEqualToIgnoringCase("wal");
                    }
                    try (var fk = stmt.executeQuery("PRAGMA foreign_keys")) {
                        assertThat(fk.next()).isTrue();
                        assertThat(fk.getInt(1)).isEqualTo(1);
                    }
                    stmt.execute("""
                            INSERT INTO cp_roles(role_id, ordinal, label, permissions_json, task_scope, project_scope, home)
                            VALUES ('admin', 0, 'Administrator', '["users.manage"]', 'all', 'all', '/runtime/workers')
                            """);
                }
                return null;
            });
        }
        try (var reopened = ControlPlaneDatabase.open(dbPath)) {
            int count = reopened.inTransaction(connection -> {
                try (var stmt = connection.createStatement();
                     var rows = stmt.executeQuery("SELECT COUNT(*) FROM cp_roles")) {
                    rows.next();
                    return rows.getInt(1);
                }
            });
            assertThat(count).isEqualTo(1);
        }
    }

    @Test
    void rollsBackFailedTransactionsCleanly() throws Exception {
        Path dbPath = temp.resolve("rollback.sqlite");
        try (var db = ControlPlaneDatabase.open(dbPath)) {
            assertThatThrownBy(() -> db.inTransaction(connection -> {
                try (var stmt = connection.createStatement()) {
                    stmt.execute("""
                            INSERT INTO cp_roles(role_id, ordinal, label, permissions_json, task_scope, project_scope, home)
                            VALUES ('admin', 0, 'Administrator', '[]', 'all', 'all', '/')
                            """);
                }
                throw new SQLException("injected failure");
            })).isInstanceOf(SQLException.class);
            int count = db.inTransaction(connection -> {
                try (var stmt = connection.createStatement();
                     var rows = stmt.executeQuery("SELECT COUNT(*) FROM cp_roles")) {
                    rows.next();
                    return rows.getInt(1);
                }
            });
            assertThat(count).isZero();
        }
    }

    @Test
    void rejectsForeignVersionlessAndUnsupportedSchemaDatabases() throws Exception {
        Path foreign = temp.resolve("foreign.sqlite");
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + foreign);
             var stmt = connection.createStatement()) {
            stmt.execute("CREATE TABLE other_table (id TEXT PRIMARY KEY)");
        }
        assertThatThrownBy(() -> ControlPlaneDatabase.open(foreign))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("not empty");

        Path future = temp.resolve("future.sqlite");
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + future);
             var stmt = connection.createStatement()) {
            stmt.execute("PRAGMA user_version=99");
        }
        assertThatThrownBy(() -> ControlPlaneDatabase.open(future))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("Unsupported");

        Path incomplete = temp.resolve("incomplete.sqlite");
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + incomplete);
             var stmt = connection.createStatement()) {
            stmt.execute("CREATE TABLE cp_roles (role_id TEXT PRIMARY KEY)");
            stmt.execute("PRAGMA user_version=1");
        }
        assertThatThrownBy(() -> ControlPlaneDatabase.open(incomplete))
                .isInstanceOf(SQLException.class);
    }

    @Test
    void v4UserMigratesWithoutAnImplicitProviderGrant() throws Exception {
        Path path = temp.resolve("v4.sqlite");
        try (var db = ControlPlaneDatabase.open(path)) {
            db.inTransaction(connection -> {
                try (var sql = connection.createStatement()) {
                    sql.execute("DROP TABLE cp_pool_refill_policies");
                    sql.execute("ALTER TABLE cp_users DROP COLUMN worker_provider");
                    sql.execute("INSERT INTO cp_roles VALUES ('operator',0,'Operator','[]','own','assigned','/runtime/tasks')");
                    sql.execute("INSERT INTO cp_users VALUES ('1001',0,'Operator','operator',NULL)");
                    sql.execute("INSERT INTO cp_user_projects VALUES ('1001',0,'messages')");
                    sql.execute("PRAGMA user_version=4");
                }
                return null;
            });
        }
        try (var upgraded = ControlPlaneDatabase.open(path)) {
            upgraded.inTransaction(connection -> {
                try (var sql = connection.createStatement();
                     var users = sql.executeQuery("SELECT worker_provider, project_id FROM cp_users JOIN cp_user_projects USING (user_id)")) {
                    assertThat(users.next()).isTrue();
                    assertThat(users.getBoolean(1)).isFalse();
                    assertThat(users.getString(2)).isEqualTo("messages");
                }
                return null;
            });
        }
    }

    @Test
    void migratesSchemaVersionOneDatabaseInPlacePreservingExistingUsersAndAddingProjectsTable() throws Exception {
        Path v1Path = temp.resolve("v1-upgrade.sqlite");
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + v1Path);
             var stmt = connection.createStatement()) {
            stmt.execute("PRAGMA foreign_keys=ON");
            stmt.execute("""
                    CREATE TABLE cp_roles (
                      role_id TEXT PRIMARY KEY,
                      ordinal INTEGER NOT NULL UNIQUE,
                      label TEXT NOT NULL,
                      permissions_json TEXT NOT NULL,
                      task_scope TEXT NOT NULL,
                      project_scope TEXT NOT NULL,
                      home TEXT NOT NULL
                    )
                    """);
            stmt.execute("""
                    CREATE TABLE cp_users (
                      user_id TEXT PRIMARY KEY,
                      ordinal INTEGER NOT NULL UNIQUE,
                      display_name TEXT NOT NULL,
                      role_id TEXT NOT NULL REFERENCES cp_roles(role_id),
                      access_key_sha256 TEXT UNIQUE
                    )
                    """);
            stmt.execute("""
                    CREATE TABLE cp_user_projects (
                      user_id TEXT NOT NULL REFERENCES cp_users(user_id) ON DELETE CASCADE,
                      ordinal INTEGER NOT NULL,
                      project_id TEXT NOT NULL,
                      PRIMARY KEY (user_id, project_id),
                      UNIQUE (user_id, ordinal)
                    )
                    """);
            stmt.execute("""
                    INSERT INTO cp_roles(role_id, ordinal, label, permissions_json, task_scope, project_scope, home)
                    VALUES ('admin', 0, 'Administrator', '["users.manage"]', 'all', 'all', '/runtime/workers')
                    """);
            stmt.execute("""
                    INSERT INTO cp_users(user_id, ordinal, display_name, role_id, access_key_sha256)
                    VALUES ('1000', 0, 'Admin', 'admin', NULL)
                    """);
            stmt.execute("PRAGMA user_version=1");
        }

        try (var db = ControlPlaneDatabase.open(v1Path)) {
            db.inTransaction(connection -> {
                try (var stmt = connection.createStatement()) {
                    try (var version = stmt.executeQuery("PRAGMA user_version")) {
                        assertThat(version.next()).isTrue();
                        assertThat(version.getInt(1)).isEqualTo(ControlPlaneDatabase.SCHEMA_VERSION);
                    }
                    try (var users = stmt.executeQuery("SELECT user_id FROM cp_users")) {
                        assertThat(users.next()).isTrue();
                        assertThat(users.getString(1)).isEqualTo("1000");
                    }
                    stmt.execute("""
                            INSERT INTO cp_projects(project_id, ordinal, definition_json)
                            VALUES ('demo', 0, '{"poolBindings":[],"targetedBindings":[]}')
                            """);
                }
                return null;
            });
        }
    }

    @Test
    void migratesSchemaVersionTwoDatabaseInPlaceAndMarksPopulatedDirectoryInitialized() throws Exception {
        Path v2Path = temp.resolve("v2-upgrade.sqlite");
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + v2Path);
             var stmt = connection.createStatement()) {
            stmt.execute("PRAGMA foreign_keys=ON");
            stmt.execute("""
                    CREATE TABLE cp_roles (
                      role_id TEXT PRIMARY KEY, ordinal INTEGER NOT NULL UNIQUE, label TEXT NOT NULL,
                      permissions_json TEXT NOT NULL, task_scope TEXT NOT NULL, project_scope TEXT NOT NULL, home TEXT NOT NULL)
                    """);
            stmt.execute("""
                    CREATE TABLE cp_users (
                      user_id TEXT PRIMARY KEY, ordinal INTEGER NOT NULL UNIQUE, display_name TEXT NOT NULL,
                      role_id TEXT NOT NULL REFERENCES cp_roles(role_id), access_key_sha256 TEXT UNIQUE)
                    """);
            stmt.execute("""
                    CREATE TABLE cp_user_projects (
                      user_id TEXT NOT NULL REFERENCES cp_users(user_id) ON DELETE CASCADE,
                      ordinal INTEGER NOT NULL, project_id TEXT NOT NULL,
                      PRIMARY KEY (user_id, project_id), UNIQUE (user_id, ordinal))
                    """);
            stmt.execute("""
                    CREATE TABLE cp_projects (
                      project_id TEXT PRIMARY KEY, ordinal INTEGER NOT NULL UNIQUE, definition_json TEXT NOT NULL)
                    """);
            stmt.execute("""
                    INSERT INTO cp_projects(project_id, ordinal, definition_json)
                    VALUES ('existing', 0, '{"poolBindings":[],"targetedBindings":[{"workerGroupIds":["g1"],"functions":[]}]}')
                    """);
            stmt.execute("PRAGMA user_version=2");
        }

        try (var db = ControlPlaneDatabase.open(v2Path)) {
            int[] state = db.inTransaction(connection -> {
                try (var stmt = connection.createStatement()) {
                    int version;
                    try (var rows = stmt.executeQuery("PRAGMA user_version")) {
                        rows.next();
                        version = rows.getInt(1);
                    }
                    int initialized;
                    try (var rows = stmt.executeQuery("SELECT COUNT(*) FROM cp_project_bootstrap")) {
                        rows.next();
                        initialized = rows.getInt(1);
                    }
                    return new int[]{version, initialized};
                }
            });
            assertThat(state).containsExactly(ControlPlaneDatabase.SCHEMA_VERSION, 1);
        }
    }

    @Test
    void migratesSchemaVersionThreeDatabaseInPlaceWithCpPools() throws Exception {
        Path v3Path = temp.resolve("v3-upgrade.sqlite");
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + v3Path);
             var stmt = connection.createStatement()) {
            stmt.execute("PRAGMA foreign_keys=ON");
            stmt.execute("""
                    CREATE TABLE cp_roles (
                      role_id TEXT PRIMARY KEY, ordinal INTEGER NOT NULL UNIQUE, label TEXT NOT NULL,
                      permissions_json TEXT NOT NULL, task_scope TEXT NOT NULL, project_scope TEXT NOT NULL, home TEXT NOT NULL)
                    """);
            stmt.execute("""
                    CREATE TABLE cp_users (
                      user_id TEXT PRIMARY KEY, ordinal INTEGER NOT NULL UNIQUE, display_name TEXT NOT NULL,
                      role_id TEXT NOT NULL REFERENCES cp_roles(role_id), access_key_sha256 TEXT UNIQUE)
                    """);
            stmt.execute("""
                    CREATE TABLE cp_user_projects (
                      user_id TEXT NOT NULL REFERENCES cp_users(user_id) ON DELETE CASCADE,
                      ordinal INTEGER NOT NULL, project_id TEXT NOT NULL,
                      PRIMARY KEY (user_id, project_id), UNIQUE (user_id, ordinal))
                    """);
            stmt.execute("""
                    CREATE TABLE cp_projects (
                      project_id TEXT PRIMARY KEY, ordinal INTEGER NOT NULL UNIQUE, definition_json TEXT NOT NULL)
                    """);
            stmt.execute("""
                    CREATE TABLE cp_project_bootstrap (
                      initialized INTEGER PRIMARY KEY CHECK (initialized = 1))
                    """);
            stmt.execute("INSERT INTO cp_project_bootstrap(initialized) VALUES (1)");
            stmt.execute("PRAGMA user_version=3");
        }

        try (var db = ControlPlaneDatabase.open(v3Path)) {
            db.inTransaction(connection -> {
                try (var stmt = connection.createStatement()) {
                    try (var rows = stmt.executeQuery("PRAGMA user_version")) {
                        assertThat(rows.next()).isTrue();
                        assertThat(rows.getInt(1)).isEqualTo(ControlPlaneDatabase.SCHEMA_VERSION);
                    }
                    stmt.execute("""
                            INSERT INTO cp_pools(pool_name, ordinal, definition_json)
                            VALUES ('general-workers', 0, '{"poolName":"general-workers","type":"ANY","functionName":"pool.general-workers","workerGroupIds":["g1"],"spec":{}}')
                            """);
                    try (var rows = stmt.executeQuery("SELECT pool_name FROM cp_pools")) {
                        assertThat(rows.next()).isTrue();
                        assertThat(rows.getString(1)).isEqualTo("general-workers");
                    }
                }
                return null;
            });
        }
    }
}
