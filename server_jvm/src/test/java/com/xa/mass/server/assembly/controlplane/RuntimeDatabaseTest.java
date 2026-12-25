package com.xa.mass.server.assembly.controlplane;

import static org.assertj.core.api.Assertions.*;
import java.nio.file.Path;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RuntimeDatabaseTest {
    @TempDir Path directory;

    @Test void groupPricingUpgradePreservesV6GrantsAndNeverPricesOldCalls() throws Exception {
        var current = PgFixture.initialize(directory, null, null, c -> {});
        var migrator = PgFixture.migrator(current);
        var db = current.deploymentId() + "_v6";
        try (var connection = migrator.exclusiveConnection(); var sql = connection.createStatement()) {
            sql.execute("CREATE DATABASE " + db + " OWNER xa_mass_owner");
            try (var rows = sql.executeQuery("SELECT minimum_runtime_contract FROM platform.deployment")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isEqualTo(RuntimeDatabase.CONTRACT);
            }
        }
        var legacy = new DatabaseProperties(current.url()+"_v6",migrator.username(),migrator.passwordFile(),db,12,null);
        try (var pool = legacy.pool(true); var c = pool.getConnection(); var sql = c.createStatement()) {
            org.flywaydb.core.Flyway.configure().dataSource(pool).defaultSchema("platform").target("6").load().migrate();
            sql.executeUpdate("""
                    INSERT INTO platform.deployment(deployment_id,redis_scope,ready) VALUES('%s','%s',true);
                    INSERT INTO platform.roles VALUES('member',1,'Member','[]','own','all','chat');
                    INSERT INTO platform.users VALUES('alice',1,'Alice','member','test-hash',false);
                    INSERT INTO llm.model_providers VALUES('maker','Maker');
                    INSERT INTO llm.actual_models VALUES('flash','maker','Flash',false);
                    INSERT INTO llm.api_providers VALUES('direct','Direct','host',NULL,'none',1);
                    INSERT INTO llm.api_provider_models VALUES('direct','flash','flash');
                    INSERT INTO llm.user_groups VALUES('vip','VIP','',true,3),('staff','Staff','',false,4);
                    INSERT INTO llm.group_channels VALUES('vip','direct','selected'),('staff','direct','all');
                    INSERT INTO llm.group_channel_models VALUES('vip','direct','flash');
                    INSERT INTO llm.group_members VALUES('alice','vip');
                    INSERT INTO llm.personal_keys VALUES('key','alice','test-secret-hash','Original',8,'2026-01-01');
                    INSERT INTO llm.key_assignments VALUES('key','maker','direct');
                    INSERT INTO llm.usage_calls(call_id,user_id,started,finished,duration,outcome,input,price_revision,
                        input_price,output_price,pricing,amount)
                        VALUES(gen_random_uuid(),'alice',1,2,3,'completed',1,20260101,'1','5','estimated',1000000);
                    """.formatted(db,db));
            DatabaseCommand.grant(c);
        }
        var env = java.util.Map.of("XA_MASS_DATABASE_URL",legacy.url(),"XA_MASS_DATABASE_USERNAME",legacy.username(),
                "XA_MASS_DATABASE_PASSWORD_FILE",legacy.passwordFile().toString(),"XA_MASS_DATABASE_DEPLOYMENT_ID",db,
                "XA_MASS_REDIS_SCOPE",db);
        DatabaseCommand.run(new String[]{"db","migrate"},c -> {},env);
        var upgraded = new DatabaseProperties(legacy.url(),current.username(),current.passwordFile(),db,12,null);
        try (var instance = new RuntimeDatabase(upgraded,db,() -> {}); var c = instance.connection(); var sql = c.createStatement()) {
            try (var rows = sql.executeQuery("""
                    SELECT minimum_runtime_contract,
                           (SELECT count(DISTINCT group_identity) FROM llm.user_groups),
                           (SELECT count(*) FROM llm.group_channels WHERE multiplier_units=10000),
                           (SELECT count(*) FROM llm.usage_calls WHERE group_identity IS NULL AND group_id IS NULL
                              AND group_name IS NULL AND multiplier_units IS NULL AND consumption_amount IS NULL
                              AND consumption_pricing IS NULL AND pricing='estimated' AND amount=1000000
                              AND input_price='1' AND price_revision=20260101 AND input=1),
                           (SELECT count(*) FROM platform.users u JOIN llm.personal_keys k USING(user_id)
                              JOIN llm.key_assignments a ON a.key_id=k.id JOIN llm.group_members m ON m.user_id=u.user_id
                              JOIN llm.group_channel_models s ON s.group_id=m.group_id AND s.provider=a.provider
                              WHERE access_key_sha256='test-hash' AND credential_hash='test-secret-hash'
                              AND k.revision=8 AND a.provider='direct' AND s.model='flash')
                      FROM platform.deployment
                    """)) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isEqualTo(3);
                assertThat(rows.getInt(2)).isEqualTo(2);
                assertThat(rows.getInt(3)).isEqualTo(2);
                assertThat(rows.getInt(4)).isOne();
                assertThat(rows.getInt(5)).isOne();
            }
            try (var rows=sql.executeQuery("""
                    SELECT count(*), has_table_privilege('llm.customer_agents','INSERT'),
                           has_table_privilege('llm.customer_agents','UPDATE'),
                           has_table_privilege('llm.customer_agents','DELETE') FROM llm.customer_agents
                    """)) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getLong(1)).isZero();
                assertThat(rows.getBoolean(2)).isTrue();
                assertThat(rows.getBoolean(3)).isFalse();
                assertThat(rows.getBoolean(4)).isFalse();
            }
        }
    }

    @Test void v8DoesNotAdoptACustomAgentRoleOrRevalueV7Consumption() throws Exception {
        var current = PgFixture.initialize(directory,null,null,c -> {});
        var migrator = PgFixture.migrator(current);
        String id = current.deploymentId()+"_v7";
        try (var c=migrator.exclusiveConnection(); var sql=c.createStatement()) {
            sql.execute("CREATE DATABASE "+id+" OWNER xa_mass_owner");
        }
        var settings = new DatabaseProperties(current.url()+"_v7",migrator.username(),migrator.passwordFile(),id,12,null);
        try (var pool=settings.pool(true); var c=pool.getConnection(); var sql=c.createStatement()) {
            org.flywaydb.core.Flyway.configure().dataSource(pool).defaultSchema("platform").target("7").load().migrate();
            sql.executeUpdate("""
                    INSERT INTO platform.deployment(deployment_id,redis_scope,ready,minimum_runtime_contract)
                        VALUES('%s','%s',true,2);
                    INSERT INTO platform.roles VALUES('llm-agent',1,'Custom','["runtime.view"]','own','assigned','/runtime/workers');
                    INSERT INTO llm.usage_calls(call_id,user_id,started,finished,duration,outcome,input,pricing,
                        amount,multiplier_units,consumption_pricing,consumption_amount)
                    VALUES(gen_random_uuid(),'alice',1,2,3,'completed',1,'estimated',1000000,6000,'estimated',6000000000);
                    """.formatted(id,id));
            var next=RuntimeDatabase.migrations(pool);
            assertThatThrownBy(next::migrate).hasStackTraceContaining("Reserved XA LLM role llm-agent");
            try (var row=sql.executeQuery("""
                    SELECT minimum_runtime_contract, to_regclass('llm.customer_agents') IS NULL,
                           (SELECT label FROM platform.roles WHERE role_id='llm-agent') FROM platform.deployment
                    """)) {
                assertThat(row.next()).isTrue();
                assertThat(row.getInt(1)).isEqualTo(2);
                assertThat(row.getBoolean(2)).isTrue();
                assertThat(row.getString(3)).isEqualTo("Custom");
            }
            sql.executeUpdate("UPDATE platform.roles SET role_id='observer' WHERE role_id='llm-agent'");
            next.migrate();
            try (var row=sql.executeQuery("""
                    SELECT minimum_runtime_contract,(SELECT count(*) FROM llm.customer_agents),
                           (SELECT consumption_amount FROM llm.usage_calls WHERE user_id='alice'
                             AND multiplier_units=6000 AND consumption_pricing='estimated') FROM platform.deployment
                    """)) {
                assertThat(row.next()).isTrue();
                assertThat(row.getInt(1)).isEqualTo(3);
                assertThat(row.getLong(2)).isZero();
                assertThat(row.getLong(3)).isEqualTo(6000000000L);
            }
        }
    }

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
                sql.executeUpdate("UPDATE platform.deployment SET minimum_runtime_contract=" + (RuntimeDatabase.CONTRACT + 1));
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
