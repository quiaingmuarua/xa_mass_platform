package com.xa.mass.shortsse;

import static com.xa.mass.shortsse.UsageStoreTest.*;
import static org.assertj.core.api.Assertions.*;

import com.xa.mass.server.assembly.controlplane.PgFixture;
import com.xa.mass.server.assembly.controlplane.RuntimeDatabase;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.project.ProjectAssemblyProperties;
import com.xa.mass.server.project.ProjectDefinition;
import com.xa.mass.server.project.ProjectDirectory;
import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.server.worker.preparation.WorkerProviderAdmission;
import com.xa.mass.worker.javase.Consumption;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import com.xa.mass.worker.javase.SupplyDefinitions;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.json.JsonMapper;

class CustomerUsageTest {
    @TempDir Path root;
    static final com.xa.mass.server.task.access.TaskCaller ADMIN = UsageTest.user("1000",true,
            "platform.use","users.manage","runtime.view","chat.use","chat.members.create");
    static final JsonMapper JSON = JsonMapper.builder().build();

    static UserDirectory directory(RuntimeDatabase db) throws Exception {
        var projects = new ProjectDirectory(new ProjectAssemblyProperties(List.of(
                ProjectDefinition.targeted("chat", List.of("g"), null))), List.of());
        return new UserDirectory(JSON,projects,db,"",ChatScenarioConfiguration.roles(true,null),
                new WorkerProviderAdmission(""));
    }

    static UsageStore.Item priced(String id,String uid,int units) {
        var e=item(id,uid,System.currentTimeMillis(),1);
        return new UsageStore.Item(e.id(),e.call(),PRICE,terms(units==3000 ? "VIP" : "Standard",units));
    }

    @Test void theSameGroupsCanCrossCustomersWhileOnlyTheCallerRosterIsReadable() throws Exception {
        try (var db=PgFixture.open(root); var users=directory(db); var d=new SupplyDefinitions(db);
             var consumption=new Consumption(db,d,()->users); var store=new UsageStore(db,ZONE)) {
            var a=users.authenticate(users.createAgent(ADMIN,"agenta","East").accessKey());
            var b=users.authenticate(users.createAgent(ADMIN,"agentb","West").accessKey());
            for (String id : List.of("alice","bobby","eric","charlie","david"))
                consumption.enroll(ADMIN,id,id,"","",switch (id) {
                    case "charlie" -> "agentb";
                    case "david" -> null;
                    default -> "agenta";
                });
            var ledger=new UsageDatabase(db);
            ledger.append(List.of(priced("aa","alice",3000),priced("bb","bobby",6000),
                    priced("cc","charlie",3000),priced("dd","david",3000)),System.currentTimeMillis(),null,null);
            var q=new UsageQueries(store,users);
            var customers=new CustomerUsage(store,q,users,()->Set.of("alice","bobby","charlie","david"));
            awaitProjection(store);
            try (var lock=com.xa.mass.server.assembly.controlplane.PgFixture.maintenance(root);
                 var stmt=lock.createStatement()) {
                lock.setAutoCommit(false);
                stmt.execute("LOCK TABLE llm.usage_rollup_state,llm.usage_user_day IN ACCESS EXCLUSIVE MODE");
                assertThat(customers.directory(a,Map.of("view","directory")).rows())
                        .extracting(CustomerUsage.CustomerChoice::userId).containsExactly("alice","bobby","eric");
                assertThat(customers.directory(b,Map.of("view","directory","search","alice")).rows()).isEmpty();
                assertThatThrownBy(() -> customers.directory(a,Map.of("view","directory","agentId","agentb")))
                        .isInstanceOf(Failure.class);
                assertThat(customers.history(a,Map.of("user","alice")).rows()).hasSize(1);
                lock.rollback();
            }
            var stats=customers.statistics(a,Map.of());
            var monthly=CustomerUsage.monthly(store);
            assertThat(monthly.forAgent("agenta").activeCustomers()).isEqualTo(2);
            assertThat(monthly.forAgent("agenta").consumptionUsd()).isEqualTo("0.0261");
            assertThat(stats.customers()).isEqualTo(3);
            assertThat(stats.activeCustomers()).isEqualTo(2);
            assertThat(stats.totals().consumptionUsd()).isEqualTo("0.0261");
            assertThat(stats.totals().tokens()).isEqualTo(204000);
            assertThat(stats.models()).isEmpty();
            assertThat(customers.statistics(a,Map.of("user","alice","view","analysis")).models()).singleElement()
                    .satisfies(model -> assertThat(model.id()).isEqualTo("model"));
            assertThat(stats.users()).extracting(CustomerUsage.Point::id).containsExactly("bobby","alice");
            var report=customers.list(a,Map.of("snapshot",stats.snapshot()));
            assertThat(report.rows()).extracting(CustomerUsage.Customer::userId).containsExactly("bobby","alice","eric");
            assertThat(report.rows().getLast().usage().consumptionUsd()).isNull();
            assertThat(customers.list(a,Map.of("activity","unassigned")).rows())
                    .extracting(CustomerUsage.Customer::userId).containsExactly("eric");
            assertThat(customers.list(a,Map.of("search","arli")).total()).isZero();
            assertThat(customers.statistics(b,Map.of()).totals().consumptionUsd()).isEqualTo("0.0087");
            assertThat(customers.list(ADMIN,Map.of("customerKind","direct")).rows())
                    .extracting(CustomerUsage.Customer::userId).containsExactly("david");
            var global=q.statistics(ADMIN,Map.of("scope","global","groupBy","agent","sort","consumption"));
            assertThat(global.totals().consumptionUsd()).isEqualTo("0.0435");
            assertThat(global.ranking()).extracting(UsageQueries.Bucket::id,
                    UsageQueries.Bucket::activeCustomers,UsageQueries.Bucket::consumptionUsd)
                    .containsExactlyInAnyOrder(tuple("agent:agenta",2L,"0.0261"),tuple("agent:agentb",1L,"0.0087"),
                            tuple("direct",1L,"0.0087"));
            assertThat(q.statistics(ADMIN,Map.of("scope","global","agentId","agenta")).totals().consumptionUsd())
                    .isEqualTo("0.0261");
            assertThat(q.history(ADMIN,Map.of("scope","global","customerKind","managed")).rows()).hasSize(3);
            assertThat(q.history(ADMIN,Map.of("scope","global","customerKind","other")).rows()).isEmpty();
            assertThatThrownBy(() -> customers.history(a,Map.of())).hasMessageContaining("customer_required");
            var single=customers.statistics(a,Map.of("user","alice"));
            var page=customers.history(a,Map.of("user","alice","snapshot",single.snapshot(),"limit","1"));
            assertThat(page.rows()).singleElement().satisfies(call -> assertThat(call.userId()).isEqualTo("alice"));
            assertThat(page.nextCursor()).isNull();
            var safe=JSON.writeValueAsString(List.of(stats,report,page));
            assertThat(safe).doesNotContain("agenta","agentId","VIP","Standard","key-","multiplier",
                    "channel","Worker","worker","host","messageId","msg-","task","upstream","standardUsd","charlie");
            for (var id : List.of("charlie","david","ghost")) {
                var bad=Map.of("user",id);
                assertThatThrownBy(() -> customers.history(a,bad)).isInstanceOf(Failure.class).hasMessageContaining("customer_unavailable");
                assertThatThrownBy(() -> customers.statistics(a,bad)).hasMessageContaining("customer_unavailable");
                assertThatThrownBy(() -> customers.list(a,bad)).hasMessageContaining("customer_unavailable");
            }
            for (String field : List.of("scope","agentId","customerKind","key","channel","messageId","callId",
                    "host","instance","worker","group","pricing","groupBy","entrypoint","maker"))
                assertThatThrownBy(() -> customers.statistics(a,Map.of(field,"global"))).isInstanceOf(Failure.class);
            assertThatThrownBy(() -> customers.list(b,Map.of("snapshot",stats.snapshot()))).isInstanceOf(Failure.class);
            assertThatThrownBy(() -> customers.list(UsageTest.user("1001",false,"chat.use","runtime.view"),Map.of()))
                    .isInstanceOf(ServerException.class);
            assertThatThrownBy(() -> customers.export(b,Map.of("snapshot",stats.snapshot()),new CustomerCsv(new MockHttpServletResponse())))
                    .isInstanceOf(Failure.class);
            // An unrelated customer's activity does not force an agent to start paging over.
            ledger.append(List.of(priced("xx","1000",10000)),System.currentTimeMillis(),null,null);
            awaitProjection(store);
            assertThat(customers.list(a,Map.of("snapshot",stats.snapshot(),"page","2","limit","1")).rows())
                    .singleElement().satisfies(row -> assertThat(row.userId()).isEqualTo("alice"));
            var saved=new MockHttpServletResponse();
            customers.export(a,Map.of("snapshot",stats.snapshot()),new CustomerCsv(saved));
            assertThat(saved.getHeader("X-XA-Export-Rows")).isEqualTo("3");
            ledger.append(List.of(priced("ae","alice",6000)),System.currentTimeMillis(),null,null);
            assertThat(customers.statistics(a,Map.of("snapshot",stats.snapshot())).totals().consumptionUsd()).isEqualTo("0.0261");
            var latest=customers.history(a,Map.of("user","alice","limit","1"));
            assertThat(latest.nextCursor()).isNotNull();
            var next=customers.history(a,Map.of("user","alice","cursor",latest.nextCursor()));
            assertThat(next.rows()).hasSize(1).doesNotContainAnyElementsOf(latest.rows());
            assertThatThrownBy(() -> customers.history(b,Map.of("user","charlie","cursor",latest.nextCursor()))).isInstanceOf(Failure.class);
            assertThatThrownBy(() -> customers.history(a,Map.of("cursor",latest.nextCursor(),"user","bobby"))).isInstanceOf(Failure.class);
            awaitProjection(store);
            assertThat(customers.history(a,Map.of("user","alice","snapshot",single.snapshot())).rows()).hasSize(1);
            assertThatThrownBy(() -> customers.statistics(a,Map.of("snapshot",stats.snapshot())))
                    .hasMessageContaining("usage_snapshot_changed");
            assertThatThrownBy(() -> customers.export(a,Map.of("snapshot",stats.snapshot()),
                    new CustomerCsv(new MockHttpServletResponse()))).hasMessageContaining("usage_snapshot_changed");
            assertThat(customers.statistics(a,Map.of()).totals().consumptionUsd()).isEqualTo("0.0435");
            assertThat(q.statistics(ADMIN,Map.of("scope","global","customerKind","other")).totals().consumptionUsd())
                    .isEqualTo("0.029");
            assertThatThrownBy(() -> users.update(ADMIN,"alice",new UserDirectory.UpdateUser("Alice","operator",List.of())))
                    .isInstanceOf(ServerException.class);
            consumption.enroll(ADMIN,"added","Added","","","agenta");
            assertThatThrownBy(() -> customers.list(a,Map.of("snapshot",stats.snapshot()))).isInstanceOf(Failure.class);
            users.clearAccessKey(ADMIN,"agenta");
            assertThatThrownBy(() -> customers.list(a,Map.of())).isInstanceOf(Failure.class);
            assertThat(customers.statistics(ADMIN,Map.of("agentId","agenta")).totals().consumptionUsd()).isEqualTo("0.0435");
        }
    }

    @Test void freeMissingLegacyAndFailedValuesStaySeparateAtTheReportingMidnight() throws Exception {
        try (var db=PgFixture.open(root); var users=directory(db); var d=new SupplyDefinitions(db);
             var consumption=new Consumption(db,d,()->users); var store=new UsageStore(db,ZONE)) {
            var agent=users.authenticate(users.createAgent(ADMIN,"direct","Direct Agency").accessKey());
            consumption.enroll(ADMIN,"alice","Alice","","","direct");
            var day=java.time.LocalDate.now(ZONE).minusDays(3);
            long midnight=day.atStartOfDay(ZONE).toInstant().toEpochMilli();
            db.inTransaction(c -> {
                try (var q=c.createStatement()) {
                    q.executeUpdate("""
                            INSERT INTO llm.usage_calls(call_id,user_id,started,finished,duration,outcome,model,input,
                                output,pricing,consumption_pricing,consumption_amount)
                            SELECT gen_random_uuid(),'alice',%1$d-1,%1$d+t,1,kind,'actual',10,1,'estimated',status,amount
                            FROM (VALUES(-1,'completed','estimated',1000),(0,'completed','free',0),
                                         (1,'completed','estimated',75),(2,'completed','unpriced',NULL),
                                         (3,'completed','incomplete',NULL),(4,'completed',NULL,NULL),
                                         (5,'interrupted','estimated',8),(6,'timeout','estimated',15),
                                         (86400000,'completed','estimated',1000)) AS v(t,kind,status,amount)
                            """.formatted(midnight));
                }
                return null;
            });
            var q=new UsageQueries(store,users);
            var reports=new CustomerUsage(store,q,users,Set::of);
            awaitProjection(store);
            var params=Map.of("from",day.toString(),"to",day.plusDays(1).toString());
            var stats=reports.statistics(agent,params);
            var m=stats.totals();
            assertThat(m.requests()).isEqualTo(7);
            assertThat(m.completed()).isEqualTo(5);
            assertThat(m.tokens()).isEqualTo(55);
            assertThat(m.consumptionUsd()).isEqualTo("0.0000000000000075");
            assertThat(m.failedUsd()).isEqualTo("0.0000000000000023");
            assertThat(m.failedTokens()).isEqualTo(22);
            assertThat(m.failedSamples()).isEqualTo(2);
            assertThat(m.valued()).isEqualTo(2);
            assertThat(List.of(m.free(),m.estimated(),m.incomplete(),m.unpriced(),m.legacy())).containsOnly(1L);
            assertThat(stats.trend()).hasSize(1);
            assertThat(stats.trend().getFirst().requests()).isEqualTo(7);
            assertThat(reports.list(agent,params).rows().getFirst().usage()).isEqualTo(m);
            var filtered=new HashMap<>(params);
            filtered.put("user","alice");
            filtered.put("outcome","failed");
            assertThat(reports.history(agent,filtered).rows()).singleElement()
                    .satisfies(line->assertThat(line.outcome()).isEqualTo("failed"));
            filtered.remove("outcome");
            filtered.put("consumptionPricing","free");
            assertThat(reports.statistics(agent,analysis(filtered)).totals().consumptionUsd()).isEqualTo("0");
            filtered.put("consumptionPricing","legacy");
            assertThat(reports.statistics(agent,analysis(filtered)).totals().consumptionUsd()).isNull();
            filtered.remove("consumptionPricing");
            filtered.put("groupBy","agent");
            filtered.put("scope","global");
            assertThat(q.statistics(ADMIN,filtered).ranking()).extracting(UsageQueries.Bucket::id).containsExactly("agent:direct");
            assertThatThrownBy(() -> reports.list(agent,Map.of("from","2026-01-01","to","2026-12-01")))
                    .isInstanceOf(Failure.class);
            var empty=reports.statistics(agent,Map.of("period","today","model","missing","user","alice","view","analysis"));
            assertThat(empty.activeCustomers()).isZero();
            assertThat(empty.totals().consumptionUsd()).isNull();
            assertThat(empty.users()).isEmpty();
        }
    }

    @Test void disabledAgentAfterGroupSelectionRollsBackTheAccountAndGroupInTheSameTransaction() throws Exception {
        String firstKey,memberKey;
        try (var db=PgFixture.open(root); var users=directory(db); var d=new SupplyDefinitions(db);
             var consumption=new Consumption(db,d,()->users)) {
            d.change(SupplyDefinitions.Kind.MAKER,Map.of("operation","create","id","vendor",
                    "revision",d.read().revision(),"displayName","Vendor"));
            d.change(SupplyDefinitions.Kind.MODEL,Map.of("operation","create","id","model",
                    "revision",d.read().revision(),"modelProvider","vendor"));
            d.change(SupplyDefinitions.Kind.CHANNEL,Map.of("operation","create","id","direct","revision",d.read().revision(),
                    "displayName","Direct","addressMode","host","authentication","none","modelMapping",Map.of("model","model")));
            var draft=new HashMap<String,Object>();
            draft.put("revision",consumption.policy().revision());
            draft.put("definitionRevision",d.read().revision());
            draft.put("group",Map.of("id","vip","name","VIP","description","","enabled",true,
                    "recommended",false,"revision",0L,"channels",Map.of("direct",Map.of("scope","all","models",List.of())),
                    "defaults",Map.of()));
            draft.put("confirmation",consumption.change(draft,false).confirmation());
            consumption.change(draft,true);
            var stamp=consumption.enrollmentGroups(ADMIN).getFirst().authorization();
            long before=consumption.policy().revision();
            firstKey=users.createAgent(ADMIN,"agenta","North").accessKey();
            users.clearAccessKey(ADMIN,"agenta");
            assertThatThrownBy(() -> consumption.enroll(ADMIN,"alice","Alice","vip",stamp,"agenta"))
                    .hasMessageContaining("agent_unavailable");
            assertThatThrownBy(() -> consumption.enroll(ADMIN,"alice","Alice","","","1001"))
                    .hasMessageContaining("agent_unavailable");
            assertThat(users.containsUser("alice")).isFalse();
            assertThat(consumption.groupedUsers()).isEmpty();
            assertThat(consumption.policy().revision()).isEqualTo(before);
            db.inTransaction(c -> {
                try (var s=c.createStatement()) {
                    for (String table : List.of("platform.users","llm.group_members"))
                        assertThat(UsageDatabase.number(s,"SELECT count(*) FROM "+table+" WHERE user_id='alice'")).isZero();
                    assertThat(UsageDatabase.number(s,"SELECT count(*) FROM llm.customer_agents")).isZero();
                }
                return null;
            });
            var activated=users.issueAccessKey(ADMIN,"agenta").accessKey();
            assertThatThrownBy(() -> users.authenticate(firstKey)).isInstanceOf(ServerException.class);
            assertThat(users.authenticate(activated).role()).isEqualTo("llm-agent");
            memberKey=consumption.enroll(ADMIN,"alice","Alice","vip",stamp,"agenta").accessKey();
            users.clearAccessKey(ADMIN,"agenta");
            assertThatThrownBy(() -> users.authenticate(activated)).isInstanceOf(ServerException.class);
            assertThat(consumption.access("alice").enabled()).isTrue();
        }
        try (var db=PgFixture.open(root); var users=directory(db); var d=new SupplyDefinitions(db);
             var consumption=new Consumption(db,d,()->users)) {
            assertThat(users.authenticate(memberKey).userId()).isEqualTo("alice");
            assertThat(consumption.affiliations()).containsExactly(entry("alice","agenta"));
            assertThat(consumption.groupedUsers()).containsExactly("alice");
            assertThat(consumption.access("alice").enabled()).isTrue();
            users.clearAccessKey(ADMIN,"alice");
            assertThatThrownBy(() -> users.update(ADMIN,"alice",new UserDirectory.UpdateUser("Alice","operator",List.of())))
                    .isInstanceOf(ServerException.class);
            assertThat(users.findUser("alice").role()).isEqualTo("llm-member");
            assertThat(users.findUser("agenta").hasAccessKey()).isFalse();
        }
    }

    @Test void slowClientCannotHoldTheReportConnectionAndHeavyReadersCannotStarveReceipts() throws Exception {
        try (var db=PgFixture.open(root); var users=directory(db); var store=new UsageStore(db,ZONE)) {
            var q=new UsageQueries(store,users);
            var customers=new CustomerUsage(store,q,users,Set::of);
            awaitProjection(store);
            var args=Map.of("snapshot",customers.list(ADMIN,Map.of()).snapshot());
            var slow=new MockHttpServletResponse() {
                @Override public jakarta.servlet.ServletOutputStream getOutputStream() {
                    // Pause HTTP delivery here. No connection or reporting permit may survive into the download.
                    assertThatThrownBy(() -> customers.export(ADMIN,args,new CustomerCsv(new MockHttpServletResponse())))
                            .hasMessageContaining("customer_export_busy");
                    store.read(true,heavy -> store.read(first -> store.read(second -> {
                        assertThatThrownBy(() -> q.history(ADMIN,Map.of("scope","global","model","rare")))
                                .hasMessageContaining("usage_busy");
                        assertThat(store.health().status()).isEqualTo("ready");
                        assertThat(q.history(ADMIN,Map.of("scope","global","messageId","missing")).rows()).isEmpty();
                        assertThat(q.history(ADMIN,Map.of("scope","global","outcome","completed","limit","100")).rows())
                                .isEmpty();
                        try (var s=heavy.createStatement()) {
                            assertThat(UsageDatabase.number(s,"SELECT count(*) FROM pg_stat_activity WHERE datname=current_database()"
                                    +" AND usename=current_user AND state='idle in transaction'")).isEqualTo(2);
                        }
                        return null;
                    })));
                    return super.getOutputStream();
                }
            };
            customers.export(ADMIN,args,new CustomerCsv(slow));
            assertThat(slow.getContentLength()).isPositive();
            var refused=new MockHttpServletResponse();
            assertThatThrownBy(() -> new CustomerCsv(refused).start(new UsageQueries.Boundary(0,1,2,0,0),
                    ZONE,true,CustomerCsv.MAX_ROWS+1,false)).hasMessageContaining("customer_export_too_large");
            var csv=new CustomerCsv(refused);
            var row=new CustomerUsage.Person("alice","宽".repeat(1500),true,null,null);
            var totals=customers.statistics(ADMIN,Map.of()).totals();
            csv.start(new UsageQueries.Boundary(0,1,2,0,0),ZONE,true,1000,false);
            assertThatThrownBy(() -> {
                for (int i=0;i<1000;i++) csv.row(row,totals);
                csv.finish();
            }).hasMessageContaining("customer_export_too_large");
            assertThat(refused.getContentAsByteArray()).isEmpty();
            assertThat(refused.getHeader("X-XA-Export-Rows")).isNull();
        }
    }

    @Test void exportKeepsEveryMatchingCustomerIncludingZerosAndEscapesSpreadsheetInput() throws Exception {
        try (var db=PgFixture.open(root); var initial=directory(db)) {
            var issued=initial.createAgent(ADMIN,"agenta","North");
            seedCustomers(db,150,1);
            try (var users=directory(db); var store=new UsageStore(db,ZONE)) {
                var a=users.authenticate(issued.accessKey());
                var customers=new CustomerUsage(store,new UsageQueries(store,users),users,Set::of);
                awaitProjection(store);
                var first=customers.list(a,Map.of("limit","100"));
                assertThat(first.total()).isEqualTo(150);
                assertThat(first.rows()).hasSize(100);
                var rest=customers.list(a,Map.of("limit","100","page","2","snapshot",first.snapshot()));
                assertThat(rest.rows()).hasSize(50).doesNotContainAnyElementsOf(first.rows());
                var response=new MockHttpServletResponse();
                customers.export(a,Map.of("snapshot",first.snapshot()),new CustomerCsv(response));
                assertThat(response.getHeader("X-XA-Export-Rows")).isEqualTo("150");
                var csv=response.getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
                assertThat(csv).startsWith("\uFEFF").contains("\"'=2+2,\"\"data\"\"\"","\"c0150\"")
                        .doesNotContain("代理商","agenta","North","Key","倍率");
                assertThat(csv.lines().count()).isEqualTo(151);
                var mine=customers.list(ADMIN,Map.of("search","c015"));
                assertThat(mine.total()).isOne();
                var admin=new MockHttpServletResponse();
                customers.export(ADMIN,Map.of("search","c015","snapshot",mine.snapshot()),new CustomerCsv(admin));
                assertThat(admin.getContentAsString(java.nio.charset.StandardCharsets.UTF_8))
                        .contains("代理商 ID","代理商名称","agenta","North").doesNotContain("c0001");
                assertThatThrownBy(() -> customers.export(a,Map.of(),new CustomerCsv(response))).isInstanceOf(Failure.class);
                assertThatThrownBy(() -> customers.export(a,Map.of("activity","unused","snapshot",first.snapshot()),
                        new CustomerCsv(response))).isInstanceOf(Failure.class);
            }
        }
    }

    static void seedCustomers(RuntimeDatabase db,int size,int agents) throws Exception {
        db.inTransaction(c -> {
            try (var p=c.createStatement()) {
                p.executeUpdate("""
                    INSERT INTO platform.users(user_id,ordinal,display_name,role_id)
                    SELECT 'c'||lpad(i::text,4,'0'),500+i,CASE WHEN i=1 THEN '=2+2,"data"' ELSE 'User '||i END,'llm-member'
                    FROM generate_series(1,%d) i
                    """.formatted(size));
                p.executeUpdate("""
                    INSERT INTO platform.user_projects(user_id,ordinal,project_id)
                    SELECT user_id,0,'chat' FROM platform.users WHERE role_id='llm-member'
                    """);
                p.executeUpdate("""
                    INSERT INTO llm.customer_agents(customer_user_id,agent_user_id,created_at,created_by)
                    SELECT user_id,CASE WHEN %1$d=1 THEN 'agenta' ELSE 'agent'||(1+(substring(user_id,2)::int-1)%%%1$d) END,
                           100,'1000' FROM platform.users WHERE role_id='llm-member'
                    """.formatted(agents));
            }
            return null;
        });
    }
}
