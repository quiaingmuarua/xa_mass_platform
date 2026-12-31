package com.xa.mass.server.credits;

import io.swagger.v3.oas.annotations.media.Schema;
import com.xa.mass.server.assembly.controlplane.RuntimeDatabase;
import com.xa.mass.server.task.directory.TaskUserId;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import java.math.BigDecimal;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.stereotype.Service;

/** One Platform Wallet per stable user. All applications share its service points. Amounts inside this class are integer 10^-16 points. */
@Service
public final class PlatformWallet {
    private final RuntimeDatabase database;
    private final Map<String, Wallet> accounts = new ConcurrentHashMap<>();
    private static final BigDecimal ZERO = BigDecimal.ZERO;
    private static final class Wallet {
        final ReentrantLock control = new ReentrantLock(); // serializes low-frequency operations only
        BigDecimal posted = ZERO, pending = ZERO, reserved = ZERO, held = ZERO;
        boolean uncertain;
        BigDecimal available() {
            BigDecimal amount = posted;
            if (pending.signum()!=0) amount=amount.subtract(pending);
            if (reserved.signum()!=0) amount=amount.subtract(reserved);
            return held.signum()==0 ? amount : amount.subtract(held);
        }
    }

    public record InitialZone(ZoneId zone) {}
    record Calendar(ZoneId zone, Long offset, Instant started, LocalDate firstDay, long usageFloor) {}
    private final Calendar calendar;
    Calendar calendar() { return calendar; }

    public PlatformWallet(RuntimeDatabase database) throws SQLException {
        this(database,Optional.empty());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public PlatformWallet(RuntimeDatabase database, Optional<InitialZone> setting) throws SQLException {
        this.database = database;
        calendar=database.inTransaction(c -> {
            database.requireOwner(c);
            var persisted=readCalendar(c);
            if (persisted==null) {
                var zone=setting.map(InitialZone::zone).orElseGet(() -> ZoneId.of("Asia/Shanghai"));
                var offset=zone.getRules().isFixedOffset() ? zone.getRules().getOffset(Instant.EPOCH).getTotalSeconds() : null;
                try (var q=c.prepareStatement("""
                        WITH start AS MATERIALIZED (SELECT clock_timestamp() AS t)
                        INSERT INTO platform.credit_calendar(zone,fixed_seconds,started,first_day,usage_floor)
                        SELECT ?,?,t,CASE WHEN ?::integer IS NULL THEN (t AT TIME ZONE ?::text)::date
                            ELSE (t AT TIME ZONE make_interval(secs=>?))::date END,high
                        FROM start,platform.credit_usage_limit
                        WHERE NOT EXISTS (SELECT FROM platform.credit_accounts WHERE posting_day IS NOT NULL)
                          AND NOT EXISTS (SELECT FROM platform.credit_days)
                          AND NOT EXISTS (SELECT FROM platform.credit_usage_bounds)
                        ON CONFLICT DO NOTHING
                        """)) {
                    q.setString(1,zone.getId());
                    q.setObject(2,offset);
                    q.setObject(3,offset);
                    q.setString(4,zone.getId());
                    q.setObject(5,offset);
                    q.executeUpdate();
                }
                persisted=readCalendar(c);
                if (persisted==null) throw new SQLException("Missing wallet calendar");
            }
            try (var s = c.createStatement()) {
                s.setFetchSize(1000);
                try (var r = s.executeQuery("SELECT user_id,balance FROM platform.credit_accounts WHERE balance<>0")) {
                    while (r.next()) wallet(r.getString(1)).posted = r.getBigDecimal(2);
                }
                try (var r=s.executeQuery("SELECT user_id,sum(amount) FROM platform.credit_holds GROUP BY user_id")) {
                    while (r.next()) wallet(r.getString(1)).held = r.getBigDecimal(2);
                }
            }
            return persisted;
        });
    }

    private static Calendar readCalendar(Connection c) throws SQLException {
        try (var q=c.createStatement(); var r=q.executeQuery("SELECT * FROM platform.credit_calendar WHERE singleton")) {
            return r.next() ? new Calendar(ZoneId.of(r.getString("zone")),r.getObject("fixed_seconds",Long.class),
                    r.getTimestamp("started").toInstant(),r.getObject("first_day",LocalDate.class),r.getLong("usage_floor")) : null;
        }
    }

    private Wallet wallet(String user) { return accounts.computeIfAbsent(user, ignored -> new Wallet()); }
    public static String points(BigDecimal units) { return units.movePointLeft(16).stripTrailingZeros().toPlainString(); }
    boolean reconciling(String user) {
        var w=accounts.get(user);
        if (w==null) return false;
        synchronized (w) { return w.uncertain; }
    }
    public record Balance(String currency, String availablePoints, String settledPoints, String pendingPoints,
                          String reservedPoints, String heldPoints, boolean reconciling) {}
    public Balance balance(String user) {
        var w = wallet(user);
        synchronized (w) {
            return new Balance("POINTS", w.uncertain ? null : points(w.available()), points(w.posted),
                    points(w.pending), points(w.reserved.add(w.held)), points(w.held), w.uncertain);
        }
    }

    public enum Admission { READY, INSUFFICIENT, RECONCILING, RUNTIME_NOT_ADMITTING }
    public Admission admission(String user) {
        var w = wallet(user);
        synchronized (w) {
            if (w.uncertain) return Admission.RECONCILING;
            if (!database.admitting()) return Admission.RUNTIME_NOT_ADMITTING;
            return w.available().signum() > 0 ? Admission.READY : Admission.INSUFFICIENT;
        }
    }

    /** Called once at completion by the owner of the request, before releasing its seat. */
    public void pending(String user, BigDecimal debit) {
        if (debit.signum() <= 0 || debit.scale() != 0) throw new IllegalArgumentException("Expected positive units");
        var w = wallet(user);
        synchronized (w) { w.pending = w.pending.add(debit); }
    }
    /** The sole writer acknowledges the original batch once, including a reconciled lost COMMIT reply. */
    public void confirmed(String user, BigDecimal debit) {
        var w = wallet(user);
        synchronized (w) {
            if (debit.signum() <= 0 || w.pending.compareTo(debit) < 0) {
                w.uncertain = true;
                throw new IllegalStateException("Unmatched settlement");
            }
            w.pending = w.pending.subtract(debit);
            w.posted = w.posted.subtract(debit);
        }
    }

    /** The balance is returned for a single-account posting only. */
    public record Posting(LocalDate day, BigDecimal balance) {}

    /** Called in the application's transaction, only for newly inserted business receipts. */
    public Posting debit(Connection c, Map<String, BigDecimal> debits) throws SQLException {
        if (debits.isEmpty()) return null;
        if (debits.values().stream().anyMatch(d -> d.signum()<=0 || d.scale()!=0))
            throw new SQLException("Invalid debit");
        return post(c,debits,true);
    }

    private Posting post(Connection c,Map<String,BigDecimal> amounts,boolean debit) throws SQLException {
        if (c.getAutoCommit() || !database.admitting()) throw new SQLException("Settlement requires an active transaction");
        var users=new String[amounts.size()];
        var units=new BigDecimal[users.length];
        int i=0;
        for (var entry:amounts.entrySet()) {
            users[i]=entry.getKey();
            units[i++]=debit ? entry.getValue().negate() : entry.getValue();
        }
        try (var q=c.prepareStatement("SELECT * FROM platform.post_credits(?,?,?,?,?)")) {
            q.setArray(1,c.createArrayOf("text",users));
            q.setArray(2,c.createArrayOf("numeric",units));
            q.setString(3,calendar.zone().getId());
            q.setObject(4,calendar.offset());
            q.setObject(5,calendar.firstDay());
            try (var r=q.executeQuery()) {
                if (!r.next() || r.getLong(3)!=users.length) throw new SQLException("Incomplete account settlement");
                return new Posting(r.getObject(1,LocalDate.class),r.getBigDecimal(2));
            }
        }
    }

    public record Adjustment(String requestId, String kind, String amountPoints, String reason, String reference) {}
    @Schema(name="CreditAdjustmentReceipt")
    public record Receipt(String requestId,String userId,String actor,String kind,String amountPoints,String reason,
                          String reference,String beforePoints,String afterPoints,boolean applied,long createdAt) {}
    @Schema(name="CreditAdjustmentHistory")
    public record History(List<Receipt> rows, String nextCursor) {}

    private static Receipt receipt(ResultSet r) throws SQLException {
        return new Receipt(r.getString("request_id"), r.getString("user_id"), r.getString("actor"), r.getString("kind"),
                points(r.getBigDecimal("delta")),r.getString("reason"),r.getString("reference"),points(r.getBigDecimal("balance_before")),
                points(r.getBigDecimal("balance_after")),r.getBoolean("applied"),r.getLong("created_at"));
    }
    private static Receipt find(Connection c, UUID id) throws SQLException {
        try (var q=c.prepareStatement("SELECT * FROM platform.credit_adjustments WHERE request_id=?")) {
            q.setObject(1,id);
            try (var r=q.executeQuery()) { return r.next() ? receipt(r) : null; }
        }
    }
    public Receipt find(String user, String requestId) {
        var id = UUID.fromString(requestId(requestId));
        try (var c=database.connection()) {
            var result = find(c,id);
            if (result==null || !result.userId().equals(user))
                throw new ServerException(ServerErrorCode.CREDIT_ACCOUNT_NOT_FOUND,"credits.receipt",null,null);
            return result;
        } catch (SQLException e) { throw unavailable(e); }
    }
    public History history(String user, String cursor, int limit) {
        if (limit < 1 || limit > 100) throw invalid("Invalid limit");
        try (var c=database.connection(); var q=c.prepareStatement("""
                SELECT * FROM platform.credit_adjustments WHERE user_id=?
                """ + (cursor==null ? "" : """
                  AND (created_at,request_id) < (SELECT created_at,request_id FROM platform.credit_adjustments
                        WHERE user_id=? AND request_id=?)
                """) + " ORDER BY created_at DESC, request_id DESC LIMIT ?")) {
            q.setString(1,user);
            if (cursor!=null) {
                q.setString(2,user);
                q.setObject(3,UUID.fromString(requestId(cursor)));
            }
            q.setInt(cursor==null ? 2 : 4,limit+1);
            var results=new ArrayList<Receipt>();
            try (var r=q.executeQuery()) { while(r.next()) results.add(receipt(r)); }
            boolean more=results.size()>limit;
            if (more) results.removeLast();
            return new History(results,more ? results.getLast().requestId() : null);
        } catch (SQLException e) { throw unavailable(e); }
    }

    public Receipt adjust(String user, String actor, Adjustment input) {
        var id=UUID.fromString(requestId(input.requestId()));
        String ref=input.reference()==null ? "" : input.reference().strip();
        if (input.kind()==null || !Set.of("topup","grant","return","correction").contains(input.kind())
                || input.amountPoints()==null || !input.amountPoints().matches("-?(0|[1-9][0-9]{0,17})([.][0-9]{1,6})?")
                || input.reason()==null || input.reason().isBlank() || input.reason().length()>200 || ref.length()>128
                || (input.reason()+ref).chars().anyMatch(Character::isISOControl))
            throw invalid("Invalid adjustment");
        var amount=new BigDecimal(input.amountPoints()).movePointRight(16).setScale(0);
        if (amount.signum()==0 || amount.signum()<0 && !input.kind().equals("correction"))
            throw invalid("Invalid amount");
        var w=wallet(user);
        w.control.lock();
        try {
            boolean allowed;
            synchronized (w) {
                if (w.uncertain) throw unavailable(null);
                allowed=amount.signum()>0 || w.available().add(amount).signum()>=0;
                if (allowed && amount.signum()<0) w.reserved=amount.negate();
            }
            boolean[] fresh={false};
            try {
                var result=database.inTransaction(c -> {
                    database.requireOwner(c);
                    var prior=find(c,id);
                    if (prior!=null) {
                        if (!prior.userId.equals(user) || !prior.actor.equals(actor) || !prior.kind.equals(input.kind())
                                || !prior.amountPoints.equals(points(amount)) || !prior.reference.equals(ref)
                                || !prior.reason.equals(input.reason().strip()))
                            throw new ServerException(ServerErrorCode.CREDIT_ADJUSTMENT_CONFLICT,"credits.adjust",null,null);
                        return prior;
                    }
                    var delta=allowed ? amount : ZERO;
                    var posted=allowed ? post(c,Map.of(user,amount),false) : null;
                    var after=allowed ? posted.balance() : postedIn(c,user);
                    try (var q=c.prepareStatement("""
                            INSERT INTO platform.credit_adjustments
                            (request_id,user_id,actor,kind,delta,reason,reference,balance_before,balance_after,applied,created_at,posting_day)
                            VALUES (?,?,?,?,?,?,?,?,?,?,?,?) RETURNING *
                            """)) {
                        q.setObject(1,id); q.setString(2,user); q.setString(3,actor); q.setString(4,input.kind());
                        q.setBigDecimal(5,amount); q.setString(6,input.reason().strip()); q.setString(7,ref);
                        q.setBigDecimal(8,after.subtract(delta)); q.setBigDecimal(9,after);
                        q.setBoolean(10,allowed); q.setLong(11,System.currentTimeMillis());
                        q.setObject(12,allowed ? posted.day() : null);
                        try (var row=q.executeQuery()) { row.next(); fresh[0]=true; return receipt(row); }
                    }
                });
                synchronized (w) {
                    if (fresh[0] && allowed) w.posted=w.posted.add(amount);
                    w.reserved=ZERO;
                }
                return result;
            } catch (SQLException e) {
                if (fresh[0] && allowed && e instanceof RuntimeDatabase.UnconfirmedCommit) {
                    synchronized (w) { w.uncertain=true; }
                }
                if ("23505".equals(e.getSQLState()))
                    throw new ServerException(ServerErrorCode.CREDIT_ADJUSTMENT_CONFLICT,"credits.adjust",null,null);
                throw unavailable(e);
            } finally {
                synchronized (w) { w.reserved=ZERO; }
            }
        } finally {
            w.control.unlock();
        }
    }
    /** Serialize determinate business purchases against manual adjustments. Model admission only
     * takes the wallet monitor briefly and subtracts the reservation while PG is busy. */
    public record Purchase<T>(T result, boolean insertedDebit) {}
    /** Run the receipt and debit through RuntimeDatabase.inTransaction and propagate its
     * outcome unchanged. A rejected purchase writes only the application's receipt. */
    @FunctionalInterface public interface PurchaseWork<T> {
        Purchase<T> execute(boolean funded) throws SQLException;
    }
    public <T> T prepay(String user, BigDecimal units, PurchaseWork<T> work) throws SQLException {
        if (units.signum()<=0 || units.scale()!=0) throw new IllegalArgumentException("Invalid purchase");
        var w=wallet(user);
        w.control.lock();
        try {
            boolean funded;
            synchronized (w) {
                if (w.uncertain || !database.admitting()) throw unavailable(null);
                funded=w.available().compareTo(units)>=0;
                if (funded) w.reserved=units;
            }
            try {
                var result=work.execute(funded);
                synchronized (w) {
                    if (result.insertedDebit()) w.posted=w.posted.subtract(units);
                    w.reserved=ZERO;
                }
                return result.result();
            } catch (RuntimeDatabase.UnconfirmedCommit failure) {
                if (funded) synchronized (w) { w.uncertain=true; }
                throw failure;
            } finally {
                synchronized (w) { w.reserved=ZERO; }
            }
        } finally {
            w.control.unlock();
        }
    }

    /** Stable application identity, independent of transient request, Worker and Key lifetimes. */
    public record Hold(String application,String businessId,String user,BigDecimal units) {
        public Hold {
            if (application==null || application.isBlank() || businessId==null || businessId.isBlank()
                    || user==null || user.isBlank() || units==null || units.signum()<=0
                    || units.scale()!=0 || units.precision()>38) throw invalid("Invalid hold");
        }
    }

    /**
     * The application creates its unique intent here, before network I/O. A replay must
     * read that intent instead of creating another one. Admission sees the temporary
     * reservation immediately. The control lock never protects an upstream call.
     */
    public <T> T reserve(Hold h, RuntimeDatabase.SqlTransaction<T> intent) throws SQLException {
        var w=wallet(h.user());
        w.control.lock();
        try {
            synchronized (w) {
                if (w.uncertain || !database.admitting()) throw unavailable(null);
                if (w.available().compareTo(h.units())<0)
                    throw new ServerException(ServerErrorCode.CREDIT_BALANCE_INSUFFICIENT,"credits.reserve",null,null);
                w.reserved=h.units();
            }
            try {
                var result=database.inTransaction(c -> {
                    database.requireOwner(c);
                    try (var q=c.prepareStatement("""
                            INSERT INTO platform.credit_holds(application,business_id,user_id,amount)
                            VALUES(?,?,?,?)
                            """)) {
                        bindHold(q,h);
                        q.executeUpdate();
                    }
                    return intent.execute(c);
                });
                synchronized (w) {
                    w.held=w.held.add(h.units());
                    w.reserved=ZERO;
                }
                return result;
            } catch (RuntimeDatabase.UnconfirmedCommit lost) {
                synchronized (w) { w.uncertain=true; }
                throw lost;
            } finally {
                synchronized (w) { w.reserved=ZERO; }
            }
        } finally { w.control.unlock(); }
    }

    private static void bindHold(PreparedStatement q, Hold h) throws SQLException {
        q.setString(1,h.application());
        q.setString(2,h.businessId());
        q.setString(3,h.user());
        q.setBigDecimal(4,h.units());
    }

    /** With no matching hold, the application must verify an existing final receipt. */
    public interface Resolution<T> {
        T finish(Connection c,boolean first,LocalDate day) throws SQLException;
    }

    public <T> T release(Hold hold, Resolution<T> receipt) throws SQLException {
        return settle(hold,ZERO,receipt);
    }

    public <T> T settle(Hold h, BigDecimal debit, Resolution<T> receipt) throws SQLException {
        if (debit==null || debit.signum()<0 || debit.scale()!=0 || debit.precision()>38) throw invalid("Invalid debit");
        var w=wallet(h.user());
        w.control.lock();
        try {
            synchronized (w) {
                if (w.uncertain || !database.admitting()) throw unavailable(null);
                // A confirmed service may exceed its estimate. Block any subsequent admission
                // from spending that excess while the final transaction is in progress.
                w.reserved=debit.subtract(h.units()).max(ZERO);
            }
            try {
                boolean[] first={false};
                var result=database.inTransaction(c -> {
                    database.requireOwner(c);
                    try(var q=c.prepareStatement("""
                            DELETE FROM platform.credit_holds
                            WHERE application=? AND business_id=? AND user_id=? AND amount=?
                            """)) {
                        bindHold(q,h);
                        first[0]=q.executeUpdate()==1;
                    }
                    var posting=first[0] && debit.signum()>0 ? debit(c,Map.of(h.user(),debit)) : null;
                    return receipt.finish(c,first[0],posting==null?null:posting.day());
                });
                synchronized (w) {
                    if (first[0]) {
                        w.held=w.held.subtract(h.units());
                        w.posted=w.posted.subtract(debit);
                        if (w.held.signum()<0) w.uncertain=true;
                    }
                    w.reserved=ZERO;
                }
                return result;
            } catch(RuntimeDatabase.UnconfirmedCommit lost) {
                synchronized (w) { w.uncertain=true; }
                throw lost;
            } finally { synchronized (w) { w.reserved=ZERO; } }
        } finally { w.control.unlock(); }
    }

    @FunctionalInterface public interface TransferReceipt {
        void insert(Connection c,LocalDate day) throws SQLException;
    }
    /** A new recipient must exist before the balance FK is checked. Receipt failure rolls everything back. */
    public boolean transfer(String payer, String recipient, BigDecimal units,
                            boolean creatingRecipient, RuntimeDatabase.SqlTransaction<Void> prepare,
                            TransferReceipt receipt) throws SQLException {
        if (payer.equals(recipient) || units.signum() <= 0 || units.scale() != 0)
            throw new IllegalArgumentException("Invalid transfer");
        var from = wallet(payer);
        // A new ID is private to the directory write lock. Rejected invitations must not
        // accumulate new zero-balance accounts in the live map.
        var to = wallet(recipient);
        boolean published = false;
        var first = payer.compareTo(recipient) < 0 ? from : to;
        var second = first == from ? to : from;
        first.control.lock();
        second.control.lock();
        try {
            synchronized (to) {
                if (to.uncertain) throw unavailable(null);
            }
            synchronized (from) {
                if (from.uncertain || !database.admitting()) throw unavailable(null);
                if (from.available().compareTo(units) < 0) return false;
                from.reserved = units;
            }
            try {
                database.publishTransaction(c -> {
                    prepare.execute(c);
                    var posted=post(c,Map.of(payer,units.negate(),recipient,units),false);
                    receipt.insert(c,posted.day());
                    return null;
                });
                synchronized (from) {
                    from.posted = from.posted.subtract(units);
                    from.reserved = ZERO;
                }
                synchronized (to) { to.posted = to.posted.add(units); }
                published = true;
                return true;
            } catch (RuntimeDatabase.UnconfirmedCommit failure) {
                synchronized (from) { from.uncertain = true; }
                synchronized (to) { to.uncertain = true; }
                throw failure;
            } finally {
                synchronized (from) { from.reserved = ZERO; }
            }
        } finally {
            if (creatingRecipient && !published) synchronized (to) {
                if (!to.uncertain && to.posted.signum()==0 && to.pending.signum()==0 && to.reserved.signum()==0 && to.held.signum()==0)
                    accounts.remove(recipient,to);
            }
            second.control.unlock();
            first.control.unlock();
        }
    }

    public BigDecimal postedIn(Connection c,String user) throws SQLException {
        try (var q=c.prepareStatement("SELECT balance FROM platform.credit_accounts WHERE user_id=?")) {
            q.setString(1,user);
            try(var r=q.executeQuery()) {return r.next()? r.getBigDecimal(1):ZERO;}
        }
    }

    public static String userId(String value) {
        try { return TaskUserId.normalize(value); }
        catch (RuntimeException invalid) { throw invalid("Invalid userId"); }
    }
    public static String requestId(String value) {
        try {
            if (value == null || !UUID.fromString(value).toString().equals(value)) throw new IllegalArgumentException();
            return value;
        } catch (IllegalArgumentException invalid) { throw invalid("requestId must be a canonical UUID"); }
    }
    static ServerException invalid(String message) {
        return new ServerException(ServerErrorCode.INVALID_CREDIT_REQUEST, "credits.validate", message, null);
    }
    private static ServerException unavailable(SQLException e) {
        return new ServerException(ServerErrorCode.CREDIT_UNAVAILABLE,"credits.account",null,e);
    }
}
