package com.xa.mass.server.user;

import com.xa.mass.server.user.UserDirectory.EnrollmentPolicy;
import com.xa.mass.server.user.UserDirectory.Role;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.ObjectMapper;

/** The live preview and the stopped database command inspect the same target configuration. */
public final class MemberUpgrade {
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, List<String>> target;
    private final Map<String, String> conflicts = new TreeMap<>();
    private final Map<String, Set<String>> differences = new TreeMap<>();
    private final Set<String> extra = new TreeSet<>();
    private final Set<String> withoutChecks = new TreeSet<>();
    private boolean addsChat;
    private int unchanged, narrowed, explicit, invalid;

    private MemberUpgrade(Map<String, String> env) {
        target = new HashMap<>(MemberAccess.checkedGrants(UserDirectory.grants(mapper,
                env.getOrDefault("XA_MASS_TARGET_MEMBER_GRANTS", "{}"))));
    }

    public static void inspect(Connection db, Map<String, String> env, boolean preview,
                               @Nullable EnrollmentPolicy policy) throws SQLException {
        var check = new MemberUpgrade(env);
        boolean installed;
        try (var query = db.createStatement(); var applied = query.executeQuery(
                "SELECT 1 FROM platform.flyway_schema_history WHERE version='17' AND type='SQL' AND success")) {
            installed = applied.next();
        }
        if (installed) {
            check.current(db, policy);
            check.report(Map.of("explicitMembers", check.target.size()), preview, 0, "before starting the Runtime");
        } else {
            check.previous(db, env, policy, false);
            check.accounts(db);
            check.finish(new TreeMap<>(), preview, 0);
        }
    }

    // V10 already has the Project lists and has resolved which old operators become suppliers.
    public static MemberUpgrade beforeV10(Connection db, Map<String, String> env,
                                          @Nullable EnrollmentPolicy policy) throws SQLException {
        var check = new MemberUpgrade(env);
        check.previous(db, env, policy, true);
        return check;
    }

    private void current(Connection db, @Nullable EnrollmentPolicy policy) throws SQLException {
        var template = PostgresUserDirectoryStore.readRoles(db, mapper).stream()
                .filter(role -> role.id().equals(MemberAccess.ID)).findFirst();
        if (template.isEmpty()) conflicts.put(MemberAccess.ID, "Missing member preset");
        else validateTemplate(template.get(), policy);

        // A configuration change may deliberately grant or revoke access. Check identities only,
        // including disabled members and members whose grants are currently dormant.
        if (target.isEmpty()) return;
        var ids = db.createArrayOf("text", target.keySet().toArray());
        try (var q = db.prepareStatement("""
                SELECT id FROM unnest(?::text[]) AS targets(id)
                WHERE NOT EXISTS (SELECT FROM platform.users WHERE user_id=id AND role_id='member')
                ORDER BY id
                """)) {
            q.setArray(1, ids);
            try (var rows = q.executeQuery()) {
                while (rows.next()) incompatible(rows.getString(1), "Named grant requires an existing member");
            }
        } finally {
            ids.free();
        }
    }

    private void validateTemplate(Role role, @Nullable EnrollmentPolicy policy) {
        try {
            MemberAccess.validateTemplate(role, policy);
        } catch (IllegalArgumentException conflict) {
            conflicts.put(MemberAccess.ID, conflict.getMessage());
        }
    }

    private void previous(Connection db, Map<String, String> env, @Nullable EnrollmentPolicy policy,
                          boolean beforeV10) throws SQLException {
        var prior = UserDirectory.grants(mapper, env.getOrDefault("XA_MASS_PREVIOUS_ROLE_GRANTS", "{}"));
        Role operator = null;
        boolean hadAppMembers = false, hasAdmin = false;
        for (var role : PostgresUserDirectoryStore.readRoles(db, mapper)) {
            String id = role.id();
            if (id.equals("operator")) {
                operator = role;
            } else if (id.equals(beforeV10 ? "llm-member" : "member")) {
                hadAppMembers = true;
                if (!role.taskScope().equals("own") || !role.projectScope().equals("assigned")
                        || !role.permissions().equals(List.of("chat.use")))
                    conflicts.put(id, "Incompatible application member preset");
            } else if (beforeV10 && (id.equals("llm-admin") || id.equals("llm-agent"))) {
                // AccountUpgrade checks these exact legacy shapes before V10 renames them.
                continue;
            } else {
                try {
                    UserDirectory.validateRole(role, policy);
                    if (id.equals("admin"))
                        hasAdmin = beforeV10 || role.permissions().containsAll(
                                List.of("platform.use", "platform.manage", "users.manage"));
                } catch (IllegalArgumentException invalidRole) {
                    conflicts.put(id, "Incompatible role preset");
                }
            }
        }
        if (!hasAdmin) conflicts.put("admin", "Missing platform administrator preset");
        if (!Set.of("admin", "operator").containsAll(prior.keySet()))
            conflicts.put("deployment", "Incompatible role permission grants");
        if (operator == null) {
            conflicts.put("operator", "Missing previous platform preset");
            return;
        }
        var base = new HashSet<>(operator.permissions());
        if (base.size() != operator.permissions().size())
            conflicts.put("operator", "Duplicate permissions in the previous preset");
        if (beforeV10 && !base.add("platform.use"))
            conflicts.put("operator", "Duplicate platform.use after V10");
        extra.addAll(base);
        extra.retainAll(MemberAccess.EXTRA);
        base.removeAll(MemberAccess.EXTRA);
        for (var grant : prior.getOrDefault("operator", List.of())) {
            if (MemberAccess.EXTRA.contains(grant)) extra.add(grant);
            else if (!base.contains(grant)) conflicts.put("operator", "Incompatible role permission grants");
        }
        for (var grant : extra)
            if (MemberAccess.eligibleExtra(grant, false)) withoutChecks.add(grant);
        // V17 merges an existing application preset. Enabling enrollment alone adds nothing.
        addsChat = hadAppMembers && !base.contains("chat.use");
        if (addsChat) base.add("chat.use");
        validateTemplate(operator.withPermissions(base), policy);
    }

    private void accounts(Connection db) throws SQLException {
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
                if (rows.getBoolean(3) || rows.getBoolean(4))
                    incompatible(rows.getString(1), "Incompatible member scope");
                else account(rows.getString(1), rows.getString(2), rows.getBoolean(5),
                        rows.getBoolean(6), rows.getBoolean(7));
            }
        }
    }

    public void afterSplit(String user, String role, List<String> projects) {
        if (role.equals("operator") || role.equals("member"))
            account(user, role, projects.contains("chat"), projects.stream().anyMatch(p -> !p.equals("chat")),
                    projects.contains("batch-checks"));
    }

    private void account(String user, String role, boolean model, boolean platform, boolean checks) {
        boolean operator = role.equals("operator");
        if (!operator && platform || operator && model && addsChat) {
            incompatible(user, "Incompatible member scope");
            return;
        }
        // All eligible users share one of two grant sets. Keep only differences for the report.
        var allowed = checks ? extra : withoutChecks;
        if (operator && platform && !allowed.isEmpty()) {
            explicit++;
            var actual = target.remove(user);
            if (actual == null || allowed.size() != actual.size() || !allowed.containsAll(actual))
                differences.put(user, allowed);
        }
        if (operator && !platform) narrowed++;
        else unchanged++;
    }

    private void incompatible(String user, String reason) {
        invalid++;
        System.out.println(mapper.writeValueAsString(Map.of("user", user, "to", "SPLIT", "evidence", List.of(reason))));
    }

    public void finish(Map<String, Integer> totals, boolean preview, int blocked) throws SQLException {
        for (String id : target.keySet()) differences.put(id, Set.of());
        differences.forEach((id, grants) -> System.out.println(mapper.writeValueAsString(
                Map.of("user", id, "to", "SPLIT", "requiredMemberGrants", grants))));
        totals.put("increasedAccess", 0);
        totals.put("unchangedAccess", unchanged);
        totals.put("restrictedAccess", narrowed);
        totals.put("explicitMembers", explicit);
        report(totals, preview, blocked + differences.size(), "before V17");
    }

    private void report(Map<String, Integer> totals, boolean preview, int blocked, String when) throws SQLException {
        conflicts.forEach((role, reason) -> System.out.println(mapper.writeValueAsString(
                Map.of("conflictingRole", role, "evidence", List.of(reason)))));
        blocked += invalid + conflicts.size();
        if (preview) System.out.println(mapper.writeValueAsString(Map.of("accountTotals", totals, "conflicts", blocked)));
        if (blocked != 0) throw new SQLException("Reconcile account scopes, presets and explicit member grants " + when
                + (conflicts.containsKey(MemberAccess.ID) ? ". " + conflicts.get(MemberAccess.ID) : ""));
    }
}
