package com.xa.mass.server.assembly.controlplane;

import com.xa.mass.kernel.redis.RedisKeyspace;
import com.xa.mass.server.user.MemberUpgrade;
import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.server.user.UserDirectory.EnrollmentPolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.ObjectMapper;

/** The account preview is read-only during service. All mutations require the deployment lock. */
public final class DatabaseCommand {
    private DatabaseCommand() {}

    public static int runtimeContract() {
        return RuntimeDatabase.CONTRACT;
    }

    @FunctionalInterface
    public interface Seed {
        void apply(Connection connection) throws Exception;
    }

    public static void run(String[] args, Seed seed, Map<String, String> env,
                           @Nullable EnrollmentPolicy policy) throws Exception {
        run(args,seed,env,policy,c -> {});
    }

    public static void run(String[] args, Seed seed, Map<String, String> env,
                           @Nullable EnrollmentPolicy policy,Seed migratePrices) throws Exception {
        if (args.length == 3 && args[1].equals("admin-seed")) {
            UserDirectory.prepareAdministrator(Path.of(args[2]), new ObjectMapper());
            return;
        }
        if (args.length < 2 || !Set.of("init", "migrate", "plan-points", "plan-accounts", "backup-scope", "restore-scope", "verify", "verify-restore", "compatible", "release").contains(args[1]))
            throw new IllegalArgumentException("Use db init <user-seed> [batch-configuration] | plan-accounts [user-seed] | plan-points | migrate | backup-scope <file> | restore-scope <file> <sha256> | verify | release <stopped-run-id>");
        var config = new DatabaseProperties(env.get("XA_MASS_DATABASE_URL"), env.get("XA_MASS_DATABASE_USERNAME"),
                Path.of(env.get("XA_MASS_DATABASE_PASSWORD_FILE")), env.get("XA_MASS_DATABASE_DEPLOYMENT_ID"), 12,
                env.get("XA_MASS_DATABASE_ROOT_CERTIFICATE"));
        String scope = env.get("XA_MASS_REDIS_SCOPE");
        new RedisKeyspace(scope);
        try (var pool = config.pool(true); var connection = pool.getConnection()) {
            String action = args[1];
            if (Set.of("plan-accounts","init","migrate","verify").contains(action)) {
                var zone=java.time.ZoneId.of(env.getOrDefault("XA_MASS_TARGET_USAGE_ZONE","Asia/Shanghai"));
                if (!zone.getRules().isFixedOffset()) {
                    try (var check=connection.prepareStatement("SELECT current_timestamp AT TIME ZONE ?::text")) {
                        check.setString(1,zone.getId());
                        check.executeQuery().close();
                    }
                }
            }
            if (action.equals("plan-accounts") || action.equals("plan-points")) {
                // Advisory locks and the run marker belong to the serving Runtime. A live
                // snapshot is diagnostic only. migrate repeats the inspection under lock.
                connection.setReadOnly(true);
                connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
                connection.setAutoCommit(false);
                if (action.equals("plan-accounts") && args.length == 3) {
                    initialDirectory(connection, args[2], env, policy);
                    connection.rollback();
                    return;
                }
                checkDeployment(connection, config.deploymentId(), scope, true);
                if (action.equals("plan-points")) {
                    if (pointsPending(connection)) {
                        migratePrices.apply(connection);
                        com.xa.mass.server.credits.LegacyPoints.inspect(new RedisKeyspace(scope),env.get("XA_MASS_REDIS_URL"),null);
                    }
                } else {
                    inspectAccounts(connection, scope, env, policy, true);
                }
                connection.rollback();
                return;
            }
            RuntimeDatabase.lock(connection);
            var flyway = action.equals("compatible") ? RuntimeDatabase.migrations(pool, "versioned:future")
                    : RuntimeDatabase.migrations(pool);
            // An online dump can carry the previous process marker. Verify it without claiming or clearing it.
            boolean recovery = action.equals("verify-restore");
            if (action.equals("init")) {
                if (args.length < 3 || args.length > 4) throw new IllegalArgumentException("Explicit user seed required");
                var users = initialDirectory(connection, args[2], env, policy);
                flyway.migrate();
                flyway.validate();
                connection.setAutoCommit(false);
                try (var insert = connection.prepareStatement(
                        "INSERT INTO platform.deployment(deployment_id,redis_scope,ready,minimum_runtime_contract) VALUES (?,?,true,?)")) {
                    insert.setString(1, config.deploymentId());
                    insert.setString(2, scope);
                    insert.setInt(3, RuntimeDatabase.CONTRACT);
                    insert.executeUpdate();
                }
                users.apply(connection);
                seed.apply(connection);
                grant(connection);
                connection.commit();
            } else {
                checkDeployment(connection, config.deploymentId(), scope, recovery || action.equals("release"));
                if (action.equals("backup-scope") || action.equals("restore-scope")) {
                    com.xa.mass.server.assembly.redis.ScopeRecovery.run(config.deploymentId(),
                            new RedisKeyspace(scope), env.get("XA_MASS_REDIS_URL"), args);
                    RuntimeDatabase.unlock(connection);
                    return;
                }
                if (action.equals("release")) {
                    if (args.length != 3) throw new IllegalArgumentException("Confirm previous stopped run ID");
                    try (var update = connection.prepareStatement("UPDATE platform.deployment SET run_id=NULL WHERE run_id=?")) {
                        update.setObject(1, UUID.fromString(args[2]));
                        if (update.executeUpdate() != 1) throw new SQLException("Stopped run ID mismatch");
                    }
                } else if (action.equals("migrate")) {
                    var owners = inspectAccounts(connection, scope, env, policy, false);
                    if (owners != null) flyway = AccountUpgrade.migrations(pool, owners);
                    boolean points=pointsPending(connection);
                    if (points) com.xa.mass.server.credits.LegacyPoints.inspect(new RedisKeyspace(scope),
                            env.get("XA_MASS_REDIS_URL"),null);
                    var groups = previousGroups(connection, env.get("XA_MASS_PREVIOUS_PROVIDER_GROUPS"));
                    flyway.migrate();
                    flyway.validate();
                    connection.setAutoCommit(false);
                    if (groups != null) expandProviderGrants(connection, groups);
                    if (points) {
                        try(var insert=connection.prepareStatement("""
                            INSERT INTO platform.legacy_points(user_id,field_name,original_value)
                            VALUES(?,?,?) ON CONFLICT(user_id,field_name) DO NOTHING
                            """)) {
                            com.xa.mass.server.credits.LegacyPoints.inspect(new RedisKeyspace(scope),
                                    env.get("XA_MASS_REDIS_URL"),(user,fields)->{
                                int batch=0;
                                for (var entry : fields.entrySet()) {
                                    insert.setString(1,user);insert.setString(2,entry.getKey());insert.setString(3,entry.getValue());
                                    insert.addBatch();
                                    if (++batch%256==0) insert.executeBatch();
                                }
                                insert.executeBatch();
                                try(var verify=connection.prepareStatement("SELECT field_name,original_value FROM platform.legacy_points WHERE user_id=?")){
                                    verify.setString(1,user);
                                    try(var rows=verify.executeQuery()){
                                        int count=0;
                                        while(rows.next()){
                                            count++;
                                            if(!rows.getString(2).equals(fields.get(rows.getString(1))))
                                                throw new SQLException("Point archive differs");
                                        }
                                        if(count!=fields.size()) throw new SQLException("Point history incomplete");
                                    }
                                }
                            });
                        }
                        migratePrices.apply(connection);
                    }
                    grant(connection);
                    connection.commit();
                }
            }
            flyway.validate();
            checkDeployment(connection, config.deploymentId(), scope, recovery);
            try (var statement = connection.createStatement();
                 var rows = statement.executeQuery("""
                         SELECT minimum_runtime_contract, validated_rank =
                             (SELECT max(installed_rank) FROM platform.flyway_schema_history)
                         FROM platform.deployment WHERE singleton
                         """)) {
                if (!rows.next() || rows.getInt(1) > RuntimeDatabase.CONTRACT || !rows.getBoolean(2))
                    throw new SQLException("Unconfirmed or incompatible deployment schema");
            }
            if (!action.equals("release")) verifyWallet(connection);
            if ((action.equals("verify") || action.equals("compatible"))
                    && (policy != null && policy.enabled() || env.containsKey("XA_MASS_TARGET_MEMBER_GRANTS")))
                MemberUpgrade.inspect(connection, env, false, policy);
            RuntimeDatabase.unlock(connection);
            System.out.println("Verified PostgreSQL 17 schema and deployment binding.");
        }
    }

    private static Seed initialDirectory(Connection connection, String source, Map<String, String> env,
                                         @Nullable EnrollmentPolicy policy) throws SQLException, java.io.IOException {
        try (var check = connection.createStatement(); var row = check.executeQuery("""
                SELECT FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
                WHERE n.nspname NOT LIKE 'pg_%' AND n.nspname <> 'information_schema' LIMIT 1
                """)) {
            if (row.next()) throw new SQLException("Initialization requires an empty database");
        }
        byte[] users;
        if ("development".equals(source)) {
            try (var stream = UserDirectory.class.getResourceAsStream("/users/development-directory.json")) {
                users = stream.readAllBytes();
            }
        } else users = Files.readAllBytes(Path.of(source));
        return UserDirectory.prepareInitialization(new ObjectMapper(), users, policy,
                env.getOrDefault("XA_MASS_TARGET_MEMBER_GRANTS", "{}"));
    }

    // Only a pre-V10 Flyway session needs the verified provider inventory.
    private static @Nullable Set<String> inspectAccounts(Connection connection, String scope, Map<String, String> env,
                                                         @Nullable EnrollmentPolicy policy, boolean preview) throws SQLException {
        if (AccountUpgrade.applied(connection)) {
            MemberUpgrade.inspect(connection, env, preview, policy);
            return null;
        }
        var owners = com.xa.mass.server.worker.identity.WorkerIdentityService.registeredProviders(
                new RedisKeyspace(scope), env.get("XA_MASS_REDIS_URL"));
        AccountUpgrade.inspect(connection, owners, env, policy, preview);
        return owners;
    }

    private static void checkDeployment(Connection connection, String id, String scope, boolean allowStopped)
            throws SQLException {
        try (var query = connection.prepareStatement(
                "SELECT run_id FROM platform.deployment WHERE ready AND deployment_id=? AND redis_scope=?")) {
            query.setString(1, id);
            query.setString(2, scope);
            try (var row = query.executeQuery()) {
                if (!row.next()) throw new SQLException("Deployment identity, Redis scope or import status mismatch");
                if (!allowStopped && row.getObject(1) != null)
                    throw new SQLException("Previous process must be reconciled: " + row.getObject(1));
            }
        }
    }

    // The old flag is consumed only by a stopped upgrade. Never infer its scope from the target deployment.
    static java.util.List<String> previousGroups(Connection connection, String json) throws SQLException {
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT 1 FROM platform.users WHERE worker_provider LIMIT 1")) {
            if (!rows.next()) return null;
        }
        return parsePreviousGroups(json);
    }

    static java.util.List<String> parsePreviousGroups(String json) throws SQLException {
        if (json == null) throw new SQLException("Missing previous Provider groups for legacy Worker grants");
        var input = new ObjectMapper().readTree(json);
        var groups = new java.util.LinkedHashSet<String>();
        if (!input.isArray() || input.size() > 100) throw new SQLException("Invalid previous Worker groups");
        for (var group : input) {
            if (!group.isString() || !group.asString().matches("[A-Za-z0-9_.:-]+") || !groups.add(group.asString()))
                throw new SQLException("Invalid previous Worker group");
        }
        return java.util.List.copyOf(groups);
    }

    static void expandProviderGrants(Connection connection, java.util.List<String> groups) throws SQLException {
        try (var insert = connection.prepareStatement("""
                INSERT INTO platform.user_worker_groups(user_id, worker_group_id)
                SELECT user_id, ? FROM platform.users WHERE worker_provider
                """)) {
            for (var group : groups) {
                insert.setString(1, group);
                insert.addBatch();
            }
            insert.executeBatch();
        }
        // Older binaries cannot express per-group grants. Fail closed if they read these rows.
        try (var statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE platform.users SET worker_provider = false WHERE worker_provider");
        }
    }

    static boolean pointsPending(Connection c) throws SQLException {
        try(var q=c.createStatement();var r=q.executeQuery("""
                SELECT NOT EXISTS (SELECT FROM platform.flyway_schema_history h,platform.deployment d
                    WHERE h.version='12' AND h.success AND h.installed_rank<=d.validated_rank)
                """)) {
            r.next();return r.getBoolean(1);
        }
    }

    // A freshly upgraded, stopped site does not acquire a calendar until the first
    // Runtime has the effective zone. Never bless a partial restore as a new cutover.
    private static void verifyWallet(Connection connection) throws SQLException {
        try (var q=connection.createStatement(); var r=q.executeQuery("""
                SELECT NOT has_table_privilege('xa_mass_runtime','platform.credit_days','UPDATE,DELETE')
                   AND NOT has_table_privilege('xa_mass_runtime','llm.video_receipts','UPDATE,DELETE')
                   AND has_table_privilege('xa_mass_runtime','llm.customer_videos','SELECT')
                   AND NOT has_table_privilege('xa_mass_runtime','llm.customer_videos','INSERT,UPDATE,DELETE')
                   AND NOT has_column_privilege('xa_mass_runtime','llm.video_tasks','quote','UPDATE')
                   AND has_column_privilege('xa_mass_runtime','llm.video_tasks','review_code','UPDATE')
                   AND has_table_privilege('xa_mass_runtime','platform.credit_holds','DELETE')
                   AND NOT has_table_privilege('xa_mass_runtime','platform.credit_holds','UPDATE')
                   AND has_column_privilege('xa_mass_runtime','llm.usage_calls','price_currency','INSERT')
                   AND has_column_privilege('xa_mass_runtime','llm.usage_user_day','service_points','UPDATE')
                   AND has_column_privilege('xa_mass_runtime','llm.usage_instance_day','service_points','UPDATE')
                   AND NOT has_table_privilege('xa_mass_runtime','platform.credit_calendar','UPDATE,DELETE')
                   AND NOT has_table_privilege('xa_mass_runtime','llm.credit_dates','UPDATE,DELETE')
                   AND NOT has_table_privilege('xa_mass_runtime','llm.usage_calls','UPDATE,DELETE')
                   AND has_column_privilege('xa_mass_runtime','llm.usage_calls','final_output','INSERT')
                   AND has_table_privilege('xa_mass_runtime','llm.usage_instance_day','UPDATE')
                   AND has_column_privilege('xa_mass_runtime','llm.usage_rollup_state','covered_from','UPDATE')
                   AND NOT has_table_privilege('xa_mass_runtime','llm.invitation_enrollments','UPDATE,DELETE')
                   AND NOT has_column_privilege('xa_mass_runtime','platform.credit_accounts','baseline','UPDATE')
                   AND has_table_privilege('xa_mass_runtime','platform.credit_days','INSERT')
                   AND has_table_privilege('xa_mass_runtime','llm.credit_dates','INSERT')
                   AND CASE WHEN EXISTS(SELECT FROM platform.credit_calendar)
                            THEN (SELECT usage_floor<=high FROM platform.credit_calendar,platform.credit_usage_limit)
                            ELSE NOT EXISTS(SELECT FROM platform.credit_accounts WHERE posting_day IS NOT NULL)
                             AND NOT EXISTS(SELECT FROM platform.credit_days)
                             AND NOT EXISTS(SELECT FROM llm.credit_dates) END
                """)) {
            if (!r.next() || !r.getBoolean(1)) throw new SQLException("Check wallet evidence, grants and recovery point");
        }
    }

    static void grant(Connection connection) throws SQLException {
        try (var statement = connection.createStatement()) {
            try (var mark = connection.prepareStatement("""
                    UPDATE platform.deployment
                    SET validated_rank=(SELECT max(installed_rank) FROM platform.flyway_schema_history)
                    WHERE singleton AND minimum_runtime_contract <= ?
                    """)) {
                mark.setInt(1, RuntimeDatabase.CONTRACT);
                if (mark.executeUpdate() != 1) throw new SQLException("Database requires a newer Runtime contract");
            }
            statement.execute("GRANT USAGE ON SCHEMA platform, history, llm, batch_checks TO xa_mass_runtime");
            statement.execute("GRANT SELECT,INSERT,UPDATE,DELETE ON ALL TABLES IN SCHEMA history,llm,batch_checks TO xa_mass_runtime");
            statement.execute("REVOKE UPDATE,DELETE ON llm.usage_calls FROM xa_mass_runtime");
            try (var tables=statement.executeQuery("SELECT to_regclass('llm.video_receipts') IS NOT NULL")) {
                tables.next();
                if (tables.getBoolean(1)) {
                    statement.execute("REVOKE UPDATE,DELETE ON llm.video_receipts,llm.video_tasks FROM xa_mass_runtime");
                    statement.execute("REVOKE INSERT,UPDATE,DELETE ON llm.video_statement,llm.video_holds,llm.customer_videos FROM xa_mass_runtime");
                    statement.execute("""
                        GRANT UPDATE (host,instance,upstream_id,state,created_at,updated_at,details,completion_tokens,
                                      total_tokens,error_code,deleted_at,finished_at,review_code,checked_at,late_evidence)
                        ON llm.video_tasks TO xa_mass_runtime
                        """);
                }
            }
            try(var tables=connection.getMetaData().getTables(null,"batch_checks","task_charges",null)){
                if(tables.next()){
                    statement.execute("GRANT USAGE ON ALL SEQUENCES IN SCHEMA batch_checks TO xa_mass_runtime");
                    statement.execute("REVOKE UPDATE,DELETE ON batch_checks.task_charges FROM xa_mass_runtime");
                    statement.execute("REVOKE ALL ON batch_checks.legacy_configuration FROM xa_mass_runtime");
                }
            }
            for (var table : new String[]{"invitation_enrollments","credit_dates"}) {
                try (var tables = connection.getMetaData().getTables(null, "llm", table, null)) {
                    if (tables.next()) statement.execute("REVOKE UPDATE,DELETE ON llm." + table + " FROM xa_mass_runtime");
                }
            }
            // Only enrollment may establish an affiliation. Runtime has no transfer or deletion operation.
            try (var tables = connection.getMetaData().getTables(null, "llm", "customer_agents", null)) {
                if (tables.next()) statement.execute("REVOKE UPDATE,DELETE ON llm.customer_agents FROM xa_mass_runtime");
            }
            try (var tables = connection.getMetaData().getTables(null, "llm", "customers", null)) {
                if (tables.next()) {
                    statement.execute("REVOKE UPDATE,DELETE ON llm.customers FROM xa_mass_runtime");
                    statement.execute("GRANT SELECT,INSERT,UPDATE,DELETE ON platform.enrollments TO xa_mass_runtime");
                }
            }
            try (var tables = connection.getMetaData().getTables(null, "platform", "external_identities", null)) {
                if (tables.next()) statement.execute("GRANT SELECT,INSERT,DELETE ON platform.external_identities TO xa_mass_runtime");
            }
            statement.execute("GRANT USAGE ON ALL SEQUENCES IN SCHEMA llm TO xa_mass_runtime");
            statement.execute("GRANT SELECT ON platform.flyway_schema_history, platform.deployment TO xa_mass_runtime");
            statement.execute("GRANT UPDATE(run_id) ON platform.deployment TO xa_mass_runtime");
            statement.execute("""
                    GRANT SELECT,INSERT,UPDATE,DELETE ON platform.roles, platform.users, platform.user_projects, platform.user_worker_groups,
                        platform.projects, platform.project_bootstrap, platform.pools, platform.pool_refill_policies
                    TO xa_mass_runtime
                    """);
        }
    }
}
