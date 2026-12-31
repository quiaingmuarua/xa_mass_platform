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
    public record Freshness(String status, Long updatedAt) {}
    public record Line(String callId, UsageController.RecentCall call, UsagePricing.Price price,
                       UsagePricing.Status pricing, String valuePoints, String originalValue,
                       String groupIdentity, String groupId, String groupName, String multiplier,
                       UsagePricing.ConsumptionStatus consumptionPricing, String consumptionPoints, Boolean chargeCredits,
                       String debitStatus, String debitedPoints, Boolean finalOutput, String pricingReason,
                       LocalDate postingDay, String agency) {}
    public record History(List<Line> rows, String snapshot, String nextCursor, boolean gap, boolean scanLimited, long readAt) {}
    public record Portion(Long tokens, long samples, String valuePoints, String consumptionPoints, String priorValueUsd) {}
    public record Totals(long requests, long completed, long failures, long interruptions, long activeUsers, long priced, long estimated,
                         long unpriced, long incomplete, String valuePoints, String estimatedPoints,
                         Portion input, Portion output, Portion cacheRead, Portion cacheWrite,
                         Long failedTokens, String failedPoints, long failedSamples, long failedValued,
                         Double cacheRatio, long cacheSamples, Double firstP90, long firstSamples,
                         Double speedP50, long speedSamples,
                         String consumptionPoints, String consumptionEstimatedPoints, long consumptionValued,
                         long consumptionEstimated, long free, long consumptionUnpriced, long consumptionIncomplete,
                         long legacy, String failedConsumptionPoints, long failedConsumptionValued,String debitedPoints,long debitCount,
                         String priorValueUsd, String priorEstimatedUsd, String priorFailedUsd) {}
    public record Bucket(String id, String name, long requests, long completed, Long tokens, String valuePoints,
                         String consumptionPoints, String groupId, Long activeCustomers, String priorValueUsd) {}
    public record Report(String snapshot, long from, long to, String zone, Integer fixedSeconds, long createdAt, boolean gap,
                         Totals totals, List<Bucket> trend, List<Bucket> ranking, boolean truncated, Freshness freshness) {}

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
    private static final String SPEED = "duration>0 AND output IS NOT NULL AND "+UsageSums.FINAL_OUTPUT;
    private static final String FIRST = "streaming AND first_text IS NOT NULL";
    private static final String SUCCESS = "outcome='completed'";
    static final int MAX_ANALYSIS = 50_000;
    private static final String RECENT = " ORDER BY finished DESC,seq DESC";
    private static final Set<String> INDEXED = Set.of("scope","user","period","from","to","snapshot","cursor","limit");

    static boolean indexedHistory(Map<String,String> params) {
        return params.containsKey("messageId") || params.containsKey("callId") || INDEXED.containsAll(params.keySet());
    }
    enum View { HISTORY, BASIC, ANALYSIS }

    static View view(Map<String,String> params) {
        return switch (params.getOrDefault("view","basic")) {
            case "basic" -> View.BASIC;
            case "analysis" -> View.ANALYSIS;
            default -> throw invalid();
        };
    }
    private final SecretKey cursorKey;
    final UsageReconciliation reconciliation;
    private final UsageStore store;
    private final UserDirectory directory;

    UsageQueries(UsageStore store, UserDirectory directory) {
        this.store = store;
        this.directory = directory;
        reconciliation=new UsageReconciliation(store,this,directory);
        try { cursorKey = KeyGenerator.getInstance("AES").generateKey(); }
        catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    record Boundary(long high, long from, long to, long time, long seq, long rosterCalls, long videoReceipts) {
        Boundary(long high, long from, long to, long time, long seq, long calls) { this(high,from,to,time,seq,calls,-1); }
        Boundary(long high, long from, long to, long time, long seq) { this(high,from,to,time,seq,-1,-1); }
    }
    static Failure invalid() { return new Failure(400,"invalid_usage_query"); }

    // The caller may not learn the global sequence, even from a personal cursor.
    String seal(Boundary b, byte[] scope) {
        try {
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE,cursorKey);
            cipher.updateAAD(scope);
            var bytes = ByteBuffer.allocate(56).putLong(b.high).putLong(b.from).putLong(b.to)
                    .putLong(b.time).putLong(b.seq).putLong(b.rosterCalls).putLong(b.videoReceipts).array();
            var result = cipher.doFinal(bytes);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(
                    ByteBuffer.allocate(12+result.length).put(cipher.getIV()).put(result).array());
        } catch (GeneralSecurityException error) { throw UsageStore.unavailable(); }
    }

    Boundary open(String ticket, byte[] scope) {
        try {
            var input = Base64.getUrlDecoder().decode(ticket);
            if (input.length != 84) throw invalid();
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE,cursorKey,new GCMParameterSpec(128,input,0,12));
            cipher.updateAAD(scope);
            var b = ByteBuffer.wrap(cipher.doFinal(input,12,input.length-12));
            return new Boundary(b.getLong(),b.getLong(),b.getLong(),b.getLong(),b.getLong(),b.getLong(),b.getLong());
        } catch (GeneralSecurityException | IllegalArgumentException invalidCursor) { throw invalid(); }
    }

    final class Filter {
        final List<Object> args = new ArrayList<>();
        final String where;
        final UsageController.Visibility access;
        final boolean global;
        final Boundary boundary;
        final byte[] scope;
        final String snapshot;
        final Freshness freshness;
        final boolean daily;
        final String source;
        final String indexedWhere;
        final int indexedArgs;
        final boolean guardPage;
        final CustomerUsage.Videos videos;

        Filter(Connection db, TaskCaller caller, Map<String,String> params, CustomerUsage.Roster customers, View view) throws SQLException {
            daily=view==View.BASIC;
            source=daily ? "llm.usage_user_day" : customers!=null && view==View.HISTORY
                    ? CustomerUsage.CUSTOMER_HISTORY : "llm.usage_calls";
            access = customers == null ? UsageController.Visibility.of(caller) : UsageController.Visibility.PERSONAL;
            var options = new TreeMap<>(params);
            if (view!=View.HISTORY) options.remove("view");
            String cursor = options.remove("cursor");
            String token = options.remove("snapshot");
            options.remove("groupBy");
            options.remove("sort");
            options.remove("limit");
            var callerScope = options.getOrDefault("scope","me");
            if (!Set.of("me","global").contains(callerScope)) throw invalid();
            global = callerScope.equals("global");
            if (global) caller.require("projects.manage", ChatChannel.PROJECT);
            if (!global && customers == null && (options.containsKey("user") || options.containsKey("group"))) throw invalid();
            if (!global && customers == null && (options.containsKey("agentId") || options.containsKey("customerKind"))) throw invalid();
            try {
                if (options.containsKey("consumptionPricing"))
                    UsagePricing.ConsumptionStatus.valueOf(options.get("consumptionPricing"));
                String group = options.get("group");
                if (group != null && !Set.of("legacy","unassigned").contains(group)
                        && !UUID.fromString(group).toString().equals(group)) throw invalid();
            } catch (IllegalArgumentException malformed) { throw invalid(); }
            if (!access.runtime() && options.containsKey("worker")
                    || access == UsageController.Visibility.PERSONAL
                    && !Collections.disjoint(options.keySet(), Set.of("host", "instance")))
                throw new Failure(403,"usage_access_denied");
            var key = new StringBuilder(caller.identityKey()).append('|').append(access);
            if (customers != null) customers.bindScope(key);
            options.forEach((k,v) -> key.append('|').append(k).append(':').append(v.length()).append(':').append(v));
            scope = key.toString().getBytes(StandardCharsets.UTF_8);
            if (cursor != null && token != null) throw invalid();
            var state=daily ? store.rollup.progress(db) : null;
            freshness=daily ? state.freshness() : new Freshness("exact",System.currentTimeMillis());
            boundary = cursor != null ? open(cursor,scope) : token != null ? open(token,scope) :
                    range(options,store.zone,daily ? state.high() : latest(db));
            if (daily) state.requireDay(date(boundary.from,store.zone));
            if (daily && ("15m".equals(options.get("period")) || boundary.to==ALL_HISTORY_END)) throw invalid();
            var sql = new StringBuilder(daily ? " WHERE report_day>=? AND report_day<?" : " WHERE finished>=? AND finished<? AND seq<=?");
            if (daily) {
                args.add(date(boundary.from,store.zone));
                args.add(date(boundary.to,store.zone));
            } else {
                args.add(boundary.from);
                args.add(boundary.to);
                args.add(boundary.high);
            }
            // A requested customer has already been checked against the caller's authorized roster.
            String user=!global && customers==null ? caller.userId() : options.remove("user");
            if (user!=null) {
                sql.append(" AND user_id=?");
                args.add(user);
            } else if (customers!=null) {
                sql.append(" AND user_id=ANY(?)");
                args.add(db.createArrayOf("text",customers.ids()));
            }
            indexedWhere=sql.toString();
            indexedArgs=args.size();
            guardPage=view==View.HISTORY && !indexedHistory(params);
            if (customers != null) {
                for (var option : List.of("search","activity","agentId","customerKind")) options.remove(option);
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
                    sql.append("direct".equals(kind) ? " AND user_id IN " : " AND user_id NOT IN ")
                            .append("(SELECT user_id FROM llm.customers)");
                }
            }
            for (var entry : options.entrySet()) {
                if (Set.of("scope","period","from","to").contains(entry.getKey())) continue;
                if (daily) throw invalid();
                if ("streaming".equals(entry.getKey())) {
                    if (customers != null || !Set.of("true","false").contains(entry.getValue())) throw invalid();
                    sql.append(" AND streaming=?");
                    args.add(Boolean.valueOf(entry.getValue()));
                    continue;
                }
                var col = FIELDS.get(entry.getKey());
                if (customers != null && entry.getKey().equals("outcome")) col = CustomerUsage.OUTCOME;
                if (col == null) throw invalid();
                sql.append(" AND ").append(col).append("=?");
                try {
                    args.add(col.equals("call_id") ? java.util.UUID.fromString(entry.getValue()) : entry.getValue());
                } catch (IllegalArgumentException malformed) { throw invalid(); }
            }
            where = sql.toString();
            // Only customer reports read video rows. An immutable receipt count on the
            // authorized roster catches late completions independently of the Messages writer.
            videos=customers==null?null:new CustomerUsage.Videos(db,customers,boundary,view,where,args);
            if (view==View.ANALYSIS) checkCandidates(db,options,user);
            long calls=-1;
            if (daily && customers!=null && (token==null || boundary.high!=state.high())) {
                // For this fixed roster and date range every newly included call increments
                // requests, even a late, failed, unpriced or zero-value call. An unrelated
                // customer's activity cannot invalidate an unchanged list or export.
                try (var q=query(db,"coalesce(sum(requests),0)",""); var r=q.executeQuery()) {
                    r.next();
                    calls=r.getLong(1);
                }
            }
            if (daily && boundary.high!=state.high() &&
                    (boundary.high>state.high() || calls<0 || boundary.rosterCalls!=calls))
                throw new Failure(409,"usage_snapshot_changed");
            snapshot = token!=null ? token : seal(new Boundary(boundary.high,boundary.from,boundary.to,0,0,calls,videos==null?-1:videos.count),scope);
        }

        private void checkCandidates(Connection db,Map<String,String> options,String user) throws SQLException {
            // Bound the indexed input *before* sparse filters, aggregation and percentile sorts.
            // Count neither an agent's neighbours nor other users for a personal drill-down.
            String index=""; Object value=null;
            if (options.containsKey("callId")) {
                index=" AND call_id=?"; value=java.util.UUID.fromString(options.get("callId"));
            } else if (options.containsKey("messageId")) {
                index=" AND message_id=?"; value=options.get("messageId");
            }
            boolean singleUser=user!=null && index.isEmpty();
            if (singleUser) {
                // One analysis permit. PG 17 prefetches bitmap heap reads only. Leave explicit
                // DBA settings and platforms without asynchronous I/O unchanged.
                try (var s=db.createStatement()) {
                    s.execute("SELECT set_config(name,'4',true) FROM pg_settings "+
                            "WHERE name='effective_io_concurrency' AND source='default' AND setting='1'");
                }
            }
            // New calls on scattered pages may not be all-visible. Project a field required
            // by the report so PG can choose a bitmap heap scan instead of serial visibility
            // probes. Keep the time order for the global range and very active users.
            // Reuse the report's user, dates and committed sequence even when changing dimensions.
            long budget=MAX_ANALYSIS-(videos==null?0:videos.count);
            if (budget<0) throw new Failure(422,"usage_analysis_too_large");
            var sql="SELECT "+(singleUser ? "amount" : "1")+" FROM "+source+indexedWhere+index+
                    (index.isEmpty() ? RECENT : "")+" LIMIT 1 OFFSET "+budget;
            try (var q=db.prepareStatement(sql)) {
                bind(q,args.subList(0,indexedArgs).toArray());
                if (value!=null) q.setObject(indexedArgs+1,value);
                try (var r=q.executeQuery()) {
                    if (r.next()) throw new Failure(422,"usage_analysis_too_large");
                }
            }
        }

        PreparedStatement query(Connection db, String columns, String suffix, Object... extra) throws SQLException {
            var p = db.prepareStatement("SELECT " + columns + " FROM "+source+where+suffix);
            bind(p,args.toArray());
            for (int i=0;i<extra.length;i++) p.setObject(1+args.size()+i,extra[i]);
            return p;
        }

        PreparedStatement pageQuery(Connection db,String columns,int limit) throws SQLException {
            String seek=boundary.seq==0 ? "" : " AND (finished,seq)<(?,?)";
            String suffix=RECENT+" LIMIT "+(limit+1);
            if (!guardPage) return query(db,columns,seek+suffix,
                    boundary.seq==0 ? new Object[0] : new Object[]{boundary.time,boundary.seq});
            // Stop as soon as a page fills. An extra row signals an unfinished search even if
            // no predicate matched. Never return it as a receipt or silently truncate the range.
            String predicates=where.substring(indexedWhere.length());
            String sql="SELECT "+columns+("*".equals(columns) ? "" : ",candidate_no")+
                    " FROM (SELECT *,row_number() OVER ("+RECENT+") AS candidate_no FROM "+source+
                    indexedWhere+seek+RECENT+" LIMIT "+(MAX_ANALYSIS+1)+") candidates "+
                    "WHERE candidate_no>"+MAX_ANALYSIS+" OR (true"+predicates+")"+suffix;
            var values=new ArrayList<>(args);
            if (boundary.seq!=0) values.addAll(indexedArgs,List.of(boundary.time,boundary.seq));
            var query=db.prepareStatement(sql);
            bind(query,values.toArray());
            return query;
        }
    }

    static LocalDate date(long time,ZoneId zone) { return Instant.ofEpochMilli(time).atZone(zone).toLocalDate(); }

    private static long latest(Connection db) throws SQLException {
        try (var s = db.createStatement()) { return number(s,"SELECT coalesce(max(seq),0) FROM llm.usage_calls"); }
    }

    static Boundary range(Map<String,String> p, ZoneId zone,long high) {
        return range(p,zone,high,Instant.now());
    }

    static Boundary range(Map<String,String> p, ZoneId zone,long high,Instant now) {
        if ((p.containsKey("messageId") || p.containsKey("callId")) &&
                Collections.disjoint(p.keySet(),Set.of("from","to","period")))
            return new Boundary(high,0,ALL_HISTORY_END,0,0);
        var today = now.atZone(zone).toLocalDate();
        LocalDate start = today, end = today.plusDays(1);
        try {
            if (p.containsKey("from") || p.containsKey("to")) {
                if (p.containsKey("period") || !p.containsKey("to") || !p.containsKey("from")) throw invalid();
                start = LocalDate.parse(p.get("from"));
                end = LocalDate.parse(p.get("to"));
            } else switch (p.getOrDefault("period","7d")) {
                case "15m" -> {
                    long until=now.toEpochMilli()+1;
                    return new Boundary(high,until-900_000L,until,0,0);
                }
                case "today" -> {}
                case "yesterday" -> { start = today.minusDays(1); end = today; }
                case "7d" -> start = today.minusDays(6);
                case "30d" -> start = today.minusDays(29);
                case "month" -> start = today.withDayOfMonth(1);
                case "previous" -> { end = today.withDayOfMonth(1); start = end.minusMonths(1); }
                default -> throw invalid();
            }
            if (!end.isAfter(start) || start.isBefore(today.minusDays(UsageRollup.DAYS-1)) ||
                    end.isAfter(today.plusDays(1))) throw new Failure(400,"usage_date_range");
            return new Boundary(high,start.atStartOfDay(zone).toInstant().toEpochMilli(),
                    end.atStartOfDay(zone).toInstant().toEpochMilli(),0,0);
        } catch (DateTimeException error) { throw new Failure(400,"usage_date_range"); }
    }

    // Opt-in only. The cache holds immutable redacted pages, never a caller credential,
    // live account state, an exact receipt lookup or a snapshot used by reconciliation.
    private record Observation(String identity,UsageController.Visibility visibility,Map<String,String> params,
                               ZoneId zone,long from,long to) {}
    private final com.github.benmanes.caffeine.cache.Cache<Observation,History> observations=
            com.github.benmanes.caffeine.cache.Caffeine.newBuilder().maximumSize(128)
                    .expireAfterWrite(Duration.ofSeconds(5)).build();

    History history(TaskCaller caller, Map<String,String> params) {
        caller.require("chat.use",ChatChannel.PROJECT);
        if (params.containsKey("reconciliation")) return reconciliation.history(caller,params);
        if (!params.containsKey("observe")) return readHistory(caller,params);
        var p=new HashMap<>(params);
        if (!"true".equals(p.remove("observe"))) throw invalid();
        if ("global".equals(p.get("scope"))) caller.require("projects.manage",ChatChannel.PROJECT);
        if (!Collections.disjoint(p.keySet(),Set.of("callId","messageId","cursor","snapshot","agentId","customerKind"))
                || "15m".equals(p.get("period"))) return readHistory(caller,p);
        var window=range(p,store.zone,0);
        if (store.uncertain(window.from,window.to)) return readHistory(caller,p);
        var key=new Observation(caller.identityKey(),UsageController.Visibility.of(caller),Map.copyOf(p),
                store.zone,window.from,window.to);
        var result=observations.get(key,k->readHistory(caller,k.params));
        if (result.gap || store.uncertain(window.from,window.to)) {
            observations.invalidate(key);
            if (!result.gap) return readHistory(caller,p);
        }
        return result;
    }

    private History readHistory(TaskCaller caller, Map<String,String> params) {
        if (params.containsKey("sort") || params.containsKey("groupBy")) throw invalid();
        // Deployment also checks the most recent completed calls. That query still
        // has the page scan limit, but cannot be starved by two busy dashboards.
        boolean completed="completed".equals(params.get("outcome")) &&
                params.keySet().stream().allMatch(key->key.equals("outcome") || INDEXED.contains(key));
        return store.history(indexedHistory(params) || completed,db -> {
            var f = new Filter(db,caller,params,null,View.HISTORY);
            var page = page(db,f,params,"*",(row,n) -> line(row,f.access,f.global,n));
            return new History(List.copyOf(page.rows),f.snapshot,page.nextCursor,store.uncertain(f.boundary.from,f.boundary.to),
                    false,f.freshness.updatedAt());
        });
    }

    static int limit(Map<String,String> params) {
        int limit;
        try { limit=Integer.parseInt(params.getOrDefault("limit","50")); }
        catch (NumberFormatException invalid) { throw invalid(); }
        if (limit < 1 || limit > 100) throw invalid();
        return limit;
    }

    record Page<T>(List<T> rows,String nextCursor) {}
    interface Projection<T> { T row(ResultSet row,long ordinal) throws SQLException; }

    <T> Page<T> page(Connection db, Filter f, Map<String,String> params, String columns, Projection<T> projection) throws SQLException {
        int limit=limit(params);
        var b = f.boundary;
        var rows = new ArrayList<T>();
        String next = null;
        try (var query = f.pageQuery(db,columns,limit); var r = query.executeQuery()) {
            long time=0, seq=0;
            while (r.next()) {
                if (f.guardPage && r.getLong("candidate_no")>MAX_ANALYSIS)
                    throw new Failure(422,"usage_history_too_sparse");
                if (rows.size() == limit) {
                    next = seal(new Boundary(b.high,b.from,b.to,time,seq,-1,f.videos==null?-1:f.videos.count),f.scope);
                    break;
                }
                time = r.getLong("finished");
                seq = r.getLong("seq");
                rows.add(projection.row(r,rows.size()+1));
            }
        }
        return new Page<>(rows,next);
    }

    private static Portion portion(ResultSet r, String field, String value) throws SQLException {
        return new Portion(lng(r,field),r.getLong(field+"_samples"),usd(r.getBigDecimal(value.replace("_value","_points")),12),
                usd(r.getBigDecimal("actual_"+value),16),usd(r.getBigDecimal(value),12));
    }

    static Totals totals(Connection db, Filter f) throws SQLException {
        String extras=f.daily
                ? ",count(DISTINCT user_id) FILTER(WHERE completed>0) AS active_users,0 AS firsts,0 AS speeds"
                : """
                ,count(DISTINCT user_id) FILTER(WHERE outcome='completed') AS active_users,
                percentile_disc(0.90) WITHIN GROUP (ORDER BY first_text) FILTER
                    (WHERE outcome='completed' AND streaming AND first_text IS NOT NULL) AS p90,
                percentile_cont(0.50) WITHIN GROUP (ORDER BY 1e9::double precision*output/duration) FILTER
                    (WHERE outcome='completed' AND duration>0 AND output IS NOT NULL) AS p50
                """ + ",count(*) FILTER(WHERE "+SUCCESS+" AND "+FIRST+") AS firsts"+
                ",count(*) FILTER(WHERE "+SUCCESS+" AND "+SPEED+") AS speeds";
        String sql = UsageSums.totals(f.daily)+extras;
        try (var query = f.query(db,sql,""); var r = query.executeQuery()) {
            if (!r.next()) throw new SQLException("Missing totals");
            long firsts=r.getLong("firsts"), speeds=r.getLong("speeds"), inputs=r.getLong("inputs");
            return new Totals(r.getLong("requests"),r.getLong("completed"),r.getLong("failures"),
                    r.getLong("interruptions"),r.getLong("active_users"),
                    r.getLong("priced"),r.getLong("estimated"),r.getLong("unpriced"),r.getLong("incomplete"),
                    usd(r.getBigDecimal("service_points"),12),usd(r.getBigDecimal("estimated_points"),12),portion(r,"input","input_value"),
                    portion(r,"output","output_value"),portion(r,"cache_read","read_value"),portion(r,"cache_write","write_value"),
                    lng(r,"failed_tokens"),usd(r.getBigDecimal("failed_points"),12),r.getLong("failed_samples"),r.getLong("failed_valued"),
                    inputs > 0 ? (double)r.getLong("reads")/inputs : null,r.getLong("cache_samples"),
                    firsts==0 ? null : r.getLong("p90")/1e6,firsts,speeds==0 ? null : r.getDouble("p50"),speeds,
                    usd(r.getBigDecimal("consumption"),16),usd(r.getBigDecimal("estimated_amount"),16),
                    r.getLong("valued"),r.getLong("actual_estimated"),r.getLong("free"),r.getLong("actual_unpriced"),
                    r.getLong("actual_incomplete"),r.getLong("legacy"),usd(r.getBigDecimal("failed_amount"),16),
                    r.getLong("failed_actual"),usd(r.getBigDecimal("debited"),16),r.getLong("debit_count"),
                    usd(r.getBigDecimal("dollars"),12),usd(r.getBigDecimal("estimates"),12),usd(r.getBigDecimal("failed_usd"),12));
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
                f.query(db,FIELDS.get(by)+" AS bucket_id,"+label+" AS label,"+UsageSums.ranking(f.daily)+","+code+" AS group_code",suffix);
                var r=q.executeQuery()) {
            while (r.next()) {
                String id = r.getString(1);
                String name = r.getString(2);
                if (agent && id.startsWith("agent:")) {
                    var owner = directory.findUser(id.substring(6));
                    if (owner != null) name = owner.displayName();
                }
                out.add(new Bucket(id,name,r.getLong(3),r.getLong(4),
                    lng(r,"tokens"),usd(r.getBigDecimal("service_points"),12),usd(r.getBigDecimal("consumption"),16),
                    r.getString("group_code"),agent && !"other".equals(id) ? r.getLong("active_customers") : null,usd(r.getBigDecimal("dollars"),12)));
            }
        }
        return out;
    }

    private PreparedStatement agents(Connection db,Filter f,String suffix) throws SQLException {
        // Join the current directory once per user, not once per call.
        var sql = "WITH per_user AS (SELECT user_id,"+UsageSums.ranking(f.daily)+" FROM "+f.source+f.where+" "+"""
                GROUP BY user_id)
                SELECT CASE WHEN agent_user_id IS NOT NULL THEN 'agent:'||agent_user_id
                            WHEN clients.user_id IS NOT NULL THEN 'direct' ELSE 'other' END AS bucket_id,
                       null AS label,sum(requests) AS requests,sum(completed) AS completed,sum(tokens) AS tokens,
                       sum(dollars) AS dollars,sum(service_points) AS service_points,sum(consumption) AS consumption,
                       null AS group_code,count(*) FILTER(WHERE completed>0) AS active_customers
                FROM per_user LEFT JOIN llm.customer_agents ON customer_user_id=user_id
                LEFT JOIN llm.customers AS clients ON clients.user_id=per_user.user_id
                """ + suffix;
        var args = new ArrayList<>(f.args);
        var query = db.prepareStatement(sql);
        bind(query,args.toArray());
        return query;
    }

    record Timeline(List<Long> starts,String expression) {}

    Timeline timeline(Boundary b,boolean daily) {
        var date = Instant.ofEpochMilli(b.from).atZone(store.zone);
        boolean minute = !daily && b.to-b.from==900_000L;
        boolean hourly = !daily && date.toLocalDate().plusDays(1).atStartOfDay(store.zone).toInstant().toEpochMilli() == b.to;
        // Boundaries come solely from the reporting zone, including 23/25 hour days.
        // All boundaries are application-generated epoch milliseconds. One scan, including DST transitions.
        var starts = new ArrayList<Long>();
        while (date.toInstant().toEpochMilli() < b.to) {
            starts.add(date.toInstant().toEpochMilli());
            date = minute ? date.plusMinutes(1) : hourly ? date.plusHours(1) :
                    date.toLocalDate().plusDays(1).atStartOfDay(store.zone);
        }
        if (daily) return new Timeline(starts,"1+(report_day-DATE '"+date(b.from,store.zone)+"')");
        var bounds = starts.stream().map(Object::toString).collect(java.util.stream.Collectors.joining(","));
        return new Timeline(starts, "width_bucket(finished,ARRAY[" + bounds + "]::bigint[])");
    }

    private List<Bucket> trend(Connection db, Filter f) throws SQLException {
        if (f.boundary.to == ALL_HISTORY_END) return List.of();
        var time = timeline(f.boundary,f.daily);
        var starts = time.starts;
        var bins = new ArrayList<Bucket>();
        var grouped = new java.util.HashMap<Integer,Bucket>();
        try (var q = f.query(db,time.expression+" AS bin,"+UsageSums.ranking(f.daily)," GROUP BY bin"); var r = q.executeQuery()) {
            while (r.next()) {
                int bin = r.getInt("bin") - 1;
                grouped.put(bin,new Bucket(starts.get(bin).toString(),null,r.getLong("requests"),
                        r.getLong("completed"),lng(r,"tokens"),usd(r.getBigDecimal("service_points"),12),
                        usd(r.getBigDecimal("consumption"),16),null,null,usd(r.getBigDecimal("dollars"),12)));
            }
        }
        for (int i=0; i<starts.size(); i++)
            bins.add(grouped.getOrDefault(i,new Bucket(starts.get(i).toString(),null,0,0,null,null,null,null,null,null)));
        return bins;
    }

    Report statistics(TaskCaller caller, Map<String,String> params) {
        if (params.containsKey("cursor") || params.containsKey("limit")) throw invalid();
        var mode=view(params);
        boolean global="global".equals(params.get("scope"));
        String by=params.getOrDefault("groupBy",mode==View.ANALYSIS ? "model" : global ? "user" : null);
        if (by!=null && (!GROUPS.contains(by) || Set.of("user","group","agent").contains(by) && !global ||
                mode==View.BASIC && !Set.of("user","agent").contains(by))) throw invalid();
        String sort = switch (params.getOrDefault("sort","consumption")) {
            case "value" -> "service_points";
            case "consumption" -> "consumption";
            case "tokens" -> "tokens";
            case "requests" -> "requests";
            default -> throw invalid();
        };
        return store.read(mode==View.ANALYSIS,db -> {
            var f = new Filter(db,caller,params,null,mode);
            var b = f.boundary;
            var totals = totals(db,f);
            var rows = by==null ? List.<Bucket>of() : buckets(db,f,by,sort);
            return new Report(f.snapshot,b.from,b.to,store.zone.getId(),store.fixedSeconds(),store.created(),store.uncertain(b.from,b.to),
                    totals,trend(db,f),rows.subList(0,Math.min(rows.size(),100)),rows.size()>100,f.freshness);
        });
    }
}
