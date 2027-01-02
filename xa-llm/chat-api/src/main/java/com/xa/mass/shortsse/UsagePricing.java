package com.xa.mass.shortsse;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;
import com.xa.mass.worker.javase.Consumption.Terms;
import java.util.regex.Pattern;
import com.xa.mass.shortsse.CallObserver.Outcome;
import com.xa.mass.shortsse.CallObserver.Tokens;

/** The models.dev price is quoted in USD. Its number directly names the point tariff per million Tokens. */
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

    public record Price(long revision, Rates rates, @JsonInclude(JsonInclude.Include.NON_NULL) Boolean conditional, String currency) {
        Price(long revision, Rates rates) { this(revision, rates, null); }
        Price(long revision, Rates rates, Boolean conditional) { this(revision, rates, conditional, "USD"); }
    }
    static final Price NONE = new Price(0, null);
    public enum Status { priced, estimated, unpriced, incomplete, not_applicable }
    public enum ConsumptionStatus { priced, estimated, free, unpriced, incomplete, not_applicable, legacy }

    /** Amount is an exact integer in 10^-16 points. Missing admission is distinct from legacy data. */
    record Charge(ConsumptionStatus status, BigDecimal amount) {}

    static Charge charge(Value standard, Terms terms) {
        if (terms == null || standard.status == Status.not_applicable)
            return new Charge(ConsumptionStatus.not_applicable, null);
        if (terms.multiplierUnits() == 0) return new Charge(ConsumptionStatus.free, BigDecimal.ZERO);
        var amount = standard.amount == null ? null :
                BigDecimal.valueOf(standard.amount).multiply(BigDecimal.valueOf(terms.multiplierUnits()));
        return new Charge(ConsumptionStatus.valueOf(standard.status.name()), amount);
    }

    record Decision(Value standard, Charge consumption, String status, BigDecimal debit) {}

    static Decision decision(CallObserver.Finished call, Price price, Terms terms, boolean admitted) {
        boolean delivered = call.submitted() && call.outcome()==Outcome.completed && call.receiptVerified()
                && call.terminalWritten() && !call.writeFailed() && (!Boolean.TRUE.equals(call.streaming()) || call.nativeStop());
        // A message_start output count is provisional for every streamed delivery.
        var value = "invalid_usage".equals(call.reason()) || "unsupported_cache_tariff".equals(call.reason())
                ? Value.incomplete(call.reason())
                : value(call.outcome(), call.tokens(), price, call.outcome()==Outcome.completed
                        && Boolean.TRUE.equals(call.streaming()) && !Boolean.TRUE.equals(call.finalOutput()));
        var cost=charge(value,terms);
        boolean needsMeter = delivered && admitted && terms!=null && terms.chargeCredits()
                && terms.multiplierUnits()!=0 && !free(price);
        String status;
        if (terms==null || !call.submitted() || terms.chargeCredits() && !admitted) status="not_admitted";
        else if (!terms.chargeCredits()) status="observation_only";
        else if (!delivered) status="not_completed";
        else if (!needsMeter) status="free";
        else if (cost.amount()==null) status="unbillable";
        else status=cost.amount().signum()==0 ? "free" : "charged";
        return new Decision(value,cost,status,status.equals("charged") ? cost.amount() : BigDecimal.ZERO);
    }

    static boolean free(Price price) {
        var r=price.rates();
        return r!=null && r.input.equals("0.000000") && r.output.equals("0.000000")
                && "0.000000".equals(r.cacheRead) && "0.000000".equals(r.cacheWrite);
    }

    record Value(Status status, Long amount, Long input, Long output, Long read, Long write, String reason) {
        Value(Status status) { this(status, null, null, null, null, null, null); }
        static Value incomplete(String reason) {
            return new Value(Status.incomplete, null, null, null, null, null, reason);
        }
    }

    static String usd(Long amount) {
        return amount == null ? null : BigDecimal.valueOf(amount, 12).stripTrailingZeros().toPlainString();
    }

    static String usd(BigDecimal units, int scale) {
        return units == null ? null : units.movePointLeft(scale).stripTrailingZeros().toPlainString();
    }

    private static Long part(Long count, String rate) {
        if (count == null) return null;
        if (count == 0) return 0L;
        return Math.multiplyExact(count, new BigDecimal(rate).unscaledValue().longValueExact());
    }

    static Value value(Outcome result, Tokens t, Price price) {
        return value(result,t,price,false);
    }

    private static Value value(Outcome result, Tokens t, Price price, boolean missingFinal) {
        boolean success = result == Outcome.completed;
        boolean missing = t.input() == null || t.output() == null;
        if (!success && t.input() == null && t.output() == null && t.cacheRead() == null && t.cacheCreation() == null)
            return new Value(Status.not_applicable);
        if (success && t.input()==null) return Value.incomplete("missing_input_tokens");
        if (success && t.output()==null) return Value.incomplete("missing_output_tokens");
        if (missingFinal) return Value.incomplete("missing_final_usage");
        Rates r = price.rates();
        if (r == null) return new Value(Status.unpriced);
        if (r.cacheRead == null && t.cacheRead() != null && t.cacheRead() > 0)
            return Value.incomplete("missing_cache_read_price");
        if (r.cacheWrite == null && t.cacheCreation() != null && t.cacheCreation() > 0)
            return Value.incomplete("missing_cache_write_price");
        try {
            Long input = part(t.input(), r.input), output = part(t.output(), r.output);
            Long read = part(t.cacheRead(), r.cacheRead), write = part(t.cacheCreation(), r.cacheWrite);
            long total = 0;
            for (var n : new Long[]{input, output, read, write})
                if (n != null) total = Math.addExact(total, n);
            return new Value(missing || t.cacheRead() == null || t.cacheCreation() == null
                    ? Status.estimated : Status.priced, total, input, output, read, write, null);
        } catch (ArithmeticException overflow) {
            return Value.incomplete("amount_overflow");
        }
    }
}
