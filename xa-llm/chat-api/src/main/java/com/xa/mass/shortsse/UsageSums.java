package com.xa.mass.shortsse;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.stream.Collectors;

/** Additive measures shared by the ledger, daily projection and exact drill-downs. */
final class UsageSums {
    private static final String SUCCESS = "outcome='completed'";
    private static final String TOKENS = "(coalesce(input,0)::numeric+coalesce(output,0)+coalesce(cache_read,0)+coalesce(cache_write,0))";
    private static final String HAS_TOKENS = "coalesce(input,output,cache_read,cache_write) IS NOT NULL";
    private static final LinkedHashMap<String,String> RAW = new LinkedHashMap<>();
    static {
        RAW.put("requests","count(*)");
        RAW.put("completed",count(SUCCESS));
        RAW.put("failures",count("outcome NOT IN ('completed','interrupted')"));
        RAW.put("interruptions",count("outcome='interrupted'"));
        RAW.put("last_call","max(finished)");
        RAW.put("tokens",sum(TOKENS,SUCCESS+" AND "+HAS_TOKENS));
        RAW.put("dollars",sum("amount",SUCCESS));
        RAW.put("debited","sum(debited)");
        RAW.put("debit_count",count("debited>0"));
        RAW.put("consumption",sum("consumption_amount",SUCCESS));
        for (String status : new String[]{"priced","estimated","incomplete","unpriced"})
            RAW.put(status,count(SUCCESS+" AND pricing='"+status+"'"));
        RAW.put("estimates",sum("amount",SUCCESS+" AND pricing='estimated'"));
        RAW.put("failed_usd",sum("amount","outcome!='completed'"));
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
    }

    private static String count(String where) { return "count(*) FILTER(WHERE "+where+")"; }
    private static String sum(String field,String where) { return "sum("+field+") FILTER(WHERE "+where+")"; }
    private static void portion(String field,String value) {
        RAW.put(field,sum(field,SUCCESS));
        RAW.put(field+"_samples",count(SUCCESS+" AND "+field+" IS NOT NULL"));
        RAW.put(value,sum(value,SUCCESS));
        RAW.put("actual_"+value,sum("CASE WHEN multiplier_units=0 THEN 0 ELSE "+value+"::numeric*multiplier_units END",
                SUCCESS+" AND consumption_amount IS NOT NULL AND "+field+" IS NOT NULL"));
    }

    private static String projection(boolean daily,String... columns) {
        return Arrays.stream(columns).map(name -> {
            String expression = daily ? (name.equals("last_call") ? "max(last_call)" : "sum("+name+")") : RAW.get(name);
            return expression+" AS "+name;
        }).collect(Collectors.joining(","));
    }

    static String totals(boolean daily) { return projection(daily,RAW.keySet().toArray(String[]::new)); }
    static String ranking(boolean daily) {
        return projection(daily,"requests","completed","tokens","dollars","consumption");
    }
    static String customers(boolean daily) {
        return projection(daily,"requests","completed","tokens","consumption","debited","valued","free","actual_estimated",
                "estimated_amount","actual_unpriced","actual_incomplete","legacy","failed_amount","failed_tokens","failed_samples","input","output",
                "cache_read","cache_write","last_call");
    }

    // Preserve NULL when neither side has evidence. Explicit zeros must survive both insert and replay.
    static final String MERGE = "INSERT INTO llm.usage_user_day AS d(report_day,user_id,"+
            String.join(",",RAW.keySet())+") SELECT report_day,user_id,"+totals(false)+
            " FROM dated GROUP BY report_day,user_id ON CONFLICT(report_day,user_id) DO UPDATE SET "+
            RAW.keySet().stream().map(k -> k.equals("last_call")
                    ? "last_call=greatest(d.last_call,excluded.last_call)"
                    : "%1$s=coalesce(d.%1$s+excluded.%1$s,d.%1$s,excluded.%1$s)".formatted(k))
                    .collect(Collectors.joining(","));
    private UsageSums() {}
}
