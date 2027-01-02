package com.xa.mass.server.assembly.controlplane;

import static org.assertj.core.api.Assertions.*;
import java.nio.file.Path;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RuntimeDatabaseTest {
    @TempDir Path directory;

    @Test void v24KeepsBothChannelsAndTheAdoptedScopeAcrossInterruptedCutover() throws Exception {
        var base = PgFixture.initialize(directory,null,null,c -> {});
        var migrator = PgFixture.migrator(base);
        String id = base.deploymentId() + "_protocols";
        try (var c = migrator.exclusiveConnection(); var sql = c.createStatement()) {
            sql.execute("CREATE DATABASE " + id + " OWNER xa_mass_owner");
        }
        var settings = new DatabaseProperties(base.url()+"_protocols",migrator.username(),migrator.passwordFile(),id,12,null);
        try (var pool=settings.pool(true); var c=pool.getConnection(); var sql=c.createStatement()) {
            org.flywaydb.core.Flyway.configure().dataSource(pool).defaultSchema("platform").target("24").load().migrate();
            sql.execute("""
                INSERT INTO platform.deployment(deployment_id,redis_scope,ready,minimum_runtime_contract,validated_rank)
                    VALUES('%1$s','%1$s',true,17,24);
                INSERT INTO platform.roles VALUES('member',0,'Member','["chat.use"]','own','assigned','/');
                INSERT INTO platform.users(user_id,ordinal,display_name,role_id,enabled,all_projects)
                    VALUES('alice',0,'Alice','member',true,false);
                INSERT INTO llm.model_providers VALUES('lab','Lab');
                INSERT INTO llm.actual_models(id,provider,kind) VALUES('flash','lab','chat'),('pro','lab','chat'),('video','lab','video');
                INSERT INTO llm.api_providers VALUES
                    ('m','Direct','host',NULL,'bearer',2,'anthropic_messages'),
                    ('r','Code','fixed','https://example.com/responses','bearer',1,'openai_responses'),
                    ('s','Film','fixed','https://example.com/api/v3/contents/generations/tasks','bearer',1,'seedance');
                INSERT INTO llm.api_provider_models VALUES
                    ('m','flash','m-f'),('m','pro','m-p'),('r','flash','r-f'),('s','video','film');
                INSERT INTO llm.user_groups(id,name,description,enabled,revision,group_identity)
                    VALUES('g','Group','',true,4,gen_random_uuid());
                INSERT INTO llm.group_channels VALUES('g','m','all',9000),('g','r','selected',15000);
                INSERT INTO llm.group_channel_models VALUES('g','r','flash');
                INSERT INTO llm.group_members VALUES('alice','g');
                INSERT INTO llm.personal_keys(id,user_id,credential_hash,name,revision,created_at,enabled) VALUES
                    ('one','alice','first','One',2,'2026-12-30T12:00:00Z',true),
                    ('two','alice','second','Two',3,'2026-12-30T12:00:00Z',false);
                INSERT INTO llm.key_assignments VALUES('one','lab','m'),('two','lab','r');
                INSERT INTO llm.builtin_channels VALUES('local','m',1,'http://localhost:7777/v1/messages','bearer','host','{"flash":"m-f"}');
                INSERT INTO llm.provider_instances(host,id,channel,capacity,enabled) VALUES('h','account','local',100,true);
                INSERT INTO llm.instance_models VALUES('h','account','flash',0);
                INSERT INTO llm.instance_credentials VALUES('h','account',gen_random_uuid(),1,decode(repeat('00',12),'hex'),'opaque');
                INSERT INTO llm.video_tasks(id,user_id,key_id,model,requested_model,channel,host,instance,
                    upstream_id,state,submitted_at,created_at,updated_at)
                    VALUES('pending','alice','one','video','video','s','host','video-id','original','running',1,1,1);
                CREATE TEMP TABLE assets AS SELECT credential_id,nonce,ciphertext FROM llm.instance_credentials;
                ALTER TABLE platform.deployment ADD CONSTRAINT stop_cutover CHECK (minimum_runtime_contract<18);
                """.formatted(id));
            assertThatThrownBy(() -> RuntimeDatabase.migrations(pool).migrate()).hasStackTraceContaining("stop_cutover");
            try (var r=sql.executeQuery("""
                    SELECT to_regclass('llm.api_provider_protocols') IS NULL AND
                        (SELECT count(*)=4 FROM llm.api_provider_models WHERE upstream IS NOT NULL)
                        AND (SELECT minimum_runtime_contract=17 FROM platform.deployment)
                    """)) { assertThat(r.next() && r.getBoolean(1)).isTrue(); }
            sql.execute("ALTER TABLE platform.deployment DROP CONSTRAINT stop_cutover");
            RuntimeDatabase.migrations(pool).migrate();
            assertThat(RuntimeDatabase.migrations(pool).migrate().migrationsExecuted).isZero();
            try (var r=sql.executeQuery("""
                    SELECT (SELECT count(*)=3 FROM llm.api_provider_protocols)
                     AND (SELECT count(*)=4 FROM llm.protocol_model_mappings)
                     AND (SELECT upstream='r-f' FROM llm.protocol_model_mappings WHERE provider='r' AND protocol='openai_responses')
                     AND (SELECT b.revision=1 AND p.endpoint='http://localhost:7777/v1/messages' AND p.mapping='{"flash":"m-f"}'
                           FROM llm.builtin_channels b JOIN llm.builtin_channel_protocols p ON b.id=p.channel)
                     AND (SELECT count(*)=1 AND bool_and(protocol='anthropic_messages' AND model='flash') FROM llm.instance_models)
                     AND (SELECT capacity=100 FROM llm.provider_instances WHERE id='account')
                     AND EXISTS(SELECT FROM assets JOIN llm.instance_credentials USING(credential_id,nonce,ciphertext))
                     AND (SELECT count(*)=2 FROM llm.personal_keys k JOIN llm.key_assignments a ON k.id=a.key_id
                          WHERE (k.enabled AND k.credential_hash='first' AND a.provider='m')
                             OR (NOT k.enabled AND k.credential_hash='second' AND a.provider='r'))
                     AND (SELECT count(*)=1 FROM llm.group_channel_models WHERE provider='r' AND model='flash')
                     AND (SELECT upstream_id='original' AND state='running' FROM llm.video_tasks WHERE id='pending')
                     AND (SELECT minimum_runtime_contract=18 FROM platform.deployment)
                    """)) { assertThat(r.next() && r.getBoolean(1)).isTrue(); }
        }
    }

    @Test void servicePointsKeepV19RowsAndHeapWithoutRepricing() throws Exception {
        var base=PgFixture.initialize(directory,null,null,c -> {});
        var migrator=PgFixture.migrator(base);
        String id=base.deploymentId()+"_points";
        try(var c=migrator.exclusiveConnection();var sql=c.createStatement()) {
            sql.execute("CREATE DATABASE "+id+" OWNER xa_mass_owner");
        }
        var old=new DatabaseProperties(base.url()+"_points",migrator.username(),migrator.passwordFile(),id,12,null);
        var env=java.util.Map.of("XA_MASS_DATABASE_URL",old.url(),"XA_MASS_DATABASE_USERNAME",old.username(),
                "XA_MASS_DATABASE_PASSWORD_FILE",old.passwordFile().toString(),"XA_MASS_DATABASE_DEPLOYMENT_ID",id,
                "XA_MASS_REDIS_SCOPE",id);
        try(var pool=old.pool(true);var c=pool.getConnection();var sql=c.createStatement()) {
            org.flywaydb.core.Flyway.configure().dataSource(pool).defaultSchema("platform").target("19").load().migrate();
            int samples="1".equals(System.getenv("XA_CREDITS_STUDY")) ? 1000000 : 1000;
            sql.execute("""
                INSERT INTO platform.deployment(deployment_id,redis_scope,ready,minimum_runtime_contract)
                  VALUES('%1$s','%1$s',true,12);
                INSERT INTO platform.roles VALUES ('member',0,'Member','["platform.use"]','own','assigned','/');
                INSERT INTO platform.users(user_id,ordinal,display_name,role_id,enabled,all_projects)
                  VALUES('alice',0,'Alice','member',true,false);
                INSERT INTO llm.model_providers VALUES('maker','Maker');
                INSERT INTO llm.actual_models VALUES('movie','maker','Movie',false,'video'),('editor','maker','Editor',true,'chat');
                INSERT INTO llm.model_aliases VALUES('dev','editor',0);
                INSERT INTO llm.api_providers VALUES('film','Film','fixed','https://video.example.com','bearer',1,'seedance');
                INSERT INTO llm.api_providers VALUES('text','Text','host',NULL,'bearer',2,'anthropic_messages');
                INSERT INTO llm.api_provider_models VALUES('film','movie','doubao-seedance-2-0-260128');
                INSERT INTO llm.user_groups(id,name,description,enabled,revision,group_identity,charge_credits)
                    VALUES ('pilot','Pilot','',true,4,gen_random_uuid(),true);
                INSERT INTO llm.group_channels VALUES('pilot','film','selected',9000);
                INSERT INTO llm.group_channel_models VALUES('pilot','film','movie');
                INSERT INTO llm.group_members VALUES('alice','pilot');
                INSERT INTO llm.personal_keys(id,user_id,credential_hash,name,revision,created_at)
                    VALUES('key','alice','hash','Pilot',1,'2026-12-30T12:00:00Z');
                INSERT INTO llm.key_assignments VALUES('key','maker','film');
                INSERT INTO llm.video_tasks(id,user_id,key_id,model,requested_model,channel,host,instance,
                                             upstream_id,state,submitted_at,created_at,updated_at)
                    VALUES('old-task','alice','key','movie','alias','film','host','account','original','running',1,1,1);
                """.formatted(id));
            // Keep fixture generation out of the migration timing and under the standard statement timeout.
            for(int offset=0;offset<samples;offset+=50000) {
                sql.execute("""
                    INSERT INTO llm.usage_calls(call_id,user_id,started,finished,duration,outcome,pricing,amount,
                                                consumption_pricing,consumption_amount,charge_credits,debit_status,debited)
                      SELECT gen_random_uuid(),'alice',1,n,1,'completed','priced',47,'priced',470000,true,'charged',470000
                      FROM generate_series(%d,%d) n
                    """.formatted(offset+1,Math.min(offset+50000,samples)));
            }
            sql.execute("CREATE TEMP TABLE original_heap AS SELECT pg_relation_filenode('llm.usage_calls') AS heap");
            DatabaseCommand.grant(c);
            long start=System.nanoTime();
            RuntimeDatabase.migrations(pool).migrate();
            System.out.println("POINTS migration rows="+samples+" elapsedMs="+(System.nanoTime()-start)/1000000);
            try(var result=sql.executeQuery("""
                    SELECT heap=pg_relation_filenode('llm.usage_calls'),
                         (SELECT count(*) FROM llm.usage_calls WHERE amount=47 AND consumption_amount=470000
                             AND debited=470000 AND price_currency IS NULL),
                         (SELECT validated_rank FROM platform.deployment)
                    FROM original_heap""")) {
                assertThat(result.next() && result.getBoolean(1)).isTrue();
                assertThat(result.getInt(2)).isEqualTo(samples);
                assertThat(result.getInt(3)).isEqualTo(19);
            }
            for (String action:java.util.List.of("migrate","verify","verify-restore"))
                DatabaseCommand.run(new String[]{"db",action},unused->{},env,null);
            sql.execute("INSERT INTO llm.api_providers VALUES('code','Code',1); INSERT INTO llm.api_provider_protocols VALUES('code','openai_responses','host',NULL,'bearer')");
            assertThatThrownBy(() -> sql.execute("UPDATE llm.api_provider_protocols SET protocol='unknown' WHERE provider='code'"))
                    .isInstanceOf(SQLException.class);
            try(var result=sql.executeQuery("""
                    SELECT (SELECT protocol='anthropic_messages' AND revision=2 FROM llm.api_providers JOIN llm.api_provider_protocols ON provider=id WHERE id='text')
                        AND (SELECT protocol='seedance' FROM llm.api_provider_protocols WHERE provider='film')
                        AND NOT has_table_privilege('xa_mass_runtime','llm.usage_calls','UPDATE,DELETE')
                        AND has_column_privilege('xa_mass_runtime','llm.usage_calls','price_currency','INSERT')
                        AND (SELECT minimum_runtime_contract=18 FROM platform.deployment)
                        AND (SELECT profile_revision=0 FROM llm.settings)
                        AND EXISTS (SELECT 1 FROM llm.actual_models m JOIN llm.model_aliases a ON a.model=m.id
                            WHERE m.id='editor' AND m.provider='maker' AND m.kind='chat' AND a.alias='dev')
                        AND (SELECT profile IS NULL AND provider='maker' AND kind='video'
                             AND label='Movie' FROM llm.actual_models WHERE id='movie')
                        AND (SELECT NOT video_enabled AND multiplier_units=9000 AND scope='selected'
                             FROM llm.group_channels WHERE group_id='pilot' AND provider='film')
                        AND (SELECT count(*)=1 FROM llm.key_assignments)
                        AND (SELECT billing='legacy' AND state='running' AND upstream_id='original'
                             FROM llm.video_statement WHERE id='old-task')
                        AND NOT EXISTS(SELECT FROM platform.credit_holds)
                        AND NOT EXISTS(SELECT FROM llm.video_receipts)
                        AND NOT has_column_privilege('xa_mass_runtime','llm.video_tasks','quote','UPDATE')
                        AND NOT has_table_privilege('xa_mass_runtime','llm.video_receipts','UPDATE,DELETE')
                    """)) {
                assertThat(result.next() && result.getBoolean(1)).isTrue();
            }
        }
    }

    @Test void v19KeepsV18CallsAndFinancialProgressAndResumesBeforePublishingGrants() throws Exception {
        var current=PgFixture.initialize(directory,null,null,c -> {});
        var migrator=PgFixture.migrator(current);
        String id=current.deploymentId()+"_usage";
        try (var c=migrator.exclusiveConnection();var sql=c.createStatement()) {
            sql.execute("CREATE DATABASE "+id+" OWNER xa_mass_owner");
        }
        var old=new DatabaseProperties(current.url()+"_usage",migrator.username(),migrator.passwordFile(),id,12,null);
        var env=java.util.Map.of("XA_MASS_DATABASE_URL",old.url(),"XA_MASS_DATABASE_USERNAME",old.username(),
                "XA_MASS_DATABASE_PASSWORD_FILE",old.passwordFile().toString(),"XA_MASS_DATABASE_DEPLOYMENT_ID",id,
                "XA_MASS_REDIS_SCOPE",id);
        try(var pool=old.pool(true);var c=pool.getConnection();var sql=c.createStatement()) {
            org.flywaydb.core.Flyway.configure().dataSource(pool).defaultSchema("platform").target("18").load().migrate();
            sql.execute("""
                    INSERT INTO platform.deployment(deployment_id,redis_scope,ready,minimum_runtime_contract)
                        VALUES('%s','%s',true,11);
                    INSERT INTO platform.roles VALUES ('member',0,'Member','["platform.use"]','own','assigned','/');
                    INSERT INTO platform.users(user_id,ordinal,display_name,role_id,enabled,all_projects)
                        VALUES('alice',0,'Alice','member',false,false);
                    INSERT INTO llm.usage_calls(call_id,user_id,started,finished,duration,streaming,outcome,
                                               pricing,amount,charge_credits,debit_status,debited)
                        VALUES(gen_random_uuid(),'alice',1,2,1,true,'completed','estimated',47,false,'observation_only',0);
                    INSERT INTO llm.usage_rollup_state(zone,format,base_high,scan_time,scan_seq,applied,updated)
                        VALUES('UTC',1,1,2,1,1,3);
                    INSERT INTO llm.credit_progress(applied) VALUES (1);
                    INSERT INTO platform.credit_calendar(zone,fixed_seconds,started,first_day,usage_floor)
                        VALUES ('UTC',0,now(),current_date,1)
                    """.formatted(id,id));
            DatabaseCommand.grant(c);
            RuntimeDatabase.migrations(pool).migrate();
            try (var r=sql.executeQuery("SELECT minimum_runtime_contract,validated_rank FROM platform.deployment")) {
                assertThat(r.next() && r.getInt(1)==18 && r.getInt(2)==18).isTrue();
            }
            for (String action:java.util.List.of("migrate","verify","verify-restore"))
                DatabaseCommand.run(new String[]{"db",action},unused->{},env,null);
            try(var r=sql.executeQuery("""
                    SELECT amount=47 AND pricing='estimated' AND debited=0 AND final_output IS NULL
                        AND conditional_price IS NULL AND pricing_reason IS NULL
                        AND (SELECT applied FROM llm.credit_progress)=1
                        AND (SELECT format FROM llm.usage_rollup_state)=1
                        AND (SELECT validated_rank FROM platform.deployment)=25
                        AND NOT has_table_privilege('xa_mass_runtime','llm.usage_calls','UPDATE,DELETE')
                        AND has_table_privilege('xa_mass_runtime','llm.usage_instance_day','UPDATE')
                    FROM llm.usage_calls
                    """)){
                assertThat(r.next() && r.getBoolean(1) && !r.next()).isTrue();
            }
        }
    }

    @Test void v18FreezesExistingBalancesAndExcludesHistoricalDebitsAfterInterruptedMigration() throws Exception {
        var current=PgFixture.initialize(directory,null,null,c -> {});
        var migrator=PgFixture.migrator(current);
        String id=current.deploymentId()+"_wallet";
        try (var c=migrator.exclusiveConnection(); var sql=c.createStatement()) {
            sql.execute("CREATE DATABASE "+id+" OWNER xa_mass_owner");
        }
        var old=new DatabaseProperties(current.url()+"_wallet",migrator.username(),migrator.passwordFile(),id,12,null);
        var env=java.util.Map.of("XA_MASS_DATABASE_URL",old.url(),"XA_MASS_DATABASE_USERNAME",old.username(),
                "XA_MASS_DATABASE_PASSWORD_FILE",old.passwordFile().toString(),"XA_MASS_DATABASE_DEPLOYMENT_ID",id,
                "XA_MASS_REDIS_SCOPE",id);
        try (var pool=old.pool(true); var c=pool.getConnection(); var sql=c.createStatement()) {
            org.flywaydb.core.Flyway.configure().dataSource(pool).defaultSchema("platform").target("17").load().migrate();
            sql.execute("""
                    INSERT INTO platform.deployment(deployment_id,redis_scope,ready,minimum_runtime_contract)
                        VALUES('%s','%s',true,10);
                    INSERT INTO platform.roles VALUES ('member',0,'Member','["platform.use"]','own','assigned','/');
                    INSERT INTO platform.users(user_id,ordinal,display_name,role_id,enabled,all_projects) VALUES
                        ('alice',0,'Alice','member',false,false),('bobb',1,'Bob','member',false,false),
                        ('carl',2,'Carl','member',false,false);
                    INSERT INTO platform.credit_accounts VALUES ('alice',10000000000000000,1),('bobb',-2,2),('carl',0,3);
                    INSERT INTO llm.usage_calls(call_id,user_id,started,finished,duration,outcome,pricing,debited)
                        VALUES(gen_random_uuid(),'alice',1,1,1,'completed','priced',22)
                    """.formatted(id,id));
            DatabaseCommand.grant(c);
            DatabaseCommand.run(new String[]{"db","plan-accounts"},unused -> {},env,null);
            RuntimeDatabase.migrations(pool).migrate(); // client stopped before grant/rank publication
            try (var r=sql.executeQuery("SELECT minimum_runtime_contract,validated_rank FROM platform.deployment")) {
                assertThat(r.next() && r.getInt(1)==18 && r.getInt(2)==17).isTrue();
            }
            for (String action: java.util.List.of("migrate","migrate","verify","verify-restore"))
                DatabaseCommand.run(new String[]{"db",action},unused -> {},env,null);
            try (var r=sql.executeQuery("""
                    SELECT (SELECT count(*) FROM platform.credit_accounts WHERE balance=baseline AND version=0)=3
                        AND NOT EXISTS (SELECT FROM platform.credit_days)
                        AND NOT has_table_privilege('xa_mass_runtime','llm.invitation_enrollments','UPDATE,DELETE')
                        AND NOT has_table_privilege('xa_mass_runtime','llm.credit_dates','UPDATE,DELETE')
                        AND NOT has_table_privilege('xa_mass_runtime','platform.credit_days','UPDATE,DELETE')
                        AND NOT has_column_privilege('xa_mass_runtime','platform.credit_accounts','baseline','UPDATE')
                        AND has_table_privilege('xa_mass_runtime','llm.credit_totals','UPDATE')
                    """)) {
                assertThat(r.next() && r.getBoolean(1)).isTrue();
            }
        }
        var settings=new DatabaseProperties(old.url(),current.username(),current.passwordFile(),id,12,null);
        try (var db=new RuntimeDatabase(settings,id,() -> {})) {
            var wallet=new com.xa.mass.server.credits.PlatformWallet(db);
            var report=new com.xa.mass.server.credits.WalletReconciliation(db,wallet);
            assertThat(wallet.balance("bobb").settledPoints()).isEqualTo("-0.0000000000000002");
            assertThat(report.overview("root",null,null,"all",null,null,10).discrepancies()).isZero();
            var alice=report.statement("alice",null,null);
            assertThat(alice.account().amounts().openingPoints()).isEqualTo("1");
            assertThat(alice.account().amounts().outgoingPoints()).isEqualTo("0");
            assertThat(alice.period().partialHistory()).isTrue();
        }
    }

    @Test void v17UnifiesOnlyIdentitiesAndReconcilesTheActualOperatorGrants() throws Exception {
        var current = PgFixture.initialize(directory, null, null, c -> {});
        var migrator = PgFixture.migrator(current);
        String id = current.deploymentId() + "_v16";
        try (var c = migrator.exclusiveConnection(); var sql = c.createStatement()) {
            sql.execute("CREATE DATABASE " + id + " OWNER xa_mass_owner");
        }
        var settings = new DatabaseProperties(current.url()+"_v16", migrator.username(), migrator.passwordFile(), id, 12, null);
        try (var pool = settings.pool(true); var c = pool.getConnection(); var sql = c.createStatement()) {
            org.flywaydb.core.Flyway.configure().dataSource(pool).defaultSchema("platform").target("16").load().migrate();
            sql.execute("""
                    INSERT INTO platform.deployment(deployment_id,redis_scope,ready,minimum_runtime_contract)
                      VALUES('%s','%s',true,9);
                    INSERT INTO platform.roles VALUES
                      ('admin',0,'Manager','["platform.use","platform.manage","users.manage"]','all','all','/'),
                      ('operator',1,'User','["platform.use","chat.use","runtime.view","batch-checks.tasks"]','own','assigned','/'),
                      ('member',2,'Customer','["chat.use"]','own','assigned','/llm/'),
                      ('fleet-reader',3,'Ops','["runtime.view","console.view"]','own','assigned','/runtime/workers');
                    INSERT INTO platform.users(user_id,ordinal,display_name,role_id,access_key_sha256,enabled,all_projects) VALUES
                      ('root1',0,'Admin','admin',repeat('a',64),true,true),
                      ('alice',1,'Personal','member',NULL,true,false),
                      ('bobby',2,'Blocked','operator',NULL,false,false),
                      ('chris',3,'Ops','operator',repeat('b',64),true,false),
                      ('david',4,'Chat','operator',repeat('c',64),true,false);
                    INSERT INTO platform.external_identities VALUES ('github','old-subject','alice',12,'Original');
                    INSERT INTO platform.user_projects VALUES ('alice',0,'chat'),('chris',0,'batch-checks'),('david',0,'chat');
                    INSERT INTO llm.customers VALUES ('alice');
                    """.formatted(id, id));
            var old = java.util.Map.of("XA_MASS_PREVIOUS_ROLE_GRANTS","{\"operator\":[\"batch-checks.diagnostics\"]}");
            assertThatThrownBy(() -> com.xa.mass.server.user.MemberUpgrade.inspect(c, old, true, null))
                    .isInstanceOf(SQLException.class);
            var inputs = new java.util.HashMap<>(old);
            inputs.put("XA_MASS_TARGET_MEMBER_GRANTS", "{\"chris\":[\"runtime.view\",\"batch-checks.diagnostics\"]}");
            com.xa.mass.server.user.MemberUpgrade.inspect(c, inputs, true, null);
            inputs.put("XA_MASS_TARGET_MEMBER_GRANTS", "{\"david\":[\"runtime.view\"]}");
            assertThatThrownBy(() -> com.xa.mass.server.user.MemberUpgrade.inspect(c, inputs, true, null))
                    .isInstanceOf(SQLException.class);
            inputs.put("XA_MASS_TARGET_MEMBER_GRANTS", "{\"chris\":[\"runtime.view\",\"batch-checks.diagnostics\"]}");
            sql.execute("UPDATE platform.roles SET permissions_json='[\"users.manage\"]' WHERE role_id='fleet-reader'");
            assertThatThrownBy(() -> com.xa.mass.server.user.MemberUpgrade.inspect(c, inputs, true, null))
                    .isInstanceOf(SQLException.class);
            sql.execute("UPDATE platform.roles SET permissions_json='[\"runtime.view\",\"console.view\"]' WHERE role_id='fleet-reader'");
            sql.execute("UPDATE platform.roles SET task_scope='all' WHERE role_id='operator'");
            assertThatThrownBy(() -> com.xa.mass.server.user.MemberUpgrade.inspect(c, inputs, false, null))
                    .isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> RuntimeDatabase.migrations(pool).migrate())
                    .isInstanceOf(org.flywaydb.core.api.FlywayException.class);
            try (var prior = sql.executeQuery("SELECT minimum_runtime_contract FROM platform.deployment")) {
                assertThat(prior.next() && prior.getInt(1) == 9).isTrue();
            }
            sql.execute("UPDATE platform.roles SET task_scope='own' WHERE role_id='operator'");
            com.xa.mass.server.user.MemberUpgrade.inspect(c, inputs, false, null);
            var flyway = RuntimeDatabase.migrations(pool);
            flyway.migrate();
            assertThat(flyway.migrate().migrationsExecuted).isZero();
            com.xa.mass.server.user.MemberUpgrade.inspect(c, java.util.Map.of(), false, null);
            try (var row = sql.executeQuery("""
                    SELECT minimum_runtime_contract=18
                      AND NOT EXISTS (SELECT FROM platform.roles WHERE role_id='operator')
                      AND (SELECT array_agg(ordinal ORDER BY ordinal) FROM platform.roles)=ARRAY[0,1,2]
                      AND (SELECT permissions_json::jsonb FROM platform.roles WHERE role_id='member')
                          ='["platform.use","chat.use","batch-checks.tasks"]'::jsonb
                      AND (SELECT count(*) FROM platform.users WHERE role_id='member')=4
                      AND (SELECT count(*) FROM platform.user_projects)=3
                      AND (SELECT user_id FROM llm.customers)='alice'
                      AND EXISTS (SELECT FROM platform.users WHERE user_id='chris' AND enabled AND access_key_sha256=repeat('b',64))
                      AND EXISTS (SELECT FROM platform.users WHERE user_id='bobby' AND NOT enabled AND access_key_sha256 IS NULL)
                      AND EXISTS (SELECT FROM platform.external_identities WHERE user_id='alice' AND provider='github' AND subject='old-subject')
                    FROM platform.deployment
                    """)) {
                assertThat(row.next() && row.getBoolean(1)).isTrue();
            }
        }
    }

    @Test void invalidNamedGrantLeavesANewDatabaseEmptyAndRetryable() throws Exception {
        var current = PgFixture.initialize(directory, null, null, c -> {});
        var migrator = PgFixture.migrator(current);
        String id = current.deploymentId() + "_retry";
        try (var c = migrator.exclusiveConnection(); var sql = c.createStatement()) {
            sql.execute("CREATE DATABASE " + id + " OWNER xa_mass_owner");
        }
        var env = new java.util.HashMap<>(java.util.Map.of(
                "XA_MASS_DATABASE_URL", current.url() + "_retry", "XA_MASS_DATABASE_USERNAME", migrator.username(),
                "XA_MASS_DATABASE_PASSWORD_FILE", migrator.passwordFile().toString(), "XA_MASS_DATABASE_DEPLOYMENT_ID", id,
                "XA_MASS_REDIS_SCOPE", id, "XA_MASS_TARGET_MEMBER_GRANTS", "{\"1000\":[\"runtime.view\"]}"));
        var preview = new String[]{"db", "plan-accounts", "development"};
        var init = new String[]{"db", "init", "development"};
        for (var args : java.util.List.of(preview, init))
            assertThatThrownBy(() -> DatabaseCommand.run(args, unused -> {}, env, null))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("existing member");
        env.put("XA_MASS_TARGET_MEMBER_GRANTS", "{\"1001\":[\"runtime.view\"]}");
        DatabaseCommand.run(preview, unused -> {}, env, null);
        DatabaseCommand.run(init, unused -> {}, env, null);
        DatabaseCommand.run(new String[]{"db", "verify"}, unused -> {}, env, null);
        assertThatThrownBy(() -> DatabaseCommand.run(preview, unused -> {}, env, null))
                .isInstanceOf(SQLException.class).hasMessageContaining("empty database");
    }

    @Test void memberPreflightUsesTheTargetEnrollmentPolicyBeforeAndAfterV17() throws Exception {
        var current = PgFixture.initialize(directory, null, null, c -> {});
        var migrator = PgFixture.migrator(current);
        String id = current.deploymentId()+"_narrow";
        try (var c = migrator.exclusiveConnection(); var sql = c.createStatement()) {
            sql.execute("CREATE DATABASE " + id + " OWNER xa_mass_owner");
        }
        var settings = new DatabaseProperties(current.url()+"_narrow", migrator.username(), migrator.passwordFile(), id, 12, null);
        var chat = new com.xa.mass.server.user.UserDirectory.EnrollmentPolicy("chat", "chat.use", "chat.members.create",
                "/llm/", true, true, java.util.Set.of(), (db, user, supply) -> false);
        var env = java.util.Map.of("XA_MASS_DATABASE_URL", settings.url(), "XA_MASS_DATABASE_USERNAME", settings.username(),
                "XA_MASS_DATABASE_PASSWORD_FILE", settings.passwordFile().toString(), "XA_MASS_DATABASE_DEPLOYMENT_ID", id,
                "XA_MASS_REDIS_SCOPE", id);
        try (var pool = settings.pool(true); var c = pool.getConnection(); var sql = c.createStatement()) {
            org.flywaydb.core.Flyway.configure().dataSource(pool).defaultSchema("platform").target("16").load().migrate();
            sql.execute("""
                    INSERT INTO platform.deployment(deployment_id,redis_scope,ready,minimum_runtime_contract)
                        VALUES('%s','%s',true,9);
                    INSERT INTO platform.roles VALUES
                        ('admin',0,'Manager','["platform.use","platform.manage","users.manage"]','all','all','/'),
                        ('operator',1,'User','["platform.use"]','own','assigned','/');
                    INSERT INTO platform.users(user_id,ordinal,display_name,role_id,access_key_sha256,enabled,all_projects) VALUES
                        ('root1',0,'Manager','admin',repeat('a',64),true,true),
                        ('alice',1,'Alice','operator',repeat('b',64),true,false);
                    INSERT INTO platform.user_projects VALUES ('alice',0,'raw');
                    """.formatted(id,id));
            DatabaseCommand.grant(c);
            for (String action : java.util.List.of("plan-accounts", "migrate"))
                assertThatThrownBy(() -> DatabaseCommand.run(new String[]{"db",action}, unused -> {},env,chat))
                        .isInstanceOf(SQLException.class).hasMessageContaining("chat.use");
            try (var r = sql.executeQuery("SELECT minimum_runtime_contract FROM platform.deployment")) {
                assertThat(r.next() && r.getInt(1) == 9).isTrue();
            }
            DatabaseCommand.run(new String[]{"db","migrate"}, unused -> {},env,null);
            for (String action : java.util.List.of("plan-accounts","verify")) {
                DatabaseCommand.run(new String[]{"db",action}, unused -> {},env,null);
                assertThatThrownBy(() -> DatabaseCommand.run(new String[]{"db",action}, unused -> {},env,chat))
                        .isInstanceOf(SQLException.class).hasMessageContaining("chat.use");
                var named = new java.util.HashMap<>(env);
                named.put("XA_MASS_TARGET_MEMBER_GRANTS","{\"alice\":[\"runtime.view\"]}");
                DatabaseCommand.run(new String[]{"db",action}, unused -> {},named,null);
                for (var invalid : java.util.List.of("root1","unknown")) {
                    named.put("XA_MASS_TARGET_MEMBER_GRANTS","{\"" + invalid + "\":[\"runtime.view\"]}");
                    assertThatThrownBy(() -> DatabaseCommand.run(new String[]{"db",action}, unused -> {},named,null))
                            .isInstanceOf(SQLException.class);
                }
            }
            try (var r = sql.executeQuery("SELECT permissions_json::jsonb='[\"platform.use\"]'::jsonb FROM platform.roles WHERE role_id='member'")) {
                assertThat(r.next() && r.getBoolean(1)).isTrue();
            }
        }
    }

    @Test void v13PreservesCredentialsAndStartsOnlyNewDebitTracking() throws Exception {
        var current = PgFixture.initialize(directory, null, null, c -> {});
        var migrator = PgFixture.migrator(current);
        var id = current.deploymentId() + "_v12";
        try (var c = migrator.exclusiveConnection(); var sql = c.createStatement()) {
            sql.execute("CREATE DATABASE " + id + " OWNER xa_mass_owner");
        }
        var legacy = new DatabaseProperties(current.url()+"_v12",migrator.username(),migrator.passwordFile(),id,12,null);
        try (var pool=legacy.pool(true); var c=pool.getConnection(); var sql=c.createStatement()) {
            org.flywaydb.core.Flyway.configure().dataSource(pool).defaultSchema("platform").target("12").load().migrate();
            sql.execute("""
                INSERT INTO platform.deployment(deployment_id,redis_scope,ready,minimum_runtime_contract)
                    VALUES('%s','%s',true,6);
                INSERT INTO platform.roles VALUES
                    ('admin',0,'Manager','["platform.manage","users.manage","platform.use"]','all','all','/'),
                    ('operator',1,'Member','["platform.use"]','own','assigned','/');
                INSERT INTO platform.users(user_id,ordinal,display_name,role_id) VALUES('alice',1,'Alice','operator');
                INSERT INTO llm.personal_keys VALUES('old','alice','original','Client',8,'2026-01-01T00:00:00Z');
                INSERT INTO llm.model_providers VALUES('maker','Maker');
                INSERT INTO llm.key_assignments VALUES('old','maker',NULL);
                """.formatted(id,id));
            org.flywaydb.core.Flyway.configure().dataSource(pool).defaultSchema("platform").target("13").load().migrate();
            sql.execute("INSERT INTO platform.users(user_id,ordinal,display_name,role_id,access_key_sha256) "
                    + "VALUES('bob1',2,'Bob','operator',repeat('a',64))");
            RuntimeDatabase.migrations(pool).migrate();
            try (var row = sql.executeQuery("""
                    SELECT (SELECT permissions_json::jsonb FROM platform.roles WHERE role_id='member')='["platform.use"]'::jsonb
                       AND NOT EXISTS (SELECT FROM platform.roles WHERE role_id='operator')
                       AND NOT EXISTS (SELECT FROM llm.customers)
                       AND (SELECT bool_and(role_id='member') FROM platform.users)
                    """)) {
                assertThat(row.next() && row.getBoolean(1)).isTrue();
            }
            try (var r = sql.executeQuery("SELECT bool_and(enabled=(user_id='bob1')) AND count(*)=2 "
                    + "AND count(access_key_sha256)=1 AND max(access_key_sha256)=repeat('a',64) FROM platform.users")) {
                assertThat(r.next() && r.getBoolean(1)).isTrue();
            }
            try(var r=sql.executeQuery("""
                    SELECT k.user_id='alice' AND k.credential_hash='original' AND k.revision=8 AND k.enabled
                        AND k.secret_revision=1 AND k.secret_reset_at IS NULL AND k.expires_at IS NULL
                        AND k.daily_limit IS NULL AND k.total_limit IS NULL AND k.max_concurrency IS NULL
                        AND m.tracking_since>0 AND m.day_debited=0 AND m.total_debited=0
                        AND a.provider IS NULL AND d.minimum_runtime_contract=18 AND NOT EXISTS (SELECT FROM llm.video_tasks)
                        AND NOT EXISTS (SELECT FROM llm.invitations)
                        AND NOT EXISTS (SELECT FROM llm.invitation_enrollments)
                    FROM llm.personal_keys k JOIN llm.key_spend m ON k.id=m.key_id AND k.user_id=m.user_id
                        JOIN llm.key_assignments a ON a.key_id=k.id CROSS JOIN platform.deployment d
                    WHERE k.id='old' AND a.maker='maker'
                    """)){
                assertThat(r.next()).isTrue();
                assertThat(r.getBoolean(1)).isTrue();
            }
        }
    }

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
                    INSERT INTO platform.roles VALUES
                        ('admin',0,'Manager','["users.manage"]','all','all','/'),
                        ('operator',1,'Member','[]','own','assigned','/');
                    INSERT INTO platform.users VALUES('alice',1,'Alice','operator','test-hash',false);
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
        // This synthetic V6 database has no Worker scope. Exercise the same preflight with an empty owner inventory.
        try (var pool = legacy.pool(true); var c = pool.getConnection()) {
            AccountUpgrade.inspect(c, java.util.Set.of(), env, null, false);
            var upgrade = AccountUpgrade.migrations(pool, java.util.Set.of());
            upgrade.migrate();
            upgrade.validate();
            DatabaseCommand.grant(c);
        }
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
                assertThat(rows.getInt(1)).isEqualTo(RuntimeDatabase.CONTRACT);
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
                    INSERT INTO platform.roles VALUES
                        ('admin',0,'Manager','["users.manage"]','all','all','/'),
                        ('operator',1,'Member','[]','own','assigned','/'),
                        ('llm-agent',2,'Custom','["runtime.view"]','own','assigned','/runtime/workers');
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
                assertThat(row.getInt(1)).isEqualTo(RuntimeDatabase.CONTRACT);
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

    @Test void accountUpgradePreservesIdentityAndBlocksMixedOwnersBeforeWriting() throws Exception {
        var current = PgFixture.initialize(directory, null, null, c -> {});
        var migrator = PgFixture.migrator(current);
        String id = current.deploymentId()+"_v9";
        try (var c = migrator.exclusiveConnection(); var sql = c.createStatement()) {
            sql.execute("CREATE DATABASE "+id+" OWNER xa_mass_owner");
        }
        var settings = new DatabaseProperties(current.url()+"_v9", migrator.username(), migrator.passwordFile(), id, 12, null);
        try (var pool = settings.pool(true); var c = pool.getConnection(); var sql = c.createStatement()) {
            org.flywaydb.core.Flyway.configure().dataSource(pool).defaultSchema("platform").target("9").load().migrate();
            sql.executeUpdate("""
                    INSERT INTO platform.deployment(deployment_id,redis_scope,ready,minimum_runtime_contract)
                      VALUES('%s','%s',true,3);
                    INSERT INTO platform.roles VALUES
                      ('admin',0,'Manager','["users.manage","chat.use"]','all','all','/'),
                      ('operator',1,'User','["chat.use"]','own','assigned','/'),
                      ('llm-member',2,'Client','["chat.use"]','own','assigned','/llm/'),
                      ('llm-admin',3,'Lead','["chat.use","chat.members.create"]','own','assigned','/llm/'),
                      ('llm-agent',4,'East','["chat.customers.view"]','own','assigned','/llm/');
                    INSERT INTO platform.users VALUES
                      ('root1',0,'Admin','admin',repeat('a',64),false),
                      ('alice',1,'Direct','llm-member',repeat('b',64),false),
                      ('bobby',2,'Customer','llm-member',null,false),
                      ('east1',3,'Agent','llm-agent',repeat('c',64),false),
                      ('host1',4,'Revoked supplier','operator',repeat('d',64),false),
                      ('host2',5,'Owns Group','operator',repeat('e',64),false),
                      ('lead1',6,'Can enroll','llm-admin',null,false);
                    INSERT INTO platform.user_projects VALUES ('alice',0,'chat'),('bobby',0,'chat'),('lead1',0,'chat'),('host2',0,'chat');
                    INSERT INTO platform.user_worker_groups VALUES ('host2','chat-workers');
                    INSERT INTO llm.customer_agents VALUES ('bobby','east1',0,'root1');
                    INSERT INTO llm.personal_keys VALUES ('id1','alice','test-digest','personal',2,'2026-12-01T00:00:00Z');
                    INSERT INTO llm.usage_calls (call_id,user_id,started,finished,duration,outcome,pricing,amount,consumption_pricing)
                       VALUES(gen_random_uuid(),'alice',2,3,1,'completed','priced',42,'legacy');
                    INSERT INTO llm.model_prices VALUES('fakemodel',1,'1','2','1','2');
                    """.formatted(id,id));
            var registered = java.util.Set.of("host1");
            assertThatThrownBy(() -> AccountUpgrade.inspect(c, registered, java.util.Map.of(), null, false)).isInstanceOf(SQLException.class);
            assertThat(AccountUpgrade.applied(c)).isFalse();
            sql.executeUpdate("DELETE FROM platform.user_projects WHERE user_id='host2'");
            sql.execute("CREATE TABLE platform.enrollments (request_id text)");
            assertThat(AccountUpgrade.applied(c)).isFalse();
            assertThatThrownBy(() -> AccountUpgrade.inspect(c, registered, java.util.Map.of(), null, false))
                    .isInstanceOf(SQLException.class).hasMessageContaining("Unverified V10");
            sql.execute("DROP TABLE platform.enrollments");
            AccountUpgrade.inspect(c, registered, java.util.Map.of(), null, false);
            AccountUpgrade.migrations(pool, registered).migrate();
            assertThat(AccountUpgrade.applied(c)).isTrue();
            DatabaseCommand.grant(c);
            try(var result=sql.executeQuery("""
                SELECT minimum_runtime_contract,
                  (SELECT count(*) FROM platform.users WHERE role_id='supplier'),
                  (SELECT count(*) FROM llm.customers),
                  (SELECT count(*) FROM llm.customer_agents WHERE agent_user_id='east1' AND customer_user_id='bobby'),
                  (SELECT count(*) FROM platform.user_worker_groups WHERE user_id='host1'),
                  (SELECT count(*) FROM platform.users WHERE access_key_sha256 IS NULL),
                  (SELECT count(*) FROM platform.users WHERE user_id='root1' AND all_projects AND access_key_sha256=repeat('a',64)),
                  (SELECT count(*) FROM platform.users WHERE role_id='agent-reader'),
                  (SELECT count(*) FROM platform.users WHERE role_id='member-issuer'),
                  (SELECT count(*) FROM llm.personal_keys WHERE user_id='alice'),
                  (SELECT count(*) FROM llm.usage_calls WHERE user_id='alice' AND amount=42 AND consumption_pricing='legacy'),
                  (SELECT count(*) FROM llm.model_prices)
                  FROM platform.deployment
                """)) {
                assertThat(result.next()).isTrue();
                assertThat(result.getInt(1)).isEqualTo(RuntimeDatabase.CONTRACT);
                for (int i = 2;i <= 12;i++) assertThat(result.getInt(i)).as("migration column "+i)
                        .isEqualTo(switch (i) { case 2, 3, 6 -> 2; case 5 -> 0; default -> 1; });
            }
        }
    }

    @Test void cleanHandoffDoesNotDependOnWhenPostgresNoticesTheDisconnectedSession() throws Exception {
        var settings = PgFixture.initialize(directory, null, null, c -> {});
        try (var first = settings.exclusiveConnection(); var next = settings.exclusiveConnection()) {
            RuntimeDatabase.lock(first);
            assertThatThrownBy(() -> RuntimeDatabase.lock(next))
                    .hasMessage("Another XA Mass process owns the database");
            RuntimeDatabase.unlock(first);
            // Keep the previous session alive while the next owner takes the lock.
            RuntimeDatabase.lock(next);
            assertThatThrownBy(() -> RuntimeDatabase.lock(first))
                    .hasMessage("Another XA Mass process owns the database");
            RuntimeDatabase.unlock(next);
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
