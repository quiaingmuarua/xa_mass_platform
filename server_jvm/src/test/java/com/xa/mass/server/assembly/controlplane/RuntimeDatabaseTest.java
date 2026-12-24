package com.xa.mass.server.assembly.controlplane;

import static org.assertj.core.api.Assertions.*;
import java.nio.file.Path;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RuntimeDatabaseTest {
    @TempDir Path directory;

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
