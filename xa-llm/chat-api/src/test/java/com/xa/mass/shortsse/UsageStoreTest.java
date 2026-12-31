package com.xa.mass.shortsse;

import static org.assertj.core.api.Assertions.*;
import static com.xa.mass.shortsse.UsagePricing.*;
import com.xa.mass.shortsse.CallObserver.*;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.ObjectMapper;

class UsageStoreTest {
    static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    static final Rates RATES = new Rates("1","5","0.1","1.25");
    static final Price PRICE = new Price(1,RATES);
    static final Tokens TOKENS = new Tokens(10000L,2000L,90000L,0L);
    static final String USER = "1001";

    static void awaitProjection(UsageStore store) {
        store.rollup.changed(UsageRollup.BATCH);
        org.awaitility.Awaitility.await().atMost(60,java.util.concurrent.TimeUnit.SECONDS).until(() ->
                "ready".equals(store.rollup.health().status()));
    }

    static Map<String,String> analysis(Map<String,String> filter) {
        var args=new java.util.HashMap<>(filter);
        args.put("view","analysis");
        return args;
    }
    @TempDir Path dir;
    private com.xa.mass.server.assembly.controlplane.RuntimeDatabase database;
    private com.xa.mass.server.assembly.controlplane.RuntimeDatabase database() {
        if (database == null) database = com.xa.mass.server.assembly.controlplane.PgFixture.open(dir);
        return database;
    }

    @org.junit.jupiter.api.AfterEach void release() throws Exception { if (database != null) database.close(); }

    static String callId(String id) {
        return java.util.UUID.nameUUIDFromBytes(id.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    }

    static UsageStore.Item item(String id, String user, long time, long seconds) {
        return item(id,user,time,seconds,"key-"+user);
    }

    static UsageStore.Item item(String id, String user, long time, long seconds, String key) {
        return item(id,user,time,seconds,key,true,new ProviderAffinity.Provider("home","p1"));
    }

    static UsageStore.Item item(String id,String user,long time,long seconds,String key,boolean finalOutput,
                                ProviderAffinity.Provider actual) {
        return new UsageStore.Item(callId(id),new Finished(user,time-500,time,seconds*1_000_000_000L,seconds*100_000_000L,
                "alias","model",true,128,"msg-"+id,"task",true,"worker","initial",
                actual,null,200,"up","up","local","subscription",
                "end_turn",200,true,true,true,false,Outcome.completed,null,TOKENS,finalOutput,key,"Key","lab",
                "channel","Channel","channel",2L,"native",null),PRICE,terms("group-"+user,10000));
    }

    static com.xa.mass.worker.javase.Consumption.Terms terms(String id, int units) {
        return new com.xa.mass.worker.javase.Consumption.Terms(java.util.UUID.fromString(callId(id)),id,"Group "+id,units);
    }

    @Test void valuesAndMissingEvidence() {
        assertThat(usd(value(Outcome.completed,TOKENS,PRICE).amount())).isEqualTo("0.029");
        var estimate = value(Outcome.completed,new Tokens(10000L,2000L,null,null),PRICE);
        assertThat(estimate.status()).isEqualTo(Status.estimated);
        assertThat(usd(estimate.amount())).isEqualTo("0.02");
        assertThat(value(Outcome.completed,TOKENS,NONE).status()).isEqualTo(Status.unpriced);
        assertThat(value(Outcome.completed,TOKENS,new Price(1,new Rates("1","5",null,null))).status())
                .isEqualTo(Status.incomplete);
        assertThat(value(Outcome.completed,new Tokens(0L,0L,0L,0L),PRICE).amount()).isZero();
        assertThat(value(Outcome.completed,new Tokens(0L,null,0L,0L),PRICE).amount()).isNull();
        assertThat(value(Outcome.completed,new Tokens(1L,0L,0L,0L),
                new Price(1,new Rates("0.000001","0",null,null))).amount()).isOne();
        assertThat(value(Outcome.completed,new Tokens(Long.MAX_VALUE,0L,0L,0L),PRICE).status())
                .isEqualTo(Status.incomplete);
        for (String s : List.of("-1","0.1234567","1e-4","NaN","1,000"))
            assertThatThrownBy(() -> new Rates(s,"1",null,null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void consumptionUsesIntegerTenThousandthsAndKeepsFreeDistinctFromZeroOrMissing() {
        var standard = value(Outcome.completed,TOKENS,PRICE);
        Map.of(10000,"0.029",6000,"0.0174",3000,"0.0087",20000,"0.058",1000000,"2.9")
                .forEach((units,amount) -> {
                    var actual = charge(standard,terms("vip",units));
                    assertThat(actual.status()).isEqualTo(ConsumptionStatus.priced);
                    assertThat(usd(actual.amount(),16)).isEqualTo(amount);
                });
        var free = terms("staff",0);
        var paid = terms("vip",6000);
        var missing = value(Outcome.completed,TOKENS,NONE);
        var zero = value(Outcome.completed,TOKENS,new Price(1,new Rates("0","0","0","0")));
        assertThat(charge(zero,paid).status()).isEqualTo(ConsumptionStatus.priced);
        assertThat(charge(zero,paid).amount()).isZero();
        var incomplete = value(Outcome.completed,new Tokens(null,2L,null,null),PRICE);
        for (var v : List.of(missing,standard,incomplete,zero)) {
            assertThat(charge(v,free).amount()).isZero();
            assertThat(charge(v,free).status()).isEqualTo(ConsumptionStatus.free);
        }
        assertThat(charge(missing,paid).status()).isEqualTo(ConsumptionStatus.unpriced);
        assertThat(charge(incomplete,paid).status()).isEqualTo(ConsumptionStatus.incomplete);
        assertThat(charge(standard,null).amount()).isNull();
        var refused = value(Outcome.rejected,new Tokens(null,null,null,null),PRICE);
        assertThat(charge(refused,free).status()).isEqualTo(ConsumptionStatus.not_applicable);
        assertThat(charge(refused,free).amount()).isNull();
        var tiny = charge(value(Outcome.completed,new Tokens(1L,0L,0L,0L),
                new Price(1,new Rates("0.000001","0",null,null))),terms("tiny",1));
        assertThat(usd(tiny.amount(),16)).isEqualTo("0.0000000000000001");
    }

    private static ModelReference reference() {
        return new ModelReference("""
                {"format":1,"date":"2026-12-24","models":{
                "lab/model":{"prices":[{"provider":"lab","rates":{"input":"1","output":"5"}}]},
                "lab/other":{"prices":[{"provider":"lab","rates":{"input":"2","output":"6"}}]},
                "lab/ambiguous":{"prices":[{"provider":"lab","rates":{"input":"1","output":"5"}},
                                           {"provider":"lab","rates":{"input":"2","output":"6"}}]}}}
                """.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test void onlyUniqueOfficialPricesAreApplied() throws Exception {
        var reference = reference();
        var expected = new Price(20261224L, new Rates("1","5",null,null));
        assertThat(reference.price("LAB","model")).isEqualTo(expected);
        assertThat(reference.price("lab","lab/model-coding")).isEqualTo(expected);
        assertThat(reference.price("lab","ambiguous")).isEqualTo(NONE);
        assertThat(reference.price("other","model")).isEqualTo(NONE);
        assertThat(reference.price("lab","proxy/model")).isEqualTo(NONE);
        assertThat(ModelReference.load("").document()).containsKeys("date","models","providers");
    }

    @Test void officialNamesRequireOneMakerAndOneTargetAndCannotReplaceExactModels() throws Exception {
        var db = new ModelReference("""
            {"format":1,"date":"2026-12-24","models":{
              "lab/flash-1214":{"prices":[
                {"provider":"lab","upstream":"flash","rates":{"input":"0.15","output":"0.6","cacheRead":"0.003"}},
                {"provider":"lab","upstream":"flash","rates":{"input":"0.1500","output":"0.60","cacheRead":"0.003"}},
                {"provider":"lab","upstream":"shared","rates":{"input":"0.15","output":"0.6","cacheRead":"0.003"}},
                {"provider":"lab","upstream":"old","conditional":true,"rates":{"input":"0.15","output":"0.6","cacheRead":"0.003"}}]},
              "lab/second":{"prices":[{"provider":"lab","upstream":"shared","rates":{"input":"0.15","output":"0.6","cacheRead":"0.003"}}]},
              "lab/old":{},
              "lab/partial":{"prices":[{"provider":"lab","upstream":"conflict","rates":{"input":"1","output":"1"}},
                                         {"provider":"lab","upstream":"conflict","rates":{"input":"2","output":"1"}}]}}}
            """.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var flash = db.price("LAB", "flash");
        assertThat(flash).isEqualTo(db.price("lab","flash-1214"));
        for (String name : List.of("shared","old","conflict","flash-coding"))
            assertThat(db.price("lab",name)).isEqualTo(NONE);
        assertThat(db.price("other","flash")).isEqualTo(NONE);
        assertThat(flash.conditional()).isTrue();
        var bill = value(Outcome.completed,new Tokens(19956L,1L,0L,0L),flash);
        assertThat(usd(bill.amount())).isEqualTo("0.002994");
        assertThat(usd(charge(bill,terms("vip",6000)).amount(),16)).isEqualTo("0.0017964");
        assertThat(ModelReference.load("").price("DeepSeek","deepseek-flash").rates()).isNotNull();
    }

    @Test void priceIsFrozenOnAdmissionAndSuccessfulUsageIsSeparate() throws Exception {
        var json = new ObjectMapper();
        try (var store = new UsageStore(database(),ZONE)) {
            var observer = store.observing(new InMemoryCallObserver(), reference());
            var pending = new MessageObservation(observer,USER);
            pending.terms = terms("free",0);
            pending.resolved("lab","missing");
            pending.message(json.readTree("{\"usage\":{\"input_tokens\":10,\"output_tokens\":0}}"),false);
            pending.terminalWritten = pending.receiptVerified = true;
            pending.finish(200);
            var priced = new MessageObservation(observer,USER);
            priced.terms = terms("vip",6000);
            priced.resolved("lab","model");
            priced.message(json.readTree("{\"usage\":{\"input_tokens\":10000,\"output_tokens\":20}}"),false);
            priced.message(json.readTree("{\"usage\":{\"output_tokens\":2000}}"),true);
            priced.terminalWritten = priced.receiptVerified = true;
            priced.finish(200);
            var partial = new MessageObservation(observer,USER);
            partial.terms = terms("vip",3000);
            partial.resolved("lab","other");
            partial.message(json.readTree("{\"usage\":{\"output_tokens\":1000}}"),false);
            partial.fail(Outcome.interrupted,"delivery");
            partial.finish(200);
            var rejected = new MessageObservation(observer,USER);
            rejected.fail(Outcome.rejected,"input");
            rejected.finish(400);
        }
        database.close();
        database = null;
        try (var store = new UsageStore(database(),ZONE)) {
            var q = new UsageQueries(store,null);
            var caller = UsageTest.user(USER,false,"chat.use");
            awaitProjection(store);
            var t = q.statistics(caller,Map.of()).totals();
            assertThat(t.requests()).isEqualTo(4);
            assertThat(t.completed()).isEqualTo(2);
            assertThat(t.valuePoints()).isEqualTo("0.02");
            assertThat(t.estimated()).isOne();
            assertThat(t.failedPoints()).isEqualTo("0.006");
            assertThat(t.failedConsumptionPoints()).isEqualTo("0.0018");
            assertThat(t.failedConsumptionValued()).isOne();
            assertThat(t.consumptionPoints()).isEqualTo("0.012");
            assertThat(t.consumptionEstimatedPoints()).isEqualTo("0.012");
            assertThat(t.consumptionEstimated()).isOne();
            assertThat(t.consumptionValued()).isEqualTo(2);
            assertThat(t.free()).isOne();
            assertThat(q.history(caller,Map.of("consumptionPricing","free")).rows().getFirst().valuePoints()).isNull();
            var denied = q.history(caller,Map.of("consumptionPricing","not_applicable")).rows();
            assertThat(denied).singleElement().satisfies(row -> {
                assertThat(row.groupName()).isNull();
                assertThat(row.consumptionPoints()).isNull();
            });
            assertThat(t.cacheRatio()).isNull();
            assertThat(t.unpriced()).isOne();
            assertThat(q.history(caller,Map.of()).rows()).extracting(UsageQueries.Line::callId).doesNotHaveDuplicates();
            assertThat(q.statistics(caller,Map.of()).totals()).isEqualTo(t);
        }
    }

    @Test void groupsKeepAdmissionTermsAcrossOutOfOrderCompletionRenameDeletionAndLegacyRows() throws Exception {
        var admin = UsageTest.user(USER,true,"chat.use","runtime.view");
        var user = UsageTest.user(USER,false,"chat.use");
        long now = System.currentTimeMillis();
        var id = java.util.UUID.randomUUID();
        var prior = new com.xa.mass.worker.javase.Consumption.Terms(id,"vip","Previous",8000);
        var current = new com.xa.mass.worker.javase.Consumption.Terms(id,"vip","Renamed",5000);
        var rebuilt = new com.xa.mass.worker.javase.Consumption.Terms(java.util.UUID.randomUUID(),"vip","Renamed",0);
        var first = item("A",USER,now-5,1);
        var second = item("B",USER,now-6,1);
        var third = item("C",USER,now-2,1);
        var fourth = item("D",USER,now-1,1);
        var db = new UsageDatabase(database());
        db.start(now);
        var batch = List.of(new UsageStore.Item(second.id(),second.call(),PRICE,current),
                new UsageStore.Item(first.id(),first.call(),PRICE,prior),
                new UsageStore.Item(third.id(),third.call(),PRICE,current),
                new UsageStore.Item(fourth.id(),fourth.call(),NONE,rebuilt));
        db.append(batch,now,null,null);
        db.append(batch,now,null,null);
        database().inTransaction(c -> {
            try (var s = c.createStatement()) {
                s.executeUpdate("""
                        INSERT INTO llm.usage_calls(call_id,user_id,started,finished,duration,outcome,pricing,amount)
                        VALUES(gen_random_uuid(),'1001',1,%d,1,'completed','priced',29000000000)
                        """.formatted(now));
            }
            return null;
        });
        db.finish(now,null,null);
        try (var store = new UsageStore(database(),ZONE)) {
            var q = new UsageQueries(store,null);
            var r = q.statistics(admin,Map.of("scope","global","groupBy","group","sort","consumption","view","analysis"));
            assertThat(r.totals().completed()).isEqualTo(5);
            assertThat(r.totals().valuePoints()).isEqualTo("0.087");
            assertThat(r.totals().priorValueUsd()).isEqualTo("0.029");
            assertThat(r.totals().consumptionPoints()).isEqualTo("0.0522");
            assertThat(r.totals().consumptionValued()).isEqualTo(4);
            assertThat(r.totals().legacy()).isOne();
            assertThat(r.totals().free()).isOne();
            assertThat(r.ranking()).extracting(UsageQueries.Bucket::id)
                    .containsExactly(id.toString(),rebuilt.groupIdentity().toString(),"legacy");
            assertThat(r.ranking().getFirst().groupId()).isEqualTo("vip");
            assertThat(r.ranking().getFirst().name()).isEqualTo("Renamed");
            assertThat(r.ranking().getFirst().consumptionPoints()).isEqualTo("0.0522");
            assertThat(r.ranking().get(1).consumptionPoints()).isEqualTo("0");
            assertThat(r.ranking().getLast().consumptionPoints()).isNull();
            var f = Map.of("scope","global","group",id.toString(),"consumptionPricing","priced");
            var totals = q.statistics(admin,analysis(f));
            assertThat(totals.totals().input().consumptionPoints()).isEqualTo("0.018");
            assertThat(totals.totals().cacheRead().consumptionPoints()).isEqualTo("0.0162");
            assertThat(totals.trend()).filteredOn(b -> b.completed()>0).extracting(UsageQueries.Bucket::consumptionPoints)
                    .containsExactly("0.0522");
            var page = q.history(admin,f);
            assertThat(page.rows()).extracting(UsageQueries.Line::consumptionPoints).containsExactly("0.0145","0.0232","0.0145");
            assertThat(page.rows()).extracting(UsageQueries.Line::multiplier).containsExactly("0.5000","0.8000","0.5000");
            assertThatThrownBy(() -> q.history(admin,Map.of("scope","global","group","legacy","snapshot",page.snapshot())))
                    .isInstanceOf(Failure.class);
            assertThatThrownBy(() -> q.history(user,Map.of("group",id.toString()))).isInstanceOf(Failure.class);
            assertThatThrownBy(() -> q.statistics(user,Map.of("groupBy","group"))).isInstanceOf(Failure.class);
            assertThatThrownBy(() -> q.statistics(user,Map.of("consumptionPricing","bad"))).isInstanceOf(Failure.class);
            assertThat(q.history(user,Map.of("callId",first.id())).rows()).singleElement().satisfies(row -> {
                assertThat(row.groupIdentity()).isNull();
                assertThat(row.groupId()).isNull();
                assertThat(row.groupName()).isEqualTo("Previous");
            });
            assertThat(q.statistics(user,Map.of("consumptionPricing","legacy","view","analysis")).totals().consumptionPoints()).isNull();
        }
    }

    @Test void aggregateAmountsAreNotNarrowedToLong() {
        var me = UsageTest.user(USER,false,"chat.use");
        try (var store = new UsageStore(database(),ZONE)) {
            var price = new Price(1,new Rates("900000000","0","0","0"));
            for (int i=0;i<2;i++) {
                var row = item("large"+i,USER,System.currentTimeMillis(),1);
                store.offer(new UsageStore.Item(row.id(),row.call(),price,terms("large",1_000_000)));
            }
            var q = new UsageQueries(store,null);
            awaitCalls(q,me,Map.of(),2);
            var r = q.statistics(me,analysis(Map.of()));
            assertThat(r.totals().valuePoints()).isEqualTo("18000000");
            assertThat(r.totals().input().valuePoints()).isEqualTo("18000000");
            assertThat(r.totals().consumptionPoints()).isEqualTo("1800000000");
            assertThat(r.totals().input().consumptionPoints()).isEqualTo("1800000000");
            assertThat(r.ranking().getFirst().consumptionPoints()).isEqualTo("1800000000");
        }
    }

    private static void awaitCalls(UsageQueries q, com.xa.mass.server.task.access.TaskCaller caller,
                                   Map<String,String> period, int count) {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (q.statistics(caller,analysis(period)).totals().requests() < count) {
            if (System.nanoTime() >= deadline) fail("Timed out waiting for usage rows");
            java.util.concurrent.locks.LockSupport.parkNanos(10_000_000L);
        }
    }

    @Test void boundedHistoryAndSummaryRespectScopeSnapshotAndTimeZone() {
        var day=java.time.LocalDate.now(ZONE).minusDays(2);
        long midnight = day.atStartOfDay(ZONE).toInstant().toEpochMilli();
        var period = Map.of("from",day.toString(),"to",day.plusDays(1).toString());
        var me = UsageTest.user(USER,false,"chat.use");
        var bob = UsageTest.user("1002",false,"chat.use","runtime.view");
        var admin = UsageTest.user("1000",true,"chat.use","runtime.view");
        try (var store = new UsageStore(database(),ZONE)) {
            var same = item("1",USER,midnight,1);
            store.offer(same);
            store.offer(same);
            store.offer(item("2",USER,midnight,2));
            store.offer(item("3",USER,midnight-1,3));
            store.offer(item("4","1002",midnight,4));
            var q = new UsageQueries(store,null);
            awaitCalls(q,me,period,2);
            var report = q.statistics(me,analysis(period));
            assertThat(report.gap()).isFalse();
            assertThat(report.trend()).hasSize(24);
            assertThat(report.trend().getFirst().completed()).isEqualTo(2);
            assertThat(report.totals().valuePoints()).isEqualTo("0.058");
            assertThat(report.totals().cacheRatio()).isEqualTo(0.9);
            assertThat(report.totals().speedP50()).isEqualTo(1500);
            assertThat(report.totals().firstP90()).isEqualTo(200);
            store.offer(item("5",USER,midnight,1));
            awaitCalls(q,me,period,3);
            var p = new java.util.HashMap<>(period);
            p.put("snapshot",report.snapshot());
            p.put("limit","1");
            var page = q.history(me,p);
            assertThat(page.rows()).hasSize(1);
            var row = page.rows().getFirst();
            assertThat(row.price()).isEqualTo(PRICE);
            assertThat(row.call().workerId()).isNull();
            assertThat(row.call().provider()).isNull();
            assertThat(row.call().taskId()).isNull();
            p.remove("snapshot");
            p.put("cursor",page.nextCursor());
            assertThat(q.history(me,p).rows().getFirst().callId()).isNotEqualTo(row.callId());
            assertThatThrownBy(() -> q.history(bob,p)).isInstanceOf(Failure.class);
            p.put("streaming","false");
            assertThatThrownBy(()->q.history(me,p)).isInstanceOf(Failure.class);
            p.remove("streaming");
            assertThat(q.history(me,Map.of("streaming","true")).rows()).extracting(UsageQueries.Line::callId)
                    .containsExactlyInAnyOrder(callId("1"),callId("2"),callId("3"),callId("5"));
            assertThat(q.history(me,Map.of("streaming","false")).rows()).isEmpty();
            assertThatThrownBy(()->q.history(me,Map.of("streaming","no"))).isInstanceOf(Failure.class);
            p.put("model","model");
            assertThatThrownBy(() -> q.history(me,p)).isInstanceOf(Failure.class);
            assertThatThrownBy(() -> q.statistics(me,Map.of("host","home"))).isInstanceOf(Failure.class);
            assertThatThrownBy(() -> q.statistics(bob,Map.of("scope","global"))).isInstanceOf(RuntimeException.class);
            assertThat(q.history(me,Map.of("messageId","msg-4")).rows()).isEmpty();
            var exact = q.statistics(me,Map.of("messageId","msg-1","view","analysis"));
            assertThat(exact.to()).isLessThan(9_007_199_254_740_991L);
            assertThat(exact.totals().completed()).isOne();
            awaitProjection(store);
            var global = q.statistics(admin,Map.of("scope","global","groupBy","user","from",period.get("from"),"to",period.get("to")));
            assertThat(global.ranking()).hasSize(2);
            assertThat(global.totals().requests()).isEqualTo(4);
            assertThat(q.history(admin,Map.of("scope","global","callId",callId("4"))).rows().getFirst().call().provider())
                    .isEqualTo("home/p1");
            assertThatThrownBy(() -> q.statistics(admin,Map.of("from","2025-01-01","to","2026-01-01")))
                    .isInstanceOf(Failure.class);
        }
    }

    @Test void databaseBusyDoesNotBlockObservation() throws Exception {
        var wallet=new com.xa.mass.server.credits.PlatformWallet(database());
        try (var store = new UsageStore(database(),ZONE,2)) {
            try (var runtime = database().connection(); var s=runtime.createStatement()) {
                assertThatThrownBy(() -> s.execute("DELETE FROM llm.usage_calls WHERE false"))
                        .isInstanceOf(java.sql.SQLException.class).hasMessageContaining("permission denied");
                assertThatThrownBy(() -> s.execute("UPDATE llm.usage_calls SET amount=0 WHERE false"))
                        .isInstanceOf(java.sql.SQLException.class).hasMessageContaining("permission denied");
            }
            try (var lock = com.xa.mass.server.assembly.controlplane.PgFixture.maintenance(dir);
                 var stmt=lock.createStatement()) {
                lock.setAutoCommit(false);
                stmt.execute("LOCK TABLE llm.usage_calls IN SHARE MODE");
                long now = System.currentTimeMillis();
                for(int i=0;i<200;i++) store.offer(item("id"+i,USER,now,1));
                assertThat(System.currentTimeMillis()-now).isLessThan(500);
                assertThat(store.health().dropped()).isPositive();
                var view=new com.xa.mass.server.credits.WalletReconciliation(database(),wallet,java.util.List.of(store));
                var period=view.overview("manager",null,null,"incomplete",null,null,10);
                assertThat(period.period().gapFrom()).isEqualTo(now);
                assertThat(period.discrepancies()).isZero();
                assertThat(period.matches()).isPositive();
                lock.rollback();
            }
        }
        try (var store = new UsageStore(database(),ZONE)) {
            assertThat(store.health().gapFrom()).isNotNull();
        }
    }

    @Test void durableFactsOutliveBothHistoryLimitsAndNeverAccumulateRoundedDollars() throws Exception {
        long now = System.currentTimeMillis();
        {
            var db = new UsageDatabase(database());
            db.start(now);
            var rows = new java.util.ArrayList<UsageStore.Item>();
            var tiny = new Price(1, new Rates("0.000001","0","0","0"));
            for (int i=0;i<10001;i++) {
                var row = item(String.valueOf(i), USER, now,1);
                rows.add(new UsageStore.Item(row.id(),row.call(),tiny,terms("tiny",1)));
            }
            db.append(rows,now,null,null);
            db.append(rows.subList(0,100),now,null,null);
            db.finish(now,null,null);
        }
        try (var store = new UsageStore(database(),ZONE)) {
            var q = new UsageQueries(store,null);
            var me = UsageTest.user(USER,false,"chat.use");
            var r = q.statistics(me,Map.of("view","analysis","model","model","channel","channel","key","key-"+USER));
            assertThat(r.totals().completed()).isEqualTo(10001);
            assertThat(r.totals().valuePoints()).isEqualTo("0.00010001");
            assertThat(r.totals().consumptionPoints()).isEqualTo("0.000000010001");
            assertThat(r.totals().input().valuePoints()).isEqualTo(r.totals().valuePoints());
            assertThat(q.history(me,Map.of("messageId","msg-0")).rows()).hasSize(1);
        }
    }

    @Test void dirtyReopenAndDamagedDatabaseAreVisible() throws Exception {
        new UsageDatabase(database()).start(System.currentTimeMillis()-1000);
        try (var store = new UsageStore(database(),ZONE)) { assertThat(store.health().gapFrom()).isNotNull(); }
        database.close();
        try (var store = new UsageStore(database(),ZONE)) {
            assertThat(store.health().status()).isEqualTo("error");
            assertThatThrownBy(() -> new UsageQueries(store,null).statistics(UsageTest.user(USER,false,"chat.use"),Map.of())).isInstanceOf(Failure.class);
            var request = new MockHttpServletRequest();
            var api = new UsageHistoryController(store,null,null,null);
            assertThatThrownBy(() -> api.storage(UsageTest.user(USER,false,"chat.use"),request,
                    new MockHttpServletResponse())).isInstanceOf(RuntimeException.class);
        }
    }
}
