package com.xa.mass.shortsse;

import static com.xa.mass.shortsse.UsagePricing.*;
import com.xa.mass.shortsse.CallObserver.Finished;
import com.xa.mass.shortsse.CallObserver.Tokens;
import com.xa.mass.shortsse.ProviderAffinity.Provider;

import com.xa.mass.server.assembly.controlplane.RuntimeDatabase;
import java.sql.*;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** The caller owns the bounded queue. A failed connection never poisons subsequent batches. */
final class UsageDatabase {
    private final RuntimeDatabase database;

    UsageDatabase(RuntimeDatabase database) { this.database = database; }

    Connection reader() throws SQLException {
        return database.connection();
    }

    static long number(Statement sql, String query) throws SQLException {
        try (var rows = sql.executeQuery(query)) { if (!rows.next()) throw new SQLException("Missing aggregate"); return rows.getLong(1); }
    }

    record State(long created, Long since, Long last, Long from, Long to) {}
    State start(long now) throws SQLException {
        return database.inTransaction(db -> {
            try (var s = db.createStatement()) {
            s.executeUpdate("INSERT INTO llm.storage_state(id,created) VALUES(1," + now + ") ON CONFLICT DO NOTHING");
            // A dirty interval is conservative even if the writer committed some batches.
            s.executeUpdate("""
                UPDATE llm.storage_state SET
                gap_from=CASE WHEN running_since IS NULL THEN gap_from
                         ELSE least(coalesce(gap_from,running_since),running_since) END,
                gap_to=CASE WHEN running_since IS NULL THEN gap_to ELSE greatest(coalesce(gap_to,0),%d) END,
                running_since=%d WHERE id=1
                """.formatted(now,now));
            try (var r = s.executeQuery("SELECT * FROM llm.storage_state WHERE id=1")) {
                if (!r.next()) throw new SQLException("Missing state");
                return new State(r.getLong("created"), lng(r,"running_since"), lng(r,"last_write"),
                        lng(r,"gap_from"), lng(r,"gap_to"));
            }
        }
        });
    }

    void finish(Long last, Long from, Long to) throws SQLException {
        try (var db = database.connection()) { state(db, last, from, to, true); }
    }

    private void state(Connection db, Long last, Long from, Long to, boolean clean) throws SQLException {
        try (var p = db.prepareStatement("UPDATE llm.storage_state SET last_write=?,gap_from=?,gap_to=?"
                + (clean ? ",running_since=NULL" : "") + " WHERE id=1")) {
            bind(p, last, from, to);
            if (p.executeUpdate() != 1) throw new SQLException("Storage state missing");
        }
    }

    Map<String,Price> prices() throws SQLException {
        var result = new HashMap<String,Price>();
        try (var db = reader(); var s = db.createStatement(); var row = s.executeQuery("SELECT * FROM llm.model_prices")) {
            while (row.next()) result.put(row.getString(1), price(row,2));
        }
        return Map.copyOf(result);
    }

    void save(String model, Price price) throws SQLException {
        try (var db = database.connection(); var p = db.prepareStatement("INSERT INTO llm.model_prices VALUES(?,?,?,?,?,?) ON CONFLICT(model) DO UPDATE SET "
                + "revision=excluded.revision,input=excluded.input,output=excluded.output,"
                + "cache_read=excluded.cache_read,cache_write=excluded.cache_write WHERE model_prices.revision=excluded.revision-1")) {
            var r = price.rates();
            bind(p, model, price.revision(), r == null ? null : r.input(), r == null ? null : r.output(),
                    r == null ? null : r.cacheRead(), r == null ? null : r.cacheWrite());
            if (p.executeUpdate() != 1) throw new SQLException("Concurrent price change");
        }
    }

    private static Price price(ResultSet r, int i) throws SQLException {
        return new Price(r.getLong(i),r.getString(i+1) == null ? null : new Rates(
                r.getString(i+1),r.getString(i+2),r.getString(i+3),r.getString(i+4)));
    }

    static void bind(PreparedStatement p, Object... values) throws SQLException {
        for (int i=0; i<values.length; i++) p.setObject(i+1, values[i]);
    }

    void append(List<UsageStore.Item> batch, Long last, Long from, Long to) throws SQLException {
        try (var db = database.connection()) {
            db.setAutoCommit(false);
            try (var timeout = db.createStatement()) { timeout.execute("SET LOCAL lock_timeout='350ms'"); }
            try (var p = db.prepareStatement("INSERT INTO llm.usage_calls VALUES(DEFAULT," + "?,".repeat(55)
                    + "?) ON CONFLICT(call_id) DO NOTHING")) {
                for (var item : batch) {
                    var c = item.call();
                    var actual = c.provider();
                    var prior = c.preferred();
                    var t = c.tokens();
                    var r = item.price().rates();
                    var v = value(c.outcome(), t, item.price());
                    bind(p, java.util.UUID.fromString(item.id()), c.userId(), c.startedAt(), c.finishedAt(), c.durationNanos(), c.firstTextNanos(),
                            c.requestedModel(), c.model(), c.streaming(), c.inputBytes(), c.messageId(), c.taskId(),
                            c.submitted(), c.workerId(), c.selection(), actual == null ? null : actual.hostKey(),
                            actual == null ? null : actual.providerId(), prior == null ? null : prior.hostKey(),
                            prior == null ? null : prior.providerId(), c.upstreamStatus(), c.upstreamRequestModel(),
                            c.upstreamModel(), c.apiProvider(), c.usageType(), c.stopReason(), c.gatewayStatus(),
                            c.nativeStop(), c.receiptVerified(), c.terminalWritten(), c.writeFailed(), c.outcome().name(),
                            c.reason(), c.consumptionKeyId(), c.consumptionKeyName(), c.modelProvider(),
                            c.requestedApiProvider(), c.requestedApiProviderName(), c.actualApiProvider(),
                            c.appliedDefinitionRevision(), c.entrypoint(), c.desktopModelProvider(),
                            t.input(), t.output(), t.cacheRead(), t.cacheCreation(), item.price().revision(),
                            r == null ? null : r.input(), r == null ? null : r.output(), r == null ? null : r.cacheRead(),
                            r == null ? null : r.cacheWrite(), v.status().name(), v.amount(), v.input(), v.output(), v.read(), v.write());
                    p.addBatch();
                }
                p.executeBatch();
            }
            state(db,last,from,to,false);
            db.commit();
        }
    }

    static Long lng(ResultSet r, String field) throws SQLException {
        long n = r.getLong(field);
        return r.wasNull() ? null : n;
    }

    private static Integer integer(ResultSet r, String field) throws SQLException {
        int n = r.getInt(field);
        return r.wasNull() ? null : n;
    }

    private static Provider provider(ResultSet r, String host, String instance) throws SQLException {
        return r.getString(host) == null ? null : new Provider(r.getString(host), r.getString(instance));
    }

    static UsageQueries.Line line(ResultSet r, boolean details, long ordinal) throws SQLException {
        var call = new Finished(r.getString("user_id"),r.getLong("started"),r.getLong("finished"),r.getLong("duration"),
                lng(r,"first_text"),r.getString("requested_model"),r.getString("model"),
                r.getObject("streaming") == null ? null : r.getBoolean("streaming"),integer(r,"input_bytes"),
                r.getString("message_id"),r.getString("task_id"),r.getBoolean("submitted"),
                details ? r.getString("worker") : null,r.getString("selection"),provider(r,"host","instance"),
                provider(r,"prior_host","prior_instance"), integer(r,"upstream_status"),r.getString("upstream_request"),
                r.getString("upstream_model"),r.getString("local_channel"),r.getString("usage_type"),r.getString("stop"),
                r.getInt("gateway_status"),r.getBoolean("native_stop"),r.getBoolean("verified"),r.getBoolean("terminal"),
                r.getBoolean("write_failed"),CallObserver.Outcome.valueOf(r.getString("outcome")),r.getString("reason"),
                new Tokens(lng(r,"input"),lng(r,"output"),lng(r,"cache_read"),lng(r,"cache_write")),
                r.getString("key_id"),r.getString("key_name"),r.getString("maker"),r.getString("requested_channel"),
                r.getString("channel_name"),r.getString("channel"),lng(r,"applied_revision"),r.getString("entrypoint"),
                r.getString("desktop_maker"));
        return new UsageQueries.Line(r.getString("call_id"),
                UsageController.project(new InMemoryCallObserver.Entry(ordinal,ordinal,call),false,details),
                price(r,r.findColumn("price_revision")),Status.valueOf(r.getString("pricing")),usd(lng(r,"amount")));
    }
}
