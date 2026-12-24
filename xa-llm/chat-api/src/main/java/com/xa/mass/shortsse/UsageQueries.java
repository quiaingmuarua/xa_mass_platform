package com.xa.mass.shortsse;

import static com.xa.mass.shortsse.UsageDatabase.*;
import static com.xa.mass.shortsse.UsagePricing.usd;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import com.xa.mass.server.task.access.TaskCaller;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.sql.*;
import java.time.*;
import java.util.*;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Bounded, read-only projections over one append-only high water mark. */
public final class UsageQueries {
    public record Line(String callId, UsageController.RecentCall call, UsagePricing.Price price,
                       UsagePricing.Status pricing, String valueUsd) {}
    public record History(List<Line> rows, String snapshot, String nextCursor, boolean gap) {}
    public record Portion(Long tokens, long samples, String valueUsd) {}
    public record Totals(long requests, long completed, long activeUsers, long priced, long estimated,
                         long unpriced, long incomplete, String valueUsd, String estimatedUsd,
                         Portion input, Portion output, Portion cacheRead, Portion cacheWrite,
                         Long failedTokens, String failedUsd, long failedSamples, long failedValued,
                         Double cacheRatio, long cacheSamples, Double firstP90, long firstSamples,
                         Double speedP50, long speedSamples) {}
    public record Bucket(String id, String name, long requests, long completed, Long tokens, String valueUsd) {}
    public record Report(String snapshot, long from, long to, String zone, long createdAt, boolean gap,
                         Totals totals, List<Bucket> trend, List<Bucket> ranking, boolean truncated) {}

    private static final Map<String,String> FIELDS = Map.ofEntries(
            Map.entry("model","model"), Map.entry("maker","maker"), Map.entry("key","key_id"),
            Map.entry("user","user_id"), Map.entry("channel","channel"), Map.entry("requestedChannel","requested_channel"),
            Map.entry("entrypoint","entrypoint"), Map.entry("outcome","outcome"), Map.entry("host","host"),
            Map.entry("instance","instance"), Map.entry("worker","worker"), Map.entry("messageId","message_id"),
            Map.entry("callId","call_id"), Map.entry("pricing","pricing"));
    private static final Set<String> GROUPS = Set.of("model","maker","channel","key","user");
    // Exclusive end of 9999-12-31. Keep the exact-ID projection safe as a JS epoch.
    private static final long ALL_HISTORY_END = 253402300800000L;
    private static final String TOKENS = "(coalesce(input,0)+coalesce(output,0)+coalesce(cache_read,0)+coalesce(cache_write,0))";
    private static final String HAS_TOKENS = "coalesce(input,output,cache_read,cache_write) IS NOT NULL";
    private static final String SPEED = "duration>0 AND output IS NOT NULL";
    private static final String FIRST = "streaming AND first_text IS NOT NULL";
    private static final String SUCCESS = "outcome='completed'";
    private static final String COLUMNS = "count(*) AS requests,count(*) FILTER(WHERE " + SUCCESS +
            ") AS completed,sum(" + TOKENS + ") FILTER(WHERE " + SUCCESS + " AND " + HAS_TOKENS +
            ") AS tokens,sum(amount) FILTER(WHERE " + SUCCESS + ") AS dollars";
    private final SecretKey cursorKey;
    private final UsageStore store;

    UsageQueries(UsageStore store) {
        this.store = store;
        try { cursorKey = KeyGenerator.getInstance("AES").generateKey(); }
        catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    private record Boundary(long high, long from, long to, long time, long seq) {}
    private static Failure invalid() { return new Failure(400,"invalid_usage_query"); }

    // The caller may not learn the global sequence, even from a personal cursor.
    private String seal(Boundary b, byte[] scope) {
        try {
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE,cursorKey);
            cipher.updateAAD(scope);
            var bytes = ByteBuffer.allocate(40).putLong(b.high).putLong(b.from).putLong(b.to)
                    .putLong(b.time).putLong(b.seq).array();
            var result = cipher.doFinal(bytes);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(
                    ByteBuffer.allocate(12+result.length).put(cipher.getIV()).put(result).array());
        } catch (GeneralSecurityException error) { throw UsageStore.unavailable(); }
    }

    private Boundary open(String ticket, byte[] scope) {
        try {
            var input = Base64.getUrlDecoder().decode(ticket);
            if (input.length != 68) throw invalid();
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE,cursorKey,new GCMParameterSpec(128,input,0,12));
            cipher.updateAAD(scope);
            var b = ByteBuffer.wrap(cipher.doFinal(input,12,input.length-12));
            return new Boundary(b.getLong(),b.getLong(),b.getLong(),b.getLong(),b.getLong());
        } catch (GeneralSecurityException | IllegalArgumentException invalidCursor) { throw invalid(); }
    }

    private final class Filter {
        final List<Object> args = new ArrayList<>();
        final String where;
        final boolean details;
        final Boundary boundary;
        final byte[] scope;
        final String snapshot;

        Filter(Connection db, TaskCaller caller, Map<String,String> params) throws SQLException {
            details = caller.hasPermission("runtime.view");
            var options = new TreeMap<>(params);
            String cursor = options.remove("cursor");
            String token = options.remove("snapshot");
            options.remove("groupBy");
            options.remove("sort");
            options.remove("limit");
            var callerScope = options.getOrDefault("scope","me");
            if (!Set.of("me","global").contains(callerScope)) throw invalid();
            boolean global = callerScope.equals("global");
            if (global) caller.requireAdmin();
            if (!global && options.containsKey("user")) throw invalid();
            if (!details && !Collections.disjoint(options.keySet(),Set.of("host","instance","worker")))
                throw new Failure(403,"usage_access_denied");
            var key = new StringBuilder(caller.identityKey()).append('|').append(details);
            options.forEach((k,v) -> key.append('|').append(k).append(':').append(v.length()).append(':').append(v));
            scope = key.toString().getBytes(StandardCharsets.UTF_8);
            if (cursor != null && token != null) throw invalid();
            boundary = cursor != null ? open(cursor,scope) : token != null ? open(token,scope) : range(db,options);
            snapshot = token != null ? token : seal(new Boundary(boundary.high,boundary.from,boundary.to,0,0),scope);
            StringBuilder sql = new StringBuilder(" WHERE finished>=? AND finished<? AND seq<=?");
            args.add(boundary.from);
            args.add(boundary.to);
            args.add(boundary.high);
            if (!global) {
                sql.append(" AND user_id=?");
                args.add(caller.userId());
            }
            for (var entry : options.entrySet()) {
                if (Set.of("scope","period","from","to").contains(entry.getKey())) continue;
                var col = FIELDS.get(entry.getKey());
                if (col == null) throw invalid();
                sql.append(" AND ").append(col).append("=?");
                try {
                    args.add(col.equals("call_id") ? java.util.UUID.fromString(entry.getValue()) : entry.getValue());
                } catch (IllegalArgumentException malformed) { throw invalid(); }
            }
            where = sql.toString();
        }

        PreparedStatement query(Connection db, String columns, String suffix, Object... extra) throws SQLException {
            var p = db.prepareStatement("SELECT " + columns + " FROM llm.usage_calls" + where + suffix);
            bind(p,args.toArray());
            for (int i=0;i<extra.length;i++) p.setObject(1+args.size()+i,extra[i]);
            return p;
        }
    }

    private Boundary range(Connection db, Map<String,String> p) throws SQLException {
        long high;
        try (var s = db.createStatement()) { high = number(s,"SELECT coalesce(max(seq),0) FROM llm.usage_calls"); }
        if ((p.containsKey("messageId") || p.containsKey("callId")) &&
                Collections.disjoint(p.keySet(),Set.of("from","to","period")))
            return new Boundary(high,0,ALL_HISTORY_END,0,0);
        var today = LocalDate.now(store.zone);
        LocalDate start = today, end = today.plusDays(1);
        try {
            if (p.containsKey("from") || p.containsKey("to")) {
                if (p.containsKey("period") || !p.containsKey("to") || !p.containsKey("from")) throw invalid();
                start = LocalDate.parse(p.get("from"));
                end = LocalDate.parse(p.get("to"));
            } else switch (p.getOrDefault("period","7d")) {
                case "today" -> {}
                case "yesterday" -> { start = today.minusDays(1); end = today; }
                case "7d" -> start = today.minusDays(6);
                case "30d" -> start = today.minusDays(29);
                case "month" -> start = today.withDayOfMonth(1);
                case "previous" -> { end = today.withDayOfMonth(1); start = end.minusMonths(1); }
                default -> throw invalid();
            }
            if (!end.isAfter(start) || end.toEpochDay()-start.toEpochDay()>93 || start.getYear()<1970 ||
                    end.getYear()>9999) throw invalid();
            return new Boundary(high,start.atStartOfDay(store.zone).toInstant().toEpochMilli(),
                    end.atStartOfDay(store.zone).toInstant().toEpochMilli(),0,0);
        } catch (DateTimeException error) { throw invalid(); }
    }

    History history(TaskCaller caller, Map<String,String> params) {
        if (params.containsKey("sort") || params.containsKey("groupBy")) throw invalid();
        int limit;
        try { limit = Integer.parseInt(params.getOrDefault("limit","50")); }
        catch (NumberFormatException invalid) { throw invalid(); }
        if (limit < 1 || limit > 100) throw invalid();
        return store.read(db -> {
            var f = new Filter(db,caller,params);
            var b = f.boundary;
            var rows = new ArrayList<Line>();
            String next = null;
            String suffix = " ORDER BY finished DESC,seq DESC LIMIT " + (limit+1);
            try (var query = b.seq == 0 ? f.query(db,"*",suffix)
                    : f.query(db,"*"," AND (finished,seq)<(?,?)"+suffix,b.time,b.seq);
                 var r = query.executeQuery()) {
                long time=0, seq=0;
                while (r.next()) {
                    if (rows.size() == limit) {
                        next = seal(new Boundary(b.high,b.from,b.to,time,seq),f.scope);
                        break;
                    }
                    time = r.getLong("finished");
                    seq = r.getLong("seq");
                    rows.add(line(r,f.details,rows.size()+1));
                }
            }
            return new History(rows,f.snapshot,next,store.uncertain(b.from,b.to));
        });
    }

    private static String portion(String field, String value) {
        return ",sum("+field+") FILTER(WHERE "+SUCCESS+") AS "+field+
                ",count("+field+") FILTER(WHERE "+SUCCESS+") AS "+field+"_samples"+
                ",sum("+value+") FILTER(WHERE "+SUCCESS+") AS "+value;
    }

    private static Portion portion(ResultSet r, String field, String value) throws SQLException {
        return new Portion(lng(r,field),r.getLong(field+"_samples"),usd(lng(r,value)));
    }

    private static Totals totals(Connection db, Filter f) throws SQLException {
        var sql = COLUMNS + """
                ,count(DISTINCT user_id) FILTER(WHERE outcome='completed') AS active_users,
                count(*) FILTER(WHERE outcome='completed' AND pricing='priced') AS priced,
                count(*) FILTER(WHERE outcome='completed' AND pricing='estimated') AS estimated,
                count(*) FILTER(WHERE outcome='completed' AND pricing='incomplete') AS incomplete,
                count(*) FILTER(WHERE outcome='completed' AND pricing='unpriced') AS unpriced,
                sum(amount) FILTER(WHERE outcome='completed' AND pricing='estimated') AS estimates,
                sum(amount) FILTER(WHERE outcome!='completed') AS failed_usd,
                count(amount) FILTER(WHERE outcome!='completed') AS failed_valued,
                count(input+cache_read+cache_write) FILTER(WHERE outcome='completed') AS cache_samples,
                sum(cache_read) FILTER(WHERE outcome='completed' AND input IS NOT NULL AND cache_write IS NOT NULL) AS reads,
                percentile_disc(0.90) WITHIN GROUP (ORDER BY first_text) FILTER
                    (WHERE outcome='completed' AND streaming AND first_text IS NOT NULL) AS p90,
                percentile_cont(0.50) WITHIN GROUP (ORDER BY 1e9::double precision*output/duration) FILTER
                    (WHERE outcome='completed' AND duration>0 AND output IS NOT NULL) AS p50,
                sum(input+cache_read+cache_write) FILTER(WHERE outcome='completed') AS inputs
                """ + ",count(*) FILTER(WHERE "+SUCCESS+" AND "+FIRST+") AS firsts"+
                ",count(*) FILTER(WHERE "+SUCCESS+" AND "+SPEED+") AS speeds"+
                ",sum("+TOKENS+") FILTER(WHERE NOT "+SUCCESS+" AND "+HAS_TOKENS+") AS failed_tokens"+
                ",count(*) FILTER(WHERE NOT "+SUCCESS+" AND "+HAS_TOKENS+") AS failed_samples"+
                portion("input","input_value")+portion("output","output_value")+
                portion("cache_read","read_value")+portion("cache_write","write_value");
        try (var query = f.query(db,sql,""); var r = query.executeQuery()) {
            if (!r.next()) throw new SQLException("Missing totals");
            long firsts=r.getLong("firsts"), speeds=r.getLong("speeds"), inputs=r.getLong("inputs");
            return new Totals(r.getLong("requests"),r.getLong("completed"),r.getLong("active_users"),
                    r.getLong("priced"),r.getLong("estimated"),r.getLong("unpriced"),r.getLong("incomplete"),
                    usd(lng(r,"dollars")),usd(lng(r,"estimates")),portion(r,"input","input_value"),
                    portion(r,"output","output_value"),portion(r,"cache_read","read_value"),portion(r,"cache_write","write_value"),
                    lng(r,"failed_tokens"),usd(lng(r,"failed_usd")),r.getLong("failed_samples"),r.getLong("failed_valued"),
                    inputs > 0 ? (double)r.getLong("reads")/inputs : null,r.getLong("cache_samples"),
                    firsts==0 ? null : r.getLong("p90")/1e6,firsts,speeds==0 ? null : r.getDouble("p50"),speeds);
        }
    }

    private static List<Bucket> buckets(Connection db,Filter f,String id,String name,String suffix) throws SQLException {
        var out = new ArrayList<Bucket>();
        try (var q = f.query(db,id+" AS group_id,"+name+" AS label,"+COLUMNS,suffix); var r=q.executeQuery()) {
            while (r.next()) out.add(new Bucket(r.getString(1),r.getString(2),r.getLong(3),r.getLong(4),
                    lng(r,"tokens"),usd(lng(r,"dollars"))));
        }
        return out;
    }

    private List<Bucket> trend(Connection db, Filter f) throws SQLException {
        var b = f.boundary;
        if (b.to == ALL_HISTORY_END) return List.of();
        var date = Instant.ofEpochMilli(b.from).atZone(store.zone);
        boolean hourly = date.toLocalDate().plusDays(1).atStartOfDay(store.zone).toInstant().toEpochMilli() == b.to;
        // Boundaries come solely from the reporting zone, including 23/25 hour days.
        var bins = new ArrayList<Bucket>();
        // All boundaries are application-generated epoch milliseconds. One scan, including DST transitions.
        var starts = new ArrayList<Long>();
        while (date.toInstant().toEpochMilli() < b.to) {
            starts.add(date.toInstant().toEpochMilli());
            date = hourly ? date.plusHours(1) : date.toLocalDate().plusDays(1).atStartOfDay(store.zone);
        }
        var bounds = starts.stream().map(Object::toString).collect(java.util.stream.Collectors.joining(","));
        String bucket = "width_bucket(finished,ARRAY[" + bounds + "]::bigint[])";
        var grouped = new java.util.HashMap<Integer,Bucket>();
        try (var q = f.query(db,bucket+" AS bin,"+COLUMNS," GROUP BY bin"); var r = q.executeQuery()) {
            while (r.next()) {
                int bin = r.getInt("bin") - 1;
                grouped.put(bin,new Bucket(starts.get(bin).toString(),null,r.getLong("requests"),
                        r.getLong("completed"),lng(r,"tokens"),usd(lng(r,"dollars"))));
            }
        }
        for (int i=0; i<starts.size(); i++)
            bins.add(grouped.getOrDefault(i,new Bucket(starts.get(i).toString(),null,0,0,null,null)));
        return bins;
    }

    Report statistics(TaskCaller caller, Map<String,String> params) {
        if (params.containsKey("cursor") || params.containsKey("limit")) throw invalid();
        String by=params.getOrDefault("groupBy","model");
        if (!GROUPS.contains(by) || by.equals("user") && !"global".equals(params.get("scope"))) throw invalid();
        String sort = switch (params.getOrDefault("sort","value")) {
            case "value" -> "dollars";
            case "tokens" -> "tokens";
            case "requests" -> "requests";
            default -> throw invalid();
        };
        return store.read(db -> {
            var f = new Filter(db,caller,params);
            var b = f.boundary;
            String label = by.equals("key") ? "max(key_name)" :
                    by.equals("channel") ? "max(CASE WHEN requested_channel=channel THEN channel_name END)" : "null";
            var totals = totals(db,f);
            var rows = buckets(db,f,FIELDS.get(by),label," GROUP BY group_id ORDER BY "+sort+" DESC NULLS LAST,group_id LIMIT 101");
            return new Report(f.snapshot,b.from,b.to,store.zone.getId(),store.created(),store.uncertain(b.from,b.to),
                    totals,trend(db,f),rows.subList(0,Math.min(rows.size(),100)),rows.size()>100);
        });
    }
}
