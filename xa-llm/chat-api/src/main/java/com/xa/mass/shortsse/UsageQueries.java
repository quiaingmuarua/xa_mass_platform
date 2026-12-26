package com.xa.mass.shortsse;

import static com.xa.mass.shortsse.UsageDatabase.*;
import static com.xa.mass.shortsse.UsagePricing.usd;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.user.UserDirectory;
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
                       UsagePricing.Status pricing, String valueUsd,
                       String groupIdentity, String groupId, String groupName, String multiplier,
                       UsagePricing.ConsumptionStatus consumptionPricing, String consumptionUsd) {}
    public record History(List<Line> rows, String snapshot, String nextCursor, boolean gap) {}
    public record Portion(Long tokens, long samples, String valueUsd, String consumptionUsd) {}
    public record Totals(long requests, long completed, long activeUsers, long priced, long estimated,
                         long unpriced, long incomplete, String valueUsd, String estimatedUsd,
                         Portion input, Portion output, Portion cacheRead, Portion cacheWrite,
                         Long failedTokens, String failedUsd, long failedSamples, long failedValued,
                         Double cacheRatio, long cacheSamples, Double firstP90, long firstSamples,
                         Double speedP50, long speedSamples,
                         String consumptionUsd, String consumptionEstimatedUsd, long consumptionValued,
                         long consumptionEstimated, long free, long consumptionUnpriced, long consumptionIncomplete,
                         long legacy, String failedConsumptionUsd, long failedConsumptionValued) {}
    public record Bucket(String id, String name, long requests, long completed, Long tokens, String valueUsd,
                         String consumptionUsd, String groupId, Long activeCustomers) {}
    public record Report(String snapshot, long from, long to, String zone, long createdAt, boolean gap,
                         Totals totals, List<Bucket> trend, List<Bucket> ranking, boolean truncated) {}

    private static final Map<String,String> FIELDS = Map.ofEntries(
            Map.entry("model","model"), Map.entry("maker","maker"), Map.entry("key","key_id"),
            Map.entry("user","user_id"), Map.entry("channel","channel"), Map.entry("requestedChannel","requested_channel"),
            Map.entry("entrypoint","entrypoint"), Map.entry("outcome","outcome"), Map.entry("host","host"),
            Map.entry("instance","instance"), Map.entry("worker","worker"), Map.entry("messageId","message_id"),
            Map.entry("callId","call_id"), Map.entry("pricing","pricing"),
            Map.entry("consumptionPricing","coalesce(consumption_pricing,'legacy')"),
            Map.entry("group","coalesce(group_identity::text,CASE WHEN consumption_pricing IS NULL THEN 'legacy' ELSE 'unassigned' END)"));
    private static final Set<String> GROUPS = Set.of("model","maker","channel","key","user","group","agent");
    // Exclusive end of 9999-12-31. Keep the exact-ID projection safe as a JS epoch.
    private static final long ALL_HISTORY_END = 253402300800000L;
    private static final String TOKENS = "(coalesce(input,0)+coalesce(output,0)+coalesce(cache_read,0)+coalesce(cache_write,0))";
    private static final String HAS_TOKENS = "coalesce(input,output,cache_read,cache_write) IS NOT NULL";
    private static final String SPEED = "duration>0 AND output IS NOT NULL";
    private static final String FIRST = "streaming AND first_text IS NOT NULL";
    private static final String SUCCESS = "outcome='completed'";
    static final String ACTIVITY = "count(*) AS requests,count(*) FILTER(WHERE " + SUCCESS +
            ") AS completed,sum(" + TOKENS + ") FILTER(WHERE " + SUCCESS + " AND " + HAS_TOKENS +
            ") AS tokens";
    static final String COLUMNS = ACTIVITY + ",sum(amount) FILTER(WHERE " + SUCCESS + ") AS dollars," +
            "sum(consumption_amount) FILTER(WHERE " + SUCCESS + ") AS consumption";
    private final SecretKey cursorKey;
    private final UsageStore store;
    private final UserDirectory directory;

    UsageQueries(UsageStore store, UserDirectory directory) {
        this.store = store;
        this.directory = directory;
        try { cursorKey = KeyGenerator.getInstance("AES").generateKey(); }
        catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    record Boundary(long high, long from, long to, long time, long seq) {}
    static Failure invalid() { return new Failure(400,"invalid_usage_query"); }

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

    final class Filter {
        final List<Object> args = new ArrayList<>();
        final String where;
        final boolean details;
        final boolean global;
        final Boundary boundary;
        final byte[] scope;
        final String snapshot;

        Filter(Connection db, TaskCaller caller, Map<String,String> params) throws SQLException {
            this(db,caller,params,null);
        }

        Filter(Connection db, TaskCaller caller, Map<String,String> params, CustomerUsage.Roster customers) throws SQLException {
            details = customers == null && caller.hasPermission("runtime.view");
            var options = new TreeMap<>(params);
            String cursor = options.remove("cursor");
            String token = options.remove("snapshot");
            options.remove("groupBy");
            options.remove("sort");
            options.remove("limit");
            var callerScope = options.getOrDefault("scope","me");
            if (!Set.of("me","global").contains(callerScope)) throw invalid();
            global = callerScope.equals("global");
            if (global) caller.requireAdmin();
            if (!global && customers == null && (options.containsKey("user") || options.containsKey("group"))) throw invalid();
            if (!global && customers == null && (options.containsKey("agentId") || options.containsKey("customerKind"))) throw invalid();
            try {
                if (options.containsKey("consumptionPricing"))
                    UsagePricing.ConsumptionStatus.valueOf(options.get("consumptionPricing"));
                String group = options.get("group");
                if (group != null && !Set.of("legacy","unassigned").contains(group)
                        && !UUID.fromString(group).toString().equals(group)) throw invalid();
            } catch (IllegalArgumentException malformed) { throw invalid(); }
            if (!details && !Collections.disjoint(options.keySet(),Set.of("host","instance","worker")))
                throw new Failure(403,"usage_access_denied");
            var key = new StringBuilder(caller.identityKey()).append('|').append(details);
            if (customers != null) customers.bindScope(key);
            options.forEach((k,v) -> key.append('|').append(k).append(':').append(v.length()).append(':').append(v));
            scope = key.toString().getBytes(StandardCharsets.UTF_8);
            if (cursor != null && token != null) throw invalid();
            boundary = cursor != null ? open(cursor,scope) : token != null ? open(token,scope) : range(db,options,store.zone);
            snapshot = token != null ? token : seal(new Boundary(boundary.high,boundary.from,boundary.to,0,0),scope);
            StringBuilder sql = new StringBuilder(" WHERE finished>=? AND finished<? AND seq<=?");
            args.add(boundary.from);
            args.add(boundary.to);
            args.add(boundary.high);
            if (customers != null) {
                // IDs come from the verified directory and the caller's assigned roster, never a client list.
                sql.append(" AND user_id=ANY(?)");
                args.add(db.createArrayOf("text",customers.ids()));
                for (var option : List.of("search","activity","agentId","customerKind")) options.remove(option);
            } else if (!global) {
                sql.append(" AND user_id=?");
                args.add(caller.userId());
            } else if (options.containsKey("agentId") || options.containsKey("customerKind")) {
                String agent = options.remove("agentId");
                String kind = options.remove("customerKind");
                if (agent != null) {
                    if (kind != null || !agent.matches("[1-9a-z][0-9a-z]{3,8}")) throw invalid();
                    sql.append(" AND user_id IN (SELECT customer_user_id FROM llm.customer_agents WHERE agent_user_id=?)");
                    args.add(agent);
                } else if ("managed".equals(kind)) {
                    sql.append(" AND user_id IN (SELECT customer_user_id FROM llm.customer_agents)");
                } else {
                    if (!Set.of("direct","other").contains(kind)) throw invalid();
                    sql.append(" AND user_id NOT IN (SELECT customer_user_id FROM llm.customer_agents)");
                    sql.append("direct".equals(kind) ? " AND user_id=ANY(?)" : " AND user_id<>ALL(?)");
                    args.add(memberIds(db));
                }
            }
            for (var entry : options.entrySet()) {
                if (Set.of("scope","period","from","to").contains(entry.getKey())) continue;
                var col = FIELDS.get(entry.getKey());
                if (customers != null && entry.getKey().equals("outcome")) col = CustomerUsage.OUTCOME;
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

    private java.sql.Array memberIds(Connection db) throws SQLException {
        return db.createArrayOf("text",directory.users().stream().filter(u -> "llm-member".equals(u.role()))
                .map(UserDirectory.UserView::userId).toArray(String[]::new));
    }

    static Boundary range(Connection db, Map<String,String> p, ZoneId zone) throws SQLException {
        long high;
        try (var s = db.createStatement()) { high = number(s,"SELECT coalesce(max(seq),0) FROM llm.usage_calls"); }
        if ((p.containsKey("messageId") || p.containsKey("callId")) &&
                Collections.disjoint(p.keySet(),Set.of("from","to","period")))
            return new Boundary(high,0,ALL_HISTORY_END,0,0);
        var today = LocalDate.now(zone);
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
            return new Boundary(high,start.atStartOfDay(zone).toInstant().toEpochMilli(),
                    end.atStartOfDay(zone).toInstant().toEpochMilli(),0,0);
        } catch (DateTimeException error) { throw invalid(); }
    }

    History history(TaskCaller caller, Map<String,String> params) {
        if (params.containsKey("sort") || params.containsKey("groupBy")) throw invalid();
        return store.history(db -> {
            var f = new Filter(db,caller,params);
            var page = page(db,f,params,"*",(row,n) -> line(row,f.details,f.global,n));
            return new History(page.rows,f.snapshot,page.nextCursor,store.uncertain(f.boundary.from,f.boundary.to));
        });
    }

    record Page<T>(List<T> rows,String nextCursor) {}
    interface Projection<T> { T row(ResultSet row,long ordinal) throws SQLException; }

    <T> Page<T> page(Connection db, Filter f, Map<String,String> params, String columns, Projection<T> projection) throws SQLException {
        int limit;
        try { limit = Integer.parseInt(params.getOrDefault("limit","50")); }
        catch (NumberFormatException invalid) { throw invalid(); }
        if (limit < 1 || limit > 100) throw invalid();
        var b = f.boundary;
        var rows = new ArrayList<T>();
        String next = null;
        String suffix = " ORDER BY finished DESC,seq DESC LIMIT " + (limit+1);
        try (var query = b.seq == 0 ? f.query(db,columns,suffix)
                : f.query(db,columns," AND (finished,seq)<(?,?)"+suffix,b.time,b.seq);
             var r = query.executeQuery()) {
            long time=0, seq=0;
            while (r.next()) {
                if (rows.size() == limit) {
                    next = seal(new Boundary(b.high,b.from,b.to,time,seq),f.scope);
                    break;
                }
                time = r.getLong("finished");
                seq = r.getLong("seq");
                rows.add(projection.row(r,rows.size()+1));
            }
        }
        return new Page<>(rows,next);
    }

    private static String portion(String field, String value) {
        return ",sum("+field+") FILTER(WHERE "+SUCCESS+") AS "+field+
                ",count("+field+") FILTER(WHERE "+SUCCESS+") AS "+field+"_samples"+
                ",sum("+value+") FILTER(WHERE "+SUCCESS+") AS "+value+
                ",sum(CASE WHEN multiplier_units=0 THEN 0 ELSE "+value+"::numeric*multiplier_units END)"+
                " FILTER(WHERE "+SUCCESS+" AND consumption_amount IS NOT NULL AND "+field+" IS NOT NULL) AS actual_"+value;
    }

    private static Portion portion(ResultSet r, String field, String value) throws SQLException {
        return new Portion(lng(r,field),r.getLong(field+"_samples"),usd(r.getBigDecimal(value),12),
                usd(r.getBigDecimal("actual_"+value),16));
    }

    static final String VALUATION = """
                count(consumption_amount) FILTER(WHERE outcome='completed') AS valued,
                sum(consumption_amount) FILTER(WHERE outcome='completed' AND consumption_pricing='estimated') AS estimated_amount,
                count(*) FILTER(WHERE outcome='completed' AND consumption_pricing='estimated') AS actual_estimated,
                count(*) FILTER(WHERE outcome='completed' AND consumption_pricing='free') AS free,
                count(*) FILTER(WHERE outcome='completed' AND consumption_pricing='unpriced') AS actual_unpriced,
                count(*) FILTER(WHERE outcome='completed' AND consumption_pricing='incomplete') AS actual_incomplete,
                count(*) FILTER(WHERE outcome='completed' AND consumption_pricing IS NULL) AS legacy,
                sum(consumption_amount) FILTER(WHERE outcome!='completed') AS failed_amount,
                count(consumption_amount) FILTER(WHERE outcome!='completed') AS failed_actual
                """;

    static Totals totals(Connection db, Filter f) throws SQLException {
        var sql = COLUMNS + """
                ,count(DISTINCT user_id) FILTER(WHERE outcome='completed') AS active_users,
                count(*) FILTER(WHERE outcome='completed' AND pricing='priced') AS priced,
                count(*) FILTER(WHERE outcome='completed' AND pricing='estimated') AS estimated,
                count(*) FILTER(WHERE outcome='completed' AND pricing='incomplete') AS incomplete,
                count(*) FILTER(WHERE outcome='completed' AND pricing='unpriced') AS unpriced,
                sum(amount) FILTER(WHERE outcome='completed' AND pricing='estimated') AS estimates,
                sum(amount) FILTER(WHERE outcome!='completed') AS failed_usd,
                count(amount) FILTER(WHERE outcome!='completed') AS failed_valued,
                """ + VALUATION + """
                ,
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
                    usd(r.getBigDecimal("dollars"),12),usd(r.getBigDecimal("estimates"),12),portion(r,"input","input_value"),
                    portion(r,"output","output_value"),portion(r,"cache_read","read_value"),portion(r,"cache_write","write_value"),
                    lng(r,"failed_tokens"),usd(r.getBigDecimal("failed_usd"),12),r.getLong("failed_samples"),r.getLong("failed_valued"),
                    inputs > 0 ? (double)r.getLong("reads")/inputs : null,r.getLong("cache_samples"),
                    firsts==0 ? null : r.getLong("p90")/1e6,firsts,speeds==0 ? null : r.getDouble("p50"),speeds,
                    usd(r.getBigDecimal("consumption"),16),usd(r.getBigDecimal("estimated_amount"),16),
                    r.getLong("valued"),r.getLong("actual_estimated"),r.getLong("free"),r.getLong("actual_unpriced"),
                    r.getLong("actual_incomplete"),r.getLong("legacy"),usd(r.getBigDecimal("failed_amount"),16),
                    r.getLong("failed_actual"));
        }
    }

    List<Bucket> buckets(Connection db,Filter f,String by,String sort) throws SQLException {
        String label = switch (by) {
            case "key" -> "max(key_name)";
            case "channel" -> "max(CASE WHEN requested_channel=channel THEN channel_name END)";
            // Retain just the most recent name per identity, breaking equal completion times by sequence.
            case "group" -> "(max(ARRAY[lpad(finished::text,20,'0'),lpad(seq::text,20,'0'),group_name]))[3]";
            default -> "null";
        };
        String code = by.equals("group") ? "max(group_id)" : "null";
        String suffix = " GROUP BY bucket_id ORDER BY "+sort+" DESC NULLS LAST,bucket_id LIMIT 101";
        var out = new ArrayList<Bucket>();
        boolean agent = by.equals("agent");
        try (var q = agent ? agents(db,f,suffix) :
                f.query(db,FIELDS.get(by)+" AS bucket_id,"+label+" AS label,"+COLUMNS+","+code+" AS group_code",suffix);
                var r=q.executeQuery()) {
            while (r.next()) {
                String id = r.getString(1);
                String name = r.getString(2);
                if (agent && id.startsWith("agent:")) {
                    var owner = directory.findUser(id.substring(6));
                    if (owner != null) name = owner.displayName();
                }
                out.add(new Bucket(id,name,r.getLong(3),r.getLong(4),
                    lng(r,"tokens"),usd(r.getBigDecimal("dollars"),12),usd(r.getBigDecimal("consumption"),16),
                    r.getString("group_code"),agent && !"other".equals(id) ? r.getLong("active_customers") : null));
            }
        }
        return out;
    }

    private PreparedStatement agents(Connection db,Filter f,String suffix) throws SQLException {
        // Join the current directory once per user, not once per call.
        var sql = "WITH per_user AS (SELECT user_id,"+COLUMNS+" FROM llm.usage_calls"+f.where+" "+"""
                GROUP BY user_id)
                SELECT CASE WHEN agent_user_id IS NOT NULL THEN 'agent:'||agent_user_id
                            WHEN member_id IS NOT NULL THEN 'direct' ELSE 'other' END AS bucket_id,
                       null AS label,sum(requests) AS requests,sum(completed) AS completed,sum(tokens) AS tokens,
                       sum(dollars) AS dollars,sum(consumption) AS consumption,
                       null AS group_code,count(*) FILTER(WHERE completed>0) AS active_customers
                FROM per_user LEFT JOIN llm.customer_agents ON customer_user_id=user_id
                LEFT JOIN unnest(?::text[]) AS clients(member_id) ON member_id=user_id
                """ + suffix;
        var args = new ArrayList<>(f.args);
        args.add(memberIds(db));
        var query = db.prepareStatement(sql);
        bind(query,args.toArray());
        return query;
    }

    record Timeline(List<Long> starts,String expression) {}

    Timeline timeline(Boundary b) {
        var date = Instant.ofEpochMilli(b.from).atZone(store.zone);
        boolean hourly = date.toLocalDate().plusDays(1).atStartOfDay(store.zone).toInstant().toEpochMilli() == b.to;
        // Boundaries come solely from the reporting zone, including 23/25 hour days.
        // All boundaries are application-generated epoch milliseconds. One scan, including DST transitions.
        var starts = new ArrayList<Long>();
        while (date.toInstant().toEpochMilli() < b.to) {
            starts.add(date.toInstant().toEpochMilli());
            date = hourly ? date.plusHours(1) : date.toLocalDate().plusDays(1).atStartOfDay(store.zone);
        }
        var bounds = starts.stream().map(Object::toString).collect(java.util.stream.Collectors.joining(","));
        return new Timeline(starts, "width_bucket(finished,ARRAY[" + bounds + "]::bigint[])");
    }

    private List<Bucket> trend(Connection db, Filter f) throws SQLException {
        if (f.boundary.to == ALL_HISTORY_END) return List.of();
        var time = timeline(f.boundary);
        var starts = time.starts;
        var bins = new ArrayList<Bucket>();
        var grouped = new java.util.HashMap<Integer,Bucket>();
        try (var q = f.query(db,time.expression+" AS bin,"+COLUMNS," GROUP BY bin"); var r = q.executeQuery()) {
            while (r.next()) {
                int bin = r.getInt("bin") - 1;
                grouped.put(bin,new Bucket(starts.get(bin).toString(),null,r.getLong("requests"),
                        r.getLong("completed"),lng(r,"tokens"),usd(r.getBigDecimal("dollars"),12),
                        usd(r.getBigDecimal("consumption"),16),null,null));
            }
        }
        for (int i=0; i<starts.size(); i++)
            bins.add(grouped.getOrDefault(i,new Bucket(starts.get(i).toString(),null,0,0,null,null,null,null,null)));
        return bins;
    }

    Report statistics(TaskCaller caller, Map<String,String> params) {
        if (params.containsKey("cursor") || params.containsKey("limit")) throw invalid();
        String by=params.getOrDefault("groupBy","model");
        if (!GROUPS.contains(by) || Set.of("user","group","agent").contains(by) && !"global".equals(params.get("scope"))) throw invalid();
        String sort = switch (params.getOrDefault("sort","value")) {
            case "value" -> "dollars";
            case "consumption" -> "consumption";
            case "tokens" -> "tokens";
            case "requests" -> "requests";
            default -> throw invalid();
        };
        return store.read(db -> {
            var f = new Filter(db,caller,params);
            var b = f.boundary;
            var totals = totals(db,f);
            var rows = buckets(db,f,by,sort);
            return new Report(f.snapshot,b.from,b.to,store.zone.getId(),store.created(),store.uncertain(b.from,b.to),
                    totals,trend(db,f),rows.subList(0,Math.min(rows.size(),100)),rows.size()>100);
        });
    }
}
