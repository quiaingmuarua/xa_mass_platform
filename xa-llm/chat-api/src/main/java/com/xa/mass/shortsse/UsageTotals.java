package com.xa.mass.shortsse;

import java.util.EnumMap;
import java.util.Map;
import com.xa.mass.shortsse.CallObserver.Finished;
import com.xa.mass.shortsse.CallObserver.Outcome;

/** One short critical section per dimension. No map, queue or HTTP work under this monitor. */
final class UsageTotals {
    private static final Outcome[] OUTCOMES = Outcome.values();
    private final long[] results = new long[OUTCOMES.length];
    // Each native field has an independent denominator. Keep incomplete observations separate.
    private final long[] usage = new long[16];
    private long started, finished, active, peak, admitted, submitted, bound, upstream, verified, terminal;
    private long afterSubmit, elapsed, firstText, textSamples, independent, initial, reused, borrowed;
    private long unattributed, tokenOverflows;

    synchronized void start() {
        started++;
        peak = Math.max(peak, ++active);
    }

    synchronized void finish(Finished call, boolean allModels, boolean missingModel) {
        if (allModels) active--;
        if (missingModel) unattributed++;
        finished++;
        results[call.outcome().ordinal()]++;
        if (call.messageId() != null) admitted++;
        if (call.submitted()) submitted++;
        if (call.workerId() != null) bound++;
        if (call.upstreamStatus() != null) upstream++;
        if (call.receiptVerified()) verified++;
        if (call.terminalWritten()) terminal++;
        if (call.outcome() == Outcome.completed && call.firstTextNanos() != null) {
            textSamples++;
            firstText += call.firstTextNanos();
        }
        boolean complete = call.outcome() == Outcome.completed;
        if (complete) {
            if (call.submitted()) afterSubmit++;
            elapsed += call.durationNanos();
        }
        switch (call.selection()) {
            case "independent" -> independent++;
            case "initial" -> initial++;
            case "reused" -> reused++;
            case "borrowed" -> borrowed++;
            case null, default -> {}
        }
        int offset = complete ? 0 : 8;
        var t = call.tokens();
        add(offset, t.input());
        add(offset + 2, t.output());
        add(offset + 4, t.cacheRead());
        add(offset + 6, t.cacheCreation());
    }

    private void add(int i, Long amount) {
        if (amount == null) return;
        if (amount > 9_007_199_254_740_991L - usage[i]) {
            tokenOverflows++;
            return;
        }
        usage[i] += amount;
        usage[i + 1]++;
    }

    public record TokenCount(long total, long samples) {}
    public record TokenCounts(TokenCount input, TokenCount output, TokenCount cacheRead, TokenCount cacheCreation) {}
    public record UsageSummary(Long started, long finished, Long active, Long peak, long admitted, long submitted,
            long bound, long upstream, long verified, long terminal, Map<Outcome, Long> outcomes,
            long independent, long initial, long reused, long borrowed, long unattributed, long tokenOverflows,
            Double successRate, Double admissionRate, Double submittedCompletionRate, Double averageMs,
            Double averageFirstTextMs, long firstTextSamples, TokenCounts tokens, TokenCounts partialTokens) {}

    private TokenCount count(int index) { return new TokenCount(usage[index], usage[index + 1]); }

    private TokenCounts counts(int start) {
        return new TokenCounts(count(start), count(start + 2), count(start + 4), count(start + 6));
    }

    private static Double ratio(double amount, long samples) { return samples == 0 ? null : amount / samples; }

    synchronized UsageSummary snapshot(boolean allModels) {
        var outcomes = new EnumMap<Outcome, Long>(Outcome.class);
        for (var key : OUTCOMES) outcomes.put(key, results[key.ordinal()]);
        long completed = outcomes.get(Outcome.completed);
        return new UsageSummary(allModels ? started : null, finished, allModels ? active : null, allModels ? peak : null,
                admitted, submitted, bound, upstream, verified, terminal, Map.copyOf(outcomes),
                independent, initial, reused, borrowed, unattributed, tokenOverflows, ratio(completed, finished),
                ratio(admitted, finished), ratio(afterSubmit, submitted), ratio(elapsed / 1e6, completed),
                ratio(firstText / 1e6, textSamples), textSamples, counts(0), counts(8));
    }
}
