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
    private static final int FORMAT = 2;
    private static final String INSTANCES=UsageSums.merge("usage_instance_day","host,instance",BusinessTotals.COLUMNS.split(","));
    private final RuntimeDatabase database;
    private final ZoneId zone;
    private final IntSupplier pending;
    private final Thread worker;
    private volatile boolean closed;
    private volatile Long pendingSince;
    private volatile String error;
    private volatile Long applied, updated, walletThrough;
    private volatile LocalDate coveredFrom;
    private boolean historyTurn;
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
        return new UsageStore.RollupHealth(status(),updated,applied,pendingSince,error,coveredFrom,walletThrough);
    }

    private String status() {
        if (error!=null) return "error";
        if (applied==null) return "building";
        return !catchingUp && pendingSince==null ? "ready" : "delayed";
    }

    record Progress(long high, UsageQueries.Freshness freshness, LocalDate coveredFrom) {
        void requireDay(LocalDate from) {
            if (coveredFrom!=null && from.isBefore(coveredFrom)) throw new Failure(503,"usage_building");
        }
    }

    Progress progress(Connection db) throws SQLException {
        // Read in the same repeatable-read snapshot as the daily rows. Never expose a partial rebuild.
        try (var s=db.createStatement(); var r=s.executeQuery(
                "SELECT zone,format,applied,updated,covered_from FROM llm.usage_rollup_state WHERE singleton")) {
            if (!r.next() || !valid(r) || lng(r,"applied")==null)
                throw new Failure(503,error==null ? "usage_building" : "usage_rollup_unavailable");
            return new Progress(r.getLong("applied"),new UsageQueries.Freshness(
                    "ready".equals(status()) ? "ready" : "delayed",r.getLong("updated")), r.getObject("covered_from",LocalDate.class));
        }
    }

    private boolean valid(ResultSet r) throws SQLException {
        return r.getInt("format")==FORMAT && zone.getId().equals(r.getString("zone"));
    }

    private record Step(Long high,Long time,LocalDate covered,Long credits,boolean more) {}

    private void limits(Connection db) throws SQLException {
        try (var s=db.createStatement()) {
            s.execute("SET LOCAL lock_timeout='300ms'; SET LOCAL statement_timeout='5s'; "+
                    "SET LOCAL work_mem='16MB'; SET LOCAL max_parallel_workers_per_gather=0");
        }
    }

    // The independent wallet checkpoint must make progress even when the business
    // projection is locked or its transaction has rolled back. Never retry from a hint.
    boolean advance(boolean check) throws SQLException {
        Step result;
        try {
            result=database.inTransaction(db -> step(db,check));
        } catch (SQLException | RuntimeException failed) {
            try {
                walletThrough=database.inTransaction(db -> {
                    limits(db);
                    return credits(db,latest(db));
                });
            } catch (SQLException | RuntimeException wallet) { failed.addSuppressed(wallet); }
            throw failed;
        }
        applied=result.high;
        updated=result.time;
        coveredFrom=result.covered;
        walletThrough=result.credits;
        catchingUp=result.more;
        return result.more;
    }

    private Step step(Connection db,boolean check) throws SQLException {
        limits(db);
        try (var s=db.createStatement();var r=s.executeQuery("""
                SELECT u.*,(SELECT applied FROM llm.credit_progress) AS credit_high,
                       (SELECT usage_floor FROM platform.credit_calendar) AS credit_start
                FROM llm.usage_rollup_state u WHERE singleton FOR UPDATE
                """)) {
            if (!r.next() || !valid(r)) return initialize(db);
            Long high=lng(r,"applied"), money=lng(r,"credit_high"), floor=lng(r,"credit_start");
            long anchor=r.getLong("base_high");
            var covered=r.getObject("covered_from",LocalDate.class);
            long latest=check || high==null || covered!=null || floor!=null && !high.equals(money) ? latest(db) : -1;
            if (check && (high==null ? anchor : high)>latest) return initialize(db);
            if (floor!=null && (money==null || latest>=0 && money<latest && (high==null || !money.equals(high)))) {
                money=credits(db,latest);
                // Prefer wallet catch-up. Yield to history after each chunk during a rebuild.
                if (high!=null && covered==null && (money==null || money<latest))
                    return new Step(high,lng(r,"updated"),covered,money,true);
            }
            if (money!=null && (floor==null || money<floor || check && money>latest))
                throw new SQLException("Inconsistent credit checkpoint");
            if (high==null || covered!=null && (historyTurn || high==latest)) {
                historyTurn=false;
                return scan(db,r,high,anchor,money);
            }
            if (high==latest && covered==null)
                return new Step(high,lng(r,"updated"),null,money,false);
            historyTurn=covered!=null;
            return increment(db,high,covered,money);
        }
    }

    // A missing financial checkpoint means an explicit offline rebuild was requested.
    private Long credits(Connection db,long latest) throws SQLException {
        try (var s=db.createStatement();var r=s.executeQuery("""
                SELECT usage_floor,(SELECT applied FROM llm.credit_progress WHERE singleton FOR UPDATE) AS through
                FROM platform.credit_calendar
                """)) {
            if (!r.next()) return null;
            long floor=r.getLong(1);
            Long through=lng(r,"through");
            if (through==null) {
                try (var clean=db.createStatement()) {
                    if (clean.executeUpdate("DELETE FROM llm.credit_totals WHERE ctid IN "+
                            "(SELECT ctid FROM llm.credit_totals LIMIT "+BATCH+")")==BATCH) return null;
                    clean.executeUpdate("INSERT INTO llm.credit_progress(applied) SELECT usage_floor FROM platform.credit_calendar");
                }
                through=floor;
            }
            if (through<floor || through>latest) throw new SQLException("Inconsistent credit checkpoint");
            return through==latest ? through : catchUpCredits(db,through,latest);
        }
    }

    private long latest(Connection db) throws SQLException {
        try (var s=db.createStatement()) { return number(s,"SELECT coalesce(max(seq),0) FROM llm.usage_calls"); }
    }

    private Step initialize(Connection db) throws SQLException {
        long high=latest(db);
        Long money=credits(db,high);
        try (var s=db.createStatement()) {
            s.executeUpdate("DELETE FROM llm.usage_rollup_state");
            for (String table:new String[]{"llm.usage_user_day","llm.usage_instance_day"})
                if (s.executeUpdate("DELETE FROM "+table+" WHERE ctid IN (SELECT ctid FROM "+table+" LIMIT "+BATCH+")")==BATCH)
                    return new Step(null,null,null,money,true);
        }
        Long now=high==0 ? System.currentTimeMillis() : null;
        try (var p=db.prepareStatement("INSERT INTO llm.usage_rollup_state"+
                "(zone,format,base_high,scan_time,scan_seq,applied,updated) VALUES(?,?,?,?,?,?,?)")) {
            bind(p,zone.getId(),FORMAT,high,Long.MAX_VALUE,Long.MAX_VALUE,high==0 ? 0L : null,now);
            p.executeUpdate();
        }
        return new Step(high==0 ? 0L : null,now,null,money,high!=0);
    }

    static final String INPUT = """
            SELECT seq,started,finished,user_id,outcome,submitted,streaming,final_output,pricing_reason,conditional_price,
                   debit_status,CASE WHEN nullif(instance,'') IS NOT NULL THEN nullif(host,'') END AS host,
                   CASE WHEN nullif(host,'') IS NOT NULL THEN nullif(instance,'') END AS instance,
                   input,output,cache_read,cache_write,pricing,amount,consumption_pricing,consumption_amount,
                   debited,multiplier_units,price_currency,input_value,output_value,read_value,write_value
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

    private long catchUpCredits(Connection db,long after,long through) throws SQLException {
        try (var p=db.prepareStatement("WITH batch AS MATERIALIZED ("+
                "SELECT seq,finished,user_id,debited FROM llm.usage_calls WHERE seq>? AND seq<=? ORDER BY seq LIMIT "+
                BATCH+")"+CREDITS+"SELECT max(seq) FROM batch")) {
            bind(p,after,through);
            try (var r=p.executeQuery()) {
                if (!r.next() || r.getObject(1)==null) throw new SQLException("Missing committed Usage rows");
                return r.getLong(1);
            }
        }
    }

    static String dayExpression(ZoneId zone) {
        return "(to_timestamp(finished/1000.0) AT TIME ZONE "+
                (zone.getRules().isFixedOffset() ? "?::interval" : "?::text")+")::date";
    }

    static String zoneParameter(ZoneId zone) {
        return zone.getRules().isFixedOffset() ?
                zone.getRules().getOffset(Instant.EPOCH).getTotalSeconds()+" seconds" : zone.getId();
    }

    private record Chunk(long time,long seq,int rows) {}

    private Chunk merge(Connection db,boolean scanning,boolean credits,Object... args) throws SQLException {
        String order=scanning ? "WHERE (finished,seq)<(?,?) AND seq<=? ORDER BY finished DESC,seq DESC"
                : "WHERE seq>? AND seq<=? ORDER BY seq";
        String sql="WITH batch AS MATERIALIZED ("+INPUT+order+" LIMIT "+BATCH+"), dated AS MATERIALIZED ("+
                "SELECT *,"+dayExpression(zone)+" AS report_day FROM batch), merged AS ("+UsageSums.MERGE+"), "+
                "instances AS ("+INSTANCES+") "+(credits ? CREDITS : "")+
                "SELECT finished,seq,(SELECT count(*) FROM batch) FROM batch ORDER BY "+
                (scanning ? "finished,seq" : "seq DESC")+" LIMIT 1";
        try (var q=db.prepareStatement(sql)) {
            bind(q,args);
            q.setString(args.length+1,zoneParameter(zone));
            try (var r=q.executeQuery()) {
                return r.next() ? new Chunk(r.getLong(1),r.getLong(2),r.getInt(3)) : new Chunk(0,0,0);
            }
        }
    }

    // Descending time/seq scan includes only the original prefix. Publish complete
    // dates, starting with the latest window. Late inserts always use the seq path.
    private Step scan(Connection db,ResultSet state,Long high,long anchor,Long money) throws SQLException {
        var batch=merge(db,true,false,state.getLong("scan_time"),state.getLong("scan_seq"),anchor);
        LocalDate covered=batch.rows==BATCH ? UsageQueries.date(batch.time,zone).plusDays(1) : null;
        boolean publish=high!=null || covered==null || !covered.isAfter(LocalDate.now(zone).minusDays(DAYS-1));
        if (publish && high==null) high=anchor;
        Long time=publish ? System.currentTimeMillis() : null;
        try (var q=db.prepareStatement("""
                UPDATE llm.usage_rollup_state SET scan_time=?,scan_seq=?,applied=?,updated=?,covered_from=? WHERE singleton
                """)) {
            bind(q,batch.time,batch.seq,high,time,covered);
            if (q.executeUpdate()!=1) throw new SQLException("Missing usage checkpoint");
        }
        return new Step(high,time,covered,money,true);
    }

    private Step increment(Connection db,long high,LocalDate covered,Long money) throws SQLException {
        boolean together=money!=null && high==money;
        // When the wallet led during recovery, meet it before resuming shared batches.
        var batch=merge(db,false,together,high,money!=null && money>high ? money : Long.MAX_VALUE);
        long next=batch.rows==0 ? high : batch.seq;
        long now=System.currentTimeMillis();
        try (var q=db.prepareStatement("UPDATE llm.usage_rollup_state SET applied=?,updated=? WHERE singleton")) {
            bind(q,next,now);
            if (q.executeUpdate()!=1) throw new SQLException("Missing usage checkpoint");
        }
        if (together) money=next;
        return new Step(next,now,covered,money,covered!=null || batch.rows==BATCH || money!=null && !together);
    }

    @Override public void close() {
        closed=true;
        worker.interrupt();
        try { worker.join(6000); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
