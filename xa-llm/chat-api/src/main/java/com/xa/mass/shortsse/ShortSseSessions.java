package com.xa.mass.shortsse;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.xa.mass.kernel.delivery.ResultContextCodec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Bounded Server stream ingress. No business callbacks, network writes or adapter controls run under its lock. */
public final class ShortSseSessions implements ExecutionStreamIngress, AutoCloseable {
    static final int MAX_EVENT_BYTES = 32 * 1024;
    static final int MAX_STREAM_BYTES = 64 * 1024;
    static final int MAX_TOTAL_BYTES = 256 * 1024;
    private static final int MAX_CALLS = 64;

    private final Map<UUID, Session> calls = new HashMap<>();
    private final Map<String, Session> tokens = new HashMap<>();
    private final java.util.Set<Session> reservations = new java.util.HashSet<>();
    private final ResultContextCodec contexts = new ResultContextCodec();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("short-sse-deadlines").factory());
    private long queued, peakQueued, peakStream, overflows, bindingsRejected, receiptsObserved;

    public ShortSseSessions() {
        timer.scheduleWithFixedDelay(this::expire, 25, 25, TimeUnit.MILLISECONDS);
    }

    Session prepare(UUID callId, String owner, String taskId) {
        return new Session(callId, owner, taskId);
    }

    synchronized void register(Session session) {
        register(session, null);
    }

    synchronized void register(Session session, Map<String, Object> privateInput) {
        if (calls.containsKey(session.callId)) throw new ResponseStatusException(HttpStatus.CONFLICT);
        if (reservations.size() >= MAX_CALLS) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
        session.privateInput = privateInput;
        session.messages = privateInput != null && privateInput.containsKey("messagesBody");
        if (session.messages) session.deadline = session.started + TimeUnit.SECONDS.toNanos(5);
        reservations.add(session);
        calls.put(session.callId, session);
        tokens.put(session.token, session);
        if (privateInput != null) {
            session.traceStages = new HashSet<>();
            session.trace("admitted", null, null, null);
        }
    }

    @Override
    public synchronized Binding bind(String streamId, String workerId, String forward,
            long executeBeforeMillis, Control control) {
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
        session.trace("worker_bound", null, null, null);
        return session;
    }

    void cancel(UUID callId, String owner) {
        Session session;
        synchronized (this) {
            session = calls.get(callId);
            if (session == null) return;
            if (!session.owner.equals(owner)) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        session.failed("cancelled");
    }

    public synchronized Map<String, Long> snapshot() {
        return Map.of("active", (long) calls.size(), "reservedSlots", (long) reservations.size(),
                "queuedBytes", queued, "peakQueuedBytes", peakQueued,
                "peakStreamBytes", peakStream, "overflows", overflows, "bindingsRejected", bindingsRejected,
                "receiptsObserved", receiptsObserved);
    }

    private void expire() {
        ArrayList<Runnable> finishes = new ArrayList<>();
        synchronized (this) {
            for (Session session : new ArrayList<>(calls.values())) {
                if (session.expired()) finishes.add(session.finishLocked("deadline"));
            }
        }
        finishes.forEach(Runnable::run);
    }

    @Override
    public void close() {
        timer.shutdownNow();
        ArrayList<Session> active;
        synchronized (this) { active = new ArrayList<>(calls.values()); }
        active.forEach(session -> session.failed("shutdown"));
    }

    sealed interface Frame permits Data, Trace {}
    record Data(long seq, String data, int charge) implements Frame {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Trace(String stage, long atMs, String workerId, String provider, Integer status, String cause) implements Frame {}
    record Receipt(String streamId, long lastSeq, long bytes, String sha256) {}
    record Completion(long lastSeq, long bytes, String sha256, String workerId) {}
    private static final Runnable NOTHING = () -> {};

    final class Session implements Binding {
        final UUID callId;
        final String owner;
        final String taskId;
        final String messageId = UUID.randomUUID().toString();
        final String token = UUID.randomUUID().toString();
        private final ArrayDeque<Frame> pending = new ArrayDeque<>();
        private final MessageDigest digest;
        private final long started = System.nanoTime();
        private long deadline = started + TimeUnit.SECONDS.toNanos(10);
        private long sequence, bytes, charge, writing, written;
        private Set<String> traceStages;
        private Control control;
        private String workerId, failure;
        private boolean messages, finished, interruptedWrite;
        private Receipt receipt;
        private String sealedDigest;

        @Override public boolean sealReceipt(long lastSeq, long size, String sha256) {
            synchronized (ShortSseSessions.this) {
                if (finished || sealedDigest != null || lastSeq != sequence || size != bytes) return false;
                sealedDigest = HexFormat.of().formatHex(digest.digest());
                return sealedDigest.equals(sha256);
            }
        }
        private Map<String, Object> privateInput;

        @Override public Map<String, Object> takePrivateInput() {
            synchronized (ShortSseSessions.this) {
                if (finished || control == null) return null;
                var input = privateInput;
                privateInput = null;
                return input;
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

        @Override
        public void workerTrace(String stage, String provider, Integer status, String cause) {
            synchronized (ShortSseSessions.this) {
                if (!finished && !expired() && sealedDigest == null && control != null) {
                    trace(stage, provider, status, cause);
                }
            }
        }

        /** One bounded slot per Chat milestone, independent of the text buffer and receipt. */
        private void trace(String stage, String provider, Integer status, String cause) {
            if (traceStages == null || traceStages.contains("worker_failure")
                    || (stage.equals("upstream_started") && traceStages.contains("upstream_response"))
                    || !traceStages.add(stage)) return;
            pending.addLast(new Trace(stage, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
                    workerId, provider, status, cause));
            ShortSseSessions.this.notifyAll();
        }

        @Override
        public void data(long seq, String data) {
            Runnable cleanup = NOTHING;
            synchronized (ShortSseSessions.this) {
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
                    ShortSseSessions.this.notifyAll();
                }
            }
            cleanup.run();
        }

        void receive(Receipt result) {
            Runnable cleanup = NOTHING;
            synchronized (ShortSseSessions.this) {
                if (finished) return;
                receiptsObserved++;
                if (control == null || receipt != null || result == null || !token.equals(result.streamId())
                        || result.lastSeq() < sequence || result.bytes() < bytes
                        || result.sha256() == null || !result.sha256().matches("[0-9a-f]{64}")) {
                    cleanup = finishLocked("receipt");
                } else {
                    receipt = result;
                    ShortSseSessions.this.notifyAll();
                }
            }
            cleanup.run();
        }

        /** Counts the frame as pending until the HTTP write has actually flushed. */
        Frame next() throws InterruptedException {
            synchronized (ShortSseSessions.this) {
                while (!finished && pending.isEmpty() && !allWritten()) ShortSseSessions.this.wait();
                Frame next = pending.pollFirst();
                if (next instanceof Data data) writing = data.charge();
                return next;
            }
        }

        void wrote(Data delivered, boolean flushed) {
            synchronized (ShortSseSessions.this) {
                releaseWriteLocked();
                if (interruptedWrite) {
                    // Clear the cancellation signal for this write before flushing diagnostics and the terminal.
                    Thread.interrupted();
                    interruptedWrite = false;
                }
                if (flushed && !finished) written = delivered.seq();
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
            synchronized (ShortSseSessions.this) {
                if (finished || !allWritten()) return null;
                String sha = sealedDigest != null ? sealedDigest : HexFormat.of().formatHex(digest.digest());
                if (bytes == receipt.bytes() && sha.equals(receipt.sha256()) && !expired()) {
                    outcome = new Completion(written, bytes, sha, workerId);
                }
                cleanup = finishLocked(outcome == null ? "receipt" : null);
            }
            cleanup.run();
            return outcome;
        }

        String failure() { synchronized (ShortSseSessions.this) { return failure; } }

        boolean active() { synchronized (ShortSseSessions.this) { return !finished; } }

        void writerStarted() { synchronized (ShortSseSessions.this) { writer = Thread.currentThread(); } }

        void writerExited() {
            synchronized (ShortSseSessions.this) {
                releaseWriteLocked();
                writer = null;
                reservations.remove(this);
            }
        }

        @Override
        public void failed(String reason) {
            Runnable cleanup;
            synchronized (ShortSseSessions.this) { cleanup = finishLocked(reason); }
            cleanup.run();
        }

        private Runnable finishLocked(String reason) {
            if (finished) return NOTHING;
            finished = true;
            failure = reason;
            calls.remove(callId, this);
            tokens.remove(token, this);
            privateInput = null;
            // The writer can still report observed milestones before an error. Discard undelivered text.
            pending.removeIf(Data.class::isInstance);
            // A blocked write retains its frame until the writer actually exits.
            queued -= charge - writing;
            charge = writing;
            ShortSseSessions.this.notifyAll();
            Control bound = control;
            control = null;
            return () -> {
                // The servlet executor may reuse a writer thread once the response returns.
                synchronized (ShortSseSessions.this) {
                    if (reason != null && writing != 0 && writer != null && writer != Thread.currentThread()) {
                        interruptedWrite = true;
                        writer.interrupt();
                    }
                }
                if (bound != null) {
                    if (reason == null) bound.detach();
                    else bound.run();
                }
            };
        }
    }
}
