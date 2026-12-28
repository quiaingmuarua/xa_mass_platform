package com.xa.mass.shortsse;

import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** One instance per Runtime. Dimension slots are never recycled. Only history is lossy. */
final class InMemoryCallObserver implements CallObserver {
    static final int USERS = 4096, MODELS = 1024, PAIRS = 16384;
    static final int PERSONAL = 100, GLOBAL = 1000, ALL_PERSONAL = 10000;

    final long startedAt = System.currentTimeMillis();
    final UUID instance = UUID.randomUUID();
    private final ConcurrentHashMap<String, Account> users = new ConcurrentHashMap<>();
    private int pairs;
    private volatile boolean userLimit;
    // Only authenticated directory IDs, one reference per additional active account.
    // Reaching the reporting cap must not close enrollment for unrelated accounts.
    private final java.util.Set<String> overflowUsers = ConcurrentHashMap.newKeySet();
    private final AtomicLong missedUsers = new AtomicLong();
    private final AtomicLong missedPairs = new AtomicLong();
    private final Account global = new Account();

    private static final class Account {
        final UsageTotals total = new UsageTotals();
        final ConcurrentHashMap<String, UsageTotals> models = new ConcurrentHashMap<>();
        final ArrayDeque<Entry> history = new ArrayDeque<>();
        volatile boolean modelLimit;
        long completed; // guarded by history lock, also the private pagination sequence
    }

    record Entry(long sequence, long personalSequence, Finished call) {}
    record History(List<Entry> entries, long evicted) {}
    private final LinkedHashMap<Long, Entry> personal = new LinkedHashMap<>();

    // Registration precedes delivery. Accounts outlive recent samples and uncommitted writer batches.
    void checkFirstJoin(String user) {
        if (users.containsKey(user) || overflowUsers.contains(user)) throw new com.xa.mass.server.error.ServerException(
                com.xa.mass.server.error.ServerErrorCode.EXISTING_USAGE, "usage.checkFirstJoin", null, null);
    }

    @Override public void onStarted(String userId, long timestamp) {
        global.total.start();
        Account account = users.get(userId);
        if (account == null && !userLimit) account = register(userId);
        if (account != null) account.total.start();
        else {
            overflowUsers.add(userId);
            missedUsers.incrementAndGet();
        }
    }

    private synchronized Account register(String userId) {
        Account account = users.get(userId);
        if (account != null) return account;
        if (users.size() >= USERS) {
            userLimit = true;
            return null;
        }
        account = new Account();
        users.put(userId, account);
        return account;
    }

    private synchronized UsageTotals allocate(Account account, String model) {
        var existing = account.models.get(model);
        if (existing != null) return existing;
        if (account == global ? global.models.size() >= MODELS : pairs >= PAIRS) {
            account.modelLimit = true;
            return null;
        }
        if (account != global) pairs++;
        var totals = new UsageTotals();
        account.models.put(model, totals);
        return totals;
    }

    private void accumulate(Account account, Finished call) {
        UsageTotals byModel = null;
        if (call.model() != null) {
            byModel = account.models.get(call.model());
            if (byModel == null && !account.modelLimit) byModel = allocate(account, call.model());
            if (byModel == null && account != global) missedPairs.incrementAndGet();
        }
        account.total.finish(call, true, byModel == null);
        if (byModel != null) byModel.finish(call, false, false);
    }

    @Override public void onFinished(Finished call) {
        var account = users.get(call.userId());
        accumulate(global, call);
        if (account != null) accumulate(account, call);
        synchronized (personal) {
            var entry = new Entry(++global.completed, account == null ? 0 : ++account.completed, call);
            global.history.addLast(entry);
            if (global.history.size() > GLOBAL) global.history.removeFirst();
            if (account == null) return;
            account.history.addLast(entry);
            personal.put(entry.sequence(), entry);
            if (account.history.size() > PERSONAL) personal.remove(account.history.removeFirst().sequence());
            if (personal.size() > ALL_PERSONAL) {
                var oldest = personal.pollFirstEntry().getValue();
                users.get(oldest.call().userId()).history.removeFirst();
            }
        }
    }

    History history(String user) {
        var account = user == null ? global : users.get(user);
        if (account == null) return new History(List.of(), 0);
        synchronized (personal) {
            return new History(List.copyOf(account.history), account.completed - account.history.size());
        }
    }

    public record UsageCoverage(boolean missingUser, boolean modelLimit, long missedUsers, long missedPairs) {}

    UsageCoverage coverage(String user) {
        if (user == null) return new UsageCoverage(false, global.modelLimit, missedUsers.get(), missedPairs.get());
        var account = users.get(user);
        return new UsageCoverage(account == null && userLimit, account != null && account.modelLimit, 0, 0);
    }

    UsageTotals.UsageSummary summary(String user, String model) {
        var account = user == null ? global : users.get(user);
        var totals = account == null ? null : model == null ? account.total : account.models.get(model);
        return totals == null ? null : totals.snapshot(model == null);
    }

    List<String> userIds(String model, String after, int limit) {
        return users.entrySet().stream().filter(e -> model == null || e.getValue().models.containsKey(model))
                .map(java.util.Map.Entry::getKey).filter(id -> id.compareTo(after) > 0).sorted().limit(limit).toList();
    }
}
