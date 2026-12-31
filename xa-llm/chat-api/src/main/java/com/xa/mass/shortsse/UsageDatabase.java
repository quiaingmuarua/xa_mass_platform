package com.xa.mass.shortsse;

import static com.xa.mass.shortsse.UsagePricing.*;
import com.xa.mass.shortsse.CallObserver.Finished;
import com.xa.mass.shortsse.CallObserver.Tokens;
import com.xa.mass.shortsse.ProviderAffinity.Provider;

import com.xa.mass.server.assembly.controlplane.RuntimeDatabase;
import java.sql.*;
import java.time.Instant;
import java.time.ZoneId;
import java.time.LocalDate;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** The caller owns the bounded queue. A failed connection never poisons subsequent batches. */
final class UsageDatabase {
    private final RuntimeDatabase database;

    private final com.xa.mass.server.credits.PlatformWallet accounts;
    UsageDatabase(RuntimeDatabase database) { this(database,null); }
    private final ZoneId zone;
    UsageDatabase(RuntimeDatabase database, com.xa.mass.server.credits.PlatformWallet accounts) {
        this(database,accounts,ZoneId.of("Asia/Shanghai"));
    }
    UsageDatabase(RuntimeDatabase database, com.xa.mass.server.credits.PlatformWallet accounts, ZoneId zone) {
        this.zone=zone;
        this.database=database;
        this.accounts=accounts;
    }

    boolean admitting() { return database.admitting(); }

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
        try (var db = database.connection()) { state(db, last, from, to, true, false); }
    }

    private LocalDate state(Connection db, Long last, Long from, Long to, boolean clean, boolean paid) throws SQLException {
        try (var p = db.prepareStatement("UPDATE llm.storage_state SET last_write=?,gap_from=?,gap_to=?"
                + (clean ? ",running_since=NULL" : "") + " WHERE id=1"
                + (paid ? " RETURNING (SELECT max(posting_day) FROM llm.credit_dates)" : ""))) {
            bind(p, last, from, to);
            if (paid) try (var row=p.executeQuery()) {
                if (!row.next()) throw new SQLException("Storage state missing");
                return row.getObject(1,LocalDate.class);
            }
            if (p.executeUpdate() != 1) throw new SQLException("Storage state missing");
            return null;
        }
    }

    private static Price price(ResultSet r, int i) throws SQLException {
        return new Price(r.getLong(i),r.getString(i+1) == null ? null : new Rates(
                r.getString(i+1),r.getString(i+2),r.getString(i+3),r.getString(i+4)),r.getObject("conditional_price", Boolean.class),
                java.util.Objects.requireNonNullElse(r.getString("price_currency"),"USD"));
    }

    static void bind(PreparedStatement p, Object... values) throws SQLException {
        for (int i=0; i<values.length; i++) p.setObject(i+1, values[i]);
    }

    void append(List<UsageStore.Item> batch, Long last, Long from, Long to) throws SQLException {
        try (var db = database.connection()) {
            db.setAutoCommit(false);
            try (var timeout = db.createStatement()) { timeout.execute("SET LOCAL lock_timeout='350ms'"); }
            // Serialize even a reconnect after an uncertain commit before assigning sequences.
            boolean paid=batch.stream().anyMatch(UsageStore.Item::reserved);
            if (paid) database.requireOwner(db);
            var previousDay=state(db,last,from,to,false,paid);
            try (var p = db.prepareStatement("""
                    INSERT INTO llm.usage_calls (
                    call_id,user_id,started,finished,duration,first_text,requested_model,model,streaming,input_bytes,
                    message_id,task_id,submitted,worker,selection,host,instance,prior_host,prior_instance,
                    upstream_status,upstream_request,upstream_model,local_channel,usage_type,stop,gateway_status,
                    native_stop,verified,terminal,write_failed,outcome,reason,key_id,key_name,maker,requested_channel,
                    channel_name,channel,applied_revision,entrypoint,desktop_maker,input,output,cache_read,cache_write,
                    price_revision,input_price,output_price,read_price,write_price,pricing,amount,input_value,
                    output_value,read_value,write_value,group_identity,group_id,group_name,multiplier_units,
                    consumption_pricing,consumption_amount,charge_credits,debit_status,debited,
                    final_output,pricing_reason,conditional_price,price_currency) VALUES(
                    """ + "?,".repeat(68)
                    + "?) ON CONFLICT(call_id) DO NOTHING")) {
                for (var item : batch) {
                    var c = item.call();
                    var actual = c.provider();
                    var prior = c.preferred();
                    var t = c.tokens();
                    var r = item.price().rates();
                    var v = item.decision().standard();
                    var terms = item.terms();
                    var charge = item.decision().consumption();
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
                            r == null ? null : r.cacheWrite(), v.status().name(), v.amount(), v.input(), v.output(), v.read(), v.write(),
                            terms == null ? null : terms.groupIdentity(), terms == null ? null : terms.groupId(),
                            terms == null ? null : terms.groupName(), terms == null ? null : terms.multiplierUnits(),
                            charge.status().name(), charge.amount(),terms!=null && terms.chargeCredits(),
                            item.decision().status(),item.decision().debit(),c.finalOutput(),v.reason(),item.price().conditional(),
                            item.price().currency());
                    p.addBatch();
                }
                // pgJDBC reports the actual affected row count for each statement in this single batch.
                // Fail closed on SUCCESS_NO_INFO rather than inferring whether an insert was new.
                int[] counts=p.executeBatch();
                if (paid) {
                    if (counts.length!=batch.size()) throw new SQLException("Incomplete usage batch");
                    var debits=new HashMap<String,BigDecimal>();
                    var keys=new HashMap<String,KeyDelta>();
                    for (int i=0;i<counts.length;i++) {
                        var item=batch.get(i);
                        if (!item.reserved()) continue;
                        if (counts[i]==0) verifyPrior(db,item);
                        else if (counts[i]!=1) throw new SQLException("Unconfirmed insert count");
                        else if (item.decision().debit().signum()>0) {
                            var call=item.call();
                            var amount=item.decision().debit();
                            if (call.consumptionKeyId()==null) throw new SQLException("Missing personal Key identity");
                            debits.merge(call.userId(),amount,BigDecimal::add);
                            keys.computeIfAbsent(call.consumptionKeyId(),id -> new KeyDelta(call.userId()))
                                    .add(call.userId(),LocalDate.ofInstant(Instant.ofEpochMilli(call.finishedAt()),zone),amount);
                        }
                    }
                    if (!debits.isEmpty()) {
                        var day=accounts.debit(db,debits).day();
                        if (!day.equals(previousDay)) startCreditDay(db,day,batch,counts);
                    }
                    updateSpend(db,keys);
                }
            }
            db.commit();
        }
    }

    /** Only the newest day's subtotal is needed for admission. Late rows still add to the total. */
    private static final class KeyDelta {
        final String owner;
        LocalDate day;
        BigDecimal total = BigDecimal.ZERO;
        BigDecimal daily = BigDecimal.ZERO;
        KeyDelta(String owner) { this.owner = owner; }
        void add(String user, LocalDate date, BigDecimal value) throws SQLException {
            if (!owner.equals(user)) throw new SQLException("Personal Key owner mismatch");
            total = total.add(value);
            if (day==null || date.isAfter(day)) {
                day = date;
                daily = value;
            } else if (date.equals(day)) daily = daily.add(value);
        }
    }

    void videoSpend(Connection db,String owner,String key,long finished,BigDecimal amount) throws SQLException {
        var delta=new KeyDelta(owner);
        delta.add(owner,LocalDate.ofInstant(Instant.ofEpochMilli(finished),zone),amount);
        var byKey=new HashMap<String,KeyDelta>();
        byKey.put(key,delta);
        updateSpend(db,byKey);
    }

    private void updateSpend(Connection db, Map<String,KeyDelta> keys) throws SQLException {
        if (keys.isEmpty()) return;
        int n = keys.size();
        String[] ids = new String[n], owners = new String[n], days = new String[n];
        BigDecimal[] totals = new BigDecimal[n], daily = new BigDecimal[n];
        int i=0;
        for (var entry:keys.entrySet()) {
            var delta=entry.getValue();
            ids[i]=entry.getKey();
            owners[i]=delta.owner;
            days[i]=delta.day.toString();
            totals[i]=delta.total;
            daily[i++]=delta.daily;
        }
        try(var q=db.prepareStatement("""
                UPDATE llm.key_spend s
                SET total_debited=s.total_debited+t.total,
                    day_debited=CASE WHEN s.reporting_day>t.day THEN s.day_debited
                                     WHEN s.reporting_day=t.day THEN s.day_debited+t.daily ELSE t.daily END,
                    reporting_day=greatest(s.reporting_day,t.day), reporting_zone=?
                FROM unnest(?::text[],?::text[],?::date[],?::numeric[],?::numeric[]) t(id,owner,day,total,daily)
                WHERE s.key_id=t.id AND s.user_id=t.owner AND (s.reporting_zone IS NULL OR s.reporting_zone=?)
                RETURNING s.key_id
                """)) {
            q.setString(1,zone.getId());
            q.setArray(2,db.createArrayOf("text",ids));
            q.setArray(3,db.createArrayOf("text",owners));
            q.setArray(4,db.createArrayOf("date",days));
            q.setArray(5,db.createArrayOf("numeric",totals));
            q.setArray(6,db.createArrayOf("numeric",daily));
            q.setString(7,zone.getId());
            try(var r=q.executeQuery()) {
                while(r.next()) keys.remove(r.getString(1));
            }
        }
        // Revocation deletes the meter. A fresh READ COMMITTED statement sees a concurrent delete.
        if (!keys.isEmpty()) try(var q=db.prepareStatement("SELECT FROM llm.personal_keys WHERE id=ANY(?) LIMIT 1")) {
            q.setArray(1,db.createArrayOf("text",keys.keySet().toArray()));
            try(var r=q.executeQuery()) {
                if(r.next()) throw new SQLException("Missing or inconsistent active Key spend");
            }
        }
    }

    // Only the first paid batch of an active day needs another statement. The storage_state
    // lock precedes sequence allocation. Replays and sequence holes never move a boundary.
    private static void startCreditDay(Connection db,LocalDate day,List<UsageStore.Item> items,int[] counts)
            throws SQLException {
        var ids=new java.util.ArrayList<java.util.UUID>();
        for (int i=0;i<counts.length;i++) {
            var item=items.get(i);
            if (counts[i]==1 && item.reserved() && item.decision().debit().signum()>0)
                ids.add(java.util.UUID.fromString(item.id()));
        }
        try (var q=db.prepareStatement("""
                INSERT INTO llm.credit_dates(posting_day,first_seq)
                SELECT ?,min(seq) FROM llm.usage_calls WHERE call_id=ANY(?)
                HAVING min(seq) > greatest((SELECT usage_floor FROM platform.credit_calendar),
                                           (SELECT max(first_seq) FROM llm.credit_dates))
                   AND NOT EXISTS (SELECT FROM llm.credit_dates WHERE posting_day>?)
                ON CONFLICT (posting_day) DO NOTHING
                """)) {
            bind(q,day,db.createArrayOf("uuid",ids.toArray()),day);
            if (q.executeUpdate()==1) return;
        }
        // Another connection may have finished its COMMIT while the state lock was waiting.
        try (var q=db.prepareStatement("SELECT max(posting_day) FROM llm.credit_dates")) {
            try (var r=q.executeQuery()) {
                if (!r.next() || !day.equals(r.getObject(1,LocalDate.class)))
                    throw new SQLException("Invalid Usage posting order");
            }
        }
    }

    private static void verifyPrior(Connection db, UsageStore.Item item) throws SQLException {
        try (var q=db.prepareStatement("""
            SELECT 1 FROM llm.usage_calls WHERE call_id=? AND user_id=? AND debit_status=? AND debited=?
            AND message_id IS NOT DISTINCT FROM ? AND group_identity=? AND multiplier_units=? AND price_revision=?
            AND model IS NOT DISTINCT FROM ? AND channel IS NOT DISTINCT FROM ? AND key_id IS NOT DISTINCT FROM ?
            AND input IS NOT DISTINCT FROM ? AND output IS NOT DISTINCT FROM ?
            AND cache_read IS NOT DISTINCT FROM ? AND cache_write IS NOT DISTINCT FROM ? AND outcome=?
            AND input_price IS NOT DISTINCT FROM ? AND output_price IS NOT DISTINCT FROM ?
            AND read_price IS NOT DISTINCT FROM ? AND write_price IS NOT DISTINCT FROM ? AND charge_credits
            AND final_output IS NOT DISTINCT FROM ? AND pricing_reason IS NOT DISTINCT FROM ?
            AND conditional_price IS NOT DISTINCT FROM ? AND pricing=? AND amount IS NOT DISTINCT FROM ?
            AND host IS NOT DISTINCT FROM ? AND instance IS NOT DISTINCT FROM ?
            AND price_currency IS NOT DISTINCT FROM ?
            AND consumption_pricing=? AND consumption_amount IS NOT DISTINCT FROM ?
            """)) {
            var c=item.call();
            var t=c.tokens();
            var actual=c.provider();
            var value=item.decision().standard();
            var r=item.price().rates();
            bind(q,java.util.UUID.fromString(item.id()),c.userId(),item.decision().status(),item.decision().debit(),
                    c.messageId(),item.terms().groupIdentity(),item.terms().multiplierUnits(),item.price().revision(),
                    c.model(),c.actualApiProvider(),c.consumptionKeyId(),t.input(),t.output(),t.cacheRead(),t.cacheCreation(),
                    c.outcome().name(),r.input(),r.output(),r.cacheRead(),r.cacheWrite(),c.finalOutput(),
                    value.reason(),item.price().conditional(),value.status().name(),value.amount(),
                    actual==null ? null : actual.hostKey(),actual==null ? null : actual.providerId(),
                    item.price().currency(),
                    item.decision().consumption().status().name(),item.decision().consumption().amount());
            try (var rows=q.executeQuery()) {
                if (!rows.next()) throw new SQLException("Conflicting settlement evidence");
            }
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
        String key=r.getString(host), id=r.getString(instance);
        return key==null || id==null || key.isEmpty() || id.isEmpty() ? null : new Provider(key,id);
    }

    static UsageQueries.Line line(ResultSet r, UsageController.Visibility access, boolean global, long ordinal) throws SQLException {
        return line(r,access,global,ordinal,false);
    }

    static UsageQueries.Line line(ResultSet r, UsageController.Visibility access, boolean global, long ordinal,
                                  boolean business) throws SQLException {
        var call = new Finished(r.getString("user_id"),r.getLong("started"),r.getLong("finished"),r.getLong("duration"),
                lng(r,"first_text"),r.getString("requested_model"),r.getString("model"),
                r.getObject("streaming") == null ? null : r.getBoolean("streaming"),integer(r,"input_bytes"),
                r.getString("message_id"),r.getString("task_id"),r.getBoolean("submitted"),
                r.getString("worker"),r.getString("selection"),provider(r,"host","instance"),
                provider(r,"prior_host","prior_instance"), integer(r,"upstream_status"),r.getString("upstream_request"),
                r.getString("upstream_model"),r.getString("local_channel"),r.getString("usage_type"),r.getString("stop"),
                r.getInt("gateway_status"),r.getBoolean("native_stop"),r.getBoolean("verified"),r.getBoolean("terminal"),
                r.getBoolean("write_failed"),CallObserver.Outcome.valueOf(r.getString("outcome")),r.getString("reason"),
                new Tokens(lng(r,"input"),lng(r,"output"),lng(r,"cache_read"),lng(r,"cache_write")),r.getObject("final_output",Boolean.class),
                r.getString("key_id"),r.getString("key_name"),r.getString("maker"),r.getString("requested_channel"),
                r.getString("channel_name"),r.getString("channel"),lng(r,"applied_revision"),r.getString("entrypoint"),
                r.getString("desktop_maker"));
        var units = lng(r,"multiplier_units");
        var status = r.getString("consumption_pricing");
        var recorded=price(r,r.findColumn("price_revision"));
        var raw=lng(r,"amount");
        return new UsageQueries.Line(r.getString("call_id"),
                UsageController.project(new InMemoryCallObserver.Entry(ordinal,ordinal,call),false,access),
                recorded,Status.valueOf(r.getString("pricing")),r.getString("price_currency")==null ? null : usd(raw),usd(raw),
                global ? r.getString("group_identity") : null, global ? r.getString("group_id") : null,
                r.getString("group_name"), units == null ? null : com.xa.mass.worker.javase.ModelGroups.multiplier(units),
                status == null ? ConsumptionStatus.legacy : ConsumptionStatus.valueOf(status),
                usd(r.getBigDecimal("consumption_amount"),16),r.getObject("charge_credits",Boolean.class),
                java.util.Objects.requireNonNullElse(r.getString("debit_status"),"legacy"),usd(r.getBigDecimal("debited"),16),
                call.finalOutput(),r.getString("pricing_reason"),business?r.getObject("posting_day",LocalDate.class):null,
                business?r.getString("agency"):null);
    }
}
