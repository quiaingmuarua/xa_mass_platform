package com.xa.mass.shortsse;

import static com.xa.mass.shortsse.UsageDatabase.*;
import com.xa.mass.server.assembly.controlplane.RuntimeDatabase;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import java.sql.*;
import java.time.*;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;

/** Rebuildable user-day totals. Only the background consumer locks the checkpoint. */
final class UsageRollup implements AutoCloseable {
    static final int DAYS = 62;
    static final int BATCH = 16_384;
    private static final int FORMAT = 1;
    private final RuntimeDatabase database;
    private final ZoneId zone;
    private final IntSupplier pending;
    private final Thread worker;
    private volatile boolean closed;
    private volatile Long pendingSince;
    private volatile String error;
    private volatile Long applied, updated;
    private volatile boolean catchingUp=true;
    private int changes;
    private long firstNanos, lastNanos;

    UsageRollup(RuntimeDatabase database, ZoneId zone, IntSupplier pending) {
        this.database=database;
        this.zone=zone;
        this.pending=pending;
        worker=Thread.ofPlatform().daemon(true).name("xa-llm-usage-days").unstarted(this::run);
    }

    void start() { worker.start(); }

    // Only the Writer signals here, after its commit. Lost hints are covered on startup.
    synchronized void changed(int count) {
        lastNanos=System.nanoTime();
        if (changes==0) {
            firstNanos=lastNanos;
            pendingSince=System.currentTimeMillis();
        }
        changes=Math.min(BATCH,changes+count);
        notifyAll();
    }

    private synchronized void awaitWork() throws InterruptedException {
        while (!closed) {
            if (changes==0) { wait(); continue; }
            long now=System.nanoTime();
            long wait=Math.min(TimeUnit.SECONDS.toNanos(240)-(now-firstNanos),
                    TimeUnit.SECONDS.toNanos(1)-(now-lastNanos));
            if (changes>=BATCH || wait<=0) { changes=0; return; }
            TimeUnit.NANOSECONDS.timedWait(this,wait);
        }
    }

    private void run() {
        try {
            boolean check=true;
            while (!closed) {
                if (pending.getAsInt()>1000) {
                    Thread.sleep(500);
                    continue;
                }
                try {
                    boolean more=advance(check);
                    check=false;
                    error=null;
                    if (more) {
                        Thread.sleep(10);
                    } else {
                        synchronized (this) { if (changes==0) pendingSince=null; }
                        awaitWork();
                    }
                } catch (SQLException | RuntimeException failure) {
                    if (error==null && !closed)
                        System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,
                                "Usage daily results paused. The call writer remains independent.");
                    error=failure instanceof SQLException sql && "55P03".equals(sql.getSQLState()) ? "busy" : "storage";
                    Thread.sleep(2000);
                }
            }
        } catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
    }

    UsageStore.RollupHealth health() {
        return new UsageStore.RollupHealth(status(),updated,applied,pendingSince,error);
    }

    private String status() {
        if (error!=null) return "error";
        if (applied==null) return "building";
        return !catchingUp && pendingSince==null ? "ready" : "delayed";
    }

    record Progress(long high, UsageQueries.Freshness freshness) {}

    Progress progress(Connection db) throws SQLException {
        // Read in the same repeatable-read snapshot as the daily rows. Never expose a partial rebuild.
        try (var s=db.createStatement(); var r=s.executeQuery(
                "SELECT zone,format,applied,updated FROM llm.usage_rollup_state WHERE singleton")) {
            if (!r.next() || !valid(r) || lng(r,"applied")==null)
                throw new Failure(503,error==null ? "usage_building" : "usage_rollup_unavailable");
            return new Progress(r.getLong("applied"),new UsageQueries.Freshness(
                    "ready".equals(status()) ? "ready" : "delayed",r.getLong("updated")));
        }
    }

    private boolean valid(ResultSet r) throws SQLException {
        return r.getInt("format")==FORMAT && zone.getId().equals(r.getString("zone"));
    }

    private record Step(Long high,Long time,boolean more) {}

    // Retrying always starts from the committed checkpoint, including after uncertain COMMIT.
    boolean advance(boolean check) throws SQLException {
        Step result=database.inTransaction(db -> {
            try (var s=db.createStatement()) {
                s.execute("SET LOCAL lock_timeout='300ms'; SET LOCAL statement_timeout='5s'; "+
                        "SET LOCAL work_mem='16MB'; SET LOCAL max_parallel_workers_per_gather=0");
                try (var r=s.executeQuery("""
                        SELECT u.*,(SELECT applied FROM llm.credit_progress) AS credit_high,
                               (SELECT usage_floor FROM platform.credit_calendar) AS credit_start
                        FROM llm.usage_rollup_state u WHERE singleton FOR UPDATE
                        """)) {
                    if (!r.next() || !valid(r)) return initialize(db);
                    Long high=lng(r,"applied");
                    long anchor=r.getLong("base_high");
                    long latest=check ? latest(db) : -1;
                    if (check && (high==null ? anchor : high)>latest) return initialize(db);
                    if (high==null)
                        return batch(db,anchor,r.getLong("scan_time"),r.getLong("scan_seq"),true,false);
                    Long floor=lng(r,"credit_start"), credits=lng(r,"credit_high");
                    if (floor!=null && credits==null) {
                        // Removing this checkpoint is an explicit offline rebuild request.
                        try (var clean=db.createStatement()) {
                            if (clean.executeUpdate("DELETE FROM llm.credit_totals WHERE ctid IN "+
                                    "(SELECT ctid FROM llm.credit_totals LIMIT "+BATCH+")")==BATCH)
                                return new Step(high,lng(r,"updated"),true);
                            clean.executeUpdate("INSERT INTO llm.credit_progress(applied) SELECT usage_floor FROM platform.credit_calendar");
                        }
                        credits=floor;
                    }
                    if (credits!=null && (credits<floor || check && credits>latest))
                        throw new SQLException("Inconsistent credit checkpoint");
                    if (credits!=null && credits<high) {
                        catchUpCredits(db,credits,high);
                        return new Step(high,lng(r,"updated"),true);
                    }
                    if (check && high==latest) return new Step(high,lng(r,"updated"),false);
                    return batch(db,high,0,0,false,high.equals(credits));
                }
            }
        });
        applied=result.high;
        updated=result.time;
        catchingUp=result.more;
        return result.more;
    }

    private long latest(Connection db) throws SQLException {
        try (var s=db.createStatement()) { return number(s,"SELECT coalesce(max(seq),0) FROM llm.usage_calls"); }
    }

    private Step initialize(Connection db) throws SQLException {
        // A zone/format change invalidates only the derived data. Bound each cleanup transaction too.
        try (var s=db.createStatement()) {
            s.executeUpdate("DELETE FROM llm.usage_rollup_state");
            if (s.executeUpdate("DELETE FROM llm.usage_user_day WHERE ctid IN "+
                    "(SELECT ctid FROM llm.usage_user_day LIMIT "+BATCH+")")==BATCH)
                return new Step(null,null,true);
        }
        long high=latest(db);
        long from=LocalDate.now(zone).minusDays(DAYS-1).atStartOfDay(zone).toInstant().toEpochMilli();
        Long now=high==0 ? System.currentTimeMillis() : null;
        try (var p=db.prepareStatement("INSERT INTO llm.usage_rollup_state"+
                "(zone,format,base_high,scan_time,scan_seq,applied,updated) VALUES(?,?,?,?,0,?,?)")) {
            bind(p,zone.getId(),FORMAT,high,from,high==0 ? 0L : null,now);
            p.executeUpdate();
        }
        return new Step(high==0 ? 0L : null,now,high!=0);
    }

    private static final String INPUT = """
            SELECT seq,finished,user_id,outcome,input,output,cache_read,cache_write,pricing,amount,
                   consumption_pricing,consumption_amount,debited,multiplier_units,input_value,output_value,read_value,write_value
            FROM llm.usage_calls
            """;

    // The financial projection has a different day and history horizon. Incremental work
    // consumes the very same materialized rows as the regular Usage projection.
    private static final String CREDITS = """
            , span AS MATERIALIZED (
                SELECT llm.posting_date(min(seq)) AS first_day,llm.posting_date(max(seq)) AS last_day
                FROM batch WHERE debited>0
            ), credit_rows AS (
                SELECT CASE WHEN span.first_day=span.last_day THEN span.first_day ELSE llm.posting_date(b.seq) END AS posting_day,
                       b.user_id,llm.finished_date(b.finished,k.zone,k.fixed_seconds) AS finished_day,b.debited
                FROM batch b CROSS JOIN span CROSS JOIN platform.credit_calendar k WHERE b.debited>0
            ), credits AS (
                INSERT INTO llm.credit_totals AS t(posting_day,user_id,finished_day,debited,calls)
                SELECT posting_day,user_id,finished_day,sum(debited),count(*) FROM credit_rows
                GROUP BY posting_day,user_id,finished_day
                ON CONFLICT (posting_day,user_id,finished_day) DO UPDATE SET
                  debited=t.debited+excluded.debited,calls=t.calls+excluded.calls
            ), credit_checkpoint AS (
                UPDATE llm.credit_progress SET applied=(SELECT max(seq) FROM batch) WHERE singleton AND EXISTS (SELECT FROM batch)
            )
            """;

    private void catchUpCredits(Connection db,long after,long through) throws SQLException {
        try (var p=db.prepareStatement("WITH batch AS MATERIALIZED ("+
                "SELECT seq,finished,user_id,debited FROM llm.usage_calls WHERE seq>? AND seq<=? ORDER BY seq LIMIT "+
                BATCH+")"+CREDITS+"SELECT count(*) FROM batch")) {
            bind(p,after,through);
            try (var r=p.executeQuery()) {
                if (!r.next() || r.getLong(1)==0) throw new SQLException("Missing committed Usage rows");
            }
        }
    }

    private Step batch(Connection db,long high,long time,long seq,boolean bootstrap,boolean credits) throws SQLException {
        // Use the time index for the fixed initial window, then the PK for late or out-of-order finishes.
        var order=bootstrap ? "WHERE (finished,seq)>(?,?) AND seq<=? ORDER BY finished,seq" : "WHERE seq>? ORDER BY seq";
        var fixed=zone.getRules().isFixedOffset();
        var day="(to_timestamp(finished/1000.0) AT TIME ZONE "+(fixed ? "?::interval" : "?::text")+")::date";
        String sql="WITH batch AS MATERIALIZED ("+INPUT+order+" LIMIT "+BATCH+"), dated AS ("+
                "SELECT *,"+day+" AS report_day FROM batch), merged AS ("+UsageSums.MERGE+") "+(credits ? CREDITS : "")+
                "SELECT finished,seq,(SELECT count(*) FROM batch) FROM batch ORDER BY "+
                (bootstrap ? "finished DESC," : "")+"seq DESC LIMIT 1";
        int rows=0;
        try (var q=db.prepareStatement(sql)) {
            if (bootstrap) bind(q,time,seq,high); else bind(q,high);
            q.setString(bootstrap?4:2,fixed ? zone.getRules().getOffset(Instant.EPOCH).getTotalSeconds()+" seconds" : zone.getId());
            try (var r=q.executeQuery()) {
                if (r.next()) { time=r.getLong(1); seq=r.getLong(2); rows=r.getInt(3); }
            }
        }
        boolean scanning=bootstrap && rows==BATCH;
        Long next=scanning ? null : (bootstrap || rows==0 ? high : seq);
        Long now=scanning ? null : System.currentTimeMillis();
        try (var q=db.prepareStatement("UPDATE llm.usage_rollup_state SET scan_time=?,scan_seq=?,applied=?,updated=? WHERE singleton")) {
            bind(q,time,seq,next,now);
            if (q.executeUpdate()!=1) throw new SQLException("Missing usage checkpoint");
        }
        return new Step(next,now,bootstrap || rows==BATCH);
    }

    @Override public void close() {
        closed=true;
        worker.interrupt();
        try { worker.join(6000); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
