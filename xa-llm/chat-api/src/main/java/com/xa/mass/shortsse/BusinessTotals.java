package com.xa.mass.shortsse;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;

import static com.xa.mass.shortsse.UsagePricing.usd;
import static com.xa.mass.shortsse.BusinessTotals.Field.*;

/** Additive measures from both projections. Compare the unrounded amounts and
 * sample counts before any display formatting, ranking or page selection. */
final class BusinessTotals {
    enum Field {
        requests, completed, failures, interruptions, refused,
        tokens, input, input_samples, output, output_samples, cache_read, cache_read_samples,
        cache_write, cache_write_samples, priced, estimated, unpriced, incomplete, missing_final,
        service_points(12), exact_points(12), estimated_points(12), failed_points(12),
        dollars(12), exact_value(12), estimates(12), consumption(16), valued, free, legacy,
        observed_only, unbillable, debited(16), debit_count, legacy_debit, legacy_meter,
        legacy_value(12), conditional_count, unattributed, anomalies,
        failed_tokens, failed_samples, failed_usd(12), failed_amount(16), failed_valued, failed_actual;
        final int scale;
        Field() { this(0); }
        Field(int scale) { this.scale=scale; }
    }
    private static final Field[] FIELDS=Field.values();
    static final String COLUMNS=String.join(",",Arrays.stream(FIELDS).map(Field::name).toList())+
            ",first_start,last_seq,example_seq";
    static final String ROLLUP=UsageSums.projection(true,COLUMNS.split(","));
    static final String RAW=UsageSums.projection(false,COLUMNS.split(","));
    private final BigDecimal[] values=new BigDecimal[FIELDS.length];
    long last,example;

    static BusinessTotals read(ResultSet rows) throws SQLException {
        var result=new BusinessTotals();
        for (var f:FIELDS) result.values[f.ordinal()]=rows.getBigDecimal(f.name());
        result.last=rows.getLong("last_seq");
        result.example=rows.getLong("example_seq");
        return result;
    }

    void add(BusinessTotals part) {
        for (int i=0;i<values.length;i++) {
            var n=part.values[i];
            if (n!=null) values[i]=values[i]==null ? n : values[i].add(n);
        }
        last=Math.max(last,part.last);
        example=Math.max(example,part.example);
    }

    BigDecimal amount(Field field) { return values[field.ordinal()]; }
    long count(Field field) { return amount(field)==null ? 0 : amount(field).longValueExact(); }
    private String text(Field field) { return usd(amount(field),field.scale); }

    void compare(BusinessTotals part,java.time.LocalDate day,String view,List<UsageReconciliation.Difference> differences) {
        for (var field:FIELDS) {
            var a=amount(field);
            var b=part.amount(field);
            if (a==null ? b!=null : b==null || a.compareTo(b)!=0)
                differences.add(new UsageReconciliation.Difference(day,view,field.name(),text(field),part.text(field)));
        }
    }

    private UsageReconciliation.Portion portion(Field quantity, Field samples) {
        return new UsageReconciliation.Portion(text(quantity),count(samples));
    }

    UsageReconciliation.Totals display() {
        return new UsageReconciliation.Totals(count(requests),count(completed),count(failures),count(interruptions),
                count(refused),text(tokens),portion(input,input_samples),portion(output,output_samples),
                portion(cache_read,cache_read_samples),portion(cache_write,cache_write_samples),
                count(priced),count(estimated),count(unpriced),count(incomplete),count(missing_final),
                text(service_points),text(exact_points),text(estimated_points),text(consumption),count(valued),count(free),
                count(legacy),count(observed_only),count(unbillable),text(debited),count(debit_count),count(legacy_debit),
                count(legacy_meter),text(legacy_value),count(conditional_count),count(unattributed),count(anomalies),
                portion(failed_tokens,failed_samples),text(failed_points),text(failed_amount),count(failed_valued),count(failed_actual),
                text(dollars),text(exact_value),text(estimates),text(failed_usd));
    }
}
