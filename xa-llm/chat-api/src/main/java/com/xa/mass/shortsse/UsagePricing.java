package com.xa.mass.shortsse;

import java.math.BigDecimal;
import java.util.regex.Pattern;
import com.xa.mass.shortsse.CallObserver.Outcome;
import com.xa.mass.shortsse.CallObserver.Tokens;

/** USD per million in the directory. Integer trillionths of USD on a call. */
public final class UsagePricing {
    private UsagePricing() {}
    private static final Pattern RATE = Pattern.compile("(0|[1-9][0-9]{0,11})(\\.[0-9]{1,6})?");

    public record Rates(String input, String output, String cacheRead, String cacheWrite) {
        public Rates {
            input = rate(input);
            output = rate(output);
            if (cacheRead != null) cacheRead = rate(cacheRead);
            if (cacheWrite != null) cacheWrite = rate(cacheWrite);
        }

        private static String rate(String text) {
            if (text == null || !RATE.matcher(text).matches()) throw new IllegalArgumentException("Invalid rate");
            return new BigDecimal(text).setScale(6).toPlainString();
        }
    }

    public record Price(long revision, Rates rates) {}
    static final Price NONE = new Price(0, null);
    public enum Status { priced, estimated, unpriced, incomplete, not_applicable }

    record Value(Status status, Long amount, Long input, Long output, Long read, Long write) {
        Value(Status status) { this(status, null, null, null, null, null); }
    }

    static String usd(Long amount) {
        return amount == null ? null : BigDecimal.valueOf(amount, 12).stripTrailingZeros().toPlainString();
    }

    private static Long part(Long count, String rate) {
        if (count == null) return null;
        if (count == 0) return 0L;
        return Math.multiplyExact(count, new BigDecimal(rate).unscaledValue().longValueExact());
    }

    static Value value(Outcome result, Tokens t, Price price) {
        boolean success = result == Outcome.completed;
        boolean missing = t.input() == null || t.output() == null;
        if (!success && t.input() == null && t.output() == null && t.cacheRead() == null && t.cacheCreation() == null)
            return new Value(Status.not_applicable);
        if (success && missing) return new Value(Status.incomplete);
        Rates r = price.rates();
        if (r == null) return new Value(Status.unpriced);
        if ((r.cacheRead == null && t.cacheRead() != null && t.cacheRead() > 0)
                || (r.cacheWrite == null && t.cacheCreation() != null && t.cacheCreation() > 0))
            return new Value(Status.incomplete);
        try {
            Long input = part(t.input(), r.input), output = part(t.output(), r.output);
            Long read = part(t.cacheRead(), r.cacheRead), write = part(t.cacheCreation(), r.cacheWrite);
            long total = 0;
            for (var n : new Long[]{input, output, read, write})
                if (n != null) total = Math.addExact(total, n);
            return new Value(missing || t.cacheRead() == null || t.cacheCreation() == null
                    ? Status.estimated : Status.priced, total, input, output, read, write);
        } catch (ArithmeticException overflow) {
            return new Value(Status.incomplete);
        }
    }
}
