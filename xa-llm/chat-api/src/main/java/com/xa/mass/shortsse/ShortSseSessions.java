package com.xa.mass.shortsse;

import com.xa.mass.kernel.delivery.ResultContextCodec;
import com.xa.mass.server.task.call.TaskRpcCallService.Observation;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Bounded Server stream ingress. No business callbacks, network writes or adapter controls run under its lock. */
public final class ShortSseSessions implements ExecutionStreamIngress, AutoCloseable {
    static final int MAX_EVENT_BYTES = 32 * 1024;
    static final int MAX_STREAM_BYTES = 64 * 1024;
    static final int MAX_TOTAL_BYTES = 256 * 1024;
    private final int maxActiveSessions;

    // Capacity and identity are shared. Each stream has exactly one writer.
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<UUID, Session> calls = new HashMap<>();
    private final Map<String, Session> tokens = new HashMap<>();
    private final java.util.Set<Session> reservations = new java.util.HashSet<>();
    private final ResultContextCodec contexts = new ResultContextCodec();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("short-sse-deadlines").factory());
    private long queued, peakQueued, peakStream, overflows, bindingsRejected, receiptsObserved;
    private long peakReservedSlots, rejectedSessions, intervalPeak;

    public ShortSseSessions() {
        this(64);
    }

    static void validateLimit(int limit) {
        if (limit < 1 || limit > 4096) throw new IllegalArgumentException("max-active-sessions requires 1..4096");
    }

    ShortSseSessions(int limit) {
        validateLimit(limit);
        maxActiveSessions = limit;
        timer.scheduleWithFixedDelay(this::expire, 25, 25, TimeUnit.MILLISECONDS);
        if (Boolean.getBoolean("xa.llm.measureSessions")) {
            var logger = System.getLogger(ShortSseSessions.class.getName());
            // The isolated scale study consumes cumulative counters outside the session lock.
            timer.scheduleWithFixedDelay(() -> logger.log(System.Logger.Level.INFO,
                    "LLM sessions " + sample()), 0, 1, TimeUnit.SECONDS);
        }
    }

    Session prepare(UUID callId, String owner, String taskId) {
        return new Session(callId, owner, taskId);
    }

    void register(Session session) {
        register(session, null, null);
    }

    void register(Session session, Map<String, Object> privateInput) {
        register(session, () -> new Input(privateInput, NOTHING), null);
    }

    void register(Session session, java.util.function.Supplier<Input> privateInput, Observation observation) {
        lock.lock();
        try {
            if (calls.containsKey(session.callId)) throw new ResponseStatusException(HttpStatus.CONFLICT);
            if (reservations.size() >= maxActiveSessions) {
                rejectedSessions++;
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
            }
            session.observation = observation;
            session.privateInput = privateInput == null ? null : privateInput.get();
            session.messages = privateInput != null;
            if (session.messages) session.deadline = session.started + TimeUnit.SECONDS.toNanos(5);
            reservations.add(session);
            peakReservedSlots = Math.max(peakReservedSlots, reservations.size());
            intervalPeak = Math.max(intervalPeak, reservations.size());
            calls.put(session.callId, session);
            tokens.put(session.token, session);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Binding bind(String streamId, String workerId, String forward,
            long executeBeforeMillis, Control control) {
        lock.lock();
        try {
            Session session = tokens.get(streamId);
            long remainingMillis = executeBeforeMillis - System.currentTimeMillis();
            if (session == null || session.control != null || remainingMillis <= 0 || session.expired()
                    || !contexts.matchesExecution(forward, session.taskId, session.messageId, workerId)) {
                bindingsRejected++;
                return null;
            }
            // Adapter holds the exact physical channel and opaque forward for this binding.
            session.control = control;
            session.workerId = workerId;
            long executionDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(remainingMillis);
            session.deadline = session.messages ? executionDeadline : Math.min(session.deadline, executionDeadline);
            return session;
        } finally {
            lock.unlock();
        }
    }

    void cancel(UUID callId, String owner) {
        Session session;
        lock.lock();
        try {
            session = calls.get(callId);
            if (session == null) return;
            if (!session.owner.equals(owner)) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        } finally {
            lock.unlock();
        }
        session.failed("cancelled");
    }

    public Map<String, Long> snapshot() {
        lock.lock();
        try {
            return Map.ofEntries(Map.entry("active", (long) calls.size()),
                    Map.entry("maxActiveSessions", (long) maxActiveSessions),
                    Map.entry("reservedSlots", (long) reservations.size()),
                    Map.entry("peakReservedSlots", peakReservedSlots), Map.entry("rejectedSessions", rejectedSessions),
                    Map.entry("queuedBytes", queued), Map.entry("peakQueuedBytes", peakQueued),
                    Map.entry("peakStreamBytes", peakStream), Map.entry("overflows", overflows),
                    Map.entry("bindingsRejected", bindingsRejected), Map.entry("receiptsObserved", receiptsObserved));
        } finally {
            lock.unlock();
        }
    }

    private Map<String, Long> sample() {
        lock.lock();
        try {
            var counters = new HashMap<>(snapshot());
            counters.put("intervalPeak", intervalPeak);
            intervalPeak = reservations.size();
            return counters;
        } finally {
            lock.unlock();
        }
    }

    private void expire() {
        ArrayList<Runnable> finishes = new ArrayList<>();
        lock.lock();
        try {
            for (Session session : new ArrayList<>(calls.values())) {
                if (session.expired()) finishes.add(session.finishLocked("deadline"));
            }
        } finally {
            lock.unlock();
        }
        finishes.forEach(Runnable::run);
    }

    @Override
    public void close() {
        timer.shutdownNow();
        ArrayList<Session> active;
        lock.lock();
        try { active = new ArrayList<>(calls.values()); }
        finally { lock.unlock(); }
        active.forEach(session -> session.failed("shutdown"));
    }

    record Data(long seq, String data, int charge) {}
    record Receipt(String streamId, long lastSeq, long bytes, String sha256) {}
    record Completion(long lastSeq, long bytes, String sha256, String workerId) {}
    private static final Runnable NOTHING = () -> {};

    final class Session implements Binding {
        final UUID callId;
        final String owner;
        final String taskId;
        final String messageId = UUID.randomUUID().toString();
        final String token = UUID.randomUUID().toString();
        private final Condition readable = lock.newCondition();
        private final ArrayDeque<Data> pending = new ArrayDeque<>();
        private final MessageDigest digest;
        private final long started = System.nanoTime();
        private long deadline = started + TimeUnit.SECONDS.toNanos(10);
        private long sequence, bytes, charge, writing, written;
        private Control control;
        private String workerId, failure;
        private boolean messages, finished, interruptedWrite;
        private Receipt receipt;
        private Observation observation;
        private Runnable pendingResult;
        private String sealedDigest;

        @Override public boolean sealReceipt(long lastSeq, long size, String sha256) {
            lock.lock();
            try {
                if (finished || sealedDigest != null || lastSeq != sequence || size != bytes) return false;
                sealedDigest = HexFormat.of().formatHex(digest.digest());
                return sealedDigest.equals(sha256);
            } finally {
                lock.unlock();
            }
        }
        private Input privateInput;

        @Override public Input takePrivateInput() {
            lock.lock();
            try {
                if (finished || control == null) return null;
                var input = privateInput;
                privateInput = null;
                return input;
            } finally {
                lock.unlock();
            }
        }
        private Thread writer;

        Session(UUID callId, String owner, String taskId) {
            this.callId = callId;
            this.owner = owner;
            this.taskId = taskId;
            try {
                digest = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException impossible) {
                throw new AssertionError(impossible);
            }
        }

        boolean expired() { return System.nanoTime() - deadline >= 0; }

        String boundWorker() {
            lock.lock();
            try { return workerId; }
            finally { lock.unlock(); }
        }

        @Override
        public void data(long seq, String data) {
            Runnable cleanup = NOTHING;
            lock.lock();
            try {
                if (finished) return;
                byte[] encoded = data.length() <= MAX_EVENT_BYTES ? data.getBytes(StandardCharsets.UTF_8) : null;
                int size = encoded == null ? MAX_EVENT_BYTES + 1 : encoded.length;
                int cost = size + 64; // An empty event still consumes a queue entry.
                if (expired()) cleanup = finishLocked("deadline");
                else if (sealedDigest != null || seq != sequence + 1 || (receipt != null && seq > receipt.lastSeq())) {
                    cleanup = finishLocked("sequence");
                } else if (size > MAX_EVENT_BYTES || cost > MAX_STREAM_BYTES - charge
                        || cost > MAX_TOTAL_BYTES - queued) {
                    overflows++;
                    cleanup = finishLocked("buffer_limit");
                } else {
                    digest.update(encoded);
                    sequence = seq;
                    bytes += size;
                    charge += cost;
                    queued += cost;
                    peakStream = Math.max(peakStream, charge);
                    peakQueued = Math.max(peakQueued, queued);
                    pending.addLast(new Data(seq, data, cost));
                    if (pending.size() == 1) readable.signal();
                }
            } finally {
                lock.unlock();
            }
            cleanup.run();
        }

        void receive(Receipt result) {
            Runnable cleanup = NOTHING;
            lock.lock();
            try {
                if (finished) return;
                receiptsObserved++;
                if (control == null || receipt != null || result == null || !token.equals(result.streamId())
                        || result.lastSeq() < sequence || result.bytes() < bytes
                        || result.sha256() == null || !result.sha256().matches("[0-9a-f]{64}")) {
                    cleanup = finishLocked("receipt");
                } else {
                    receipt = result;
                    if (allWritten()) readable.signal();
                }
            } finally {
                lock.unlock();
            }
            cleanup.run();
        }

        void onResult(Runnable deliver) {
            lock.lock();
            try {
                if (finished) return;
                pendingResult = deliver;
                readable.signal();
            } finally {
                lock.unlock();
            }
        }

        /** Counts the frame as pending until the HTTP write has actually flushed. */
        Data next() throws InterruptedException {
            while (true) {
                Runnable deliver;
                lock.lockInterruptibly();
                try {
                    while (!finished && pendingResult == null && pending.isEmpty() && !allWritten()) {
                        readable.await();
                    }
                    deliver = pendingResult;
                    if (deliver == null) {
                        Data next = pending.pollFirst();
                        if (next != null) writing = next.charge();
                        return next;
                    }
                    pendingResult = null;
                } finally {
                    lock.unlock();
                }
                deliver.run();
            }
        }

        void wrote(Data delivered, boolean flushed) {
            lock.lock();
            try {
                releaseWriteLocked();
                if (interruptedWrite) {
                    // Clear the cancellation signal for this write before flushing diagnostics and the terminal.
                    Thread.interrupted();
                    interruptedWrite = false;
                }
                if (flushed && !finished) written = delivered.seq();
            } finally {
                lock.unlock();
            }
        }

        private void releaseWriteLocked() {
            charge -= writing;
            queued -= writing;
            writing = 0;
        }

        private boolean allWritten() { return receipt != null && written == receipt.lastSeq(); }

        /** Called by the single writer only, after all data writes completed. */
        Completion complete() {
            Runnable cleanup;
            Completion outcome = null;
            lock.lock();
            try {
                if (finished || !allWritten()) return null;
                String sha = sealedDigest != null ? sealedDigest : HexFormat.of().formatHex(digest.digest());
                if (bytes == receipt.bytes() && sha.equals(receipt.sha256()) && !expired()) {
                    outcome = new Completion(written, bytes, sha, workerId);
                }
                cleanup = finishLocked(outcome == null ? "receipt" : null);
            } finally {
                lock.unlock();
            }
            cleanup.run();
            return outcome;
        }

        String failure() {
            lock.lock();
            try { return failure; }
            finally { lock.unlock(); }
        }

        boolean active() {
            lock.lock();
            try { return !finished; }
            finally { lock.unlock(); }
        }

        void writerStarted() {
            lock.lock();
            try { writer = Thread.currentThread(); }
            finally { lock.unlock(); }
        }

        void writerExited() {
            lock.lock();
            try {
                releaseWriteLocked();
                writer = null;
                reservations.remove(this);
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void failed(String reason) {
            Runnable cleanup;
            lock.lock();
            try { cleanup = finishLocked(reason); }
            finally { lock.unlock(); }
            cleanup.run();
        }

        private Runnable finishLocked(String reason) {
            if (finished) return NOTHING;
            finished = true;
            failure = reason;
            calls.remove(callId, this);
            tokens.remove(token, this);
            if (privateInput != null) privateInput.close();
            privateInput = null;
            pendingResult = null;
            pending.clear();
            // A blocked write retains its frame until the writer actually exits.
            queued -= charge - writing;
            charge = writing;
            readable.signal();
            Control bound = control;
            control = null;
            Observation registration = observation;
            observation = null;
            return () -> {
                if (registration != null) registration.close();
                // The servlet executor may reuse a writer thread once the response returns.
                lock.lock();
                try {
                    if (reason != null && writing != 0 && writer != null && writer != Thread.currentThread()) {
                        interruptedWrite = true;
                        writer.interrupt();
                    }
                } finally {
                    lock.unlock();
                }
                if (bound != null) {
                    if (reason == null) bound.detach();
                    else bound.run();
                }
            };
        }
    }
}
