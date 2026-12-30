package com.xa.mass.server.credits;

import com.xa.mass.server.assembly.controlplane.RuntimeDatabase;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.*;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.Semaphore;

import static com.xa.mass.server.credits.PlatformWallet.invalid;
import static com.xa.mass.server.credits.PlatformWallet.usd;

/** A fresh, read-only committed cut for every report. No writer lock, long-lived snapshot or result cache. */
@Service
public final class WalletReconciliation {
    public record Period(LocalDate from,LocalDate to,String zone,long asOf,long enabledAt,LocalDate coveredFrom,
                         boolean partialHistory,boolean catchingUp,boolean missingEvidence,Long gapFrom,Long gapTo) {}
    public record Amounts(String openingUsd,String incomingUsd,String outgoingUsd,String closingUsd,
                          Map<String,String> sourcesUsd,String incomingDifferenceUsd,String outgoingDifferenceUsd,
                          String expectedClosingUsd,String balanceDifferenceUsd,String finishedOutsideUsd,
                          String postedOutsideUsd,int discrepancyDays,boolean brokenContinuity) {}
    public record Account(String userId,Amounts amounts,boolean reconciling) {}
    public record Day(LocalDate day,Amounts amounts) {}
    public record Overview(Period period,Amounts totals,int accounts,int discrepancies,int reconciling,
                           int matches,List<Account> rows,String nextCursor) {}
    public record Statement(Period period,Account account,List<Day> days,PlatformWallet.Balance live) {}
    public record Receipt(String source,String id,String amountUsd,long occurredAt,LocalDate postingDay,String related) {}
    public record Receipts(Period period,String userId,String source,List<Receipt> rows,String nextCursor,
                           String rawDebitUsd,String projectedDebitUsd) {}

    private static final int TAIL=16_384;
    private static final Set<String> SOURCES=Set.of("all","llm","finished","batch","transfer_in","transfer_out",
            "topup","grant","correction_in","correction_out","return");
    /** A writer may have already dropped observations before its next successful state commit. */
    public record Gap(Long from,Long to) {}
    public interface LiveCoverage { Gap observationGap(); }

    private final List<LiveCoverage> coverage;
    private final RuntimeDatabase database;
    private final PlatformWallet wallet;
    private final Semaphore readers=new Semaphore(2);
    private final byte[] cursorKey=new byte[32];

    public WalletReconciliation(RuntimeDatabase database,PlatformWallet wallet) {
        this(database,wallet,List.of());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public WalletReconciliation(RuntimeDatabase database,PlatformWallet wallet,List<LiveCoverage> coverage) {
        this.coverage=List.copyOf(coverage);
        this.database=database;
        this.wallet=wallet;
        new SecureRandom().nextBytes(cursorKey);
    }

    @FunctionalInterface private interface Query<T> { T execute(Connection c,Cut cut) throws SQLException; }

    private <T> T read(LocalDate from,LocalDate to,Query<T> query) {
        if (!readers.tryAcquire()) throw unavailable(null);
        try (var c=database.connection()) {
            c.setReadOnly(true);
            c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            c.setAutoCommit(false);
            try (var q=c.createStatement()) {
                q.execute("SET LOCAL lock_timeout='750ms'; SET LOCAL statement_timeout='15s'; "+
                        "SET LOCAL work_mem='16MB'; SET LOCAL max_parallel_workers_per_gather=0");
            }
            var result=query.execute(c,cut(c,from,to));
            c.rollback();
            return result;
        } catch (SQLException e) {
            throw unavailable(e);
        } finally { readers.release(); }
    }

    private static ServerException unavailable(Exception cause) {
        return new ServerException(ServerErrorCode.CREDIT_UNAVAILABLE,"credits.reconciliation",null,cause);
    }

    private record Cut(Period period,long applied,long high,boolean hasProjection) {
        boolean complete() { return !period.catchingUp() && !period.missingEvidence(); }
        LocalDate start() { return period.coveredFrom(); }
        LocalDate end() { return period.to().plusDays(1); }
    }

    private Cut cut(Connection c,LocalDate from,LocalDate to) throws SQLException {
        var calendar=wallet.calendar();
        try (var q=c.createStatement(); var r=q.executeQuery("""
                SELECT statement_timestamp(),applied,high,gap_from,gap_to FROM platform.credit_progress
                """)) {
            if (!r.next()) throw new SQLException("Missing wallet evidence");
            var instant=r.getTimestamp(1).toInstant();
            var today=instant.atZone(calendar.zone()).toLocalDate();
            if (from==null && to==null) { from=today.withDayOfMonth(1); to=today; }
            if (from==null || to==null || to.isAfter(today) || from.isAfter(to) || from.getYear()<1
                    || ChronoUnit.DAYS.between(from,to)>=62) throw invalid("Expected 1 to 62 calendar days through today");
            var start=from.isBefore(calendar.firstDay()) ? calendar.firstDay() : from;
            Long progress=r.getObject(2,Long.class);
            long high=r.getLong(3), applied=progress==null ? calendar.usageFloor() : progress;
            Long gapFrom=r.getObject(4,Long.class), gapTo=r.getObject(5,Long.class);
            for (var source:coverage) {
                var gap=source.observationGap();
                if (gap.from()!=null && gap.to()!=null) {
                    gapFrom=gapFrom==null ? gap.from() : Math.min(gapFrom,gap.from());
                    gapTo=gapTo==null ? gap.to() : Math.max(gapTo,gap.to());
                }
            }
            if (gapFrom!=null && (gapFrom>=to.plusDays(1).atStartOfDay(calendar.zone()).toInstant().toEpochMilli()
                    || gapTo!=null && gapTo<from.atStartOfDay(calendar.zone()).toInstant().toEpochMilli()))
                gapFrom=gapTo=null;
            boolean missing=applied<calendar.usageFloor() || applied>high;
            // Gaps in an identity sequence are normal. Bound work by actual rows, not high minus applied.
            boolean behind=false;
            if (!missing && high-applied>TAIL) try (var p=c.prepareStatement(
                    "SELECT 1 FROM platform.credit_usage_sequences WHERE seq>? LIMIT 1 OFFSET "+TAIL)) {
                p.setLong(1,applied);
                try (var rows=p.executeQuery()) { behind=rows.next(); }
            }
            if (!behind && !missing && high>applied) try (var p=c.prepareStatement(
                    "SELECT 1 FROM platform.credit_calls WHERE seq>? AND posting_day IS NULL LIMIT 1")) {
                p.setLong(1,applied);
                try (var rows=p.executeQuery()) { missing=rows.next(); }
            }
            var period=new Period(from,to,calendar.zone().getId(),instant.toEpochMilli(),calendar.started().toEpochMilli(),
                    start.isAfter(to) ? null : start,!from.isAfter(calendar.firstDay()),behind,missing,gapFrom,gapTo);
            return new Cut(period,applied,high,progress!=null);
        }
    }

    public Overview overview(String caller,LocalDate from,LocalDate to,String filter,String user,String cursor,int limit) {
        if (!Set.of("all","difference","incomplete").contains(filter)) throw invalid("Unknown wallet filter");
        if (user!=null) PlatformWallet.userId(user);
        checkLimit(limit);
        return read(from,to,(c,cut) -> {
            String scope=caller+"|accounts|"+cut.period.from()+"|"+cut.period.to()+"|"+filter+"|"+user+"|"+limit;
            var after=open(scope,cursor);
            var accounts=accounts(c,cut,null,null);
            var page=new ArrayList<Account>();
            var total=new WalletAmounts();
            int differences=0,uncertain=0,matches=0;
            boolean more=false;
            for (var entry:accounts.entrySet()) {
                String id=entry.getKey();
                var part=entry.getValue().amounts;
                boolean problem=!part.discrepancies.isEmpty();
                boolean unknown=wallet.reconciling(id);
                if (unknown) uncertain++;
                if (problem) differences++;
                total.opening=total.opening.add(part.opening);
                total.closing=total.closing.add(part.closing);
                total.add(part);
                if (user!=null && !id.equals(user) || filter.equals("difference") && !problem ||
                        filter.equals("incomplete") && !unknown && cut.complete() &&
                                !cut.period.partialHistory() && cut.period.gapFrom()==null) continue;
                matches++;
                if (after!=null && id.compareTo(after)<=0) continue;
                if (page.size()==limit) more=true;
                else page.add(new Account(id,cut.start()==null ? null : part.result(cut.complete()),unknown));
            }
            return new Overview(cut.period,cut.start()==null ? null : total.result(cut.complete()),accounts.size(),
                    differences,uncertain,matches,page,more ? seal(scope,page.getLast().userId()) : null);
        });
    }

    public Statement statement(String user,LocalDate from,LocalDate to) {
        return read(from,to,(c,cut) -> {
            var days=new ArrayList<Day>();
            var account=accounts(c,cut,user,days).get(user);
            if (account==null) throw new ServerException(ServerErrorCode.CREDIT_ACCOUNT_NOT_FOUND,"credits.reconciliation",null,null);
            var balance=wallet.balance(user);
            return new Statement(cut.period,new Account(user,cut.start()==null ? null : account.amounts.result(cut.complete()),
                    balance.reconciling()),days,balance);
        });
    }

    // Keep only one running total per user. The two indexed neighbors also reveal missing
    // archive rows even in a period with no surviving activity.
    private static final String BALANCES="""
            SELECT u.user_id,
              CASE WHEN a.posting_day<? THEN a.balance ELSE coalesce(prev.closing,a.baseline,0) END,
              CASE WHEN a.posting_day<? THEN a.version ELSE coalesce(prev.version,0) END,
              coalesce(following.opening,CASE WHEN a.posting_day>=? THEN a.opening ELSE a.balance END,0),
              coalesce(following.start_version,CASE WHEN a.posting_day>=? THEN a.start_version ELSE a.version END,0)
            FROM platform.users u LEFT JOIN platform.credit_accounts a USING(user_id)
            LEFT JOIN LATERAL (
              SELECT closing,version FROM platform.credit_days d WHERE d.user_id=a.user_id AND posting_day<?
              ORDER BY posting_day DESC LIMIT 1
            ) prev ON a.posting_day>=?
            LEFT JOIN LATERAL (
              SELECT opening,start_version FROM platform.credit_days d WHERE d.user_id=a.user_id AND posting_day>=?
              ORDER BY posting_day LIMIT 1
            ) following ON a.posting_day>=?
            """;

    private static final String CALLS="""
            SELECT posting_day,user_id,finished_day,debited FROM platform.credit_usage_days
            WHERE ? AND (posting_day>=? AND posting_day<? OR
                finished_day<>posting_day AND finished_day>=? AND finished_day<?)
            UNION ALL
            SELECT posting_day,user_id,finished_day,debited FROM platform.credit_calls WHERE seq>? AND seq<=?
            """;

    private static final String ACTIVITY="""
            WITH span AS (SELECT ?::date AS lo,?::date AS hi,?::text AS who),
            calls AS MATERIALIZED (
                SELECT f.* FROM (%s) f WHERE ?::text IS NULL OR f.user_id=?
            ), movements AS (
                SELECT user_id,posting_day,source,delta FROM platform.credit_receipts,span
                WHERE posting_day>=lo AND posting_day<hi AND (who IS NULL OR user_id=who)
                UNION ALL
                SELECT user_id,posting_day,'llm',-debited FROM calls,span
                WHERE posting_day>=lo AND posting_day<hi AND (who IS NULL OR user_id=who)
                UNION ALL
                SELECT user_id,posting_day,'outside_finish',debited FROM calls,span
                WHERE posting_day>=lo AND posting_day<hi AND (who IS NULL OR user_id=who)
                  AND (finished_day<lo OR finished_day>=hi)
                UNION ALL
                SELECT user_id,finished_day,'outside_posting',debited FROM calls,span
                WHERE finished_day>=lo AND finished_day<hi AND (who IS NULL OR user_id=who)
                  AND (posting_day<lo OR posting_day>=hi)
            )
            SELECT user_id,posting_day,NULL AS source,opening,incoming,outgoing,closing,start_version,version
              FROM platform.credit_days,span
              WHERE posting_day>=lo AND posting_day<hi AND (who IS NULL OR user_id=who)
            UNION ALL
            SELECT user_id,posting_day,NULL,opening,incoming,outgoing,balance,start_version,version
              FROM platform.credit_accounts,span
              WHERE posting_day>=lo AND posting_day<hi AND (who IS NULL OR user_id=who)
            UNION ALL
            SELECT user_id,posting_day,source,sum(delta),NULL,NULL,NULL,NULL,NULL FROM movements
              GROUP BY user_id,posting_day,source,sign(delta)
            ORDER BY 1,2,3 NULLS FIRST
            """;

    private Map<String,Ledger> accounts(Connection c,Cut cut,String user,List<Day> detail) throws SQLException {
        var results=new TreeMap<String,Ledger>();
        var lo=cut.start()==null ? cut.end() : cut.start();
        var hi=cut.end();
        try (var p=c.prepareStatement(BALANCES+(user==null ? "" : " WHERE u.user_id=?"))) {
            bind(p,lo,lo,hi,hi,lo,lo,hi,hi);
            if (user!=null) p.setString(9,user);
            p.setFetchSize(1024);
            try (var r=p.executeQuery()) {
                while (r.next()) results.put(r.getString(1),new Ledger(r));
            }
        }
        if (cut.start()==null) return results;
        var callSql=cut.complete() ? CALLS : """
                SELECT NULL::date posting_day,NULL::text user_id,NULL::date finished_day,NULL::numeric debited WHERE false
                """;
        try (var p=c.prepareStatement(ACTIVITY.formatted(callSql))) {
            bind(p,lo,hi,user);
            if (!cut.complete()) {
                p.setString(4,user);
                p.setString(5,user);
            } else {
                p.setBoolean(4,cut.hasProjection());
                p.setObject(5,lo); p.setObject(6,hi);
                p.setObject(7,lo); p.setObject(8,hi);
                p.setLong(9,cut.applied()); p.setLong(10,cut.high());
                p.setString(11,user); p.setString(12,user);
            }
            p.setFetchSize(1024);
            try (var r=p.executeQuery()) {
                while (r.next()) {
                    var ledger=results.computeIfAbsent(r.getString(1),k -> new Ledger());
                    ledger.accept(r,cut,detail);
                }
            }
        }
        for (var ledger:results.values()) ledger.finish(cut,detail);
        return results;
    }

    private static final class Ledger {
        final WalletAmounts amounts=new WalletAmounts();
        BigDecimal expected=BigDecimal.ZERO;
        long version,last;
        LocalDate date;
        WalletAmounts day;
        Ledger() {}
        Ledger(ResultSet r) throws SQLException {
            amounts.opening=amounts.closing=r.getBigDecimal(2);
            version=r.getLong(3);
            expected=r.getBigDecimal(4);
            last=r.getLong(5);
        }
        void accept(ResultSet r,Cut cut,List<Day> detail) throws SQLException {
            var when=r.getObject(2,LocalDate.class);
            if (!when.equals(date)) {
                closeDay(cut,detail);
                if (detail!=null) idleUntil(when,cut,detail);
                date=when;
                day=new WalletAmounts();
                day.opening=day.closing=amounts.closing;
            }
            String source=r.getString(3);
            if (source==null) {
                day.broken=day.opening.compareTo(r.getBigDecimal(4))!=0 ||
                        version!=r.getLong(8) || r.getLong(9)<=r.getLong(8);
                day.in=r.getBigDecimal(5);
                day.out=r.getBigDecimal(6);
                day.closing=r.getBigDecimal(7);
                version=r.getLong(9);
            } else if (source.equals("outside_finish")) day.outsideFinish=r.getBigDecimal(4);
            else if (source.equals("outside_posting")) day.outsidePosting=r.getBigDecimal(4);
            else day.source(source,r.getBigDecimal(4));
        }
        void finish(Cut cut,List<Day> detail) {
            var closing=day==null ? amounts.closing : day.closing;
            if (last!=version || expected.compareTo(closing)!=0) {
                if (day==null) {
                    date=cut.start();
                    day=new WalletAmounts();
                    day.opening=amounts.closing;
                }
                day.broken=true;
                day.closing=expected;
            }
            closeDay(cut,detail);
            if (detail!=null) idleUntil(cut.end(),cut,detail);
        }
        void closeDay(Cut cut,List<Day> detail) {
            if (day==null) return;
            day.finish(date,cut.complete());
            amounts.add(day);
            amounts.closing=day.closing;
            if (detail!=null) detail.add(new Day(date,day.result(cut.complete())));
            day=null;
        }
        void idleUntil(LocalDate until,Cut cut,List<Day> rows) {
            var idle=new WalletAmounts();
            idle.opening=idle.closing=amounts.closing;
            for (var d=cut.start().plusDays(rows.size());d.isBefore(until);d=d.plusDays(1))
                rows.add(new Day(d,idle.result(cut.complete())));
        }
    }

    public Receipts receipts(String caller,String user,LocalDate day,String source,String cursor,int limit) {
        if (day==null || !SOURCES.contains(source)) throw invalid("Expected a date and a wallet receipt source");
        checkLimit(limit);
        return read(day,day,(c,cut) -> {
            String scope=caller+"|receipts|"+user+"|"+day+"|"+source+"|"+limit;
            var after=open(scope,cursor);
            boolean finished=source.equals("finished");
            var page=new ArrayList<Receipt>();
            if (cut.start()==null && !finished) return new Receipts(cut.period,user,source,page,null,null,null);
            var zone=wallet.calendar().zone();
            // The posting interval is a contiguous sequence range. Completion time uses
            // the existing user/time index and may point to a different posting interval.
            var calls=finished ? "finished>=? AND finished<?" : """
                    seq>=(SELECT first_seq FROM platform.credit_usage_bounds WHERE posting_day=?)
                    AND seq<coalesce((SELECT min(first_seq) FROM platform.credit_usage_bounds WHERE posting_day>?),9223372036854775807)
                    """;
            String sql="""
                    WITH facts AS (
                      SELECT source,id,delta,created_at,posting_day,related FROM platform.credit_receipts
                      WHERE user_id=? AND posting_day=? AND (?='all' OR source=?)
                      UNION ALL
                      SELECT 'llm',call_id,-debited,finished,posting_day,NULL FROM platform.credit_calls
                      WHERE user_id=? AND ? AND
                    """+calls+"""
                    )
                    SELECT * FROM facts
                    """+(after==null ? "" : " WHERE (created_at,id,source)<(?,?,?)")+
                    " ORDER BY created_at DESC,id DESC,source DESC LIMIT ?";
            try (var p=c.prepareStatement(sql)) {
                bind(p,user,day,source,source,user,finished || source.equals("llm") || source.equals("all"),
                        finished ? day.atStartOfDay(zone).toInstant().toEpochMilli() : day,
                        finished ? day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() : day);
                int i=9;
                if (after!=null) {
                    var parts=after.split(",");
                    p.setLong(i++,Long.parseLong(parts[0]));
                    p.setObject(i++,UUID.fromString(parts[1]));
                    p.setString(i++,parts[2]);
                }
                p.setInt(i,limit+1);
                try (var r=p.executeQuery()) {
                    while (r.next()) page.add(new Receipt(r.getString(1),r.getString(2),usd(r.getBigDecimal(3)),
                            r.getLong(4),r.getObject(5,LocalDate.class),r.getString(6)));
                }
            }
            String next=null;
            if (page.size()>limit) {
                page.removeLast();
                var last=page.getLast();
                next=seal(scope,last.occurredAt()+","+last.id()+","+last.source());
            }
            String raw=null,projected=null;
            if (source.equals("llm") || source.equals("all")) {
                // Recompute the WHOLE day from original calls, independently of both the
                // paginated rows and the projection being checked.
                try (var p=c.prepareStatement("SELECT coalesce(sum(debited),0) FROM platform.credit_calls WHERE user_id=? AND "+calls)) {
                    bind(p,user,day,day);
                    try (var r=p.executeQuery()) { r.next(); raw=usd(r.getBigDecimal(1)); }
                }
                if (cut.complete()) try (var p=c.prepareStatement("SELECT coalesce(sum(debited),0) FROM ("+
                        CALLS+") f WHERE user_id=? AND posting_day=?")) {
                    bind(p,cut.hasProjection(),day,cut.end(),day,cut.end(),cut.applied(),cut.high(),user,day);
                    try (var r=p.executeQuery()) { r.next(); projected=usd(r.getBigDecimal(1)); }
                }
            }
            return new Receipts(cut.period,user,source,page,next,raw,projected);
        });
    }

    private static void checkLimit(int limit) {
        if (limit<1 || limit>100) throw invalid("Expected page size 1 to 100");
    }

    private static void bind(PreparedStatement q,Object... values) throws SQLException {
        for (int i=0;i<values.length;i++) q.setObject(i+1,values[i]);
    }

    // A cursor authorizes nothing. Its only use is a seek position within this caller's
    // selection. Each page replaces the preceding cut, including its totals.
    private String seal(String scope,String value) {
        try {
            var signer=Mac.getInstance("HmacSHA256");
            signer.init(new SecretKeySpec(cursorKey,"HmacSHA256"));
            var signature=signer.doFinal((scope+"|"+value).getBytes(StandardCharsets.UTF_8));
            return value+"."+Base64.getUrlEncoder().withoutPadding().encodeToString(signature);
        } catch (GeneralSecurityException e) { throw unavailable(e); }
    }
    private String open(String scope,String cursor) {
        if (cursor==null) return null;
        int end=cursor.lastIndexOf('.');
        if (end<=0 || cursor.length()>200) throw invalid("Invalid wallet cursor");
        String value=cursor.substring(0,end);
        if (!MessageDigest.isEqual(cursor.getBytes(StandardCharsets.UTF_8),seal(scope,value).getBytes(StandardCharsets.UTF_8)))
            throw invalid("Invalid wallet cursor");
        return value;
    }
}
