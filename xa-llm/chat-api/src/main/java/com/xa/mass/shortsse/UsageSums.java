package com.xa.mass.shortsse;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.stream.Collectors;

/** Additive measures shared by the ledger, daily projection and exact drill-downs. */
final class UsageSums {
    private static final String SUCCESS = "outcome='completed'";
    // Keep provisional counts in the receipt. They are not successful output samples.
    static final String FINAL_OUTPUT = "(streaming IS NOT TRUE OR final_output IS NOT FALSE)";
    private static final String OUTPUT = "CASE WHEN outcome<>'completed' OR "+FINAL_OUTPUT+" THEN output END";
    private static final String TOKENS = "(coalesce(input,0)::numeric+coalesce("+OUTPUT+",0)+coalesce(cache_read,0)+coalesce(cache_write,0))";
    private static final String HAS_TOKENS = "coalesce(input,"+OUTPUT+",cache_read,cache_write) IS NOT NULL";
    static final String NO_INSTANCE = "(nullif(host,'') IS NULL OR nullif(instance,'') IS NULL)";
    static final String LEGACY_METER = "(streaming IS TRUE AND final_output IS NULL)";
    static final String ANOMALY = "outcome<>'completed' OR pricing IN ('incomplete','unpriced') OR "+
            LEGACY_METER+" OR debit_status IS NULL OR debit_status='unbillable' OR consumption_pricing IS NULL OR "+NO_INSTANCE;
    private static final String[] BASIC;
    private static final LinkedHashMap<String,String> RAW = new LinkedHashMap<>();
    static {
        RAW.put("requests","count(*)");
        RAW.put("completed",count(SUCCESS));
        RAW.put("failures",count("outcome NOT IN ('completed','interrupted')"));
        RAW.put("interruptions",count("outcome='interrupted'"));
        RAW.put("last_call","max(finished)");
        RAW.put("tokens",sum(TOKENS,SUCCESS+" AND "+HAS_TOKENS));
        RAW.put("dollars",sum("amount",SUCCESS+" AND price_currency IS NULL"));
        RAW.put("service_points",sum("amount",SUCCESS+" AND price_currency IS NOT NULL"));
        RAW.put("debited","sum(debited)");
        RAW.put("debit_count",count("debited>0"));
        RAW.put("consumption",sum("consumption_amount",SUCCESS));
        for (String status : new String[]{"priced","estimated","incomplete","unpriced"})
            RAW.put(status,count(SUCCESS+" AND pricing='"+status+"'"));
        RAW.put("estimates",sum("amount",SUCCESS+" AND pricing='estimated' AND price_currency IS NULL"));
        RAW.put("estimated_points",sum("amount",SUCCESS+" AND price_currency IS NOT NULL AND pricing='estimated'"));
        RAW.put("failed_usd",sum("amount","outcome!='completed' AND price_currency IS NULL"));
        RAW.put("failed_points",sum("amount","outcome!='completed' AND price_currency IS NOT NULL"));
        RAW.put("failed_valued",count("outcome!='completed' AND amount IS NOT NULL"));
        RAW.put("valued",count(SUCCESS+" AND consumption_amount IS NOT NULL"));
        RAW.put("estimated_amount",sum("consumption_amount",SUCCESS+" AND consumption_pricing='estimated'"));
        for (String status : new String[]{"estimated","unpriced","incomplete"})
            RAW.put("actual_"+status,count(SUCCESS+" AND consumption_pricing='"+status+"'"));
        RAW.put("free",count(SUCCESS+" AND consumption_pricing='free'"));
        RAW.put("legacy",count(SUCCESS+" AND consumption_pricing IS NULL"));
        RAW.put("failed_amount",sum("consumption_amount","outcome!='completed'"));
        RAW.put("failed_actual",count("outcome!='completed' AND consumption_amount IS NOT NULL"));
        String known=SUCCESS+" AND input IS NOT NULL AND cache_read IS NOT NULL AND cache_write IS NOT NULL";
        RAW.put("cache_samples",count(known));
        RAW.put("reads",sum("cache_read",known));
        RAW.put("inputs",sum("input::numeric+cache_read+cache_write",known));
        RAW.put("failed_tokens",sum(TOKENS,"outcome!='completed' AND "+HAS_TOKENS));
        RAW.put("failed_samples",count("outcome!='completed' AND "+HAS_TOKENS));
        portion("input","input_value");
        portion("output","output_value");
        portion("cache_read","read_value");
        portion("cache_write","write_value");
        BASIC=RAW.keySet().toArray(String[]::new);
        RAW.put("first_start","min(started)");
        RAW.put("last_seq","max(seq)");
        RAW.put("exact_value",sum("amount",SUCCESS+" AND pricing='priced' AND price_currency IS NULL"));
        RAW.put("exact_points",sum("amount",SUCCESS+" AND price_currency IS NOT NULL AND pricing='priced'"));
        RAW.put("observed_only",count(SUCCESS+" AND debit_status='observation_only'"));
        RAW.put("unbillable",count(SUCCESS+" AND debit_status='unbillable'"));
        RAW.put("missing_final",count(SUCCESS+" AND pricing_reason='missing_final_usage'"));
        RAW.put("legacy_meter",count(SUCCESS+" AND "+LEGACY_METER));
        RAW.put("legacy_value",sum("amount",SUCCESS+" AND "+LEGACY_METER));
        RAW.put("legacy_debit",count(SUCCESS+" AND debit_status IS NULL"));
        RAW.put("conditional_count",count(SUCCESS+" AND conditional_price"));
        RAW.put("unattributed",count(SUCCESS+" AND "+NO_INSTANCE));
        RAW.put("refused",count("outcome='rejected' AND NOT submitted"));
        RAW.put("anomalies",count(ANOMALY));
        RAW.put("example_seq","max(seq) FILTER(WHERE "+ANOMALY+")");
    }

    private static String count(String where) { return "count(*) FILTER(WHERE "+where+")"; }
    private static String sum(String field,String where) { return "sum("+field+") FILTER(WHERE "+where+")"; }
    private static void portion(String field,String value) {
        String delivered=field.equals("output")?SUCCESS+" AND "+FINAL_OUTPUT:SUCCESS;
        RAW.put(field,sum(field,delivered));
        RAW.put(field+"_samples",count(delivered+" AND "+field+" IS NOT NULL"));
        RAW.put(value,sum(value,SUCCESS+" AND price_currency IS NULL"));
        RAW.put(value.replace("_value","_points"),sum(value,SUCCESS+" AND price_currency IS NOT NULL"));
        RAW.put("actual_"+value,sum("CASE WHEN multiplier_units=0 THEN 0 ELSE "+value+"::numeric*multiplier_units END",
                delivered+" AND consumption_amount IS NOT NULL AND "+field+" IS NOT NULL"));
    }

    private static String aggregate(String name) {
        return switch (name) {
            case "first_start" -> "min";
            case "last_call","last_seq","example_seq" -> "max";
            default -> "sum";
        };
    }

    static String projection(boolean daily,String... columns) {
        return Arrays.stream(columns).map(name -> {
            String expression = daily ? aggregate(name)+"("+name+")" : RAW.get(name);
            return expression+" AS "+name;
        }).collect(Collectors.joining(","));
    }

    static String totals(boolean daily) { return projection(daily,BASIC); }
    static String ranking(boolean daily) {
        return projection(daily,"requests","completed","tokens","dollars","service_points","consumption");
    }
    static String customers(boolean daily) {
        return projection(daily,"requests","completed","tokens","consumption","debited","valued","free","actual_estimated",
                "estimated_amount","actual_unpriced","actual_incomplete","legacy","failed_amount","failed_tokens","failed_samples","input","output",
                "cache_read","cache_write","last_call");
    }

    // Preserve NULL when neither side has evidence. Explicit zeros must survive both insert and replay.
    static String merge(String table,String keys,String[] columns) {
        String fields=String.join(",",columns);
        return "INSERT INTO llm."+table+" AS d(report_day,"+keys+","+fields+") SELECT report_day,"+keys+","+
                projection(false,columns)+" FROM dated GROUP BY report_day,"+keys+
                " ON CONFLICT(report_day,"+keys+") DO UPDATE SET "+Arrays.stream(columns).map(k -> switch(aggregate(k)) {
                    case "min" -> k+"=least(d."+k+",excluded."+k+")";
                    case "max" -> k+"=greatest(d."+k+",excluded."+k+")";
                    default -> "%1$s=coalesce(d.%1$s+excluded.%1$s,d.%1$s,excluded.%1$s)".formatted(k);
                }).collect(Collectors.joining(","));
    }
    static final String MERGE = merge("usage_user_day","user_id",RAW.keySet().toArray(String[]::new));
    private UsageSums() {}
}
