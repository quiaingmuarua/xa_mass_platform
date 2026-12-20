package com.xa.mass.llm.perf;

import com.google.gson.*;
import java.util.*;
import java.util.concurrent.*;
import static com.xa.mass.llm.perf.Data.*;
import static com.xa.mass.llm.perf.Workload.*;
import static com.xa.mass.llm.perf.Transport.Target;

/** Admission is per shard and spans the entire task, including all dependencies and tool waits. */
final class Generator implements AutoCloseable {
    private final Transport http;
    private final List<Target> users;
    private final Map<String, List<Target>> direct;
    private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
    private record Prior(JsonObject answer, double end) {}
    private record Previous(String task, CompletableFuture<Prior> result) {}
    private final Queue<Throwable> errors = new ConcurrentLinkedQueue<>();
    private SdkControl sdk;
    Generator(Transport http, List<Target> users, Map<String, List<Target>> direct) {
        this.http = http;
        this.users = users;
        this.direct = direct;
    }

    private Target target(boolean bypass, String model, int shard, int pos) {
        var targets = bypass ? direct.get(model) : users;
        return targets.get((bypass ? pos : shard) % targets.size());
    }

    static String refusal(double lag, boolean available) {
        return lag > .100 ? "late" : !available ? "refused" : null;
    }

    static void fail(Attempt r, String outcome) {
        r.outcome = outcome;
        r.start = r.end = now();
    }

    private void single(Attempt row, Target target, String name, boolean control, boolean bounded)
            throws Exception {
        row.start = now();
        if (bounded && row.start - row.planned > .1) {
            fail(row, "late");
            return;
        }

        var bytes = payload(row.cid, row.model, name, row.mode);
        if (control)
            sdk.send(row, bytes);
        else
            http.send(target, row, bytes, Double.POSITIVE_INFINITY);
    }

    private Prior execute(Job job, Position p, List<Attempt> calls, Previous previous, boolean bypass)
            throws Exception {
        var first = calls.getFirst();
        if (!job.multi()) {
            single(first, target(bypass, first.model, p.shard(), p.index() / (users.size() == 1 ? 2 : 1)), SHORT,
                    false, true);
            return null;
        }

        double due = first.due, deadline = due + d(SPEC, "taskDeadline") / job.speed(), planned = due;
        var transcript = new JsonArray();
        if (previous != null) {
            Prior prior;
            try {
                prior = previous.result.get(Math.max(0, (long) ((deadline - now()) * 1e9)), TimeUnit.NANOSECONDS);
            } catch (TimeoutException e) {
                return null;
            }
            if (prior == null)
                return null;
            transcript.add(initial(previous.task, 0));
            history(transcript, prior.answer);
            first.wait = Math.max(0, prior.end - due);
        }

        transcript.add(initial(p.id(), p.kind()));
        for (var row : calls) {
            if (planned >= deadline) {
                until(deadline);
                return null;
            }
            until(planned);
            if (now() >= deadline)
                return null;
            byte[] bytes = request(row.cid, row.model, transcript, row.profile);
            row.start = now();
            row.planned = planned;
            JsonObject block =
                    http.send(target(bypass, row.model, p.shard(), p.index() + row.step), row, bytes, deadline);
            if (block == null)
                return null;
            if (!row.profile.tools())
                return new Prior(block, row.end);
            history(transcript, block);
            row.toolWait = toolWait(row.cid, job.speed());
            planned = row.end + row.toolWait;
        }

        throw new Failure("unfinished_task");
    }

    private static <T> T await(Future<T> task, double deadline) throws Exception {
        return task.get(Math.max(0, (long) ((deadline - now()) * 1e9)), TimeUnit.NANOSECONDS);
    }

    List<Attempt> run(Job job, double start, int cap, boolean bypass, boolean interrupt) throws Exception {
        double drain = start + job.seconds() + 2 * job.guard() + job.recovery() + 90;
        List<List<Position>> plan = new ArrayList<>();
        for (int i = 0; i < job.shards(); i++)
            plan.add(new ArrayList<>());
        for (var p : job.plan(users.size() == 1))
            plan.get(p.shard()).add(p);
        List<Future<List<Attempt>>> results = new ArrayList<>();
        for (var shard : plan)
            results.add(pool.submit(() -> {
                var available = new Semaphore(cap);
                var pending = new HashMap<Integer, Previous>();
                var rows = new ArrayList<Attempt>();
                for (var p : shard) {
                    double due = start + p.due();
                    until(due);
                    var prior = p.parent() < 0 ? null : Objects.requireNonNull(pending.remove(p.parent()));
                    String key = prior == null ? p.id() : prior.task + "/" + p.id();
                    String session = job.multi() ? (prior == null ? p.id() : prior.task) : null;
                    String model = users.size() > 1 || p.index() % 2 == 0 ? A : B;
                    var group = new ArrayList<Attempt>();
                    for (int step = 0; step < rounds(p.kind()); step++) {
                        String id = job.multi() ? key + "." + p.kind() + "." + step + "." + job.speed() : p.id();
                        var profile = job.multi() ? profile(id) : PROFILES.get(SHORT);
                        group.add(new Attempt(id, p.id(), session, model, due, step, profile, "normal", model));
                    }
                    rows.addAll(group);
                    group.getLast().interrupt = interrupt && p.due() == job.guard();
                    var future = new CompletableFuture<Prior>();
                    if (p.kind() == 0 && prior == null)
                        pending.put(p.index(), new Previous(p.id(), future));
                    group.getFirst().offered = now();
                    double lag = group.getFirst().offered - due;
                    boolean acquired = lag <= .100 && available.tryAcquire();
                    if (!acquired) {
                        fail(group.getFirst(), refusal(lag, false));
                        future.complete(null);
                    } else
                        pool.execute(() -> {
                            try {
                                future.complete(execute(job, p, group, prior, bypass));
                            } catch (Throwable e) {
                                errors.add(e);
                                future.complete(null);
                            } finally {
                                available.release();
                            }
                        });
                }
                check(available.tryAcquire(cap, Math.max(0, (long) ((drain - now()) * 1e9)), TimeUnit.NANOSECONDS),
                        "drain_timeout");
                return rows;
            }));
        var rows = new ArrayList<Attempt>();
        for (var task : results)
            rows.addAll(await(task, drain));
        check(errors.isEmpty(), "load_error");
        return rows;
    }

    record Load(String group, String model, String profile, int clients, double rate, String mode, int offset,
            boolean once) {
        static Load closed(int n, String name) {
            return new Load("normal", A, name, n, 0, "normal", 0, false);
        }

        static Load paced(double rate, String model, String name) {
            return new Load(model, model, name, 0, rate, "normal", 0, false);
        }

        static Load one(int n, String model, String name) {
            return new Load(model, model, name, n, 0, "normal", 0, true);
        }
    }

    private final class Shard {
        final int index;
        final ReplayRandom rng;
        final List<Attempt> rows = new ArrayList<>();
        final Semaphore available = new Semaphore(32);
        Shard(int i) {
            index = i;
            rng = new ReplayRandom(SEED + i);
        }

        synchronized Attempt offer(String nonce, Load l, double due) {
            String name = l.profile.equals("mix") ? mix(rng) : l.profile;
            String id = nonce + index + HexFormat.of().toHexDigits(rows.size()).substring(1);
            Attempt r = Attempt.single(id, l.model, due, name, l.mode, l.group);
            r.offered = now();
            rows.add(r);
            if (!available.tryAcquire()) {
                fail(r, "refused");
                return null;
            }
            return r;
        }

        void dispatch(Attempt r, Load l, boolean bypass, boolean control) {
            try {
                String name = l.profile.equals("mix") ? PROFILES.entrySet()
                                                                .stream()
                                                                .filter(e -> e.getValue() == r.profile)
                                                                .findFirst()
                                                                .orElseThrow()
                                                                .getKey()
                                                      : l.profile;
                single(r, target(bypass, r.model, index, 0), name, control, false);
            } catch (Throwable t) {
                errors.add(t);
            } finally {
                available.release();
            }
        }
    }

    List<Attempt> baseline(List<Load> loads, double start, double end, String nonce, boolean bypass,
            boolean control) throws Exception {
        if (control && sdk == null)
            sdk = new SdkControl(http, users.getFirst());
        List<Future<?>> schedules = new ArrayList<>();
        var shards = new ArrayList<Shard>();
        for (int i = 0; i < 4; i++) {
            var shard = new Shard(i);
            shards.add(shard);
            for (var l : loads) {
                if (l.rate > 0)
                    schedules.add(pool.submit(() -> {
                        for (int n = shard.index; start + n / l.rate < end; n += 4) {
                            double due = start + n / l.rate;
                            until(due);
                            var r = shard.offer(nonce, l, due);
                            if (r != null)
                                pool.execute(() -> shard.dispatch(r, l, bypass, control));
                        }
                        return null;
                    }));
                else
                    for (int s = i; s < l.clients; s += 4) {
                        double due = start + l.offset + .001 * s;
                        schedules.add(pool.submit(() -> {
                            until(due);
                            while (now() < end && errors.isEmpty()) {
                                var r = shard.offer(nonce, l, now());
                                if (r != null)
                                    shard.dispatch(r, l, bypass, control);
                                else
                                    Thread.sleep(20);
                                if (l.once)
                                    break;
                            }
                            return null;
                        }));
                    }
            }
        }

        for (var s : schedules)
            await(s, end + 90);
        var result = new ArrayList<Attempt>();
        for (var shard : shards) {
            check(shard.available.tryAcquire(
                          32, Math.max(0, (long) ((end + 90 - now()) * 1e9)), TimeUnit.NANOSECONDS),
                    "baseline_drain");
            result.addAll(shard.rows);
        }

        check(errors.isEmpty(), "baseline_error");
        return result;
    }

    public void close() {
        pool.shutdownNow();
        if (sdk != null)
            sdk.close();
    }
}
