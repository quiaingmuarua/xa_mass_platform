package com.xa.mass.server.assembly.controlplane;

import com.xa.mass.server.user.MemberUpgrade;
import com.xa.mass.server.user.UserDirectory.EnrollmentPolicy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.ObjectMapper;

/** Runs under the database command's exclusive lock before the first V10 write. */
final class AccountUpgrade {
    private AccountUpgrade() {}

    static boolean applied(Connection c) throws SQLException {
        try (var sql = c.createStatement(); var rows = sql.executeQuery("""
                SELECT 1 FROM platform.flyway_schema_history WHERE version='10' AND type='SQL' AND success
                """)) {
            return rows.next();
        }
    }

    private static boolean exists(Connection c, String table) throws SQLException {
        try (var q = c.prepareStatement("SELECT to_regclass(?) IS NOT NULL")) {
            q.setString(1, table);
            try (var row = q.executeQuery()) { row.next(); return row.getBoolean(1); }
        }
    }

    static Flyway migrations(DataSource pool, Set<String> owners) {
        if (!owners.stream().allMatch(id -> id.matches("[1-9a-z][0-9a-z]{3,8}")))
            throw new IllegalArgumentException("Invalid owner identity");
        // Session-local input. Never store registration evidence in a separate SQL authority.
        return Flyway.configure().dataSource(pool).defaultSchema("platform").locations("classpath:db/migration")
                .cleanDisabled(true).validateMigrationNaming(true)
                .initSql("SET xa_mass.provider_owners = '"+String.join(",", owners)+"'").load();
    }

    static void inspect(Connection c, Set<String> owners, Map<String, String> env,
                        @Nullable EnrollmentPolicy policy, boolean preview) throws SQLException {
        var totals = new TreeMap<String,Integer>();
        // A same-name relation without a successful V10 is not trusted authorization data.
        try (var sql = c.createStatement(); var rows = sql.executeQuery("""
                SELECT 1 WHERE to_regclass('platform.enrollments') IS NOT NULL
                    OR to_regclass('llm.customers') IS NOT NULL OR to_regclass('llm.agent_offers') IS NOT NULL
                    OR EXISTS (SELECT FROM information_schema.columns
                               WHERE table_schema='platform' AND table_name='users' AND column_name='all_projects')
                """)) {
            if (rows.next()) throw new SQLException("Unverified V10 account objects. Reconcile before upgrade.");
        }
        var members = MemberUpgrade.beforeV10(c, env, policy);
        var evidence = new TreeMap<String, Set<String>>();
        var projects = grants(c, "platform.user_projects", "project_id");
        var groups = grants(c, "platform.user_worker_groups", "worker_group_id");
        var report = new ObjectMapper();
        int conflicts = 0;
        try (var sql = c.createStatement(); var rows = sql.executeQuery("""
                SELECT role_id FROM platform.roles
                 WHERE role_id IN ('member','member-issuer','agent','agent-reader','supplier')
                    OR jsonb_exists_any(permissions_json::jsonb,
                          ARRAY['platform.manage','projects.manage','projects.observe','workers.provide','customers.create'])
                    OR role_id IN ('admin','operator') AND jsonb_exists_any(permissions_json::jsonb,
                          ARRAY['chat.customers.view','chat.members.create'])
                    OR role_id='admin' AND (project_scope<>'all' OR NOT jsonb_exists(permissions_json::jsonb,'users.manage'))
                    OR role_id='operator' AND project_scope<>'assigned'
                    OR role_id='llm-agent' AND permissions_json::jsonb <> '["chat.customers.view"]'::jsonb
                    OR role_id='llm-member' AND permissions_json::jsonb <> '["chat.use"]'::jsonb
                    OR role_id='llm-admin' AND permissions_json::jsonb <> '["chat.use","chat.members.create"]'::jsonb
                """)) {
            while (rows.next()) {
                conflicts++;
                System.out.println(report.writeValueAsString(Map.of("conflictingRole", rows.getString(1))));
            }
        }
        projects.keySet().forEach(user -> evidence.computeIfAbsent(user, k -> new TreeSet<>()).add("project"));
        groups.keySet().forEach(user -> evidence.computeIfAbsent(user, k -> new TreeSet<>()).add("workerGroup"));
        for (String user : owners) evidence.computeIfAbsent(user, k -> new TreeSet<>()).add("registration");
        var sources = Map.of("llm.group_members","membership","llm.personal_keys","personalKey",
                "llm.remote_approvals","channel","llm.customer_agents","customer");
        for (var entry : sources.entrySet()) {
            if (!exists(c, entry.getKey())) continue;
            String column = entry.getValue().equals("customer") ? "customer_user_id" : "user_id";
            try (var statement = c.createStatement(); var rows = statement.executeQuery("SELECT DISTINCT "+column+" FROM "+entry.getKey())) {
                while (rows.next()) evidence.computeIfAbsent(rows.getString(1), k -> new TreeSet<>()).add(entry.getValue());
            }
        }
        if (exists(c, "llm.customer_agents")) {
            try (var sql = c.createStatement(); var rows = sql.executeQuery("SELECT DISTINCT agent_user_id FROM llm.customer_agents")) {
                while (rows.next()) evidence.computeIfAbsent(rows.getString(1), k -> new TreeSet<>()).add("agent");
            }
        }
        try (var statement = c.createStatement(); var rows = statement.executeQuery(
                """
                SELECT user_id,role_id,access_key_sha256 IS NOT NULL,worker_provider,permissions_json
                  FROM platform.users JOIN platform.roles USING (role_id) ORDER BY user_id
                """)) {
            while (rows.next()) {
                var id = rows.getString(1);
                var role = rows.getString(2);
                var facts = evidence.remove(id);
                if (facts == null) facts = new TreeSet<>();
                if (rows.getBoolean(4)) facts.add("workerGroup");
                boolean provider = !Collections.disjoint(facts, Set.of("registration","workerGroup","channel"));
                boolean split = provider && (!role.equals("operator") || !Collections.disjoint(facts,
                        Set.of("membership","project","personalKey","customer","agent")));
                String next = provider ? "supplier" : switch (role) {
                    case "llm-agent" -> "agent-reader";
                    case "llm-member" -> "member";
                    case "llm-admin" -> "member-issuer";
                    default -> role;
                };
                if (split) conflicts++;
                else members.afterSplit(id, next, projects.getOrDefault(id, List.of()));
                if (next.equals("operator")) next = "member";
                totals.merge(Set.of("admin","member","supplier","agent-reader").contains(next)
                        ? next : "restricted", 1, Integer::sum);
                if (preview) {
                    if (split) System.out.println(report.writeValueAsString(Map.of("user",id,"from",role,
                            "to","SPLIT","evidence",facts)));
                    continue;
                }
                System.out.println(report.writeValueAsString(Map.of("user", id,"from", role,"to", split?"SPLIT":next,
                        "evidence", facts,"login", rows.getBoolean(3),"permissions", report.readTree(rows.getString(5)),
                        "projects", projects.getOrDefault(id, List.of()),"workerGroups", groups.getOrDefault(id, List.of()))));
            }
        }
        for (var orphan:evidence.keySet())
            System.out.println(report.writeValueAsString(Map.of("missingOwner", orphan, "evidence", evidence.get(orphan))));
        members.finish(totals, preview, conflicts + evidence.size());
    }

    private static Map<String, List<String>> grants(Connection c, String table, String column) throws SQLException {
        var result = new HashMap<String, List<String>>();
        if (!exists(c, table)) return result;
        try (var q = c.createStatement(); var rows = q.executeQuery(
                "SELECT user_id," + column + " FROM " + table + " ORDER BY 1,2")) {
            while (rows.next()) result.computeIfAbsent(rows.getString(1), k -> new ArrayList<>()).add(rows.getString(2));
        }
        return result;
    }
}
