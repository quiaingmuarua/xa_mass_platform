package com.xa.mass.shortsse;

import static com.xa.mass.shortsse.UsagePricing.*;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import org.sqlite.ProgressHandler;

/** One application-local writer. Producer threads never access JDBC or wait for capacity. */
public final class UsageStore implements AutoCloseable {
    record Item(String id, CallObserver.Finished call, Price price) {}
    private record Edit(String model, Price price, CompletableFuture<Price> result) {}
    public record Health(boolean enabled, String status, Long createdAt, Long lastWrite, Long oldestAt,
                         int pending, long dropped, Long gapFrom, Long gapTo, Long bytes, String zone) {}
    private record Gap(Long from, Long to) {}

    private final Path path;
    final ZoneId zone;
    private final UsageDatabase db;
    private final ArrayBlockingQueue<Object> queue;
    private final Semaphore readers = new Semaphore(2);
    private final AtomicLong dropped = new AtomicLong();
    private volatile Map<String,Price> prices = Map.of();
    private volatile boolean closing, ready, fault;
    private volatile Gap gap = new Gap(null,null);
    private volatile Long created, last;
    private volatile int writing;
    private final Thread writer;

    public UsageStore(Path file, ZoneId zone) {
        this(file, zone, 8192);
    }

    UsageStore(Path file, ZoneId zone, int capacity) {
        this.zone = zone;
        path = file.toAbsolutePath().normalize();
        queue = new ArrayBlockingQueue<>(capacity);
        db = new UsageDatabase(path);
        writer = Thread.ofPlatform().daemon(true).name("xa-llm-usage").unstarted(this::write);
        try {
            db.open();
            prices = db.prices();
            var state = db.start(System.currentTimeMillis());
            created = state.created();
            last = state.last();
            gap = new Gap(state.from(),state.to());
            ready = true;
            writer.start();
        } catch (SQLException | RuntimeException | IOException unavailable) {
            db.close();
            warn("Storage unavailable, check private path, ownership and schema");
        }
    }

    private static void warn(String text) {
        System.getLogger(UsageStore.class.getName()).log(System.Logger.Level.WARNING, "XA LLM Usage: " + text);
    }

    CallObserver observing(InMemoryCallObserver live) {
        return new CallObserver() {
            @Override public void onStarted(String user, long time) { live.onStarted(user,time); }
            @Override public Price price(String model) { return prices.getOrDefault(model, NONE); }
            @Override public void finished(String id, Finished call, Price price) {
                try { offer(new Item(id,call,price)); }
                finally { live.onFinished(call); }
            }
        };
    }

    private synchronized boolean enqueue(Object item) {
        return ready && !closing && queue.offer(item);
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

    boolean uncertain(long from, long until) {
        var g = gap;
        return !ready || fault || (g.from != null && g.from < until && g.to >= from);
    }

    long created() { return created; }

    Health health() {
        var g = gap;
        Long oldest = null, bytes = null;
        boolean error = !ready || fault;
        if (ready) {
            try {
                oldest = read(c -> {
                    try (var s = c.createStatement(); var r = s.executeQuery("SELECT min(finished) AS oldest FROM usage_calls")) {
                        return UsageDatabase.lng(r,"oldest");
                    }
                });
                bytes = Files.size(path);
                for (String suffix : List.of("-wal","-shm")) {
                    var file = Path.of(path + suffix);
                    if (Files.exists(file)) bytes += Files.size(file);
                }
            } catch (IOException | Failure failure) { error = true; }
        }
        int pending = queue.size()+writing;
        return new Health(true,error ? "error" : pending > 1000 ? "delayed" : "ready",created,last,oldest,
                pending,dropped.get(),g.from,g.to,bytes,zone.getId());
    }

    Map<String,Price> prices() {
        if (!ready) throw unavailable();
        return prices;
    }

    Price change(String model, long revision, Rates rates) {
        Edit edit = new Edit(model,new Price(revision,rates),new CompletableFuture<>());
        if (!enqueue(edit)) throw unavailable();
        try {
            return edit.result.get(5,TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Failure failure) throw failure;
        } catch (TimeoutException timeout) {
            // The transaction may be committed. Read the current revision before another edit.
        }
        throw unavailable();
    }

    private void apply(Edit edit) {
        long current = prices.getOrDefault(edit.model,NONE).revision();
        if (edit.price.revision() != current) {
            edit.result.completeExceptionally(new Failure(409,"revision_conflict"));
            return;
        }
        try {
            var next = new Price(Math.incrementExact(current),edit.price.rates());
            var changed = new HashMap<>(prices);
            changed.put(edit.model,next);
            var snapshot = Map.copyOf(changed);
            db.save(edit.model,next);
            prices = snapshot;
            edit.result.complete(next);
        } catch (SQLException | RuntimeException error) {
            try { prices = db.prices(); }
            catch (SQLException | RuntimeException failed) { ready = false; closing = true; }
            edit.result.completeExceptionally(unavailable());
        }
    }

    private void flush(List<Item> batch) {
        writing = batch.size();
        for (int i=0; i<3; i++) {
            try {
                var g = gap;
                long now = System.currentTimeMillis();
                db.append(batch,now,g.from,g.to);
                last = now;
                fault = false;
                return;
            } catch (SQLException | RuntimeException failure) {
                fault = true;
                if (Thread.currentThread().isInterrupted()) break;
            }
        }
        batch.forEach(this::lost);
    }

    private void write() {
        var batch = new ArrayList<Item>(100);
        try {
            while (!closing || !queue.isEmpty()) {
                Object entry = queue.take();
                if (entry == this) break;
                if (entry instanceof Edit edit) { apply(edit); continue; }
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
                if (entry instanceof Edit edit) apply(edit);
                if (entry == this) break;
            }
            var g = gap;
            db.state(last,g.from,g.to,true);
        } catch (SQLException | RuntimeException | InterruptedException failure) {
            warn("Writer stopped without confirming a clean shutdown");
        } finally {
            ready = false;
            db.close();
        }
    }

    interface Read<T> { T run(Connection c) throws SQLException; }

    <T> T read(Read<T> action) {
        if (!ready || !readers.tryAcquire()) throw unavailable();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        try (var connection = db.reader()) {
            // Bound the temp pager used by ORDER BY (median/P90) but allow
            // larger periods to spill to disk instead of unbounded heap growth.
            try (var settings = connection.createStatement()) {
                settings.execute("PRAGMA temp.cache_size=-16384");
                settings.execute("PRAGMA cache_size=-8192");
            }
            ProgressHandler.setHandler(connection, 8192, new ProgressHandler() {
                @Override protected int progress() {
                    return Thread.currentThread().isInterrupted() || System.nanoTime() - until >= 0 ? 1 : 0;
                }
            });
            return action.run(connection);
        } catch (SQLException failure) {
            if (failure.getMessage() != null && failure.getMessage().contains("integer overflow"))
                throw new Failure(422,"usage_sum_overflow");
            throw unavailable();
        } finally {
            readers.release();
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
    }
}
