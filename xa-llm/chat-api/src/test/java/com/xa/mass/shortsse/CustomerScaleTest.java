package com.xa.mass.shortsse;

import static com.xa.mass.shortsse.CustomerUsageTest.*;
import static com.xa.mass.shortsse.UsageStoreTest.*;
import static org.assertj.core.api.Assertions.assertThat;

import com.xa.mass.server.assembly.controlplane.PgFixture;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletResponse;

/** Opt-in comparison of the same one-million-call workload with balanced and concentrated agency traffic. */
@EnabledIfEnvironmentVariable(named="XA_CUSTOMER_SCALE",matches="1")
class CustomerScaleTest {
    @TempDir Path tmp;

    /** Synthetic receipt projections only, independent of wallet reconciliation. */
    @org.junit.jupiter.api.Test void closedVideoStatements() throws Exception {
        try(var db=PgFixture.open(tmp);var initial=directory(db)) {
            var credential=createAgent(initial,"agenta","East").accessKey();
            seedCustomers(db,2000,1);
            long start=LocalDate.now(ZONE).minusDays(61).atStartOfDay(ZONE).toInstant().toEpochMilli();
            try(var c=db.connection();var q=c.prepareStatement("""
                WITH jobs AS (
                  INSERT INTO llm.video_tasks(id,user_id,key_id,model,requested_model,channel,host,instance,
                       upstream_id,state,submitted_at,created_at,updated_at,finished_at,completion_tokens)
                  SELECT user_id||'-'||n,user_id,'private','movie','movie','video','host','first',
                       user_id||'-'||n,'succeeded',day,day/1000,day/1000,day,821
                  FROM llm.customers CROSS JOIN (SELECT n,?::bigint+n*86400000::bigint AS day FROM generate_series(?,?) n) days
                  RETURNING id,finished_at
                )
                INSERT INTO llm.video_receipts(task_id,status,finished,recorded_at,standard,consumption,debited,posting_day)
                  SELECT id,'settled',finished_at,finished_at,303770000000000,303770000000000,
                         303770000000000,(to_timestamp(finished_at/1000) AT TIME ZONE 'Asia/Shanghai')::date
                  FROM jobs
                """)) {
                for(int i=0;i<62;i+=2) {
                    UsageDatabase.bind(q,start,i,i+1);
                    assertThat(q.executeUpdate()).isEqualTo(4000);
                }
            }
            try(var c=PgFixture.maintenance(tmp);var q=c.createStatement()) {
                q.execute("ANALYZE llm.video_tasks; ANALYZE llm.video_receipts");
            }
            try(var users=directory(db);var store=new UsageStore(db,ZONE)) {
                awaitProjection(store);
                var partner=users.authenticate(credential);
                var today=LocalDate.now(ZONE);
                var period=Map.of("from",today.minusDays(61).toString(),"to",today.plusDays(1).toString());
                var reports=new CustomerUsage(store,new UsageQueries(store,users),users,Set::of);
                var summary=new ArrayList<Long>();
                var pages=new ArrayList<Long>();
                var exports=new ArrayList<Long>();
                var history=new ArrayList<Long>();
                for(int i=0;i<7;i++) {
                    long then=System.nanoTime();
                    var report=reports.statistics(partner,period);
                    summary.add(ms(then));
                    assertThat(report.activeCustomers()).isEqualTo(2000);
                    assertThat(report.totals().requests()).isZero();
                    assertThat(report.totals().services().videoTasks()).isEqualTo(124000);
                    assertThat(report.totals().debitedPoints()).isEqualTo("3766.748");
                    var filters=new HashMap<>(period);
                    filters.put("snapshot",report.snapshot());
                    then=System.nanoTime();
                    assertThat(reports.list(partner,filters).total()).isEqualTo(2000);
                    pages.add(ms(then));
                    then=System.nanoTime();
                    var export=new MockHttpServletResponse();
                    reports.export(partner,filters,new CustomerCsv(export));
                    exports.add(ms(then));
                    assertThat(export.getHeader("X-XA-Export-Rows")).isEqualTo("2000");
                    then=System.nanoTime();
                    var personal=new HashMap<>(period);
                    personal.put("user","c0001");
                    personal.put("limit","50");
                    var first=reports.history(partner,personal);
                    history.add(ms(then));
                    assertThat(first.rows()).hasSize(50);
                    assertThat(first.nextCursor()).isNotBlank();
                }
                System.out.printf("VIDEO_CUSTOMERS tasks=124000 customers=2000 days=62 overviewMs=%s pageMs=%s csvMs=%s first50Ms=%s%n",
                        summary,pages,exports,history);
            }
        }
    }

    @ParameterizedTest @ValueSource(booleans={false,true})
    void reports(boolean skew) throws Exception {
        var start = LocalDate.now(ZONE).minusDays(30);
        long base = start.minusDays(60).atStartOfDay(ZONE).toInstant().toEpochMilli();
        var period = Map.of("from",start.toString(),"to",start.plusDays(30).toString());
        var global = Map.of("from",period.get("from"),"to",period.get("to"),
                "scope","global","groupBy","agent","sort","consumption");
        try (var db=PgFixture.open(tmp); var initial=directory(db)) {
            String login=createAgent(initial,"agent1","Agent 1").accessKey();
            for (int i=2;i<=20;i++) createAgent(initial,"agent"+i,"Agent "+i);
            seedCustomers(db,2000,20);
            var names=new String[1800];
            for (int i=0;i<names.length;i++) names[i]="c%04d".formatted(i+1);
            var ledger = new UsageDatabase(db);
            ledger.start(base);
            for (int i=0;i<1_000_000;i+=2000) {
                var batch=new ArrayList<UsageStore.Item>();
                for (int j=i;j<i+2000;j++) {
                    // 100 customers per agency, 10 with no calls. Concentrate half the calls on agent1.
                    int k = !skew ? j%1800 : j%2==0 ? (j/2%90)*20 : (j/2%1710)/19*20+1+(j/2%19);
                    batch.add(item("scale-"+j,names[k], base+j*7776L, 1+j%31));
                }
                ledger.append(batch,base+i*7776L,null,null);
            }
            ledger.finish(base+999999L*7776L,null,null);
            try (var users=directory(db); var store=new UsageStore(db,ZONE)) {
                awaitProjection(store);
                var a=users.authenticate(login);
                var q=new UsageQueries(store,users);
                var reports=new CustomerUsage(store,q,users,Set::of);
                var list=reports.list(ADMIN,period);
                assertThat(list.total()).isEqualTo(2000);
                assertThat(reports.list(ADMIN,Map.of("from",period.get("from"),"to",period.get("to"),"activity","unused"))
                        .total()).isEqualTo(200);
                var rows = new ArrayList<Long>();
                var all = new ArrayList<Long>();
                var export = new ArrayList<Long>();
                for (int i=0;i<20;i++) {
                    long t=System.nanoTime();
                    var overview=reports.statistics(a,period);
                    var page=reports.list(a,Map.of("from",period.get("from"),"to",period.get("to"),"snapshot",overview.snapshot()));
                    rows.add(ms(t));
                    assertThat(page.rows()).hasSize(50);
                    assertThat(overview.activeCustomers()).isEqualTo(90);
                    assertThat(overview.totals().completed()).isEqualTo(skew?166666:16666);
                    t=System.nanoTime();
                    var rank=q.statistics(ADMIN,global);
                    all.add(ms(t));
                    assertThat(rank.totals().completed()).isEqualTo(333333);
                    assertThat(rank.ranking()).hasSize(20);
                    var out=new MockHttpServletResponse();
                    t=System.nanoTime();
                    reports.export(ADMIN,Map.of("from",period.get("from"),"to",period.get("to"),
                            "snapshot",list.snapshot()),new CustomerCsv(out));
                    export.add(ms(t));
                    assertThat(out.getHeader("X-XA-Export-Rows")).isEqualTo("2000");
                    assertThat(out.getContentAsString().lines().count()).isEqualTo(2001);
                    if (i==0) System.out.println("customer csv bytes "+out.getContentAsByteArray().length);
                }
                System.out.println("customer skew="+skew+" ledger bytes="+store.health().bytes());
                print("overview + page",rows);
                print("global ranking",all);
                print("csv",export);
                store.read(c -> {
                    String range=" WHERE outcome='completed' AND finished>="+(base+60*86400000L)+" AND finished<"+(base+90*86400000L)+
                            " AND seq<=1000000";
                    // Isolate the join cost using the same agents and facts. Timed reports above run the full projections.
                    for (String query:List.of(
                            "SELECT agent_user_id,count(DISTINCT user_id),sum(consumption_amount) FROM llm.usage_calls"+
                            " JOIN llm.customer_agents ON user_id=customer_user_id"+range+" GROUP BY agent_user_id",
                            "WITH per_user AS (SELECT user_id,sum(consumption_amount) AS consumption FROM llm.usage_calls"+
                            range+" GROUP BY user_id) SELECT agent_user_id,count(*),sum(consumption) FROM per_user"+
                            " JOIN llm.customer_agents ON user_id=customer_user_id GROUP BY agent_user_id")) {
                        try (var s=c.createStatement(); var r=s.executeQuery("EXPLAIN (ANALYZE, BUFFERS) "+query)) {
                            while (r.next()) System.out.println("customer plan "+r.getString(1));
                        }
                    }
                    return null;
                });
            }
        }
    }

    private static long ms(long start) { return (System.nanoTime()-start)/1_000_000; }
    private static void print(String label,List<Long> data) {
        Collections.sort(data);
        System.out.println("customer "+label+" P95 ms "+data.get(18)+" samples "+data);
    }
}
