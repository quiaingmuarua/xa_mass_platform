package com.xa.mass.shortsse;

import static com.xa.mass.shortsse.UsageDatabase.lng;
import static com.xa.mass.shortsse.UsagePricing.usd;
import static com.xa.mass.shortsse.UsageQueries.invalid;

import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.sql.*;
import java.util.*;
import java.util.function.Supplier;

/** Customer reports share the Usage window and its ledger. Only this projection crosses the Agent boundary. */
public final class CustomerUsage {
    static final String OUTCOME = "(CASE outcome WHEN 'completed' THEN 'completed' " +
            "WHEN 'interrupted' THEN 'interrupted' ELSE 'failed' END)";
    private static final Set<String> COMMON = Set.of("period","from","to","user","model","outcome",
            "consumptionPricing","snapshot","agentId","customerKind");
    private static final Set<String> LIST = Set.of("search","activity","sort","page","limit");
    public record Metrics(long requests,long completed,Long input,Long output,Long cacheRead,Long cacheWrite,
                          Long tokens,String consumptionPoints,long valued,long free,long estimated,String estimatedPoints,
                          long unpriced,long incomplete,long legacy,String failedPoints,Long failedTokens,long failedSamples,Long lastCall,String debitedPoints) {}
    public record Customer(String userId,String displayName,boolean grouped,
                           @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                           String agentId,Metrics usage) {}
    public sealed interface CustomerList permits Customers,CustomerDirectory {}
    public record Customers(long from,long to,String zone,String snapshot,boolean gap,long total,List<Customer> rows,
                            UsageQueries.Freshness freshness) implements CustomerList {}
    public record CustomerChoice(String userId,String displayName) {}
    public record CustomerDirectory(long total,List<CustomerChoice> rows) implements CustomerList {}
    public record Point(String id,String name,long requests,long completed,Long tokens,String consumptionPoints) {}
    public record Overview(long from,long to,String zone,String snapshot,boolean gap,int customers,long activeCustomers,
                           Metrics totals,List<Point> trend,List<Point> users,List<Point> models,
                           UsageQueries.Freshness freshness) {}
    public record Detail(String userId,String displayName,long finishedAt,String model,Long input,Long output,
                         Long cacheRead,Long cacheWrite,String consumptionPoints,String consumptionPricing,String outcome,String debitedPoints,String debitStatus) {}
    public record Details(long from,long to,String zone,String snapshot,boolean gap,List<Detail> rows,String nextCursor) {}

    record Person(String id,String name,boolean grouped,String agentId,String agentName) {}
    record Roster(boolean delegated,SortedMap<String,Person> entries) {
        String[] ids() { return entries.keySet().toArray(String[]::new); }
        void bindScope(StringBuilder key) {
            key.append("|customers|").append(delegated);
            for (var p : entries.values()) {
                key.append('|').append(p.id).append(':').append(p.name.length()).append(':').append(p.name)
                        .append(':').append(p.grouped).append(':').append(p.agentId);
                if (p.agentName != null) key.append(':').append(p.agentName.length()).append(':').append(p.agentName);
            }
        }
    }

    private final UsageStore store;
    private final UsageQueries queries;
    private final UserDirectory users;
    private final Supplier<Set<String>> grouped;

    CustomerUsage(UsageStore store, UsageQueries queries, UserDirectory users, Supplier<Set<String>> grouped) {
        this.store = store;
        this.queries = queries;
        this.users = users;
        this.grouped = grouped;
    }

    private Roster roster(Connection db, TaskCaller caller, Map<String,String> params, Set<String> additional)
            throws SQLException {
        boolean delegated = !caller.allowed("projects.manage",ChatChannel.PROJECT);
        if (delegated) {
            caller.require("chat.customers.view",ChatChannel.PROJECT);
            if (params.containsKey("agentId") || params.containsKey("customerKind")) throw invalid();
        } else {
            caller.require("projects.manage",ChatChannel.PROJECT);
            caller.requirePermission("chat.use");
            caller.requireProject(ChatChannel.PROJECT);
        }
        for (String field : params.keySet())
            if (!COMMON.contains(field) && !additional.contains(field)) throw invalid();
        if (params.containsKey("outcome") && !Set.of("completed","interrupted","failed").contains(params.get("outcome")))
            throw invalid();
        String owner = delegated ? caller.userId() : params.get("agentId");
        String kind = params.get("customerKind");
        if (kind != null && (owner != null || !Set.of("direct","managed").contains(kind))) throw invalid();
        if (owner != null) {
            var account = users.findUser(owner);
            if (account == null || !users.allowed(owner,"chat.customers.view",ChatChannel.PROJECT) || delegated && !account.enabled())
                throw new Failure(403,"usage_access_denied");
        }
        String requested = params.get("user");
        String search = params.getOrDefault("search","").toLowerCase(Locale.ROOT);
        var enrolled = grouped.get();
        var result = new TreeMap<String,Person>();
        // A scoped query never reads another partner's roster. Keep customers without calls.
        var lookup = "SELECT c.user_id,agent_user_id FROM llm.customers c LEFT JOIN llm.customer_agents a ON a.customer_user_id=c.user_id WHERE true"+
                (owner==null ? "" : " AND agent_user_id=?")+(requested==null ? "" : " AND c.user_id=?");
        var agents = new HashMap<String,String>();
        try (var q = db.prepareStatement(lookup)) {
            if (owner != null) q.setString(1,owner);
            if (requested != null) q.setString(owner==null ? 1 : 2,requested);
            q.setFetchSize(128);
            try (var rows = q.executeQuery()) {
                while (rows.next()) agents.put(rows.getString(1),rows.getString(2));
            }
        }
        agents.keySet().stream().map(users::findUser).forEach(u -> {
            if (u == null) return;
            String id=u.userId(), name=u.displayName(), agent=agents.get(id);
            if (requested != null && !requested.equals(id)) return;
            if ("direct".equals(kind) && agent != null || "managed".equals(kind) && agent == null) return;
            if (!id.contains(search) && !name.toLowerCase(Locale.ROOT).contains(search)) return;
            if ("unassigned".equals(params.get("activity")) && enrolled.contains(id)) return;
            var account = delegated || agent == null ? null : users.findUser(agent);
            result.put(id,new Person(id,name,enrolled.contains(id),delegated ? null : agent,
                    account == null ? null : account.displayName()));
        });
        if (requested != null && !result.containsKey(requested)) throw new Failure(404,"customer_unavailable");
        return new Roster(delegated,result);
    }

    private static Metrics metrics(ResultSet r) throws SQLException {
        return new Metrics(r.getLong("requests"),r.getLong("completed"),lng(r,"input"),lng(r,"output"),
                lng(r,"cache_read"),lng(r,"cache_write"),lng(r,"tokens"),usd(r.getBigDecimal("consumption"),16),
                r.getLong("valued"),r.getLong("free"),r.getLong("actual_estimated"),usd(r.getBigDecimal("estimated_amount"),16),
                r.getLong("actual_unpriced"),r.getLong("actual_incomplete"),r.getLong("legacy"),
                usd(r.getBigDecimal("failed_amount"),16),lng(r,"failed_tokens"),r.getLong("failed_samples"),lng(r,"last_call"),usd(r.getBigDecimal("debited"),16));
    }

    public record AgentMonth(long activeCustomers, long completed, long valued, String consumptionPoints, boolean gap,
                             UsageQueries.Freshness freshness) {}
    record Month(Map<String,AgentMonth> totals,boolean gap,UsageQueries.Freshness freshness) {
        AgentMonth forAgent(String id) { return totals.getOrDefault(id,new AgentMonth(0,0,0,null,gap,freshness)); }
    }

    // Read all agent summaries in one bounded report. The account picker never runs this query.
    static Month monthly(UsageStore store) {
        return store.read(db -> {
            var results = new HashMap<String,AgentMonth>();
            var progress=store.rollup.progress(db);
            var window = UsageQueries.range(Map.of("period","month"),store.zone,progress.high());
            boolean gap = store.uncertain(window.from(),window.to());
            try (var q = db.prepareStatement("""
                    WITH per_user AS (
                        SELECT user_id,sum(completed) AS completed,sum(valued) AS valued,sum(consumption) AS consumption
                        FROM llm.usage_user_day WHERE completed>0 AND report_day>=? AND report_day<?
                        GROUP BY user_id
                    )
                    SELECT agent_user_id,count(*),sum(completed),sum(valued),sum(consumption)
                    FROM per_user JOIN llm.customer_agents ON customer_user_id=user_id GROUP BY agent_user_id
                    """)) {
                UsageDatabase.bind(q,UsageQueries.date(window.from(),store.zone),UsageQueries.date(window.to(),store.zone));
                try (var r=q.executeQuery()) {
                    while (r.next()) results.put(r.getString(1),new AgentMonth(
                            r.getLong(2),r.getLong(3),r.getLong(4),usd(r.getBigDecimal(5),16),gap,progress.freshness()));
                }
            }
            return new Month(results,gap,progress.freshness());
        });
    }

    Overview statistics(TaskCaller caller, Map<String,String> params) {
        var mode=UsageQueries.view(params);
        if (mode==UsageQueries.View.ANALYSIS && !params.containsKey("user")) throw new Failure(400,"customer_required");
        return store.read(mode==UsageQueries.View.ANALYSIS,db -> {
            var people = roster(db,caller,params,Set.of("view"));
            var f = queries.new Filter(db,caller,params,people,mode);
            var b = f.boundary;
            var time = queries.timeline(b,f.daily);
            // Only an explicit single-customer analysis reads calls or ranks models.
            var model=f.daily ? "null::text" : "model";
            var kind=f.daily ? "" : "WHEN grouping(model)=0 THEN 'model' ";
            var groups=f.daily ? "" : ",(model)";
            var sql = """
                    WITH grouped AS (
                      SELECT CASE WHEN grouping(user_id)=0 THEN 'user'
                    """+kind+" WHEN grouping(bin)=0 THEN 'time' ELSE 'total' END AS kind,user_id,"+model+
                    " AS model,bin,"+UsageSums.customers(f.daily)+
                    " FROM (SELECT *,"+time.expression()+" AS bin FROM "+f.source+f.where+
                    ") calls GROUP BY GROUPING SETS ((),(user_id),(bin)"+groups+")"+"""
                    ), ranked AS (
                      SELECT *,count(*) FILTER(WHERE kind='user' AND completed>0) OVER() AS active,
                             row_number() OVER (PARTITION BY kind ORDER BY consumption DESC NULLS LAST,user_id,model) AS position
                      FROM grouped
                    )
                    SELECT * FROM ranked WHERE position<=100 ORDER BY kind,position
                    """;
            var clients = new ArrayList<Point>();
            var models = new ArrayList<Point>();
            var trend = new ArrayList<Point>();
            for (long start : time.starts()) trend.add(new Point(Long.toString(start),null,0,0,null,null));
            Metrics totals=null;
            long active=0;
            try (var q=db.prepareStatement(sql)) {
                UsageDatabase.bind(q,f.args.toArray());
                try (var r=q.executeQuery()) {
                    while (r.next()) {
                        var metrics=metrics(r);
                        switch (r.getString("kind")) {
                            case "total" -> { totals=metrics; active=r.getLong("active"); }
                            case "user" -> {
                                var user=people.entries.get(r.getString("user_id"));
                                clients.add(point(user.id,user.name,metrics));
                            }
                            case "model" -> models.add(point(r.getString("model"),null,metrics));
                            case "time" -> {
                                int index=r.getInt("bin")-1;
                                trend.set(index,point(trend.get(index).id,null,metrics));
                            }
                        }
                    }
                }
            }
            return new Overview(b.from(),b.to(),store.zone.getId(),f.snapshot,store.uncertain(b.from(),b.to()),
                    people.entries.size(),active,Objects.requireNonNull(totals),trend,clients,models,f.freshness);
        });
    }

    private static Point point(String id,String name,Metrics m) {
        return new Point(id,name,m.requests,m.completed,m.tokens,m.consumptionPoints);
    }

    Details history(TaskCaller caller, Map<String,String> params) {
        if (!params.containsKey("user")) throw new Failure(400,"customer_required");
        return store.history(UsageQueries.indexedHistory(params),db -> {
            var people = roster(db,caller,params,Set.of("cursor","limit"));
            var f = queries.new Filter(db,caller,params,people,UsageQueries.View.HISTORY);
            var b = f.boundary;
            var page = queries.page(db,f,params,"""
                    seq,finished,user_id,model,input,output,cache_read,cache_write,consumption_amount,debited,coalesce(debit_status,'legacy') AS debit_status,
                    coalesce(consumption_pricing,'legacy') AS status,
                    """ + OUTCOME + " AS result", (r,n) -> {
                var user=people.entries.get(r.getString("user_id"));
                return new Detail(user.id,user.name,r.getLong("finished"),r.getString("model"),lng(r,"input"),
                        lng(r,"output"),lng(r,"cache_read"),lng(r,"cache_write"),
                        usd(r.getBigDecimal("consumption_amount"),16),r.getString("status"),r.getString("result"),usd(r.getBigDecimal("debited"),16),r.getString("debit_status"));
            });
            return new Details(b.from(),b.to(),store.zone.getId(),f.snapshot,store.uncertain(b.from(),b.to()),
                    page.rows(),page.nextCursor());
        });
    }

    private static int positive(Map<String,String> params,String name,int defaultValue,int max) {
        int n;
        try { n=Integer.parseInt(params.getOrDefault(name,Integer.toString(defaultValue))); }
        catch (NumberFormatException e) { throw invalid(); }
        if (n<1 || n>max) throw invalid();
        return n;
    }

    Customers list(TaskCaller caller,Map<String,String> params) {
        return query(caller,params,null);
    }

    // Choosing a customer must not depend on a finished or healthy daily projection.
    CustomerDirectory directory(TaskCaller caller,Map<String,String> params) {
        if (!Set.of("view","search","page","limit","agentId","customerKind").containsAll(params.keySet()))
            throw invalid();
        int size=positive(params,"limit",50,100);
        long offset=(long)(positive(params,"page",1,Integer.MAX_VALUE)-1)*size;
        return store.history(true,db -> {
            var people=roster(db,caller,params,Set.of("view","search","page","limit"));
            var rows=people.entries.values().stream().skip(offset).limit(size)
                    .map(p -> new CustomerChoice(p.id,p.name)).toList();
            return new CustomerDirectory(people.entries.size(),rows);
        });
    }

    void export(TaskCaller caller,Map<String,String> params,CustomerCsv csv) {
        if (!params.containsKey("snapshot") || params.containsKey("page") || params.containsKey("limit")) throw invalid();
        store.export(() -> {
            query(caller,params,csv);
            try { csv.send(); }
            catch (IOException failure) { throw new UncheckedIOException(failure); }
        });
    }

    // Pagination is over the already grouped directory. The ledger itself uses the shared time/sequence cursor.
    private Customers query(TaskCaller caller,Map<String,String> params,CustomerCsv csv) {
        int limit=positive(params,"limit",50,100), page=positive(params,"page",1,Integer.MAX_VALUE);
        String order = switch (params.getOrDefault("sort","consumption")) {
            case "consumption" -> "consumption";
            case "tokens" -> "tokens";
            case "completed" -> "completed";
            case "recent" -> "last_call";
            default -> throw invalid();
        };
        String activity = switch (params.getOrDefault("activity","all")) {
            case "all","unassigned" -> "";
            case "active" -> " WHERE completed>0";
            case "unused" -> " WHERE requests IS NULL";
            default -> throw invalid();
        };
        var opts = new HashMap<>(params);
        opts.remove("page");
        return store.read(csv != null,db -> {
            var people = roster(db,caller,opts,LIST);
            var f = queries.new Filter(db,caller,opts,people,UsageQueries.View.BASIC);
            var b = f.boundary;
            var rows = new ArrayList<Customer>();
            var sql = "WITH ledger AS (SELECT user_id,"+UsageSums.customers(true)+" FROM "+f.source+f.where+
                    " GROUP BY user_id) SELECT customer_id,ledger.*,count(*) OVER() AS total FROM unnest(?::text[]) AS roster(customer_id)"+
                    " LEFT JOIN ledger ON customer_id=user_id"+activity+" ORDER BY "+order+" DESC NULLS LAST,customer_id"+
                    (csv == null ? " LIMIT ? OFFSET ?" : " LIMIT "+(CustomerCsv.MAX_ROWS+1));
            long total=0;
            boolean gap=store.uncertain(b.from(),b.to());
            try (var q=db.prepareStatement(sql)) {
                UsageDatabase.bind(q,f.args.toArray());
                int i=f.args.size();
                q.setArray(++i,db.createArrayOf("text",people.ids()));
                if (csv == null) {
                    q.setInt(++i,limit);
                    q.setLong(++i,(page-1L)*limit);
                }
                q.setFetchSize(100);
                try (var r=q.executeQuery()) {
                    boolean more=r.next();
                    if (more) total=r.getLong("total");
                    if (csv != null) csv.start(b,store.zone,people.delegated,total,gap);
                    while (more) {
                        var user=people.entries.get(r.getString("customer_id"));
                        var usage=metrics(r);
                        if (csv == null) rows.add(new Customer(user.id,user.name,user.grouped,user.agentId,usage));
                        else csv.row(user,usage);
                        more=r.next();
                    }
                    if (csv != null) csv.finish();
                }
            } catch (IOException e) { throw new UncheckedIOException(e); }
            return new Customers(b.from(),b.to(),store.zone.getId(),f.snapshot,gap,total,rows,f.freshness);
        });
    }
}
