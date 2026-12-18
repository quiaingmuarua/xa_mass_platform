package com.xa.mass.server.task.call;

import com.xa.mass.kernel.delivery.ResultContextCodec;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.task.call.TaskRpcCallService.Observation;
import com.xa.mass.server.task.call.TaskRpcStreamService.Completion;
import com.xa.mass.server.task.call.TaskRpcStreamService.ConsumerAction;
import com.xa.mass.server.task.call.TaskRpcStreamService.Definition;
import com.xa.mass.server.task.call.TaskRpcStreamService.Execution;
import com.xa.mass.server.task.call.TaskRpcStreamService.Failure;
import com.xa.mass.server.task.call.TaskRpcStreamService.PrivateInput;
import com.xa.mass.workerdelivery.json.Jsons;
import java.io.IOException;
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
import java.util.function.Supplier;

/** Bounded Server stream ingress. No business callbacks, network writes or adapter controls run under its lock. */
final class StreamSessions implements StreamIngress, AutoCloseable {
    static final int MAX_EVENT_BYTES = 32 * 1024;
    static final int MAX_STREAM_BYTES = 64 * 1024;
    static final int MAX_TOTAL_BYTES = 256 * 1024;
    final Definition definition;
    private final int maxActiveSessions;
    private boolean closed;

    // Capacity and identity are shared. Each stream has exactly one writer.
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<UUID, Session> calls = new HashMap<>();
    private final Map<String, Session> tokens = new HashMap<>();
    private final java.util.Set<Session> reservations = new java.util.HashSet<>();
    private final ResultContextCodec contexts = new ResultContextCodec();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("task-stream-deadlines").factory());
    private long queued, peakQueued, peakStream, overflows, bindingsRejected, receiptsObserved;
    private long peakReservedSlots, rejectedSessions, intervalPeak;

    StreamSessions(Definition definition) {
        this.definition = definition;
        maxActiveSessions = definition.maxActive();
        timer.scheduleWithFixedDelay(this::expire, 25, 25, TimeUnit.MILLISECONDS);
    }

    Session prepare(UUID callId, String owner, String taskId, String messageId) {
        return new Session(callId, owner, taskId, messageId);
    }

    void register(Session session, Supplier<PrivateInput> privateInput, Observation observation) {
        // Ownership passes exactly once, even if capacity or shutdown races the supplier.
        PrivateInput input = privateInput == null ? null : java.util.Objects.requireNonNull(privateInput.get());
        lock.lock();
        try {
            if (closed) throw new ServerException(ServerErrorCode.TASK_DATA_UNAVAILABLE, "stream.register", null, null);
            if (calls.containsKey(session.callId))
                throw new ServerException(ServerErrorCode.STREAM_CALL_CONFLICT, "stream.register", null, null);
            if (reservations.size() >= maxActiveSessions) {
                rejectedSessions++;
                throw new ServerException(ServerErrorCode.STREAM_CAPACITY_EXCEEDED, "stream.register", null, null);
            }
            session.observation = observation;
            session.privateInput = input;
            input = null;
            reservations.add(session);
            peakReservedSlots = Math.max(peakReservedSlots, reservations.size());
            intervalPeak = Math.max(intervalPeak, reservations.size());
            calls.put(session.callId, session);
            tokens.put(session.token, session);
        } finally {
            lock.unlock();
            if (input != null) input.close();
        }
    }

    @Override
    public Binding bind(String streamId, String workerId, String forward,
            long executeBeforeMillis, Control control) {
        // Decode once outside the shared lock. No lease is inspected or reconstructed here.
        long earliest = control.admissionStartNanos();
        var context = contexts.decodeForRouting(forward).orElse(null);
        lock.lock();
        try {
            Session session = tokens.get(streamId);
            long remainingMillis = executeBeforeMillis - System.currentTimeMillis();
            if (session == null || session.control != null || remainingMillis <= 0 || session.expired()
                    || earliest != 0 && session.started - earliest < 0
                    || context == null || !context.taskId().equals(session.taskId)
                    || !context.messageId().equals(session.messageId) || !context.workerId().equals(workerId)
                    || !context.workerGroupId().equals(definition.group()) || !definition.event().equals(context.messageEventName())) {
                bindingsRejected++;
                return null;
            }
            // Adapter holds the exact verified route and opaque forward for this binding.
            session.control = control;
            session.workerId = workerId;
            long executionDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(remainingMillis);
            session.deadline = definition.overallLimit() == null ? executionDeadline
                    : Math.min(session.started + definition.overallLimit().toNanos(), executionDeadline);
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
            if (!session.owner.equals(owner)) throw new ServerException(ServerErrorCode.TASK_ACCESS_DENIED, "stream.cancel", null, null);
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

    Map<String, Long> sample() {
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
        try { closed = true; active = new ArrayList<>(reservations); }
        finally { lock.unlock(); }
        active.forEach(session -> { session.failed("shutdown"); session.close(); });
    }

    record Data(long seq, String data, int charge) {}
    record Receipt(String streamId, long lastSeq, long bytes, String sha256) {
        static Receipt parse(String raw) {
            if (raw.length() > 512) return null;
            try {
                var fields = Jsons.parseObject(raw);
                // A canonical round trip also excludes duplicate fields, escapes and trailing content.
                if (fields.size() == 4 && fields.get("streamId") instanceof String id
                        && fields.get("lastSeq") instanceof Long seq && seq >= 0
                        && fields.get("bytes") instanceof Long size && size >= 0
                        && fields.get("sha256") instanceof String sha && sha.matches("[0-9a-f]{64}")
                        && raw.equals(Jsons.toJson(fields))) return new Receipt(id, seq, size, sha);
            } catch (IllegalArgumentException malformed) {
                return null;
            }
            return null;
        }
    }

    private static final Runnable NOTHING = () -> {};

    final class Session implements Binding, Execution {
        final UUID callId;
        final String owner;
        final String taskId;
        final String messageId;
        final String token = UUID.randomUUID().toString();
        private final Condition readable = lock.newCondition();
        private final ArrayDeque<Data> pending = new ArrayDeque<>();
        private final MessageDigest digest;
        private final long started = System.nanoTime();
        private long deadline = started + definition.bindingWait().toNanos();
        private long sequence, bytes, charge, writing, written;
        private Control control;
        private String workerId, failure;
        private boolean consumed, releasing, finished, interruptedWrite;
        private Receipt receipt;
        private Observation observation;
        private Runnable pendingResult;
        private String sealedDigest;

        @Override public boolean sealReceipt(long lastSeq, long size, String sha256) {
            lock.lock();
            try {
                if (finished || expired() || sealedDigest != null || lastSeq != sequence || size != bytes) return false;
                sealedDigest = HexFormat.of().formatHex(digest.digest());
                return sealedDigest.equals(sha256);
            } finally {
                lock.unlock();
            }
        }
        private PrivateInput privateInput;

        @Override public PrivateInput takePrivateInput() {
            lock.lock();
            try {
                if (finished || expired() || control == null) return null;
                var input = privateInput;
                privateInput = null;
                return input;
            } finally {
                lock.unlock();
            }
        }
        private Thread writer;

        Session(UUID callId, String owner, String taskId, String messageId) {
            this.messageId = messageId;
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

        @Override public String messageId() { return messageId; }

        @Override public String boundWorker() {
            lock.lock();
            try { return workerId; }
            finally { lock.unlock(); }
        }

        @Override
        public void data(long seq, String data) {
            byte[] encoded = data.length() <= MAX_EVENT_BYTES ? data.getBytes(StandardCharsets.UTF_8) : null;
            int size = encoded == null ? MAX_EVENT_BYTES + 1 : encoded.length;
            int cost = size + 64; // An empty event still consumes a queue entry.
            Runnable cleanup = NOTHING;
            lock.lock();
            try {
                if (finished) return;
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
                if (control == null || receipt != null || definition.privateDelivery() && sealedDigest == null
                        || result == null || !token.equals(result.streamId())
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

        /** The current frame stays charged until the callback returns or unwinds. */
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

        void wrote(Data delivered, boolean accepted) {
            lock.lock();
            try {
                releaseWriteLocked();
                if (interruptedWrite) {
                    // Clear our cancellation signal before the caller handles the failure.
                    Thread.interrupted();
                    interruptedWrite = false;
                }
                if (accepted && !finished) written = delivered.seq();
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

        /** Called by the single consumer only, after all fragments were accepted. */
        Completion complete() {
            Runnable cleanup;
            Completion outcome = null;
            lock.lock();
            try {
                if (finished || !allWritten()) return null;
                String sha = sealedDigest != null ? sealedDigest : HexFormat.of().formatHex(digest.digest());
                boolean late = expired();
                if (bytes == receipt.bytes() && sha.equals(receipt.sha256()) && !late) {
                    outcome = new Completion(written, bytes, sha, workerId);
                }
                cleanup = finishLocked(late ? "deadline" : outcome == null ? "receipt" : null);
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

        @Override public Completion consume(ConsumerAction action) throws IOException, InterruptedException {
            lock.lock();
            try {
                if (consumed || releasing) throw new IllegalStateException("Execution is closed or already consumed");
                consumed = true;
                writer = Thread.currentThread();
            } finally {
                lock.unlock();
            }
            try {
                Data frame;
                while ((frame = next()) != null) {
                    boolean accepted = false;
                    try {
                        if (active()) {
                            action.accept(frame.seq(), frame.data());
                            accepted = true;
                        }
                    } finally {
                        wrote(frame, accepted);
                    }
                }
                var verified = complete();
                if (verified == null) throw new Failure(failure());
                return verified;
            } catch (InterruptedException interrupted) {
                String reason = failure();
                if (reason != null) throw new Failure(reason);
                throw interrupted;
            } finally {
                failed("consumer_closed");
                lock.lock();
                try {
                    writer = null;
                    if (releasing) reservations.remove(this);
                } finally {
                    lock.unlock();
                }
            }
        }

        @Override public void cancel() { failed("cancelled"); }

        @Override public void close() {
            cancel();
            lock.lock();
            try {
                releasing = true;
                if (writer == null) reservations.remove(this);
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
            PrivateInput unclaimed = privateInput;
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
                if (unclaimed != null) unclaimed.close();
                // An executor may reuse the thread once the callback unwinds.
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
