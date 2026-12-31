package com.xa.mass.worker.javase;

import java.sql.*;
import java.util.*;
import static com.xa.mass.worker.javase.Consumption.*;
import static com.xa.mass.worker.javase.LlmRows.*;
import static com.xa.mass.worker.javase.DefinitionRows.JSON;

final class ConsumptionRows {
    private ConsumptionRows() {}

    static Map<UUID, UUID> agentOffers(Connection c, String agent) throws SQLException {
        var rows = new TreeMap<UUID, UUID>();
        try (var q = c.prepareStatement("SELECT group_identity,revision FROM llm.agent_offers WHERE agent_id=?")) {
            q.setString(1, agent);
            try (var rs = q.executeQuery()) {
                while (rs.next()) rows.put(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class));
            }
        }
        return rows;
    }

    static void saveOffers(Connection c, String agent, Set<UUID> before, Set<UUID> after) throws SQLException {
        for (var id:before) if (!after.contains(id))
            revision(update(c,"DELETE FROM llm.agent_offers WHERE agent_id=? AND group_identity=?", agent, id));
        for (var id:after) if (!before.contains(id))
            revision(update(c, """
                    INSERT INTO llm.agent_offers(agent_id,group_id,group_identity)
                    SELECT ?,id,group_identity FROM llm.user_groups WHERE group_identity=?
                    """, agent, id));
    }

    static boolean assignedCustomer(Connection db, String id, boolean toSupply) throws SQLException {
        // Role changes are offline to the affected credential. Never turn an
        // existing customer or Key owner into a supplier through a directory edit.
        try (var q = db.prepareStatement("""
                SELECT EXISTS(SELECT FROM llm.customer_agents WHERE customer_user_id=?)
                  OR ? AND (EXISTS(SELECT FROM llm.customers WHERE user_id=?)
                      OR EXISTS(SELECT FROM llm.group_members WHERE user_id=?)
                      OR EXISTS(SELECT FROM llm.personal_keys WHERE user_id=?))
                """)) {
            q.setString(1, id);
            q.setBoolean(2, toSupply);
            for (int i = 3; i <= 5; i++) q.setString(i, id);
            try (var rows = q.executeQuery()) { rows.next(); return rows.getBoolean(1); }
        }
    }

    static Map<String,Integer> customerCounts(Connection db) throws SQLException {
        var counts = new HashMap<String,Integer>();
        read(db,"SELECT agent_user_id,count(*) FROM llm.customer_agents GROUP BY agent_user_id",
                r -> counts.put(r.getString(1), r.getInt(2)));
        return counts;
    }

    static Map<String,String> affiliations(Connection db) throws SQLException {
        var rows = new HashMap<String,String>();
        read(db,"SELECT customer_user_id,agent_user_id FROM llm.customer_agents",
                r -> rows.put(r.getString(1),r.getString(2)));
        return rows;
    }

    static boolean customer(Connection c, String id) throws SQLException {
        try (var q = c.prepareStatement("SELECT 1 FROM llm.customers WHERE user_id=?")) {
            q.setString(1, id);
            try (var r = q.executeQuery()) { return r.next(); }
        }
    }

    static Set<String> customers(Connection db) throws SQLException {
        var customers = new HashSet<String>();
        read(db,"SELECT user_id FROM llm.customers", r -> customers.add(r.getString(1)));
        return customers;
    }

    static void assignCustomer(Connection db, String customer, String agent, String creator) throws SQLException {
        revision(update(db,"""
                INSERT INTO llm.customer_agents(customer_user_id,agent_user_id,created_at,created_by)
                VALUES(?,?,?,?)
                """,customer,agent,System.currentTimeMillis(),creator));
    }

    static State load(Connection c) throws SQLException {
        var groups = new HashMap<String,ModelGroups.Group>();
        var defaults = new HashMap<String,Map<String,String>>();
        var grants = new HashMap<String,Map<String,ModelGroups.Grant>>();
        var selected = new HashMap<List<String>,Set<String>>();
        var members = new HashMap<String,String>();
        var keys = new HashMap<String,Credential>();
        var choices = new HashMap<String,Map<String,String>>();
        var unavailable = new HashMap<String,Set<String>>();
        var approvals = new ArrayList<Approval>();
        read(c,"SELECT group_id,provider,model FROM llm.group_channel_models",r ->
                selected.computeIfAbsent(List.of(r.getString(1),r.getString(2)), x -> new TreeSet<>()).add(r.getString(3)));
        read(c,"SELECT group_id,provider,scope,multiplier_units,video_enabled FROM llm.group_channels",r ->
                grants.computeIfAbsent(r.getString(1), x -> new HashMap<>()).put(r.getString(2),
                        new ModelGroups.Grant(r.getString(3),selected.getOrDefault(
                                List.of(r.getString(1),r.getString(2)),Set.of()),ModelGroups.multiplier(r.getLong(4)),r.getBoolean(5))));
        read(c,"SELECT group_id,maker,provider FROM llm.group_defaults",r ->
                defaults.computeIfAbsent(r.getString(1), x -> new HashMap<>()).put(r.getString(2),r.getString(3)));
        read(c,"SELECT id,name,description,enabled,revision,group_identity,charge_credits,user_concurrency FROM llm.user_groups",r ->
                groups.put(r.getString(1),new ModelGroups.Group(r.getString(1),r.getString(2),r.getString(3),
                        r.getBoolean(4),r.getLong(5),grants.getOrDefault(r.getString(1),Map.of()),
                        defaults.getOrDefault(r.getString(1),Map.of()),Objects.requireNonNull(r.getObject(6,UUID.class)),r.getBoolean(7),r.getInt(8))));
        read(c,"SELECT user_id,group_id FROM llm.group_members",r -> members.put(r.getString(1),r.getString(2)));
        read(c,"SELECT key_id,maker,provider FROM llm.key_assignments",r -> {
            if (r.getString(3) == null)
                unavailable.computeIfAbsent(r.getString(1),x -> new TreeSet<>()).add(r.getString(2));
            else choices.computeIfAbsent(r.getString(1),x -> new HashMap<>()).put(r.getString(2),r.getString(3));
        });
        read(c,"SELECT id,user_id,credential_hash,name,revision,created_at,enabled,expires_at,daily_limit,total_limit,max_concurrency,secret_revision,secret_reset_at FROM llm.personal_keys",r -> {
            var id = r.getString(1);
            keys.put(id,new Credential(r.getString(2),r.getString(3),new PersonalKey(id,r.getString(4),
                    r.getLong(5),r.getString(6),choices.getOrDefault(id,Map.of()),unavailable.getOrDefault(id,Set.of()),
                    r.getBoolean(7), instant(r,8), points(r,9), points(r,10), r.getObject(11)==null ? null : Math.toIntExact(r.getLong(11)),
                    r.getLong(12), instant(r,13))));
        });
        read(c,"SELECT user_id,host,local_id,definition,review FROM llm.remote_approvals ORDER BY 1,2,3",r ->
                approvals.add(new Approval(r.getString(1),r.getString(2),r.getString(3),r.getString(4),
                        JSON.fromJson(r.getString(5),ChannelReview.class))));
        try (var q = c.createStatement();
             var r = q.executeQuery("SELECT consumption_revision,recommended,approval_revision FROM llm.settings")) {
            if (!r.next()) throw new SQLException("Missing consumption settings");
            return new State(4,r.getLong(1),new ModelGroups(groups,members,r.getString(2)),keys,
                    new Approvals(r.getLong(3),approvals));
        }
    }

    static void save(Connection c, State old, State next) throws SQLException {
        save(c, old, next, null);
    }

    static void save(Connection c, State old, State next, String editedKey) throws SQLException {
        var policy = next.policy();
        revision(update(c,"""
                UPDATE llm.settings SET consumption_revision=?,recommended=?,approval_revision=?
                WHERE consumption_revision=?
                """,next.revision(),policy.recommended(),next.remote().revision(),old.revision()));
        if (policy != old.policy()) {
            for (var id : old.policy().groups().keySet())
                if (!policy.groups().containsKey(id)) update(c,"DELETE FROM llm.user_groups WHERE id=?",id);
            changed(old.policy().groups(),policy.groups(),(id,g) -> {
                var prior = old.policy().groups().get(id);
                if (prior != null && prior.revision() == g.revision()) {
                    changed(prior.channels(),g.channels(),(provider,grant) -> revision(update(c,"""
                            UPDATE llm.group_channels SET multiplier_units=? WHERE group_id=? AND provider=?
                            """,grant.units(),id,provider)));
                    return;
                }
                update(c,"""
                        INSERT INTO llm.user_groups(id,name,description,enabled,revision,group_identity,charge_credits,user_concurrency)
                        VALUES(?,?,?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET
                        name=excluded.name,description=excluded.description,enabled=excluded.enabled,revision=excluded.revision,
                        charge_credits=excluded.charge_credits,user_concurrency=excluded.user_concurrency
                        """,id,g.name(),g.description(),g.enabled(),g.revision(),g.groupIdentity(),g.chargeCredits(),g.userConcurrency());
                update(c,"DELETE FROM llm.group_channels WHERE group_id=?",id);
                for (var grant : g.channels().entrySet()) {
                    update(c,"INSERT INTO llm.group_channels(group_id,provider,scope,multiplier_units,video_enabled) VALUES(?,?,?,?,?)",
                            id,grant.getKey(),grant.getValue().scope(),grant.getValue().units(),grant.getValue().videoEnabled());
                    for (var model : grant.getValue().models())
                        update(c,"INSERT INTO llm.group_channel_models VALUES(?,?,?)",id,grant.getKey(),model);
                }
                for (var d : g.defaults().entrySet())
                    update(c,"INSERT INTO llm.group_defaults VALUES(?,?,?)",id,d.getKey(),d.getValue());
            });
            for (var id : old.policy().members().keySet())
                if (!policy.members().containsKey(id)) update(c,"DELETE FROM llm.group_members WHERE user_id=?",id);
            changed(old.policy().members(),policy.members(),(id,g) -> update(c,"""
                    INSERT INTO llm.group_members VALUES(?,?) ON CONFLICT(user_id) DO UPDATE SET group_id=excluded.group_id
                    """,id,g));
        }
        if (editedKey != null) writeKey(c, editedKey, old.keys().get(editedKey), next.keys().get(editedKey));
        else if (old.keys() != next.keys()) {
            for (var id : old.keys().keySet())
                if (!next.keys().containsKey(id)) writeKey(c, id, old.keys().get(id), null);
            changed(old.keys(), next.keys(), (id, credential) -> writeKey(c, id, old.keys().get(id), credential));
        }
        if (old.remote() != next.remote()) {
            var before = Set.copyOf(old.remote().approvals());
            var after = Set.copyOf(next.remote().approvals());
            for (var a : before) if (!after.contains(a))
                update(c,"DELETE FROM llm.remote_approvals WHERE user_id=? AND host=? AND local_id=?",
                        a.providerUserId(),a.hostKey(),a.apiProvider());
            for (var a : after) if (!before.contains(a))
                update(c,"INSERT INTO llm.remote_approvals VALUES(?,?,?,?,?)",a.providerUserId(),a.hostKey(),
                        a.apiProvider(),a.definitionId(),a.review() == null ? null : JSON.toJson(a.review()));
        }
    }

    private static String instant(ResultSet r,int column) throws SQLException {
        Long time = r.getObject(column,Long.class);
        return time == null ? null : java.time.Instant.ofEpochMilli(time).toString();
    }
    private static Long epoch(String time) {
        return time == null ? null : java.time.Instant.parse(time).toEpochMilli();
    }
    private static String points(ResultSet r,int column) throws SQLException {
        var units = r.getBigDecimal(column);
        return units == null ? null : KeySpend.points(units);
    }

    static Map<String,KeySpend> loadSpend(Connection c, java.time.Clock clock, State state) throws SQLException {
        var zone = clock.getZone();
        var today = java.time.LocalDate.now(clock);
        boolean changed;
        try (var q=c.prepareStatement("SELECT EXISTS (SELECT FROM llm.key_spend WHERE reporting_zone<>?)")) {
            q.setString(1,zone.getId());
            try(var r=q.executeQuery()) { r.next(); changed=r.getBoolean(1); }
        }
        // Executed only after changing the reporting zone. Never reprice or rebuild lifetime totals.
        if (changed) update(c,"""
            WITH charges AS (
                SELECT user_id,key_id,finished,debited FROM llm.usage_calls WHERE debited>0
                UNION ALL
                SELECT t.user_id,t.key_id,v.finished,v.debited FROM llm.video_receipts v
                    JOIN llm.video_tasks t ON t.id=v.task_id WHERE v.debited>0
            ), amounts AS (
                SELECT s.key_id,coalesce(sum(u.debited),0) AS amount
                FROM llm.key_spend s LEFT JOIN charges u
                  ON u.user_id=s.user_id AND u.key_id=s.key_id AND u.finished>=s.tracking_since
                 AND u.finished>=? AND u.finished<? AND u.debited>0
                WHERE s.reporting_zone<>? GROUP BY s.key_id
            )
            UPDATE llm.key_spend s SET reporting_day=?, reporting_zone=?, day_debited=a.amount
            FROM amounts a WHERE s.key_id=a.key_id
            """,today.atStartOfDay(zone).toInstant().toEpochMilli(),
                today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli(),zone.getId(),today,zone.getId());
        var result = new HashMap<String,KeySpend>();
        read(c,"SELECT key_id,user_id,tracking_since,total_debited,reporting_day,day_debited FROM llm.key_spend", r -> {
            String id = r.getString(1);
            var credential=state.keys().get(id);
            if (credential==null || !credential.owner().equals(r.getString(2))) throw new SQLException("Key spend owner mismatch");
            result.put(id,new KeySpend(clock,r.getLong(3),r.getBigDecimal(4),
                    r.getObject(5,java.time.LocalDate.class),r.getBigDecimal(6)));
        });
        read(c,"SELECT key_id,user_id,amount FROM llm.video_holds",r -> {
            var id=r.getString(1);
            var key=state.keys().get(id);
            if (key!=null && !key.owner().equals(r.getString(2))) throw new SQLException("Video hold owner mismatch");
            var meter=result.get(id);
            if (meter!=null) meter.hold(r.getBigDecimal(3));
        });
        for (String id:state.keys().keySet()) {
            if (!result.containsKey(id)) {
                System.getLogger(ConsumptionRows.class.getName()).log(System.Logger.Level.ERROR,
                        "Missing personal Key spend. Paid admission blocked for affected Key.");
                result.put(id,KeySpend.unknown(clock));
            }
        }
        return result;
    }

    private static void writeKey(Connection c, String id, Credential prior, Credential credential) throws SQLException {
        if (credential == null) {
            revision(update(c,"DELETE FROM llm.personal_keys WHERE id=? AND user_id=? AND revision=? AND credential_hash=?",
                    id, prior.owner(), prior.key().revision(), prior.hash()));
            return;
        }
        var key = credential.key();
        var created = prior == null;
        if (created) {
            revision(update(c,"""
                    INSERT INTO llm.personal_keys(id,user_id,credential_hash,name,revision,created_at,
                        enabled,expires_at,daily_limit,total_limit,max_concurrency,secret_revision,secret_reset_at)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """,id,credential.owner(),credential.hash(),key.name(),key.revision(),key.createdAt(),
                    key.enabled(),epoch(key.expiresAt()),KeySpend.units(key.dailyLimitPoints()),
                    KeySpend.units(key.totalLimitPoints()),key.maxConcurrency(),key.secretRevision(),epoch(key.secretResetAt())));
            revision(update(c,"INSERT INTO llm.key_spend(key_id,user_id,tracking_since) VALUES(?,?,?)",
                    id,credential.owner(),epoch(key.createdAt())));
        } else {
            if (credential.hash().equals(prior.hash()) != (key.secretRevision()==prior.key().secretRevision()))
                throw new SQLException("Inconsistent Key generation");
            revision(update(c,"""
                    UPDATE llm.personal_keys SET credential_hash=?,name=?,revision=?,enabled=?,expires_at=?,
                      daily_limit=?,total_limit=?,max_concurrency=?,secret_revision=?,secret_reset_at=?
                    WHERE id=? AND user_id=? AND revision=? AND credential_hash=?
                    """,credential.hash(),key.name(),key.revision(),key.enabled(),epoch(key.expiresAt()),
                    KeySpend.units(key.dailyLimitPoints()),KeySpend.units(key.totalLimitPoints()),key.maxConcurrency(),
                    key.secretRevision(),epoch(key.secretResetAt()),id,credential.owner(),prior.key().revision(),prior.hash()));
            if (prior.key().assignments().equals(key.assignments()) && prior.key().unavailable().equals(key.unavailable())) return;
        }
        update(c,"DELETE FROM llm.key_assignments WHERE key_id=?",id);
        for (var entry : key.assignments().entrySet())
            update(c,"INSERT INTO llm.key_assignments VALUES(?,?,?)",id,entry.getKey(),entry.getValue());
        for (var maker : key.unavailable())
            update(c,"INSERT INTO llm.key_assignments VALUES(?,?,NULL)",id,maker);
    }
}
