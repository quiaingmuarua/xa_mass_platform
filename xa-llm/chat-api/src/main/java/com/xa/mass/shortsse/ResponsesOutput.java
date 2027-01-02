package com.xa.mass.shortsse;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.concurrent.atomic.AtomicLong;
import tools.jackson.databind.ObjectMapper;

/** Charge the current record and the entire suffix starting at the first executable item. */
final class ResponsesOutput extends InferenceResponse {
    static final int PER_CALL = 4 * 1024 * 1024;

    static final class Budget {
        private final long limit;
        private final AtomicLong used = new AtomicLong();
        Budget(long limit) { this.limit = limit; }
        long used() { return used.get(); }

        void reserve(int n) {
            long before;
            do {
                before = used.get();
                if (n > limit - before) throw invalid("sse_limit");
            } while (!used.compareAndSet(before, before + n));
        }
    }

    private final Budget budget;
    private final ResponsesEvents events = new ResponsesEvents();
    private final ArrayDeque<byte[]> pending = new ArrayDeque<>();
    private int charged;
    private boolean bufferedText;

    ResponsesOutput(HttpServletResponse response, ObjectMapper mapper, Budget budget) {
        super(response, mapper, true);
        this.budget = budget;
    }

    @Override void charge(int bytes) {
        if (bytes > PER_CALL - charged) throw invalid("sse_limit");
        budget.reserve(bytes);
        charged += bytes;
    }

    @Override void event(String raw) throws IOException {
        var event = payload(raw);
        if (event == null) {
            if (!events.hold) release();
            else {
                int bytes = raw.getBytes(StandardCharsets.UTF_8).length + 1;
                budget.used.addAndGet(-bytes);
                charged -= bytes;
            }
            return;
        }
        events.accept(event);
        var type = event.path("type").asString();
        if (events.completed || events.failed) {
            if (observation != null) observation.responses(event.path("response"), events.completed);
            if (events.failed) {
                if (observation != null) observation.fail(CallObserver.Outcome.upstream_error,
                        "response.incomplete".equals(type) ? "response_incomplete" : "upstream_event");
                throw invalid("upstream_event");
            }
        }
        boolean text = "response.output_text.delta".equals(type) && !event.path("delta").asString("").isEmpty();
        if (events.hold) {
            pending.add((raw + "\n").getBytes(StandardCharsets.UTF_8));
            bufferedText |= text;
        } else {
            if (!response.isCommitted()) response.setContentType("text/event-stream");
            send(raw + "\n");
            if (text && observation != null) observation.flushedText();
            release();
        }
    }

    @Override boolean finish(boolean streaming) throws IOException {
        if (!streaming || !events.completed) throw invalid("sse_missing_stop");
        // All of the held tail is now deliverable. Avoid a servlet flush for each argument delta.
        while (!pending.isEmpty()) send(pending.remove(), pending.isEmpty());
        if (bufferedText && observation != null) observation.flushedText();
        return true;
    }

    @Override void release() {
        pending.clear();
        budget.used.addAndGet(-charged);
        charged = 0;
    }
}
