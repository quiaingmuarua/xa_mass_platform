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
        return new UserDirectory(JSON, projects, db,"","", ChatScenarioConfiguration.enrollment(true),
                new WorkerProviderAdmission(""));
    }

    static UserDirectory.IssuedAccessKey createAgent(UserDirectory users, String id, String name) {
        users.create(ADMIN, new UserDirectory.User(id, name, "agent", List.of("chat")));
        return users.issueAccessKey(ADMIN, id);
    }

    static UsageStore.Item priced(String id,String uid,int units) {
        var e=item(id,uid,System.currentTimeMillis(),1);
        return new UsageStore.Item(e.id(),e.call(),PRICE,terms(units==3000 ? "VIP" : "Standard",units));
    }

    @Test void onlyFinalVideoReceiptsEnterTheAuthorizedCustomersCombinedStatement() throws Exception {
        try (var db=PgFixture.open(root); var users=directory(db); var d=new SupplyDefinitions(db);
             var consumption=new Consumption(db,d,()->users); var store=new UsageStore(db,ZONE)) {
            var partner=users.authenticate(createAgent(users,"agenta","East").accessKey());
            var other=users.authenticate(createAgent(users,"agentb","West").accessKey());
            consumption.enroll(ADMIN,"alice","Alice","","","agenta");
            consumption.enroll(ADMIN,"bobby","Bob","","","agenta");
            consumption.enroll(ADMIN,"david","David","","","agentb");
            var ledger=new UsageDatabase(db);
            ledger.append(List.of(priced("aaa","alice",3000)),System.currentTimeMillis(),null,null);
            awaitProjection(store);
            var q=new UsageQueries(store,users);
            var reports=new CustomerUsage(store,q,users,Set::of);
            var initial=reports.list(partner,Map.of());
            long now=System.currentTimeMillis();
            receipt(db,"david","hidden",now);
            assertThat(reports.list(partner,Map.of("snapshot",initial.snapshot())).total()).isEqualTo(2);
            assertThat(reports.statistics(other,Map.of()).totals().consumptionPoints()).isEqualTo("2.035404");
            receipt(db,"bobby","first",now);
            receipt(db,"alice","second",now);
            assertThatThrownBy(()->reports.list(partner,Map.of("snapshot",initial.snapshot())))
                    .hasMessageContaining("usage_snapshot_changed");
            var totals=reports.statistics(partner,Map.of());
            var m=totals.totals();
            assertThat(totals.activeCustomers()).isEqualTo(2);
            assertThat(m.requests()).isOne();
            assertThat(m.tokens()).isEqualTo(102000);
            assertThat(m.services().videoTasks()).isEqualTo(2);
            assertThat(m.services().videoTokens()).isEqualTo(161540);
            assertThat(m.services().messageConsumptionPoints()).isEqualTo("0.0087");
            assertThat(m.services().videoConsumptionPoints()).isEqualTo("4.070808");
            assertThat(m.consumptionPoints()).isEqualTo("4.079508");
            assertThat(m.debitedPoints()).isEqualTo("4.070808");
            assertThat(CustomerUsage.monthly(store).forAgent("agenta").consumptionPoints()).isEqualTo(m.consumptionPoints());
            assertThat(totals.trend()).filteredOn(p->p.services()!=null&&p.services().videoTasks()>0).hasSize(1);
            assertThat(reports.list(partner,Map.of("activity","unused")).rows()).isEmpty();
            assertThat(reports.list(partner,Map.of("activity","active")).rows())
                    .extracting(CustomerUsage.Customer::userId).containsExactly("alice","bobby");
            var analysis=reports.statistics(partner,Map.of("user","alice","view","analysis","model","movie"));
            assertThat(analysis.totals().requests()).isZero();
            assertThat(analysis.models()).extracting(CustomerUsage.Point::consumptionPoints).containsExactly("2.035404");
            var history=reports.history(partner,Map.of("user","alice","limit","1"));
            assertThat(history.rows()).singleElement().satisfies(v->{
                assertThat(v.service()).isEqualTo("video");
                assertThat(v.input()).isNull();
                assertThat(v.videoTokens()).isEqualTo(80770);
                assertThat(v.debitedPoints()).isEqualTo("2.035404");
            });
            var next=Map.of("user","alice","limit","1","cursor",history.nextCursor());
            assertThat(reports.history(partner,next).rows()).extracting(CustomerUsage.Detail::service).containsExactly("messages");
            var out=new MockHttpServletResponse();
            reports.export(partner,Map.of("snapshot",totals.snapshot()),new CustomerCsv(out));
            assertThat(out.getContentAsString(java.nio.charset.StandardCharsets.UTF_8))
                    .contains("视频实扣积分","实扣合计积分","2.035404","2.044104","80770").doesNotContain("david","hidden");
            assertThat(JSON.writeValueAsString(List.of(totals,history,analysis))).doesNotContain("david","private",
                    "channel","upstream","host","multiplier","wallet","keyId","requestId","groupIdentity");
            receipt(db,"alice","late",now);
            assertThatThrownBy(()->reports.history(partner,next)).hasMessageContaining("usage_snapshot_changed");
            assertThat(reports.history(partner,Map.of("user","alice")).rows()).hasSize(3);
            assertThat(q.statistics(ADMIN,Map.of("scope","global")).totals().consumptionPoints()).isEqualTo("0.0087");
        }
    }

    private static void receipt(RuntimeDatabase db,String owner,String id,long now) throws Exception {
        db.inTransaction(c->{
            try(var q=c.prepareStatement("""
                    INSERT INTO llm.video_tasks(id,user_id,key_id,model,requested_model,channel,host,instance,
                         upstream_id,state,submitted_at,created_at,updated_at,completion_tokens)
                      VALUES (?,?,'private','movie','alias','private','private','private',?,'succeeded',?,0,0,80770)
                    """)){
                UsageDatabase.bind(q,id,owner,id,now);
                q.executeUpdate();
            }
            try(var q=c.prepareStatement("""
                    INSERT INTO llm.video_receipts(task_id,status,finished,recorded_at,standard,consumption,debited,posting_day)
                      VALUES (?,'settled',?,?,22615600000000000,20354040000000000,20354040000000000,current_date)
                    """)){
                UsageDatabase.bind(q,id,now,now);
                q.executeUpdate();
            }
            return null;
        });
    }

    @Test void theSameGroupsCanCrossCustomersWhileOnlyTheCallerRosterIsReadable() throws Exception {
        try (var db=PgFixture.open(root); var users=directory(db); var d=new SupplyDefinitions(db);
             var consumption=new Consumption(db,d,()->users); var store=new UsageStore(db,ZONE)) {
            var a = users.authenticate(createAgent(users,"agenta","East").accessKey());
            var b = users.authenticate(createAgent(users,"agentb","West").accessKey());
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
            assertThat(monthly.forAgent("agenta").consumptionPoints()).isEqualTo("0.0261");
            assertThat(stats.customers()).isEqualTo(3);
            assertThat(stats.activeCustomers()).isEqualTo(2);
            assertThat(stats.totals().consumptionPoints()).isEqualTo("0.0261");
            assertThat(stats.totals().tokens()).isEqualTo(204000);
            assertThat(stats.models()).isEmpty();
            assertThat(customers.statistics(a,Map.of("user","alice","view","analysis")).models()).singleElement()
                    .satisfies(model -> assertThat(model.id()).isEqualTo("model"));
            assertThat(stats.users()).extracting(CustomerUsage.Point::id).containsExactly("bobby","alice");
            var report=customers.list(a,Map.of("snapshot",stats.snapshot()));
            assertThat(report.rows()).extracting(CustomerUsage.Customer::userId).containsExactly("bobby","alice","eric");
            assertThat(report.rows().getLast().usage().consumptionPoints()).isNull();
            assertThat(customers.list(a,Map.of("activity","unassigned")).rows())
                    .extracting(CustomerUsage.Customer::userId).containsExactly("eric");
            assertThat(customers.list(a,Map.of("search","arli")).total()).isZero();
            assertThat(customers.statistics(b,Map.of()).totals().consumptionPoints()).isEqualTo("0.0087");
            assertThat(customers.list(ADMIN,Map.of("customerKind","direct")).rows())
                    .extracting(CustomerUsage.Customer::userId).containsExactly("david");
            var global=q.statistics(ADMIN,Map.of("scope","global","groupBy","agent","sort","consumption"));
            assertThat(global.totals().consumptionPoints()).isEqualTo("0.0435");
            assertThat(global.ranking()).extracting(UsageQueries.Bucket::id,
                    UsageQueries.Bucket::activeCustomers,UsageQueries.Bucket::consumptionPoints)
                    .containsExactlyInAnyOrder(tuple("agent:agenta",2L,"0.0261"),tuple("agent:agentb",1L,"0.0087"),
                            tuple("direct",1L,"0.0087"));
            assertThat(q.statistics(ADMIN,Map.of("scope","global","agentId","agenta")).totals().consumptionPoints())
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
                    "channel","Worker","worker","host","messageId","msg-","task","upstream","standardPoints","charlie");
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
            assertThat(customers.statistics(a,Map.of("snapshot",stats.snapshot())).totals().consumptionPoints()).isEqualTo("0.0261");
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
            assertThat(customers.statistics(a,Map.of()).totals().consumptionPoints()).isEqualTo("0.0435");
            assertThat(q.statistics(ADMIN,Map.of("scope","global","customerKind","other")).totals().consumptionPoints())
                    .isEqualTo("0.029");
            assertThatThrownBy(() -> users.update(ADMIN,"alice",new UserDirectory.UpdateUser("Alice","admin",List.of("chat"))))
                    .isInstanceOf(ServerException.class);
            consumption.enroll(ADMIN,"added","Added","","","agenta");
            assertThatThrownBy(() -> customers.list(a,Map.of("snapshot",stats.snapshot()))).isInstanceOf(Failure.class);
            users.setEnabled(ADMIN,"agenta", false);
            assertThatThrownBy(() -> customers.list(a,Map.of())).isInstanceOf(Failure.class);
            assertThat(customers.statistics(ADMIN,Map.of("agentId","agenta")).totals().consumptionPoints()).isEqualTo("0.0435");
        }
    }

    @Test void freeMissingLegacyAndFailedValuesStaySeparateAtTheReportingMidnight() throws Exception {
        try (var db=PgFixture.open(root); var users=directory(db); var d=new SupplyDefinitions(db);
             var consumption=new Consumption(db,d,()->users); var store=new UsageStore(db,ZONE)) {
            var agent = users.authenticate(createAgent(users,"direct","Direct Agency").accessKey());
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
            assertThat(m.consumptionPoints()).isEqualTo("0.0000000000000075");
            assertThat(m.failedPoints()).isEqualTo("0.0000000000000023");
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
            assertThat(reports.statistics(agent,analysis(filtered)).totals().consumptionPoints()).isEqualTo("0");
            filtered.put("consumptionPricing","legacy");
            assertThat(reports.statistics(agent,analysis(filtered)).totals().consumptionPoints()).isNull();
            filtered.remove("consumptionPricing");
            filtered.put("groupBy","agent");
            filtered.put("scope","global");
            assertThat(q.statistics(ADMIN,filtered).ranking()).extracting(UsageQueries.Bucket::id).containsExactly("agent:direct");
            assertThatThrownBy(() -> reports.list(agent,Map.of("from","2026-01-01","to","2026-12-01")))
                    .isInstanceOf(Failure.class);
            var empty=reports.statistics(agent,Map.of("period","today","model","missing","user","alice","view","analysis"));
            assertThat(empty.activeCustomers()).isZero();
            assertThat(empty.totals().consumptionPoints()).isNull();
            assertThat(empty.users()).isEmpty();
        }
    }

    private static void setupVip(SupplyDefinitions d, Consumption consumption) {
        d.change(SupplyDefinitions.Kind.MAKER,Map.of("operation","create","id","vendor",
                "revision",d.read().revision(),"displayName","Vendor"));
        d.change(SupplyDefinitions.Kind.MODEL,Map.of("operation","create","id","model",
                "revision",d.read().revision(),"modelProvider","vendor"));
        d.change(SupplyDefinitions.Kind.CHANNEL,Map.of("operation","create","id","direct","revision",d.read().revision(),
                "displayName","Direct","addressMode","host","authentication","none","modelMapping",Map.of("model","model")));
        changeVip(d, consumption, false);
    }

    private static void changeVip(SupplyDefinitions d, Consumption consumption, boolean remove) {
        var draft = new HashMap<String, Object>();
        draft.put("revision", consumption.policy().revision());
        draft.put("definitionRevision", d.read().revision());
        if (remove) draft.put("deleteGroupId", "vip");
        else draft.put("group", Map.of("id","vip","name","VIP","description","","enabled",true,
                "recommended",false,"revision",0L,"channels",Map.of("direct",Map.of("scope","all","models",List.of())),
                "defaults",Map.of()));
        draft.put("confirmation",consumption.change(draft,false).confirmation());
        consumption.change(draft,true);
    }

    @Test void existingAccountCannotBringPastOrPendingUsageToANewAgent() throws Exception {
        try (var db = PgFixture.open(root); var users = directory(db); var d = new SupplyDefinitions(db);
             var c = new Consumption(db, d, () -> users); var store = new UsageStore(db, ZONE)) {
            var service = new com.xa.mass.server.user.Enrollments(db, users, List.of(c));
            var agent = users.authenticate(createAgent(users, "north", "North").accessKey());
            users.create(ADMIN, new UserDirectory.User("alice","Alice","member",List.of()));
            var caller = users.authenticate(users.issueAccessKey(ADMIN,"alice").accessKey());
            var live = new InMemoryCallObserver();
            c.observeActivity(live::checkFirstJoin);
            var request = service.request("chat", caller, "alice","Alice");
            var pending = service.request("chat", caller, "alice","Alice");
            var option = service.offers("chat", agent).getFirst();
            service.confirm("chat", agent, request.code(), option.id(), option.revision());
            var observed = priced("one","alice",10000);
            live.onStarted("alice", System.currentTimeMillis());
            assertThatThrownBy(() -> service.confirm("chat", agent, pending.code(), option.id(), option.revision()))
                    .isInstanceOfSatisfying(ServerException.class, e -> assertThat(e.errorCode())
                            .isEqualTo(com.xa.mass.server.error.ServerErrorCode.ENROLLMENT_CONFLICT));
            assertThat(service.status("chat", caller, pending.code(), pending.secret()).state()).isEqualTo("pending");
            assertThatThrownBy(() -> service.request("chat",caller,"alice","Alice")).isInstanceOf(ServerException.class);
            live.onFinished(observed.call());
            assertThatThrownBy(() -> service.claim("chat",caller,request.code(),request.secret(),option.revision()))
                    .isInstanceOf(ServerException.class);
            assertThat(c.affiliations()).isEmpty();
            new UsageDatabase(db).append(List.of(observed),System.currentTimeMillis(),null,null);
            c.observeActivity(new InMemoryCallObserver()::checkFirstJoin);
            assertThatThrownBy(() -> service.request("chat",caller,"alice","Alice")).isInstanceOf(ServerException.class);
            assertThatThrownBy(() -> service.claim("chat",caller,request.code(),request.secret(),option.revision()))
                    .isInstanceOf(ServerException.class);
            assertThat(users.allowed("alice","chat.use","chat")).isFalse();
            assertThat(c.customerCounts()).isEmpty();
            var q = new UsageQueries(store,users);
            var reports = new CustomerUsage(store,q,users,Set::of);
            assertThatThrownBy(() -> reports.history(agent, Map.of("user","alice"))).hasMessageContaining("customer_unavailable");
            var manager = UsageTest.user("chief",false,"chat.use","projects.manage","projects.observe");
            var filters = Map.of("scope","global","host","home","instance","p1");
            var page = q.history(manager,filters);
            var call = page.rows().getFirst().call();
            assertThat(call.provider()).isEqualTo("home/p1");
            assertThat(call.workerId()).isNull();
            assertThat(call.taskId()).isNull();
            assertThatThrownBy(() -> q.history(manager,Map.of("worker","worker"))).hasMessageContaining("usage_access_denied");
            assertThatThrownBy(() -> q.history(UsageTest.user("alice",false,"chat.use"),Map.of("host","home")))
                    .hasMessageContaining("usage_access_denied");
            assertThat(q.history(ADMIN,Map.of("scope","global","customerKind","other")).rows()).hasSize(1);
        }
    }

    @Test void unrelatedKeysDoNotInvalidateOffersAndWithdrawnAccountsCanLeaveAGrant() throws Exception {
        try (var db = PgFixture.open(root); var users = directory(db); var d = new SupplyDefinitions(db);
             var c = new Consumption(db, d, () -> users)) {
            setupVip(d, c);
            createAgent(users, "north","North");
            createAgent(users, "south","South");
            var group = c.enrollmentGroups(ADMIN).getFirst();
            c.enroll(ADMIN,"alice","Alice","vip",group.authorization(),null);
            var first = c.agentPolicy("north", null, null);
            c.agentPolicy("south",c.agentPolicy("south",null,null).revision(),List.of("vip"));
            var maker = d.read().actualModels().get("model").modelProvider();
            var key = c.issue("alice", null, Map.of("name","first","assignments",Map.of(maker,"direct"),
                    "authorization",c.access("alice").authorization()));
            c.revoke("alice",key.key().keyId(),Map.of("revision",1L));
            c.agentPolicy("north",first.revision(),List.of("vip"));
            assertThatThrownBy(() -> c.agentPolicy("north",first.revision(),List.of())).hasMessageContaining("revision_conflict");
            users.update(ADMIN,"alice",new UserDirectory.UpdateUser("Alice","member",List.of()));
            assertThat(c.options(true).counts()).containsEntry("vip",1);
            assertThat(c.policy().members()).filteredOn(m -> m.id().equals("alice")).singleElement()
                    .satisfies(m -> assertThat(m.eligibility()).isEqualTo("no_project"));
            assertThatThrownBy(() -> changeVip(d,c,true)).hasMessageContaining("group_not_empty");
            var edit = new HashMap<String,Object>();
            edit.put("revision",c.policy().revision());
            edit.put("definitionRevision",d.read().revision());
            edit.put("userId","alice");
            edit.put("groupId","vip");
            assertThatThrownBy(() -> c.change(edit,false)).hasMessageContaining("group_denied");
            edit.put("groupId","");
            edit.put("confirmation",c.change(edit,false).confirmation());
            c.change(edit,true);
            assertThat(users.allowed("alice","chat.use","chat")).isFalse();
            changeVip(d,c,true);
            users.update(ADMIN,"alice",new UserDirectory.UpdateUser("Alice","member",List.of("chat")));
            assertThat(c.groupedUsers()).doesNotContain("alice");
        }
    }

    @Test void aRecreatedGroupDoesNotInheritOffersAndARevokedDirectCustomerCannotBecomeASupplier() throws Exception {
        try (var db = PgFixture.open(root); var users = directory(db); var d = new SupplyDefinitions(db);
             var consumption = new Consumption(db, d, () -> users)) {
            setupVip(d, consumption);
            var service = new com.xa.mass.server.user.Enrollments(db, users, List.of(consumption));
            var agent = users.authenticate(createAgent(users, "north", "North").accessKey());
            var initial = consumption.agentPolicy("north", null, null);
            consumption.agentPolicy("north", initial.revision(), List.of("vip"));
            var vip = service.offers("chat", agent).getLast();
            var request = service.request("chat", null, "alice", "Alice");
            service.confirm("chat", agent, request.code(), "vip", vip.revision());
            changeVip(d, consumption, true);
            // A stale UUID would be filtered by the API even if the grant leaked on disk.
            db.inTransaction(connection -> {
                try (var sql = connection.createStatement();
                     var rows = sql.executeQuery("SELECT 1 FROM llm.agent_offers WHERE agent_id='north'")) {
                    assertThat(rows.next()).isFalse();
                }
                return null;
            });
            changeVip(d, consumption, false);
            assertThat(service.offers("chat", agent)).extracting(o -> o.id()).containsExactly("");
            assertThatThrownBy(() -> service.claim("chat", null, request.code(), request.secret(), vip.revision()))
                    .isInstanceOf(ServerException.class);
            assertThat(users.containsUser("alice")).isFalse();
            consumption.enroll(ADMIN, "alice", "Alice", "", "", null);
            users.setEnabled(ADMIN, "alice", false);
            assertThatThrownBy(() -> users.update(ADMIN, "alice",
                    new UserDirectory.UpdateUser("Alice", "supplier", List.of()))).isInstanceOf(ServerException.class);
            assertThat(users.canSupply("alice")).isFalse();
            assertThat(users.allowed("alice", "chat.use", "chat")).isTrue();
        }
    }

    @Test void onlyOneAgentCanApproveAndWithdrawingProjectAccessInvalidatesTheOffer() throws Exception {
        try (var db = PgFixture.open(root); var users = directory(db); var definitions = new SupplyDefinitions(db);
             var consumption = new Consumption(db, definitions, () -> users)) {
            var service = new com.xa.mass.server.user.Enrollments(db, users, List.of(consumption));
            var request = service.request("chat", null, "alice", "Alice");
            var agents = List.of(users.authenticate(createAgent(users, "north", "North").accessKey()),
                    users.authenticate(createAgent(users, "south", "South").accessKey()));
            var barrier = new java.util.concurrent.CyclicBarrier(2);
            try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                var jobs = agents.stream().map(agent -> executor.submit(() -> {
                    var offer = service.offers("chat", agent).getFirst();
                    barrier.await(10, java.util.concurrent.TimeUnit.SECONDS);
                    try {
                        service.confirm("chat", agent, request.code(), "", offer.revision());
                        return agent.userId();
                    } catch (ServerException conflict) {
                        // A code already approved by another agent is indistinguishable from an unknown code.
                        assertThat(conflict.errorCode()).isEqualTo(com.xa.mass.server.error.ServerErrorCode.ENROLLMENT_NOT_FOUND);
                        return null;
                    }
                })).toList();
                var winners = new ArrayList<String>();
                for (var job : jobs) {
                    String winner = job.get();
                    if (winner != null) winners.add(winner);
                }
                var status = service.status("chat", null, request.code(), request.secret());
                assertThat(winners).containsExactly(status.agentId());
                assertThat(status.state()).isEqualTo("approved");
                users.update(ADMIN, status.agentId(), new UserDirectory.UpdateUser("Withdrawn", "agent", List.of()));
                assertThatThrownBy(() -> service.claim("chat", null, request.code(), request.secret(), status.offer().revision()))
                        .isInstanceOf(ServerException.class);
                assertThat(users.containsUser("alice")).isFalse();
                assertThat(consumption.affiliations()).isEmpty();
                users.update(ADMIN, status.agentId(), new UserDirectory.UpdateUser("Restored", "agent", List.of("chat")));
                users.setEnabled(ADMIN, status.agentId(), false);
                assertThatThrownBy(() -> service.status("chat", null, request.code(), request.secret()))
                        .isInstanceOfSatisfying(ServerException.class, e -> assertThat(e.errorCode())
                                .isEqualTo(com.xa.mass.server.error.ServerErrorCode.ENROLLMENT_CONFLICT));
            }
        }
    }

    @Test void applicantOwnsClaimAndGrantIsRecheckedInsideOneCommit() throws Exception {
        try (var db = PgFixture.open(root); var users = directory(db); var d = new SupplyDefinitions(db);
             var c = new Consumption(db, d, ()->users)) {
            setupVip(d, c);
            var service = new com.xa.mass.server.user.Enrollments(db, users, List.of(c));
            var sponsor = users.authenticate(createAgent(users,"agenta","North").accessKey());
            var other = users.authenticate(createAgent(users,"agentb","South").accessKey());
            var before = c.agentPolicy("agenta", null, null);
            var selected = c.agentPolicy("agenta", before.revision(), List.of("vip"));
            var vip = service.offers("chat", sponsor).getLast();
            assertThat(vip.id()).isEqualTo("vip");
            var a = service.request("chat", null,"alice","Alice");
            assertThatThrownBy(() -> service.request("other", null,"alice","Alice")).isInstanceOf(RuntimeException.class);
            assertThatThrownBy(() -> service.confirm("chat", other, a.code(),"vip", vip.revision()))
                    .isInstanceOf(ServerException.class);
            service.confirm("chat", sponsor, a.code(),"vip", vip.revision());
            assertThatThrownBy(() -> service.claim("chat", null, a.code(), a.code(), vip.revision()))
                    .isInstanceOf(ServerException.class);
            assertThat(service.status("chat", null, a.code(), a.secret()).offer()).isEqualTo(vip);
            var withdrawn = c.agentPolicy("agenta", selected.revision(), List.of());
            c.agentPolicy("agenta", withdrawn.revision(), List.of("vip"));
            assertThatThrownBy(() -> service.claim("chat", null, a.code(), a.secret(), vip.revision()))
                    .isInstanceOf(ServerException.class);
            assertThat(users.containsUser("alice")).isFalse();
            var b = service.request("chat", null,"alice","Alice");
            var grant = service.offers("chat", sponsor).getLast();
            service.confirm("chat", sponsor, b.code(),"vip", grant.revision());
            try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                var start = new java.util.concurrent.CyclicBarrier(8);
                var jobs = new java.util.ArrayList<java.util.concurrent.Future<Boolean>>();
                for (int i = 0; i < start.getParties(); i++) jobs.add(pool.submit(() -> {
                    start.await(10, java.util.concurrent.TimeUnit.SECONDS);
                    try {
                        var key = service.claim("chat", null, b.code(), b.secret(), grant.revision());
                        assertThat(users.authenticate(key.accessKey()).userId()).isEqualTo("alice");
                        return true;
                    } catch (ServerException conflict) {
                        assertThat(conflict.errorCode()).isIn(com.xa.mass.server.error.ServerErrorCode.ENROLLMENT_CONFLICT,
                                com.xa.mass.server.error.ServerErrorCode.USER_ID_UNAVAILABLE);
                        return false;
                    }
                }));
                int succeeded = 0;
                for (var job : jobs) if (job.get(10, java.util.concurrent.TimeUnit.SECONDS)) succeeded++;
                assertThat(succeeded).isOne();
            }
            assertThat(service.status("chat", null, b.code(), b.secret()).state()).isEqualTo("activated");
            assertThat(c.affiliations()).containsExactly(entry("alice","agenta"));
            assertThat(c.access("alice").enabled()).isTrue();
            var expired = service.request("chat", null,"expire","Expires");
            db.inTransaction(conn -> {
                try (var sql = conn.createStatement()) {
                    sql.executeUpdate("UPDATE platform.enrollments SET expires_at=1 WHERE user_id='expire'");
                }
                return null;
            });
            assertThatThrownBy(() -> service.status("chat", null, expired.code(), expired.secret()))
                    .isInstanceOf(ServerException.class);
            users.create(ADMIN, new UserDirectory.User("other","Other","member", List.of()));
            var secret = users.issueAccessKey(ADMIN,"other").accessKey();
            var caller = users.authenticate(secret);
            var join = service.request("chat", caller,"other","Other");
            var ungrouped = service.offers("chat", sponsor).getFirst();
            users.update(ADMIN, "other", new UserDirectory.UpdateUser("Other", "member", List.of("chat")));
            assertThatThrownBy(() -> service.confirm("chat", sponsor, join.code(), "", ungrouped.revision()))
                    .isInstanceOfSatisfying(ServerException.class, e -> assertThat(e.errorCode())
                            .isEqualTo(com.xa.mass.server.error.ServerErrorCode.ENROLLMENT_CONFLICT));
            assertThat(service.status("chat", caller, join.code(), join.secret()).state()).isEqualTo("pending");
            users.update(ADMIN, "other", new UserDirectory.UpdateUser("Other", "member", List.of()));
            service.confirm("chat", sponsor, join.code(),"", ungrouped.revision());
            assertThatThrownBy(() -> service.claim("chat", null, join.code(), join.secret(), ungrouped.revision()))
                    .isInstanceOf(ServerException.class);
            assertThat(service.claim("chat", caller, join.code(), join.secret(), ungrouped.revision()).accessKey()).isNull();
            assertThat(users.authenticate(secret).allowed("chat.use","chat")).isTrue();
            assertThat(c.groupedUsers()).doesNotContain("other");
            assertThat(c.affiliations()).containsEntry("other","agenta");
            assertThatThrownBy(() -> service.request("chat", users.authenticate(secret),"other","Other"))
                    .isInstanceOf(ServerException.class);
        }
    }

    @Test void disabledAgentAfterGroupSelectionRollsBackTheAccountAndGroupInTheSameTransaction() throws Exception {
        String firstKey, memberKey;
        try (var db = PgFixture.open(root); var users = directory(db); var d = new SupplyDefinitions(db);
             var consumption = new Consumption(db, d, ()->users)) {
            setupVip(d, consumption);
            var stamp=consumption.enrollmentGroups(ADMIN).getFirst().authorization();
            long before=consumption.policy().revision();
            firstKey = createAgent(users,"agenta","North").accessKey();
            users.setEnabled(ADMIN,"agenta", false);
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
            assertThat(users.authenticate(activated).role()).isEqualTo("agent");
            memberKey=consumption.enroll(ADMIN,"alice","Alice","vip",stamp,"agenta").accessKey();
            users.setEnabled(ADMIN,"agenta", false);
            assertThatThrownBy(() -> users.authenticate(activated)).isInstanceOf(ServerException.class);
            assertThat(consumption.access("alice").enabled()).isTrue();
        }
        try (var db=PgFixture.open(root); var users=directory(db); var d=new SupplyDefinitions(db);
             var consumption=new Consumption(db,d,()->users)) {
            assertThat(users.authenticate(memberKey).userId()).isEqualTo("alice");
            assertThat(consumption.affiliations()).containsExactly(entry("alice","agenta"));
            assertThat(consumption.groupedUsers()).containsExactly("alice");
            assertThat(consumption.access("alice").enabled()).isTrue();
            users.setEnabled(ADMIN,"alice", false);
            assertThatThrownBy(() -> users.update(ADMIN,"alice",new UserDirectory.UpdateUser("Alice","admin",List.of("chat"))))
                    .isInstanceOf(ServerException.class);
            assertThat(users.findUser("alice").role()).isEqualTo("member");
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
            var issued = createAgent(initial,"agenta","North");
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
                    WITH seeded AS (
                        INSERT INTO platform.users(user_id,ordinal,display_name,role_id)
                        SELECT 'c'||lpad(i::text,4,'0'),500+i,CASE WHEN i=1 THEN '=2+2,"data"' ELSE 'User '||i END,'member'
                        FROM generate_series(1,%1$d) i RETURNING user_id
                    ), projects AS (
                        INSERT INTO platform.user_projects(user_id,ordinal,project_id)
                        SELECT user_id,0,'chat' FROM seeded
                    ), customers AS (
                        INSERT INTO llm.customers SELECT user_id FROM seeded RETURNING user_id
                    )
                    INSERT INTO llm.customer_agents(customer_user_id,agent_user_id,created_at,created_by)
                    SELECT user_id,CASE WHEN %2$d=1 THEN 'agenta' ELSE 'agent'||(1+(substring(user_id,2)::int-1)%%%2$d) END,
                           100,'1000' FROM customers
                    """.formatted(size, agents));
            }
            return null;
        });
    }
}
