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
        return new UsageStore.Item(callId(id),new Finished(user,time-500,time,seconds*1_000_000_000L,seconds*100_000_000L,
                "alias","model",true,128,"msg-"+id,"task",true,"worker","initial",
                new ProviderAffinity.Provider("home","p1"),null,200,"up","up","local","subscription",
                "end_turn",200,true,true,true,false,Outcome.completed,null,TOKENS,"key-"+user,"Key","lab",
                "channel","Channel","channel",2L,"native",null),PRICE);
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

    @Test void priceIsFrozenOnAdmissionAndSuccessfulUsageIsSeparate() throws Exception {
        var json = new ObjectMapper();
        try (var store = new UsageStore(database(),ZONE)) {
            var observer = store.observing(new InMemoryCallObserver());
            var pending = new MessageObservation(observer,USER);
            pending.resolved("model");
            pending.message(json.readTree("{\"usage\":{\"input_tokens\":10,\"output_tokens\":0}}"),false);
            store.change("model",0,RATES);
            pending.terminalWritten = pending.receiptVerified = true;
            pending.finish(200);
            var priced = new MessageObservation(observer,USER);
            priced.resolved("model");
            store.change("model",1,new Rates("2","6",null,null));
            priced.message(json.readTree("{\"usage\":{\"input_tokens\":10000,\"output_tokens\":20}}"),false);
            priced.message(json.readTree("{\"usage\":{\"output_tokens\":2000}}"),true);
            priced.terminalWritten = priced.receiptVerified = true;
            priced.finish(200);
            var partial = new MessageObservation(observer,USER);
            partial.resolved("model");
            partial.message(json.readTree("{\"usage\":{\"output_tokens\":1000}}"),false);
            partial.fail(Outcome.interrupted,"delivery");
            partial.finish(200);
            var rejected = new MessageObservation(observer,USER);
            rejected.fail(Outcome.rejected,"input");
            rejected.finish(400);
            assertThatThrownBy(() -> store.change("model",1,null)).isInstanceOf(Failure.class);
        }
        database.close();
        database = null;
        try (var store = new UsageStore(database(),ZONE)) {
            assertThat(store.prices().get("model").revision()).isEqualTo(2);
            var q = new UsageQueries(store);
            var caller = UsageTest.user(USER,false,"chat.use");
            var t = q.statistics(caller,Map.of()).totals();
            assertThat(t.requests()).isEqualTo(4);
            assertThat(t.completed()).isEqualTo(2);
            assertThat(t.valueUsd()).isEqualTo("0.02");
            assertThat(t.estimated()).isOne();
            assertThat(t.failedUsd()).isEqualTo("0.006");
            assertThat(t.cacheRatio()).isNull();
            assertThat(t.unpriced()).isOne();
            assertThat(q.history(caller,Map.of()).rows()).extracting(UsageQueries.Line::callId).doesNotHaveDuplicates();
            store.change("model",2,null);
            assertThat(q.statistics(caller,Map.of()).totals()).isEqualTo(t);
        }
    }

    @Test void boundedHistoryAndSummaryRespectScopeSnapshotAndTimeZone() {
        long midnight = Instant.parse("2026-01-31T16:00:00Z").toEpochMilli();
        var period = Map.of("from","2026-02-01","to","2026-02-02");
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
            store.change("model",0,RATES);
            var q = new UsageQueries(store);
            var report = q.statistics(me,period);
            assertThat(report.gap()).isFalse();
            assertThat(report.trend()).hasSize(24);
            assertThat(report.trend().getFirst().completed()).isEqualTo(2);
            assertThat(report.totals().valueUsd()).isEqualTo("0.058");
            assertThat(report.totals().cacheRatio()).isEqualTo(0.9);
            assertThat(report.totals().speedP50()).isEqualTo(1500);
            assertThat(report.totals().firstP90()).isEqualTo(200);
            store.offer(item("5",USER,midnight,1));
            store.change("model",1,RATES);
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
            p.put("model","model");
            assertThatThrownBy(() -> q.history(me,p)).isInstanceOf(Failure.class);
            assertThatThrownBy(() -> q.statistics(me,Map.of("host","home"))).isInstanceOf(Failure.class);
            assertThatThrownBy(() -> q.statistics(bob,Map.of("scope","global"))).isInstanceOf(RuntimeException.class);
            assertThat(q.history(me,Map.of("messageId","msg-4")).rows()).isEmpty();
            var exact = q.statistics(me,Map.of("messageId","msg-1"));
            assertThat(exact.to()).isLessThan(9_007_199_254_740_991L);
            assertThat(exact.totals().completed()).isOne();
            var global = q.statistics(admin,Map.of("scope","global","groupBy","user","from","2026-02-01","to","2026-02-02"));
            assertThat(global.ranking()).hasSize(2);
            assertThat(global.totals().requests()).isEqualTo(4);
            assertThat(q.history(admin,Map.of("scope","global","callId",callId("4"))).rows().getFirst().call().provider())
                    .isEqualTo("home/p1");
            assertThatThrownBy(() -> q.statistics(admin,Map.of("from","2025-01-01","to","2026-01-01")))
                    .isInstanceOf(Failure.class);
        }
    }

    @Test void databaseBusyDoesNotBlockObservationOrOverwritePrices() throws Exception {
        try (var store = new UsageStore(database(),ZONE,2)) {
            store.change("model",0,RATES);
            try (var lock = database().connection(); var stmt=lock.createStatement()) {
                lock.setAutoCommit(false);
                stmt.execute("LOCK TABLE llm.usage_calls, llm.model_prices IN SHARE MODE");
                long now = System.currentTimeMillis();
                for(int i=0;i<200;i++) store.offer(item("id"+i,USER,now,1));
                assertThat(System.currentTimeMillis()-now).isLessThan(500);
                assertThat(store.health().dropped()).isPositive();
                assertThatThrownBy(() -> store.change("model",1,null)).isInstanceOf(Failure.class);
                lock.rollback();
            }
            assertThat(store.prices().get("model")).isEqualTo(PRICE);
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
                rows.add(new UsageStore.Item(row.id(),row.call(),tiny));
            }
            db.append(rows,now,null,null);
            db.append(rows.subList(0,100),now,null,null);
            db.finish(now,null,null);
        }
        try (var store = new UsageStore(database(),ZONE)) {
            var q = new UsageQueries(store);
            var me = UsageTest.user(USER,false,"chat.use");
            var r = q.statistics(me,Map.of("model","model","channel","channel","key","key-"+USER));
            assertThat(r.totals().completed()).isEqualTo(10001);
            assertThat(r.totals().valueUsd()).isEqualTo("0.00010001");
            assertThat(r.totals().input().valueUsd()).isEqualTo(r.totals().valueUsd());
            assertThat(q.history(me,Map.of("messageId","msg-0")).rows()).hasSize(1);
        }
    }

    @Test void dirtyReopenAndDamagedDatabaseAreVisible() throws Exception {
        new UsageDatabase(database()).start(System.currentTimeMillis()-1000);
        try (var store = new UsageStore(database(),ZONE)) { assertThat(store.health().gapFrom()).isNotNull(); }
        database.close();
        try (var store = new UsageStore(database(),ZONE)) {
            assertThat(store.health().status()).isEqualTo("error");
            assertThatThrownBy(store::prices).isInstanceOf(Failure.class);
            var request = new MockHttpServletRequest();
            var api = new UsageHistoryController(store,null);
            assertThatThrownBy(() -> api.storage(UsageTest.user(USER,false,"chat.use"),request,
                    new MockHttpServletResponse())).isInstanceOf(RuntimeException.class);
        }
    }
}
