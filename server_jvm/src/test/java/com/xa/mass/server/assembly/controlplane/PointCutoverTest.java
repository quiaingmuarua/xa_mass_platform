package com.xa.mass.server.assembly.controlplane;

import com.xa.mass.server.credits.CreditAccountStore;
import com.xa.mass.server.credits.LegacyPointModels.Adjustment;
import com.xa.mass.server.testsupport.RedisTestScope;
import io.lettuce.core.RedisClient;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static com.xa.mass.server.testsupport.ServerIntegrationProfile.REDIS_URL;
import static org.assertj.core.api.Assertions.*;

@Tag("redis-owner")
class PointCutoverTest {
    @Test void preV10ChecksThePostSplitMembersBeforeAnyMigration(@TempDir Path dir) throws Exception {
        var scope = RedisTestScope.create("old_member");
        var current = PgFixture.migrator(PgFixture.initialize(dir,null,null,c -> {}));
        String id = current.deploymentId() + "_v9";
        try (var c = current.exclusiveConnection(); var sql = c.createStatement()) {
            sql.execute("CREATE DATABASE " + id + " OWNER xa_mass_owner");
        }
        var db = new DatabaseProperties(current.url()+"_v9",current.username(),current.passwordFile(),id,12,null);
        var env = new HashMap<>(Map.of("XA_MASS_DATABASE_URL",db.url(),"XA_MASS_DATABASE_USERNAME",db.username(),
                "XA_MASS_DATABASE_PASSWORD_FILE",db.passwordFile().toString(),"XA_MASS_DATABASE_DEPLOYMENT_ID",id,
                "XA_MASS_REDIS_SCOPE",scope.scope(),"XA_MASS_REDIS_URL",REDIS_URL,
                "XA_MASS_PREVIOUS_ROLE_GRANTS","{\"operator\":[\"batch-checks.diagnostics\"]}"));
        try (var pool = db.pool(true); var c = pool.getConnection(); var sql = c.createStatement()) {
            org.flywaydb.core.Flyway.configure().dataSource(pool).defaultSchema("platform").target("9").load().migrate();
            sql.execute("""
                    INSERT INTO platform.deployment(deployment_id,redis_scope,ready,minimum_runtime_contract,run_id)
                        VALUES('%s','%s',true,3,gen_random_uuid());
                    INSERT INTO platform.roles VALUES
                        ('admin',0,'Manager','["users.manage"]','all','all','/'),
                        ('operator',1,'User','["runtime.view","messages.use","batch-checks.tasks"]','own','assigned','/'),
                        ('llm-member',2,'Customer','["chat.use"]','own','assigned','/llm/');
                    INSERT INTO platform.users(user_id,ordinal,display_name,role_id,access_key_sha256) VALUES
                        ('root1',0,'Admin','admin',repeat('a',64)), ('host1',1,'Host','operator',repeat('b',64)),
                        ('ops01',2,'Ops','operator',repeat('c',64)), ('buyer',3,'Buyer','llm-member',repeat('d',64));
                    INSERT INTO platform.user_projects VALUES ('ops01',0,'messages'),('buyer',0,'chat');
                    INSERT INTO platform.user_worker_groups VALUES ('host1','chat-workers');
                    """.formatted(id,scope.scope()));
            DatabaseCommand.grant(c);
            var plan = new String[]{"db","plan-accounts"};
            assertThatThrownBy(() -> DatabaseCommand.run(plan, unused -> {},env,null))
                    .isInstanceOf(java.sql.SQLException.class).hasMessageContaining("V17");
            env.put("XA_MASS_TARGET_MEMBER_GRANTS","{\"ops01\":[\"runtime.view\"],\"host1\":[\"runtime.view\"]}");
            assertThatThrownBy(() -> DatabaseCommand.run(plan, unused -> {},env,null))
                    .isInstanceOf(java.sql.SQLException.class);
            env.put("XA_MASS_TARGET_MEMBER_GRANTS","{\"ops01\":[\"runtime.view\"]}");
            DatabaseCommand.run(plan, unused -> {},env,null);
            sql.execute("INSERT INTO platform.user_projects VALUES('ops01',1,'batch-checks')");
            sql.execute("UPDATE platform.deployment SET run_id=NULL");
            var migrate = new String[]{"db","migrate"};
            assertThatThrownBy(() -> DatabaseCommand.run(migrate, unused -> {},env,null))
                    .isInstanceOf(java.sql.SQLException.class).hasMessageContaining("V17");
            assertThat(AccountUpgrade.applied(c)).isFalse();
            env.put("XA_MASS_TARGET_MEMBER_GRANTS","{\"ops01\":[\"runtime.view\",\"batch-checks.diagnostics\"]}");
            DatabaseCommand.run(migrate, unused -> {},env,null);
            DatabaseCommand.run(migrate, unused -> {},env,null);
            try (var row=sql.executeQuery("""
                    SELECT minimum_runtime_contract=16 AND
                       (SELECT role_id='supplier' FROM platform.users WHERE user_id='host1') AND
                       (SELECT role_id='member' FROM platform.users WHERE user_id='ops01') AND
                       (SELECT user_id FROM llm.customers)='buyer' AND
                       (SELECT permissions_json::jsonb='["messages.use","batch-checks.tasks","platform.use","chat.use"]'::jsonb
                        FROM platform.roles WHERE role_id='member')
                    FROM platform.deployment
                    """)) {
                assertThat(row.next() && row.getBoolean(1)).isTrue();
            }
        } finally {
            var client=RedisClient.create(REDIS_URL);
            try (var connection=client.connect()) { scope.cleanup(connection.sync()); }
            finally { client.shutdown(); }
        }
    }

    @Test void dryRunThenStopAndArchiveWithoutIssuingPoints(@TempDir Path dir) throws Exception {
        var scope=RedisTestScope.create("point_cutover");
        var client=RedisClient.create(REDIS_URL);
        try (var redis=client.connect()) {
            try (var account=new CreditAccountStore(client,scope.keyspace())) {
                account.adjust("1001","1000",new Adjustment(UUID.randomUUID().toString(),123,"original"));
            }
            var current=PgFixture.migrator(PgFixture.initialize(dir,null,null,c->{}));
            String id=current.deploymentId()+"_points";
            try(var c=current.exclusiveConnection();var sql=c.createStatement()) {
                sql.execute("CREATE DATABASE "+id+" OWNER xa_mass_owner");
            }
            var db=new DatabaseProperties(current.url()+"_points",current.username(),current.passwordFile(),id,12,null);
            var env=Map.of("XA_MASS_DATABASE_URL",db.url(),"XA_MASS_DATABASE_USERNAME",db.username(),
                    "XA_MASS_DATABASE_PASSWORD_FILE",db.passwordFile().toString(),"XA_MASS_DATABASE_DEPLOYMENT_ID",id,
                    "XA_MASS_REDIS_SCOPE",scope.scope(),"XA_MASS_REDIS_URL",REDIS_URL);
            try (var pool=db.pool(true);var c=pool.getConnection();var sql=c.createStatement()) {
                org.flywaydb.core.Flyway.configure().dataSource(pool).defaultSchema("platform").target("11").load().migrate();
                sql.executeUpdate("""
                        INSERT INTO platform.deployment(deployment_id,redis_scope,ready,minimum_runtime_contract,run_id)
                        VALUES ('%s','%s',true,5,gen_random_uuid())
                        """.formatted(id,scope.scope()));
                DatabaseCommand.grant(c);
                RuntimeDatabase.lock(c);
                assertThatThrownBy(() -> DatabaseCommand.run(new String[]{"db","plan-accounts"}, unused -> {}, env, null))
                        .isInstanceOf(java.sql.SQLException.class).hasMessageContaining("before V17");
                sql.executeUpdate("""
                        INSERT INTO platform.roles VALUES
                            ('admin',0,'Manager','["platform.use","platform.manage","users.manage"]','all','all','/'),
                            ('operator',1,'Business','["platform.use","batch-checks.tasks"]','own','assigned','/');
                        INSERT INTO platform.users(user_id,ordinal,display_name,role_id,access_key_sha256,all_projects) VALUES
                            ('1000',0,'Manager','admin',repeat('a',64),true),
                            ('1001',1,'Business','operator',repeat('b',64),false);
                        INSERT INTO platform.user_projects VALUES ('1001',0,'batch-checks');
                        """);
                DatabaseCommand.run(new String[]{"db","plan-accounts"}, unused -> {}, env, null);
                DatabaseCommand.run(new String[]{"db","plan-points"},unused->{},env,null);
                assertThat(DatabaseCommand.pointsPending(c)).isTrue();
                RuntimeDatabase.unlock(c);
                assertThat(sql.executeUpdate("UPDATE platform.deployment SET run_id=NULL WHERE run_id IS NOT NULL")).isOne();
                DatabaseCommand.run(new String[]{"db","migrate"},unused->{},env,null);
                assertThat(DatabaseCommand.pointsPending(c)).isFalse();
                try (var row = sql.executeQuery("""
                        SELECT role_id='member' AND access_key_sha256=repeat('b',64) AND enabled
                        FROM platform.users WHERE user_id='1001'
                        """)) {
                    assertThat(row.next() && row.getBoolean(1)).isTrue();
                }
                var rerun=new HashMap<>(env);
                rerun.remove("XA_MASS_REDIS_URL");
                DatabaseCommand.run(new String[]{"db","migrate"},unused->{},rerun,null);
                try(var rows=sql.executeQuery("""
                        SELECT original_value, (SELECT count(*) FROM platform.credit_accounts),
                        has_table_privilege('xa_mass_runtime','platform.legacy_points','SELECT'),
                        has_table_privilege('xa_mass_runtime','batch_checks.task_charges','UPDATE')
                        FROM platform.legacy_points WHERE user_id='1001' AND field_name='balance'
                        """)){
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getString(1)).isEqualTo("123");
                    assertThat(rows.getInt(2)).isZero();
                    assertThat(rows.getBoolean(3)).isFalse();
                    assertThat(rows.getBoolean(4)).isFalse();
                }
            }
        } finally {
            try(var connection=client.connect()){scope.cleanup(connection.sync());}
            client.shutdown();
        }
    }
}
