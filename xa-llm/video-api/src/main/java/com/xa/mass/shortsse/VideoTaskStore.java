package com.xa.mass.shortsse;

import com.xa.mass.server.assembly.controlplane.RuntimeDatabase;
import com.xa.mass.shortsse.VideoExchange.Origin;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static com.xa.mass.shortsse.SeedanceProtocol.JSON;

/** A durable video belongs to a user and a stable personal key, not to an RPC item or rotating service task. */
final class VideoTaskStore {
    record Task(String id, String user, String key, String model, String requested, String channel,
                Origin origin, String upstream, String state, long created, long updated,
                Map<String,Object> details, Long completion, Long total, String error) {
        boolean active() { return state.equals("queued") || state.equals("running"); }
        @Override public String toString() { return "VideoTask[id=" + id + ", state=" + state + "]"; }
    }

    private final RuntimeDatabase db;
    private final int limit;
    VideoTaskStore(RuntimeDatabase db, int limit) {
        this.db = db;
        this.limit = limit;
    }

    private <T> T transact(RuntimeDatabase.SqlTransaction<T> action) {
        try { return db.inTransaction(action); }
        catch (SQLException e) { throw new Failure(503, "video_storage_unavailable"); }
    }

    private static Task row(ResultSet r) throws SQLException {
        String host = r.getString("host"), channel = r.getString("channel"), model = r.getString("model");
        Origin origin = host == null ? null : new Origin(host, r.getString("instance"), channel, model);
        Map<String,Object> details = JSON.readValue(r.getString("details"), new tools.jackson.core.type.TypeReference<>() {});
        return new Task(r.getString("id"), r.getString("user_id"), r.getString("key_id"), model,
                r.getString("requested_model"), channel, origin, r.getString("upstream_id"), r.getString("state"),
                r.getLong("created_at"), r.getLong("updated_at"), Map.copyOf(details),
                r.getObject("completion_tokens", Long.class), r.getObject("total_tokens", Long.class), r.getString("error_code"));
    }

    private static List<Task> rows(PreparedStatement q) throws SQLException {
        try (var r = q.executeQuery()) {
            var result = new ArrayList<Task>();
            while (r.next()) result.add(row(r));
            return List.copyOf(result);
        }
    }

    private static Task one(PreparedStatement q) throws SQLException {
        try (var r = q.executeQuery()) {
            if (!r.next()) throw new SQLException("Missing video transition");
            return row(r);
        }
    }

    // A crash leaves no safe way to tell whether a dispatched create was accepted. Never dispatch it again.
    List<Task> restore() {
        return transact(c -> {
            try (var q = c.createStatement()) {
                q.executeUpdate("""
                    UPDATE llm.video_tasks SET state='uncertain',error_code='video_submission_unknown'
                    WHERE state='submitting'
                    """);
            }
            try (var q = c.prepareStatement("SELECT * FROM llm.video_tasks WHERE state IN ('queued','running','uncertain') ORDER BY submitted_at")) {
                return rows(q);
            }
        });
    }

    // Only the single Runtime owner admits creates. Serialize the small intent transaction, never the HTTP call.
    private final java.util.concurrent.locks.ReentrantLock create = new java.util.concurrent.locks.ReentrantLock();

    Task begin(String user, String key, String actual, String requested, String channel, Map<String,Object> details) {
        create.lock();
        try {
            return transact(c -> {
                try (var q = c.prepareStatement("""
                    INSERT INTO llm.video_tasks(id,user_id,key_id,model,requested_model,channel,state,
                        submitted_at,created_at,updated_at,details)
                    SELECT ?,?,?,?,?,?,'submitting',?,?,?,?::jsonb
                    WHERE (SELECT count(*) FROM llm.video_tasks
                        WHERE state IN ('queued','running','submitting','uncertain')) < ?
                    RETURNING *
                    """)) {
                    long now = System.currentTimeMillis();
                    q.setString(1, "cgt-" + UUID.randomUUID().toString().replace("-", ""));
                    q.setString(2, user);
                    q.setString(3, key);
                    q.setString(4, actual);
                    q.setString(5, requested);
                    q.setString(6, channel);
                    q.setLong(7, now);
                    q.setLong(8, now/1000);
                    q.setLong(9, now/1000);
                    q.setString(10, JSON.writeValueAsString(details));
                    q.setInt(11, limit);
                    try (var r = q.executeQuery()) {
                        if (!r.next()) throw new Failure(429, "video_capacity");
                        return row(r);
                    }
                }
            });
        } finally { create.unlock(); }
    }

    Task submitted(Task task, Origin origin, String upstream, String error) {
        // Reconcile a lost database response once, using the original identity and evidence only.
        try { return link(task, origin, upstream, error); }
        catch (Failure unavailable) { return link(task, origin, upstream, error); }
    }

    private Task link(Task task, Origin origin, String upstream, String error) {
        return transact(c -> {
            String state = upstream != null ? "queued" : "video_submission_unknown".equals(error) ? "uncertain" : "rejected";
            try (var q = c.prepareStatement("""
                UPDATE llm.video_tasks SET state=?,host=?,instance=?,upstream_id=?,error_code=?,
                    updated_at=extract(epoch from clock_timestamp())::bigint WHERE id=? AND state='submitting' RETURNING *
                """)) {
                q.setString(1, state);
                q.setString(2, origin == null ? null : origin.host());
                q.setString(3, origin == null ? null : origin.instance());
                q.setString(4, upstream);
                q.setString(5, error);
                q.setString(6, task.id);
                try (var r = q.executeQuery()) {
                    if (r.next()) return row(r);
                }
            }
            try (var q = c.prepareStatement("SELECT * FROM llm.video_tasks WHERE id=? AND state=? AND upstream_id IS NOT DISTINCT FROM ?")) {
                q.setString(1, task.id);
                q.setString(2, state);
                q.setString(3, upstream);
                return one(q);
            }
        });
    }

    Task advance(Task task, SeedanceProtocol.Status next) {
        if (!task.active() || task.state.equals("running") && next.state().equals("queued")) return task;
        if (task.state.equals(next.state()) && java.util.Objects.equals(task.error, next.error())) return task;
        return transact(c -> {
            try (var q = c.prepareStatement("""
                UPDATE llm.video_tasks SET state=?,created_at=?,updated_at=?,details=details || ?::jsonb,
                    completion_tokens=?,total_tokens=?,error_code=?
                WHERE id=? AND state IN ('queued','running') AND (state='queued' OR ? <> 'queued') RETURNING *
                """)) {
                q.setString(1, next.state());
                q.setLong(2, next.created() > 0 ? next.created() : task.created);
                q.setLong(3, next.updated() > 0 ? next.updated() : System.currentTimeMillis()/1000);
                q.setString(4, JSON.writeValueAsString(next.details()));
                q.setObject(5, next.completion());
                q.setObject(6, next.total());
                q.setString(7, next.error());
                q.setString(8, task.id);
                q.setString(9, next.state());
                try (var r = q.executeQuery()) { if (r.next()) return row(r); }
            }
            // A previous confirmation may already be durable even when its acknowledgement was lost.
            try (var q = c.prepareStatement("SELECT * FROM llm.video_tasks WHERE id=?")) {
                q.setString(1, task.id);
                return one(q);
            }
        });
    }

    void hide(Task task) {
        if (task.active() || task.upstream == null) throw new Failure(400, "video_not_terminal");
        transact(c -> {
            try (var q = c.prepareStatement("""
                UPDATE llm.video_tasks SET deleted_at=? WHERE id=? AND user_id=? AND key_id=? AND deleted_at IS NULL
                AND state IN ('succeeded','expired','failed','cancelled')
                """)) {
                q.setLong(1, System.currentTimeMillis());
                q.setString(2, task.id);
                q.setString(3, task.user);
                q.setString(4, task.key);
                if (q.executeUpdate() != 1) throw missing();
            }
            return null;
        });
    }

    static Failure missing() { return new Failure(404, "video_not_found"); }

    Task owned(String user, String key, String id) {
        return transact(c -> {
            try (var q = c.prepareStatement("SELECT * FROM llm.video_tasks WHERE user_id=? AND id=? AND deleted_at IS NULL"
                    + (key == null ? "" : " AND key_id=? AND upstream_id IS NOT NULL"))) {
                q.setString(1, user);
                q.setString(2, id);
                if (key != null) q.setString(3, key);
                try (var r = q.executeQuery()) {
                    if (!r.next()) throw missing();
                    return row(r);
                }
            }
        });
    }

    record Filter(String user, String key, String model, String state, String tier, List<String> ids,
                  String host, String instance, boolean nativeApi, int page, int size) {}
    record Page(long total, List<Task> items) {}

    Page list(Filter filter) {
        StringBuilder where = new StringBuilder(" FROM llm.video_tasks WHERE deleted_at IS NULL");
        var values = new ArrayList<Object>();
        if (filter.nativeApi) {
            where.append(" AND upstream_id IS NOT NULL AND submitted_at>=?");
            values.add(System.currentTimeMillis() - java.time.Duration.ofDays(7).toMillis());
        }
        String[] fields = {"user_id", "key_id", "model", "state", "details->>'service_tier'", "host", "instance"};
        String[] criteria = {filter.user, filter.key, filter.model, filter.state, filter.tier, filter.host, filter.instance};
        for (int i=0; i<fields.length; i++) if (criteria[i] != null) {
            where.append(" AND ").append(fields[i]).append("=?");
            values.add(criteria[i]);
        }
        if (!filter.ids.isEmpty()) {
            where.append(" AND id IN (").append(String.join(",", java.util.Collections.nCopies(filter.ids.size(), "?"))).append(')');
            values.addAll(filter.ids);
        }
        return transact(c -> {
            long total;
            try (var count = c.prepareStatement("SELECT COUNT(*)" + where)) {
                for (int i=0; i<values.size(); i++) count.setObject(i+1,values.get(i));
                try (var r = count.executeQuery()) { r.next(); total = r.getLong(1); }
            }
            try (var q = c.prepareStatement("SELECT *" + where + " ORDER BY submitted_at DESC,id DESC LIMIT ? OFFSET ?")) {
                for (int i=0; i<values.size(); i++) q.setObject(i+1, values.get(i));
                q.setInt(values.size()+1, filter.size);
                q.setLong(values.size()+2, (long) (filter.page - 1) * filter.size);
                return new Page(total, rows(q));
            }
        });
    }
}
