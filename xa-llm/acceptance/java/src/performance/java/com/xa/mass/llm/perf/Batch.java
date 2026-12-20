package com.xa.mass.llm.perf;

import com.google.gson.*;
import java.util.*;
import java.util.regex.*;
import static com.xa.mass.llm.perf.Data.*;
import static com.xa.mass.llm.perf.Workload.*;

/** Independent evidence join. Ingress observations can explain a loss but never repair one. */
final class Batch {
    static final Pattern RECEIPT = Pattern.compile(
            "Messages verified messageId=([^ ]+) model=([^ ]+) workerId=([^ ]+) upstreamStatus=(\\d+)");
    record Receipt(String model, String worker, int status) {}
    final List<Attempt> rows;
    final Map<String, OriginServer.Observation> calls;
    final double base, start, end;
    final boolean direct;
    final JsonObject proof = obj();
    final List<List<Attempt>> groups = new ArrayList<>();
    List<JsonObject> sessions;
    Batch(List<Attempt> rows, Map<String, OriginServer.Observation> calls, double base, double warm,
            double seconds, boolean direct) {
        this.rows = rows;
        this.calls = calls;
        // The scored window cannot recover the generator's exact clock by subtracting warm.
        this.base = base;
        start = base + warm;
        end = start + seconds;
        this.direct = direct;
        for (var r : rows) {
            if (r.step == 0)
                groups.add(new ArrayList<>(1));
            var group = groups.getLast();
            check(r.step == group.size()
                            && (r.step == 0
                                    || group.getFirst().task.equals(r.task)
                                            && (group.getLast().complete() || r.outcome.equals("blocked"))),
                    "continuation");
            group.add(r);
        }
    }

    void verifyPlan(Job job) {
        Map<String, List<Attempt>> index = new HashMap<>();
        for (var g : groups)
            check(index.put(g.getFirst().task, g) == null, "duplicate_task");
        Map<Integer, String> prior = new HashMap<>();
        int position = 0;
        for (var p : job.plan()) {
            var group = index.remove(p.id());
            String session = p.parent() < 0 ? p.id() : prior.remove(p.parent());
            if (p.kind() == 0 && p.parent() < 0)
                prior.put(p.index(), session);
            check(group != null && group.size() == rounds(p.kind()) && session != null, "missing_position");
            for (var r : group) {
                String cid = job.multi() ? (p.parent() < 0 ? "" : session + "/") + p.id() + "." + p.kind() + "."
                                + r.step + "." + job.speed()
                                         : p.id();
                double expected = base + p.due();
                String mismatch = !cid.equals(r.cid) ? "wrong_request_id"
                        : r.due != expected ? "wrong_due"
                        : !Objects.equals(r.session, job.multi() ? session : null) ? "wrong_session" : null;
                if (mismatch != null) {
                    proof.addProperty("position", position);
                    proof.addProperty("step", r.step);
                    double delta = (r.due - expected) * 1e9;
                    if (Double.isFinite(delta))
                        proof.addProperty("dueDeltaNs", delta);
                    throw new Failure(mismatch);
                }
            }
            position++;
        }

        check(index.isEmpty(), "unplanned_position");
    }

    static Map<String, Receipt> receipts(String text) {
        var out = new HashMap<String, Receipt>();
        var m = RECEIPT.matcher(text);
        while (m.find())
            check(out.put(m.group(1), new Receipt(m.group(2), m.group(3), Integer.parseInt(m.group(4)))) == null,
                    "duplicate_receipt");
        return out;
    }

    static Map<String, String[]> ingress(String text) {
        var out = new HashMap<String, String[]>();
        text.lines().filter(s -> !s.isBlank()).forEach(s -> {
            String[] f = s.split(" ");
            if (!f[0].equals("-"))
                check((f.length == 4 || f.length == 6) && out.put(f[0], f) == null, "duplicate_ingress");
        });
        return out;
    }

    void reconcile(World world, String log, String access) {
        sessions = World.sessions(log);
        var verified = receipts(log);
        var probe = ingress(access);
        var seen = new HashSet<String>();
        int submitted = 0, completed = 0, mids = 0;
        Map<String, Integer> paths = new TreeMap<>(), upstream = new TreeMap<>();
        var busy = new HashMap<String, List<OriginServer.Observation>>();
        for (var row : rows) {
            check(seen.add(row.cid), "duplicate_call");
            var fields = probe.remove(row.cid);
            if (fields != null) {
                row.upstream = fields[2];
                row.limiter = fields[3];
                if (fields.length == 6) {
                    row.mid = correlate(row, fields[4], row.mid);
                    row.worker = correlate(row, fields[5], row.worker);
                }
            }
            if (!direct && world.plan.candidates() != null && row.http != 0) {
                check(fields != null && row.http == Integer.parseInt(fields[1]), "missing_ingress");
                check(!(row.http >= 300 && row.http < 400 || Set.of(400, 401, 403, 404, 413).contains(row.http)),
                        "unexpected_admission");
            }
            var worker = world.workers.get(row.worker);
            if (row.worker != null)
                check(worker != null && worker.models().contains(row.model), "unqualified_worker");
            if (row.mid != null) {
                mids++;
                check(world.messages.add(row.mid), "duplicate_message");
                Receipt receipt = verified.remove(row.mid);
                if (receipt != null) {
                    check(receipt.equals(new Receipt(row.model, row.worker, 200)), "wrong_binding");
                    row.receipt = true;
                }
            }
            var origin = calls.get(row.cid);
            if (origin != null) {
                submitted++;
                count(upstream, origin.outcome);
                var supply = world.topology.get(origin.provider);
                check(!origin.outcome.equals("failed") && supply != null && row.model.equals(origin.model)
                                && supply.models().contains(row.model),
                        "origin_mismatch");
                if (!direct) {
                    check(origin.concurrent <= supply.seats(), "over_capacity");
                    if (worker != null) {
                        check(worker.provider().equals(origin.provider), "wrong_provider");
                        busy.computeIfAbsent(row.worker, x -> new ArrayList<>()).add(origin);
                    }
                }
                check(row.input == origin.input
                                && (row.profile.input() == 0
                                        || Math.abs(row.profile.input() * 1024 - row.input) <= 32),
                        "origin_size");
            }
            if (row.complete()) {
                check(origin != null && origin.outcome.equals("complete") && origin.events == row.events
                                && origin.deltas == row.profile.count() && row.first != 0 && row.stop != 0,
                        "missing_origin_or_terminal");
                if (!direct) {
                    check(row.receipt && worker != null, "missing_receipt");
                    if (world.plan.mixed())
                        check(row.session == null
                                        ? "independent".equals(row.selection)
                                        : List.of("initial", "reused", "borrowed").contains(row.selection),
                                "selection");
                    count(paths, worker.local() ? "local" : "remote");
                }
                completed++;
            }
        }

        check(probe.isEmpty() && verified.isEmpty() && submitted == calls.size(), "unmatched_evidence");
        for (var calls : busy.values()) {
            calls.sort(Comparator.comparingDouble(c -> c.at));
            for (int i = 1; i < calls.size(); i++)
                check(calls.get(i).at >= calls.get(i - 1).end, "overlapping_worker");
        }

        proof.addProperty("offered", rows.size());
        proof.addProperty("taskCount", groups.size());
        proof.addProperty("withMessage", mids);
        proof.addProperty("provider", submitted);
        proof.addProperty("receipts", rows.stream().filter(r -> r.receipt).count());
        proof.addProperty("complete", completed);
        proof.add("upstream", JSON.toJsonTree(upstream));
        proof.add("errors", obj());
        proof.add("paths", JSON.toJsonTree(paths));
    }

    static String correlate(Attempt r, String fromLog, String fromClient) {
        if ("-".equals(fromLog))
            return fromClient;
        check(fromClient == null || fromLog.equals(fromClient), "conflicting_headers");
        return fromClient == null && !r.complete() ? fromLog : fromClient;
    }
}
