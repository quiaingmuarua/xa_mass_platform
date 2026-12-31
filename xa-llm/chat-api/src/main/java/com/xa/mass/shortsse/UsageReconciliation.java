package com.xa.mass.shortsse;

import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.time.*;
import java.util.*;

import static com.xa.mass.shortsse.BusinessTotals.Field;
import static com.xa.mass.shortsse.UsageDatabase.bind;
import static com.xa.mass.shortsse.UsagePricing.usd;
import static com.xa.mass.shortsse.UsageQueries.*;

/** One read-only business cut. Rankings and selected dates are views of the same
 * complete sums. No HTTP client holds a JDBC cursor across requests. */
public final class UsageReconciliation {
    @Schema(name="UsageBusinessPortion")
    public record Portion(String tokens,long samples) {}
    @Schema(name="UsageBusinessTotals")
    public record Totals(long requests,long completed,long failures,long interruptions,long refused,
                         String tokens,Portion input,Portion output,Portion cacheRead,Portion cacheWrite,
                         long priced,long estimated,long unpriced,long incomplete,long missingFinal,
                         String valuePoints,String exactPoints,String estimatedPoints,String consumptionPoints,long valued,
                         long free,long legacy,long observationOnly,long unbillable,String debitedPoints,long debitCount,
                         long legacyDebit,long legacyMeter,String legacyValueUsd,long conditionalCount,
                         long unattributed,long anomalies,Portion failedTokens,String failedPoints,
                         String failedConsumptionPoints,long failedValued,long failedConsumptionValued,
                         String priorValueUsd,String priorExactUsd,String priorEstimatedUsd,String priorFailedUsd) {}
    @Schema(name="UsageBusinessSubject")
    public record Subject(String kind,String userId,String agentId,String host,String instance) {}
    @Schema(name="UsageBusinessRow")
    public record Row(Subject subject,String name,Totals totals) {}
    @Schema(name="UsageBusinessDay")
    public record Day(LocalDate day,Totals totals,String example) {}
    @Schema(name="UsageBusinessDifference")
    public record Difference(LocalDate day,String view,String field,String expected,String actual) {}
    @Schema(name="UsageBusinessPeriod")
    public record Period(LocalDate from,LocalDate to,String zone,Integer fixedSeconds,long asOf,Long aggregatedAt,
                         Long createdAt,LocalDate coveredFrom,boolean partialHistory,boolean catchingUp,
                         boolean gap,Long gapFrom,Long gapTo,boolean settlementPending) {}
    @Schema(name="UsageBusinessWallet")
    public record Wallet(String zone,long enabledAt,String status,String businessPoints,String completedPoints,String postedPoints,
                         String calendarDifferencePoints,String postedFromOutsidePoints,String postedLaterPoints,String postingDifferencePoints) {}
    @Schema(name="UsageBusinessReport")
    public record Report(Period period,String snapshot,Totals global,Totals users,Totals agents,Totals instances,
                         List<Difference> differences,String groupBy,Row selected,List<Day> trend,
                         int matches,List<Row> rows,String nextCursor,Wallet wallet) {}

    private final UsageStore store;
    private final UsageQueries queries;
    private final UserDirectory directory;
    UsageReconciliation(UsageStore store,UsageQueries queries,UserDirectory directory) {
        this.store=store;
        this.queries=queries;
        this.directory=directory;
    }

    private static final Set<String> SELECTION=Set.of("user","agentId","customerKind","host","instance","unassigned");
    private static final Set<String> REPORT=Set.of("scope","from","to","groupBy","sort","search","issue","limit","cursor","snapshot");
    private static final Set<String> DETAIL=Set.of("scope","reconciliation","day","issue","example","cursor","limit");
    private static final Set<String> ISSUES=Set.of("all","anomaly","unpriced","incomplete","legacy","unattributed",
            "unbillable","observation","free","missing_final","failed","conditional");
    private static final Subject UNKNOWN=new Subject("unknown",null,null,null,null);
    private static Subject user(String id) { return new Subject("user",id,null,null,null); }
    private static Subject instance(String host,String id) {
        return new Subject(host==null?"unassigned":"instance",null,null,host,id);
    }
    private static Subject agent(String value) {
        if ("unknown".equals(value)) return UNKNOWN;
        return value.startsWith("agent:")?new Subject("agent",null,value.substring(6),null,null)
                :new Subject(value,null,null,null,null);
    }

    private record Selection(Subject subject,String issue,int limit) {}
    static void requireManager(TaskCaller caller) {
        caller.require("chat.use",ChatChannel.PROJECT);
        caller.require("projects.manage",ChatChannel.PROJECT);
    }

    private static Selection select(Map<String,String> p,boolean history) {
        if (!"global".equals(p.getOrDefault("scope","global"))) throw invalid();
        var allowed=history?DETAIL:REPORT;
        for (var key:p.keySet()) if (!allowed.contains(key) && !SELECTION.contains(key)) throw invalid();
        String issue=p.getOrDefault("issue","all");
        if (!ISSUES.contains(issue)) throw invalid();
        int limit=UsageQueries.limit(p);
        var keys=new HashSet<>(p.keySet());
        keys.retainAll(SELECTION);
        Subject target;
        if (keys.isEmpty()) target=null;
        else if (keys.equals(Set.of("user"))) target=user(p.get("user"));
        else if (keys.equals(Set.of("agentId"))) target=agent("agent:"+p.get("agentId"));
        else if (keys.equals(Set.of("customerKind")) && Set.of("direct","other","unknown").contains(p.get("customerKind")))
            target=agent(p.get("customerKind"));
        else if (keys.equals(Set.of("host","instance"))) target=instance(p.get("host"),p.get("instance"));
        else if (keys.equals(Set.of("unassigned")) && "true".equals(p.get("unassigned"))) target=instance(null,null);
        else throw invalid();
        return new Selection(target,issue,limit);
    }

    private static boolean walletAccess(TaskCaller c) {
        return c.managesPlatform() && c.hasPermission("credits.view") && c.hasPermission("credits.manage");
    }

    private byte[] scope(TaskCaller c,String purpose,Map<String,String> p) {
        var key=new StringBuilder("llm-business|").append(purpose).append('|').append(c.identityKey())
                .append('|').append(UsageController.Visibility.of(c)).append('|').append(walletAccess(c)).append('|').append(store.zone);
        new TreeMap<>(p).forEach((name,value)->{
            if (!name.equals("cursor") && !name.equals("snapshot"))
                key.append('|').append(name).append('=').append(value.length()).append(':').append(value);
        });
        return key.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static Failure changed() { return new Failure(409,"usage_snapshot_changed"); }

    private record Cut(LocalDate from,LocalDate to,long start,long end,long applied,long high,Period period) {}
    private Cut cut(Connection db,Map<String,String> p) throws SQLException {
        var state=store.rollup.progress(db);
        long now,latest;
        try (var s=db.createStatement();var r=s.executeQuery(
                "SELECT clock_timestamp(),coalesce(max(seq),0) FROM llm.usage_calls")) {
            r.next();
            now=r.getTimestamp(1).getTime();
            latest=r.getLong(2);
        }
        var zone=store.zone;
        var today=date(now,zone);
        LocalDate from=today.withDayOfMonth(1),to=today.plusDays(1);
        if (p.containsKey("from") || p.containsKey("to")) {
            if (!p.containsKey("from") || !p.containsKey("to")) throw invalid();
            from=parse(p.get("from")); to=parse(p.get("to"));
        }
        if (from.getYear()<1 || from.isAfter(today) || !to.isAfter(from) || to.isAfter(today.plusDays(1))
                || to.isAfter(from.plusDays(UsageRollup.DAYS))) throw invalid();
        state.requireDay(from);
        long start=millis(from,zone), end=millis(to,zone);
        if (state.high()>latest) throw new Failure(503,"usage_rollup_unavailable");
        boolean behind=overBudget(db,state.high(),latest);
        var gap=store.observationGap();
        boolean intersects=gap.from()!=null && gap.from()<end && gap.to()>=start;
        var health=store.settlementHealth();
        var period=new Period(from,to,zone.getId(),store.fixedSeconds(),now,state.freshness().updatedAt(),
                store.created(),state.coveredFrom(),start<store.created(),behind,store.uncertain(start,end),
                intersects?gap.from():null,intersects?gap.to():null,
                health.waiting()>0 || "settlement_unconfirmed".equals(health.reason()));
        return new Cut(from,to,start,end,state.high(),behind?state.high():latest,period);
    }

    private static long millis(LocalDate d,ZoneId zone) { return d.atStartOfDay(zone).toInstant().toEpochMilli(); }
    private static LocalDate parse(String value) {
        if (value.length()!=10) throw invalid();
        try { return LocalDate.parse(value); }
        catch (DateTimeException e) { throw invalid(); }
    }

    private static boolean overBudget(Connection c,long low,long high) throws SQLException {
        if (high-low<=UsageRollup.BATCH) return false;
        try (var q=c.prepareStatement("SELECT 1 FROM llm.usage_calls WHERE seq>? AND seq<=? LIMIT 1 OFFSET "+UsageRollup.BATCH)) {
            bind(q,low,high);
            try (var r=q.executeQuery()) { return r.next(); }
        }
    }

    // Customer identity and agency are write-once. A contradictory pre-enrollment
    // day remains visible to the manager without enlarging any customer's scope.
    static final String OWNER="""
            CASE WHEN ag.agent_user_id IS NOT NULL AND (customer.user_id IS NULL OR d.first_start<ag.created_at)
                      THEN 'unknown'
                 WHEN ag.agent_user_id IS NOT NULL THEN 'agent:'||ag.agent_user_id
                 WHEN customer.user_id IS NOT NULL THEN 'direct' ELSE 'other' END
            """;
    static final String OWNERS="""
            LEFT JOIN llm.customer_agents ag ON ag.customer_user_id=d.user_id
            LEFT JOIN llm.customers customer ON customer.user_id=d.user_id
            """;

    // The date predicate is applied to both the projection and its exact, bounded tail.
    private String data(Cut cut,boolean instances,List<Object> args) {
        String keys=instances?"host,instance":"user_id";
        String table=instances?"usage_instance_day":"usage_user_day";
        args.add(cut.from); args.add(cut.to);
        String stored="SELECT report_day,"+keys+","+BusinessTotals.COLUMNS+" FROM llm."+table+
                " WHERE report_day>=? AND report_day<?";
        if (cut.high==cut.applied) return stored;
        args.add(UsageRollup.zoneParameter(store.zone));
        args.add(cut.applied); args.add(cut.high); args.add(cut.start); args.add(cut.end);
        return stored+" UNION ALL SELECT "+UsageRollup.dayExpression(store.zone)+" AS report_day,"+
                keys+","+BusinessTotals.RAW+" FROM ("+UsageRollup.INPUT+
                "WHERE seq>? AND seq<=? AND finished>=? AND finished<?) b GROUP BY report_day,"+keys;
    }

    private static final class Results {
        final Map<Subject,BusinessTotals> rows=new HashMap<>();
        final Map<LocalDate,BusinessTotals> global=new TreeMap<>(),agency=new HashMap<>(),instances=new HashMap<>(),trend=new HashMap<>();
        final BusinessTotals users=new BusinessTotals(),selected=new BusinessTotals();
        final Subject target;
        final String axis;

        Results(Subject target,String axis) {
            this.target=target;
            this.axis=axis;
        }
        void include(Subject id,LocalDate day,BusinessTotals values,boolean list) {
            if (list) rows.computeIfAbsent(id,k->new BusinessTotals()).add(values);
            if (id.equals(target)) {
                selected.add(values);
                trend.computeIfAbsent(day,k->new BusinessTotals()).add(values);
            }
        }

        void accept(ResultSet r,boolean instanceView) throws SQLException {
            var values=BusinessTotals.read(r);
            var day=r.getObject("report_day",LocalDate.class);
            if (instanceView) {
                instances.computeIfAbsent(day,k->new BusinessTotals()).add(values);
                include(instance(r.getString("host"),r.getString("instance")),day,values,axis.equals("instance"));
                return;
            }
            String owner=r.getString("agency"),id=r.getString("user_id");
            if (id!=null) {
                users.add(values);
                include(user(id),r.getObject("focus",LocalDate.class),values,
                        axis.equals("user") || axis.equals("agent") && agent(owner).equals(target));
            } else if (owner!=null) {
                agency.computeIfAbsent(day,k->new BusinessTotals()).add(values);
                include(agent(owner),day,values,axis.equals("agent") && target==null);
            } else global.put(day,values);
        }
    }

    private void read(Connection db,Cut cut,Results result,boolean instances) throws SQLException {
        var args=new ArrayList<>();
        String sql="WITH ledger AS ("+data(cut,instances,args)+")";
        if (instances) {
            sql+=" SELECT report_day,host,instance,"+BusinessTotals.ROLLUP+
                    " FROM ledger GROUP BY report_day,host,instance";
        } else {
            // At most one user needs a per-day series. Group remaining users once for the period.
            args.add(result.target==null?null:result.target.userId);
            sql+=", attributed AS (SELECT d.*,"+OWNER+" AS agency,"+
                    " CASE WHEN d.user_id=? THEN d.report_day END AS focus FROM ledger d "+OWNERS+") "+
                    "SELECT report_day,agency,user_id,focus,"+BusinessTotals.ROLLUP+
                    " FROM attributed GROUP BY GROUPING SETS ((report_day),(report_day,agency),(agency,user_id,focus))";
        }
        try (var q=db.prepareStatement(sql)) {
            bind(q,args.toArray());
            q.setFetchSize(512);
            try (var r=q.executeQuery()) { while (r.next()) result.accept(r,instances); }
        }
    }

    Report report(TaskCaller caller,Map<String,String> p) {
        requireManager(caller);
        var choice=select(p,false);
        String axis=p.getOrDefault("groupBy","user");
        var target=choice.subject;
        if (target!=null && !axis.equals(target.userId!=null?"user":Set.of("instance","unassigned").contains(target.kind)?"instance":"agent")
                || !Set.of("user","agent","instance").contains(axis)) throw invalid();
        var order=switch(p.getOrDefault("sort","value")) {
            case "value" -> Field.service_points;
            case "consumption" -> Field.consumption;
            case "debited" -> Field.debited;
            case "requests" -> Field.requests;
            case "tokens" -> Field.tokens;
            default -> throw invalid();
        };
        var snapshotScope=scope(caller,"cut",Map.of());
        // The authenticated Boundary carries the resolved instants. A first page
        // without explicit dates and the UI's echoed calendar range must agree.
        var filters=new HashMap<>(p);
        filters.remove("from");
        filters.remove("to");
        var pageScope=scope(caller,"list",filters);
        if (p.containsKey("cursor") && p.containsKey("snapshot")) throw invalid();
        Boundary prior=p.containsKey("cursor")?queries.open(p.get("cursor"),pageScope):
                p.containsKey("snapshot")?queries.open(p.get("snapshot"),snapshotScope):null;
        return store.read(true,db -> {
            var cut=cut(db,p);
            if (prior!=null && (prior.from()!=cut.start || prior.to()!=cut.end)) throw invalid();
            var values=new Results(target,axis);
            read(db,cut,values,false);
            read(db,cut,values,true);
            return finish(db,caller,p,choice,cut,values,order,prior,snapshotScope,pageScope);
        });
    }

    private String name(Subject id) {
        var key=id.userId==null?id.agentId:id.userId;
        var person=key==null || directory==null ? null : directory.findUser(key);
        return person==null ? key : person.displayName();
    }

    private static boolean matches(Subject id,String name,String search) {
        if (search.isEmpty()) return true;
        for (var label:new String[]{id.userId,id.agentId,id.host,id.instance,name})
            if (label!=null && label.toLowerCase(Locale.ROOT).contains(search)) return true;
        return false;
    }

    private static boolean contains(BusinessTotals v,String issue) {
        return switch(issue) {
            case "all" -> true;
            case "failed" -> v.count(Field.failures)+v.count(Field.interruptions)>0;
            case "legacy" -> v.count(Field.legacy)+v.count(Field.legacy_meter)+v.count(Field.legacy_debit)>0;
            default -> v.count(switch(issue) {
                case "anomaly" -> Field.anomalies;
                case "observation" -> Field.observed_only;
                case "conditional" -> Field.conditional_count;
                default -> Field.valueOf(issue);
            })>0;
        };
    }

    private Report finish(Connection db,TaskCaller caller,Map<String,String> p,Selection selection,Cut cut,
                          Results result,Field order,Boundary prior,byte[] snapshotScope,byte[] pageScope) throws SQLException {
        var global=new BusinessTotals();
        var agents=new BusinessTotals();
        var instances=new BusinessTotals();
        var empty=new BusinessTotals();
        var differences=new ArrayList<Difference>();
        var days=new ArrayList<Day>();
        var target=selection.subject;
        for (var d=cut.from;d.isBefore(cut.to);d=d.plusDays(1)) {
            var daily=result.global.getOrDefault(d,empty);
            var byAgent=result.agency.getOrDefault(d,empty);
            var byInstance=result.instances.getOrDefault(d,empty);
            global.add(daily); agents.add(byAgent); instances.add(byInstance);
            daily.compare(byAgent,d,"agent",differences);
            daily.compare(byInstance,d,"instance",differences);
            var series=target==null ? daily : result.trend.getOrDefault(d,empty);
            var example=series.example==0 ? null : queries.seal(
                    new Boundary(cut.high,cut.start,cut.end,millis(d,store.zone),series.example),scope(caller,"example",Map.of()));
            days.add(new Day(d,series.display(),example));
        }
        global.compare(result.users,null,"user",differences);
        global.compare(agents,null,"agent",differences);
        global.compare(instances,null,"instance",differences);
        if (cut.period.catchingUp) differences.clear();
        long count=global.count(Field.requests);
        if (prior!=null && (prior.high()>cut.high || global.last>prior.high() || prior.rosterCalls()!=count))
            throw changed();
        var scope=new Boundary(cut.high,cut.start,cut.end,cut.period.asOf,0,count);
        String search=p.getOrDefault("search","").toLowerCase(Locale.ROOT).trim();
        var sorted=result.rows.entrySet().stream().filter(e->contains(e.getValue(),selection.issue))
                .filter(e->matches(e.getKey(),search.isEmpty()?null:name(e.getKey()),search))
                .sorted(Comparator.<Map.Entry<Subject,BusinessTotals>,BigDecimal>comparing(
                        e->e.getValue().amount(order),Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(e->e.getKey().toString())).toList();
        int start=prior==null?0:Math.toIntExact(prior.seq());
        if (start>sorted.size()) throw changed();
        int end=Math.min(sorted.size(),start+selection.limit);
        var rows=sorted.subList(start,end).stream().map(e->new Row(e.getKey(),name(e.getKey()),e.getValue().display())).toList();
        String next=end==sorted.size()?null:queries.seal(new Boundary(cut.high,cut.start,cut.end,cut.period.asOf,end,count),pageScope);
        var selected=target==null?null:new Row(target,name(target),result.selected.display());
        Wallet wallet=target!=null && target.userId!=null && walletAccess(caller) ?
                wallet(db,cut,target.userId,result.selected) : null;
        return new Report(cut.period,queries.seal(scope,snapshotScope),global.display(),result.users.display(),
                agents.display(),instances.display(),differences,result.axis,selected,days,sorted.size(),rows,next,wallet);
    }

    // Only a platform wallet reader can join the service-time report to the pinned
    // accounting calendar. Both sources use exactly the same committed sequence.
    private Wallet wallet(Connection db,Cut cut,String user,BusinessTotals totals) throws SQLException {
        ZoneId zone;
        long enabled,floor,applied;
        try (var q=db.createStatement();var r=q.executeQuery("""
                SELECT zone,started,usage_floor,(SELECT applied FROM llm.credit_progress) AS applied
                FROM platform.credit_calendar
                """)) {
            if (!r.next()) return null;
            zone=ZoneId.of(r.getString(1));
            enabled=r.getTimestamp(2).getTime();
            floor=r.getLong(3);
            applied=r.getObject(4)==null?floor:r.getLong(4);
        }
        var a=totals.amount(Field.debited);
        boolean partial=cut.start<enabled || millis(cut.from,zone)<enabled || totals.count(Field.legacy_debit)>0;
        String status=null;
        if (millis(cut.to,zone)<=enabled) status="partial";
        else if (cut.period.catchingUp || applied>cut.high || applied<floor || overBudget(db,applied,cut.high)) status="catching_up";
        else if (cut.period.gap || cut.period.settlementPending) status="uncertain";
        if (status!=null) return new Wallet(zone.getId(),enabled,status,usd(a,16),null,null,null,null,null,null);
        try (var q=db.prepareStatement("""
                WITH spans AS (SELECT ?::date AS lo,?::date AS hi), receipts AS (
                    SELECT posting_day,finished_day,debited FROM llm.credit_totals
                    WHERE user_id=? AND EXISTS(SELECT FROM llm.credit_progress)
                    UNION ALL
                    SELECT posting_day,finished_day,debited FROM platform.credit_calls
                    WHERE user_id=? AND seq>? AND seq<=?
                ), dated AS (
                    SELECT debited,finished_day>=lo AND finished_day<hi AS finished,
                           posting_day>=lo AND posting_day<hi AS posted FROM receipts,spans
                )
                SELECT coalesce(sum(debited) FILTER(WHERE finished),0),
                       coalesce(sum(debited) FILTER(WHERE posted),0),
                       coalesce(sum(debited) FILTER(WHERE posted AND NOT finished),0),
                       coalesce(sum(debited) FILTER(WHERE finished AND NOT posted),0),
                       count(*) FILTER(WHERE posted IS NULL AND finished)
                FROM dated
                """)) {
            bind(q,cut.from,cut.to,user,user,applied,cut.high);
            try (var r=q.executeQuery()) {
                r.next();
                if (a==null && totals.count(Field.requests)==0) a=BigDecimal.ZERO;
                var b=r.getBigDecimal(1); var c=r.getBigDecimal(2);
                var in=r.getBigDecimal(3); var out=r.getBigDecimal(4);
                if (partial) return new Wallet(zone.getId(),enabled,"partial",usd(a,16),usd(b,16),usd(c,16),
                        null,null,null,null);
                boolean same=millis(cut.from,zone)==cut.start && millis(cut.to,zone)==cut.end;
                boolean known=r.getLong(5)==0 && a!=null && (!same || a.compareTo(b)==0)
                        && c.subtract(b).compareTo(in.subtract(out))==0;
                return new Wallet(zone.getId(),enabled,known?"ready":"inconsistent",usd(a,16),usd(b,16),usd(c,16),
                        known?usd(b.subtract(a),16):null,usd(in,16),usd(out,16),known?usd(c.subtract(b),16):null);
            }
        }
    }

    private static String predicate(Selection selection,List<Object> args) {
        var parts=new ArrayList<String>();
        var target=selection.subject;
        if (target!=null) switch (target.kind) {
            case "instance" -> {
                parts.add("host=? AND instance=?");
                args.add(target.host); args.add(target.instance);
            }
            case "unassigned" -> parts.add(UsageSums.NO_INSTANCE);
            case "user" -> { /* applied to the time index */ }
            default -> {
                parts.add("agency=?");
                args.add(target.agentId==null ? target.kind : "agent:"+target.agentId);
            }
        }
        parts.add(switch(selection.issue) {
            case "all" -> "true";
            case "anomaly" -> "("+UsageSums.ANOMALY+")";
            case "legacy" -> "outcome='completed' AND (consumption_pricing IS NULL OR debit_status IS NULL OR "+UsageSums.LEGACY_METER+")";
            case "unattributed" -> "outcome='completed' AND "+UsageSums.NO_INSTANCE;
            case "observation" -> "outcome='completed' AND debit_status='observation_only'";
            case "unbillable" -> "outcome='completed' AND debit_status='unbillable'";
            case "conditional" -> "outcome='completed' AND conditional_price";
            case "free" -> "outcome='completed' AND consumption_pricing='free'";
            case "missing_final" -> "outcome='completed' AND pricing_reason='missing_final_usage'";
            case "failed" -> "outcome<>'completed'";
            default -> { args.add(selection.issue); yield "outcome='completed' AND pricing=?"; }
        });
        return String.join(" AND ",parts);
    }

    History history(TaskCaller caller,Map<String,String> p) {
        requireManager(caller);
        var selection=select(p,true);
        var snapshot=queries.open(p.get("reconciliation"),scope(caller,"cut",Map.of()));
        byte[] key=scope(caller,"detail",p);
        var prior=p.containsKey("cursor")?queries.open(p.get("cursor"),key):null;
        long from=snapshot.from(),to=snapshot.to();
        if (p.containsKey("day")) {
            var d=parse(p.get("day"));
            from=millis(d,store.zone); to=millis(d.plusDays(1),store.zone);
            if (from<snapshot.from() || to>snapshot.to()) throw invalid();
        }
        var args=new ArrayList<Object>();
        var index=new StringBuilder("finished>=? AND finished<? AND seq<=?");
        Collections.addAll(args,from,to,snapshot.high());
        if (selection.subject!=null && selection.subject.userId!=null) {
            index.append(" AND user_id=?"); args.add(selection.subject.userId);
        }
        if (p.containsKey("example")) {
            var example=queries.open(p.get("example"),scope(caller,"example",Map.of()));
            if (example.high()!=snapshot.high() || example.time()!=from || example.from()!=snapshot.from()
                    || example.to()!=snapshot.to() || !p.containsKey("day")) throw invalid();
            index.append(" AND seq=?"); args.add(example.seq());
        }
        if (prior!=null) {
            index.append(" AND (finished,seq)<(?,?)"); args.add(prior.time()); args.add(prior.seq());
        }
        var condition=predicate(selection,args);
        // Include the final candidate as a progress marker, even when it did not match.
        // Returning an empty page with a continuation is different from exhausting the search.
        String sql="""
                WITH candidates AS (
                    SELECT *,started AS first_start,row_number() OVER (ORDER BY finished DESC,seq DESC) AS n
                    FROM llm.usage_calls WHERE %s ORDER BY finished DESC,seq DESC LIMIT %d
                ), attributed AS (
                    SELECT d.*,%s AS agency FROM candidates d %s
                ), matched AS (
                    SELECT *, (%s) AS included FROM attributed
                )
                SELECT *,CASE WHEN debited>0 AND seq>(SELECT usage_floor FROM platform.credit_calendar)
                         THEN llm.posting_date(seq) END AS posting_day
                FROM matched WHERE included OR n=%d ORDER BY finished DESC,seq DESC LIMIT %d
                """.formatted(index,MAX_ANALYSIS,OWNER,OWNERS,condition,MAX_ANALYSIS,selection.limit+1);
        long start=from,end=to;
        return store.history(p.containsKey("example"),db -> {
            var out=new ArrayList<Line>();
            var visibility=UsageController.Visibility.of(caller);
            String next=null;
            boolean limited=false;
            try (var q=db.prepareStatement(sql)) {
                bind(q,args.toArray());
                try (var rows=q.executeQuery()) {
                    long time=0,seq=0;
                    while (rows.next()) {
                        if (out.size()==selection.limit) {
                            next=queries.seal(new Boundary(snapshot.high(),start,end,time,seq),key);
                            break;
                        }
                        time=rows.getLong("finished"); seq=rows.getLong("seq");
                        if (rows.getBoolean("included")) out.add(UsageDatabase.line(rows,visibility,true,out.size()+1,true));
                        if (rows.getInt("n")==MAX_ANALYSIS) {
                            limited=true;
                            next=queries.seal(new Boundary(snapshot.high(),start,end,time,seq),key);
                        }
                    }
                }
            }
            return new History(out,p.get("reconciliation"),next,store.uncertain(start,end),limited,snapshot.time());
        });
    }
}
