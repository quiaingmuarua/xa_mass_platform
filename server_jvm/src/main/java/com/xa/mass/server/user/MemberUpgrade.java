package com.xa.mass.server.user;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.ObjectMapper;

/** Preflight for V17. The same comparison runs before drain and under the exclusive migration lock. */
public final class MemberUpgrade {
    private MemberUpgrade() {}

    public static void inspect(Connection db, Map<String, String> env, boolean preview,
                               UserDirectory.@Nullable EnrollmentPolicy policy) throws SQLException {
        try (var query = db.createStatement(); var applied = query.executeQuery(
                "SELECT 1 FROM platform.flyway_schema_history WHERE version='17' AND type='SQL' AND success")) {
            if (applied.next()) return;
        }
        var mapper = new ObjectMapper();
        var prior = UserDirectory.grants(mapper, env.getOrDefault("XA_MASS_PREVIOUS_ROLE_GRANTS", "{}"));
        var target = MemberAccess.checkedGrants(UserDirectory.grants(mapper,
                env.getOrDefault("XA_MASS_TARGET_MEMBER_GRANTS", "{}")));
        var base = new HashSet<String>();
        boolean hadAppMembers = false, hasAdmin = false;
        var conflicts = new TreeSet<String>();
        for (var role : PostgresUserDirectoryStore.readRoles(db, mapper)) {
            String id = role.id();
            if (id.equals("operator") || id.equals("member")) {
                if (!role.taskScope().equals("own") || !role.projectScope().equals("assigned")) conflicts.add(id);
                if (id.equals("operator")) {
                    base.addAll(role.permissions());
                    if (base.size() != role.permissions().size()) conflicts.add(id);
                } else {
                    hadAppMembers = true;
                    if (!role.permissions().equals(List.of("chat.use"))) conflicts.add(id);
                }
            } else {
                try {
                    UserDirectory.validateRole(role, policy);
                    if (id.equals("admin"))
                        hasAdmin = role.permissions().containsAll(List.of("platform.use", "platform.manage", "users.manage"));
                } catch (IllegalArgumentException invalid) {
                    conflicts.add(id);
                }
            }
        }
        if (!hasAdmin) conflicts.add("admin");
        if (!Set.of("admin", "operator").containsAll(prior.keySet())) conflicts.add("deployment");
        var extra = new TreeSet<>(base);
        extra.retainAll(MemberAccess.EXTRA);
        base.removeAll(MemberAccess.EXTRA);
        for (var grant : prior.getOrDefault("operator", List.of())) {
            if (MemberAccess.EXTRA.contains(grant)) extra.add(grant);
            else if (!base.contains(grant)) conflicts.add("operator");
        }
        if (!base.contains("platform.use") || !base.stream().allMatch(p -> MemberAccess.BASE.contains(p)
                || p.equals("chat.use"))) conflicts.add("operator");

        int unchanged = 0, narrowed = 0, invalid = 0;
        var required = new TreeMap<String, Set<String>>();
        try (var q = db.createStatement(); var rows = q.executeQuery("""
                SELECT u.user_id, u.role_id, u.all_projects,
                    EXISTS (SELECT FROM platform.user_worker_groups g WHERE g.user_id=u.user_id),
                    COALESCE(bool_or(p.project_id='chat'),false),
                    COALESCE(bool_or(p.project_id<>'chat'),false),
                    COALESCE(bool_or(p.project_id='batch-checks'),false)
                FROM platform.users u LEFT JOIN platform.user_projects p USING(user_id)
                WHERE u.role_id IN ('operator','member') GROUP BY u.user_id
                """)) {
            while (rows.next()) {
                String user = rows.getString(1);
                boolean model = rows.getBoolean(5), platform = rows.getBoolean(6);
                boolean operator = "operator".equals(rows.getString(2));
                if (rows.getBoolean(3) || rows.getBoolean(4) || !operator && platform
                        || operator && model && hadAppMembers && !base.contains("chat.use")) {
                    invalid++;
                    System.out.println(mapper.writeValueAsString(Map.of("user", user, "to", "SPLIT",
                            "evidence", List.of("incompatible member scope"))));
                    continue;
                }
                if (operator && platform && !extra.isEmpty()) {
                    var allowed = new TreeSet<>(extra);
                    if (!rows.getBoolean(7)) allowed.removeIf(p -> p.startsWith("batch-checks."));
                    if (!allowed.isEmpty()) required.put(user, allowed);
                }
                if (operator && !platform) narrowed++;
                else unchanged++;
            }
        }
        var changed = new TreeSet<>(required.keySet());
        changed.addAll(target.keySet());
        changed.removeIf(id -> required.containsKey(id) && target.containsKey(id)
                && target.get(id).size() == required.get(id).size()
                && required.get(id).equals(Set.copyOf(target.get(id))));
        for (String id : changed) {
            System.out.println(mapper.writeValueAsString(Map.of("user", id, "to", "SPLIT",
                    "requiredMemberGrants", required.getOrDefault(id, Set.of()))));
        }
        for (String role : conflicts)
            System.out.println(mapper.writeValueAsString(Map.of("conflictingRole", role,
                    "evidence", List.of("incompatible template or deployment grants"))));
        int blocked = invalid + changed.size() + conflicts.size();
        if (preview) System.out.println(mapper.writeValueAsString(Map.of(
                "accountTotals", Map.of("increasedAccess", 0, "unchangedAccess", unchanged, "restrictedAccess", narrowed,
                        "explicitMembers", required.size()), "conflicts", blocked)));
        if (blocked != 0)
            throw new SQLException("Reconcile the previous template and explicit member grants before V17");
    }
}
