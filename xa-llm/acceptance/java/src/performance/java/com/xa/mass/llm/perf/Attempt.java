package com.xa.mass.llm.perf;

import static com.xa.mass.llm.perf.Workload.*;

final class Attempt {
    final String cid, task, session, model, mode, group;
    final double due;
    final Profile profile;
    final int step;
    double planned, offered, close, start, wire, head, first, last, gap, stop, end, wait, toolWait;
    int http, events, input, bytes, received, buffer;
    boolean interrupt, receipt, handshake;
    String worker, mid, selection, outcome = "blocked", upstream, limiter;
    Attempt(String cid, String task, String session, String model, double due, int step, Profile profile,
            String mode, String group) {
        this.cid = cid;
        this.task = task;
        this.session = session;
        this.model = model;
        this.due = planned = due;
        this.step = step;
        this.profile = profile;
        this.mode = mode;
        this.group = group;
    }

    static Attempt single(String id, String model, double due, String profile, String mode, String group) {
        return new Attempt(id, id, null, model, due, 0, PROFILES.get(profile), mode, group);
    }

    boolean complete() { return "complete".equals(outcome); }
    String classification() {
        if (http == 429) {
            if ("REJECTED".equals(limiter))
                return "gateway_429";
            if ("429".equals(upstream))
                return "runtime_429";
        }

        if (http == 504 || http == 502)
            return outcome + (worker != null ? "_bound" : "_no_binding_observed");
        if (outcome.equals("incomplete"))
            return head != 0 ? "stream_eof" : wire == 0 ? "client_before_write" : "unknown_submission";
        return outcome;
    }
}
