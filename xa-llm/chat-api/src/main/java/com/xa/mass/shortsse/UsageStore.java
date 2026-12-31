package com.xa.mass.shortsse;

import static com.xa.mass.shortsse.UsagePricing.*;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import com.xa.mass.worker.javase.Consumption.Terms;
import com.xa.mass.server.assembly.controlplane.RuntimeDatabase;
import com.xa.mass.server.credits.PlatformWallet;
import com.xa.mass.server.credits.WalletReconciliation;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** One application-local writer. Producer threads never access JDBC or wait for capacity. */
public final class UsageStore implements AutoCloseable, WalletReconciliation.LiveCoverage {
    record Item(String id, CallObserver.Finished call, Price price, Terms terms, Decision decision, boolean reserved) {
        Item(String id, CallObserver.Finished call, Price price, Terms terms) {
            this(id,call,price,terms,UsagePricing.decision(call,price,terms,false),false);
        }
    }
    private final PlatformWallet accounts;
    final Settlement settlement;
    private int reserved;
    private final java.util.LinkedHashMap<String, Long> outstanding = new java.util.LinkedHashMap<>();
    private volatile boolean halted;
    private static final int MAX_OUTSTANDING=2048;
    private static final long MAX_WAIT=TimeUnit.SECONDS.toNanos(5);
    public record SettlementHealth(String status,int inFlight,int waiting,Long oldestMs,
                                   int maxOutstanding,long maxWaitMs,String reason) {}

    PlatformWallet wallet() { return accounts; }
    UsageDatabase ledger() { return db; }
    PlatformWallet.Balance balance(String user) { return accounts.balance(user); }

    synchronized SettlementHealth settlementHealth() {
        long now = time.getAsLong();
        Long age = outstanding.isEmpty() ? null : TimeUnit.NANOSECONDS.toMillis(now-outstanding.firstEntry().getValue());
        String reason = blocked(now);
        return new SettlementHealth(reason==null ? "ready" : "paused",reserved,outstanding.size(),age,
                MAX_OUTSTANDING,TimeUnit.NANOSECONDS.toMillis(MAX_WAIT),reason);
    }

    private String blocked(long now) {
        if (halted) return "settlement_unconfirmed";
        if (accounts==null || !ready || closing || fault) return "writer_unavailable";
        if (!db.admitting()) return "runtime_not_admitting";
        if (!outstanding.isEmpty() && now-outstanding.firstEntry().getValue()>=MAX_WAIT) return "settlement_overdue";
        if (reserved+outstanding.size()>=MAX_OUTSTANDING) return "settlement_capacity";
        if (queue.remainingCapacity()<=reserved) return "writer_queue_capacity";
        return null;
    }

    synchronized void reserve() {
        String reason = blocked(time.getAsLong());
        if (reason!=null) throw new Failure(503,reason);
        reserved++;
    }
    void halt() { halted=true; warn("Paid admissions paused until reconciliation"); }
    synchronized void complete(Item item) {
        if (!item.reserved()) { offer(item); return; }
        reserved--;
        if (!ready || closing || outstanding.putIfAbsent(item.id(),time.getAsLong())!=null || !queue.offer(item)) {
            halt();
            lost(item);
        }
    }
    private void acknowledge(List<Item> items) {
        for (var item:items) if (item.reserved) {
            if (item.decision.debit().signum()>0) accounts.confirmed(item.call.userId(),item.decision.debit());
            synchronized (this) { outstanding.remove(item.id()); }
        }
    }
    public record RollupHealth(String status,Long updatedAt,Long through,Long pendingSince,String error,
                               java.time.LocalDate coveredFrom,Long walletThrough) {}
    public record Health(boolean enabled, String status, Long createdAt, Long lastWrite, Long oldestAt,
                         int pending, long dropped, Long gapFrom, Long gapTo, Long bytes, String zone,
                         RollupHealth rollup,long maxReadWaitMs,long maxConnectionWaitMs,SettlementHealth settlement, Metering.MeteringHealth metering) {}
    private record Gap(Long from, Long to) {}

    private final java.util.function.LongSupplier time;
    final ZoneId zone;
    final UsageRollup rollup;
    private final UsageDatabase db;
    private final ArrayBlockingQueue<Object> queue;
    private final Semaphore readers = new Semaphore(2,true);
    private final Semaphore waiting = new Semaphore(4);
    private final AtomicLong maxReadWait = new AtomicLong(), maxConnectionWait = new AtomicLong();
    private final Semaphore detail = new Semaphore(1);
    private final Semaphore analysis = new Semaphore(1);
    private final Semaphore exports = new Semaphore(1);
    private final Semaphore diagnostics = new Semaphore(1);
    private final AtomicLong dropped = new AtomicLong();
    private volatile boolean closing, ready, fault;
    private volatile Gap gap = new Gap(null,null);
    private volatile Long created, last;
    private volatile int writing;
    private final Thread writer;

    public UsageStore(RuntimeDatabase database, ZoneId zone) {
        this(database, zone, 8192);
    }

    public UsageStore(RuntimeDatabase database, ZoneId zone, PlatformWallet credits) {
        this(database,zone,8192,credits);
    }

    UsageStore(RuntimeDatabase database, ZoneId zone, int capacity) { this(database,zone,capacity,null); }

    UsageStore(RuntimeDatabase database, ZoneId zone, int capacity, PlatformWallet credits) {
        this(database,zone,capacity,credits,System::nanoTime);
    }

    UsageStore(RuntimeDatabase database, ZoneId zone, int capacity, PlatformWallet credits,
               java.util.function.LongSupplier time) {
        this.time=time;
        this.accounts=credits;
        settlement=new Settlement(this, credits);
        this.zone = zone;
        queue = new ArrayBlockingQueue<>(capacity);
        db = new UsageDatabase(database,credits,zone);
        rollup = new UsageRollup(database,zone,this::pending);
        writer = Thread.ofPlatform().daemon(true).name("xa-llm-usage").unstarted(this::write);
        try {
            var state = db.start(System.currentTimeMillis());
            created = state.created();
            last = state.last();
            gap = new Gap(state.from(),state.to());
            ready = true;
            writer.start();
            rollup.start();
        } catch (SQLException | RuntimeException unavailable) {
            warn("Storage unavailable, check database connectivity and schema");
        }
    }

    private static void warn(String text) {
        System.getLogger(UsageStore.class.getName()).log(System.Logger.Level.WARNING, "XA LLM Usage: " + text);
    }

    CallObserver observing(InMemoryCallObserver live, ModelReference reference) {
        return new CallObserver() {
            @Override public void onStarted(String user, long time) { live.onStarted(user,time); }
            @Override public Price price(String maker, String model) { return reference.price(maker, model); }
            @Override public Settlement.Ticket admit(String user,String model,String channel,boolean streaming,Price price,Terms terms) {
                if (accounts==null) throw new Failure(503,"writer_unavailable");
                return settlement.admit(user,model,channel,streaming,price,terms);
            }
            @Override public void onFinished(Finished call) { live.onFinished(call); }
            @Override public void finished(String id, Finished call, Price price, Terms terms) {
                try { offer(new Item(id,call,price,terms)); }
                finally { live.onFinished(call); }
            }
        };
    }

    private synchronized boolean enqueue(Object item) {
        return ready && !closing && queue.remainingCapacity()>reserved && queue.offer(item);
    }

    void offer(Item item) {
        if (!enqueue(item)) lost(item);
    }

    private synchronized void lost(Item item) {
        long time = item.call.finishedAt();
        gap = new Gap(gap.from == null ? time : Math.min(gap.from,time),
                gap.to == null ? time : Math.max(gap.to,time));
        long count = dropped.incrementAndGet();
        if ((count & (count - 1)) == 0) warn("Incomplete usage records, dropped this run: " + count);
    }

    @Override public WalletReconciliation.Gap observationGap() {
        var g=gap;
        return new WalletReconciliation.Gap(g.from,g.to);
    }

    boolean uncertain(long from, long until) {
        var g = gap;
        return !ready || fault || (g.from != null && g.from < until && g.to >= from);
    }

    long created() { return created; }
    Integer fixedSeconds() {
        return zone.getRules().isFixedOffset() ? zone.getRules().getOffset(java.time.Instant.EPOCH).getTotalSeconds() : null;
    }

    Health health() {
        var g = gap;
        Long oldest = null, bytes = null;
        boolean error = !ready || fault;
        if (ready && diagnostics.tryAcquire()) {
            try {
                // Probe storage independently of reporting capacity. Only size and age are optional.
                try (var c = db.reader(); var s = c.createStatement()) {
                    s.setQueryTimeout(1);
                    UsageDatabase.number(s,"SELECT id FROM llm.storage_state WHERE id=1");
                    try (var r = s.executeQuery("SELECT min(finished), pg_total_relation_size('llm.usage_calls') FROM llm.usage_calls")) {
                        if (r.next()) { oldest = r.getObject(1,Long.class); bytes = r.getLong(2); }
                    } catch (SQLException optional) {
                        if (c.isClosed()) error = true;
                    }
                }
            } catch (SQLException failure) { error = true; }
            finally { diagnostics.release(); }
        }
        int pending = queue.size()+writing;
        return new Health(true,error ? "error" : pending > 1000 ? "delayed" : "ready",created,last,oldest,
                pending,dropped.get(),g.from,g.to,bytes,zone.getId(),rollup.health(),
                maxReadWait.get(),maxConnectionWait.get(),settlementHealth(),settlement.metering.health());
    }

    private void flush(List<Item> batch) {
        writing = batch.size();
        boolean required=batch.stream().anyMatch(Item::reserved);
        for (int i=0; ; i++) {
            try {
                var g = gap;
                long now = System.currentTimeMillis();
                db.append(batch,now,g.from,g.to);
                last = now;
                break;
            } catch (SQLException | RuntimeException failure) {
                fault = true;
                if (i<2) continue;
                if (!required) { batch.forEach(this::lost); return; }
                // Never recycle a paid batch until its commit is known. Preserve the dirty marker on shutdown.
                if (closing) throw new IllegalStateException("Unconfirmed settlement");
                try { Thread.sleep(1000); }
                catch (InterruptedException stop) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Settlement interrupted",stop);
                }
            }
        }
        acknowledge(batch);
        fault=false;
        rollup.changed(batch.size());
    }

    private void write() {
        var batch = new ArrayList<Item>(100);
        try {
            while (!closing || !queue.isEmpty()) {
                Object entry = queue.take();
                if (entry == this) break;
                batch.add((Item) entry);
                long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100);
                while (batch.size() < 100) {
                    if (closing && queue.isEmpty()) break;
                    entry = queue.poll(Math.max(0,until-System.nanoTime()),TimeUnit.NANOSECONDS);
                    if (!(entry instanceof Item item)) break;
                    batch.add(item);
                }
                flush(batch);
                batch.clear();
                writing = 0;
                if (entry == this) break;
            }
            var g = gap;
            if (!halted && reserved==0 && outstanding.isEmpty()) db.finish(last,g.from,g.to);
        } catch (SQLException | RuntimeException | InterruptedException failure) {
            warn("Writer stopped without confirming a clean shutdown");
        } finally {
            ready = false;
        }
    }

    interface Read<T> { T run(Connection c) throws SQLException; }

    void export(Runnable action) {
        if (!exports.tryAcquire()) throw new Failure(429,"customer_export_busy");
        try { action.run(); }
        finally { exports.release(); }
    }

    <T> T history(boolean priority,Read<T> action) {
        if (priority && detail.tryAcquire()) return execute(detail,System.nanoTime(),action);
        return read(action);
    }

    <T> T read(Read<T> action) {
        return read(false,action);
    }

    <T> T read(boolean expensive, Read<T> action) {
        long start=System.nanoTime();
        var permits = expensive ? analysis : readers;
        if (expensive) {
            if (pending()>1000 || !permits.tryAcquire()) throw new Failure(429,"usage_busy");
        } else if (!takeReader()) {
            throw new Failure(429,"usage_busy");
        }
        return execute(permits,start,action);
    }

    // Absorb short, simultaneous page opens without queuing unbounded servlet threads.
    // Waiting never borrows a connection or the reserved receipt reader.
    private boolean takeReader() {
        if (!waiting.tryAcquire()) return false;
        try { return readers.tryAcquire(500,TimeUnit.MILLISECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
        finally { waiting.release(); }
    }

    int pending() { return queue.size()+writing; }

    private <T> T execute(Semaphore permits,long start,Read<T> action) {
        try {
            if (!ready) throw unavailable();
            maxReadWait.accumulateAndGet(TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start),Math::max);
            return transaction(permits == analysis,start,action);
        } finally { permits.release(); }
    }

    private <T> T transaction(boolean expensive,long start,Read<T> action) {
        long requested=System.nanoTime();
        try (var connection = db.reader()) {
            maxConnectionWait.accumulateAndGet(TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-requested),Math::max);
            int remaining = (expensive ? 2000 : 3000) - (int)TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start);
            if (remaining < 50) throw new Failure(429,"usage_busy");
            connection.setReadOnly(true);
            connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            connection.setAutoCommit(false);
            try (var settings = connection.createStatement()) {
                // PG 17 limits the transaction as well as each statement (including cursor fetches).
                settings.execute("SET LOCAL transaction_timeout="+remaining+"; SET LOCAL statement_timeout="+(remaining-25)+
                        "; SET LOCAL lock_timeout=300; SET LOCAL work_mem='16MB'; SET LOCAL max_parallel_workers_per_gather=0");
            }
            return action.run(connection);
        } catch (SQLException failure) {
            if ("57014".equals(failure.getSQLState()) || "25P04".equals(failure.getSQLState()))
                throw new Failure(422,"usage_query_timeout");
            if ("22003".equals(failure.getSQLState()))
                throw new Failure(422,"usage_sum_overflow");
            throw unavailable();
        }
    }

    static Failure unavailable() { return new Failure(503,"usage_unavailable"); }

    @Override public void close() {
        synchronized (this) {
            if (closing) return;
            closing = true;
            queue.offer(this);
        }
        try {
            writer.join(5000);
            if (writer.isAlive()) writer.interrupt();
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        finally { rollup.close(); }
    }
}
