package com.xa.mass.server.assembly.controlplane;

import static org.assertj.core.api.Assertions.*;
import java.nio.file.Path;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RuntimeDatabaseTest {
    @TempDir Path directory;

    @Test void supplierExpansionRequiresOldScopeAndIsAtomicAcrossRetries() throws Exception {
        var settings = PgFixture.initialize(directory, null, null, c -> {});
        try (var pool = PgFixture.migrator(settings).pool(true); var c = pool.getConnection(); var sql = c.createStatement()) {
            sql.executeUpdate("UPDATE platform.users SET worker_provider=true WHERE user_id='1001'");
            assertThatThrownBy(() -> DatabaseCommand.previousGroups(c, null)).isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> DatabaseCommand.previousGroups(c, "[\"a\",\"a\"]")).isInstanceOf(SQLException.class);
            var groups = DatabaseCommand.previousGroups(c, "[\"chat-workers\",\"llm-host-managers\"]");
            c.setAutoCommit(false);
            DatabaseCommand.expandProviderGrants(c, groups);
            c.rollback();
            assertThat(DatabaseCommand.previousGroups(c, "[\"chat-workers\",\"llm-host-managers\"]")).isEqualTo(groups);
            DatabaseCommand.expandProviderGrants(c, groups);
            c.commit();
            assertThat(DatabaseCommand.previousGroups(c, "[\"new-group\"]")).isNull();
            try (var rows = sql.executeQuery("SELECT user_id, worker_group_id FROM platform.user_worker_groups ORDER BY worker_group_id")) {
                for (String group : groups) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getString(1)).isEqualTo("1001");
                    assertThat(rows.getString(2)).isEqualTo(group);
                }
                assertThat(rows.next()).isFalse();
            }
        }
    }

    @Test void acceptsOnlyValidatedCompatibleFutureMigrations() throws Exception {
        var settings = PgFixture.initialize(directory, null, null, c -> {});
        try (var pool = PgFixture.migrator(settings).pool(true); var c = pool.getConnection()) {
            var script = directory.resolve("V999999__compatible_addition.sql");
            java.nio.file.Files.writeString(script, "ALTER TABLE platform.users ADD COLUMN note text");
            var next = org.flywaydb.core.Flyway.configure().dataSource(pool).defaultSchema("platform")
                    .locations("classpath:db/migration", "filesystem:" + directory).load();
            next.migrate();
            // A stopped upgrade between applying DDL and confirming the new contract.
            assertThatThrownBy(() -> PgFixture.open(directory)).hasRootCauseMessage(
                    "Check schema compatibility, deployment, Redis scope, runtime privileges and previous process shutdown");
            next.validate();
            DatabaseCommand.grant(c);
            assertThatThrownBy(() -> RuntimeDatabase.migrations(pool).validate())
                    .isInstanceOf(org.flywaydb.core.api.exception.FlywayValidateException.class);
            try (var old = PgFixture.open(directory)) {
                old.inTransaction(connection -> {
                    try (var sql = connection.createStatement()) {
                        assertThat(sql.executeUpdate("UPDATE platform.users SET display_name='compatible'")).isEqualTo(3);
                    }
                    return null;
                });
            }
            try (var sql = c.createStatement()) {
                sql.executeUpdate("UPDATE platform.deployment SET minimum_runtime_contract=2");
            }
            assertThatThrownBy(() -> PgFixture.open(directory)).hasRootCauseMessage(
                    "Check schema compatibility, deployment, Redis scope, runtime privileges and previous process shutdown");
        }
    }

    @Test void refusesAnotherWriterAndRollsBackBeforeRestart() throws Exception {
        try (var db = PgFixture.open(directory)) {
            assertThatThrownBy(() -> PgFixture.open(directory)).hasRootCauseMessage("Another XA Mass process owns the database");
            assertThatThrownBy(() -> db.inTransaction(c -> {
                try (var q = c.createStatement()) { q.execute("UPDATE platform.users SET display_name='rollback'"); }
                throw new SQLException("injected");
            })).isInstanceOf(SQLException.class);
        }
        try (var reopened = PgFixture.open(directory); var c = reopened.connection();
             var q = c.createStatement(); var rows = q.executeQuery("SELECT display_name FROM platform.users")) {
            int count = 0;
            while (rows.next()) {
                assertThat(rows.getString(1)).isNotEqualTo("rollback");
                count++;
            }
            assertThat(count).isEqualTo(3);
        }
    }
}
