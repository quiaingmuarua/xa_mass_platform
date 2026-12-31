package com.xa.mass.shortsse;

import static com.xa.mass.shortsse.UsageStoreTest.*;
import static org.assertj.core.api.Assertions.*;

import com.xa.mass.server.assembly.controlplane.PgFixture;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class UsageRollupTest {
    @TempDir Path dir;

    @Test void consecutiveFullMonthsFitOnTheLastReportDay() {
        var now=Instant.parse("2026-08-31T15:59:59Z");
        var july=UsageQueries.range(Map.of("period","previous"),ZONE,10,now);
        var august=UsageQueries.range(Map.of("period","month"),ZONE,10,now);
        assertThat(UsageQueries.date(july.from(),ZONE)).isEqualTo(LocalDate.of(2026,7,1));
        assertThat(july.to()).isEqualTo(august.from());
        assertThat(UsageQueries.date(august.to(),ZONE)).isEqualTo(LocalDate.of(2026,9,1));
        assertThat(UsageQueries.range(Map.of("from","2026-07-01","to","2026-09-01"),ZONE,10,now).from())
                .isEqualTo(july.from());
        assertThatThrownBy(() -> UsageQueries.range(Map.of("from","2026-07-01","to","2026-09-01"),
                ZONE,10,now.plusSeconds(1))).hasMessageContaining("usage_date_range");
    }

    @Test void anOrdinaryThirdReaderCanUseTheNextShortSlot() throws Exception {
        try (var db=PgFixture.open(dir); var store=new UsageStore(db,ZONE)) {
            awaitProjection(store);
            var started=new java.util.concurrent.CountDownLatch(1);
            var waiting=store.read(first -> store.read(second -> {
                var result=java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                    started.countDown();
                    return store.read(c -> {
                        try (var s=c.createStatement()) { return UsageDatabase.number(s,"SELECT 42"); }
                    });
                });
                try {
                    assertThat(started.await(1,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                    assertThatThrownBy(() -> result.get(40,java.util.concurrent.TimeUnit.MILLISECONDS))
                            .isInstanceOf(java.util.concurrent.TimeoutException.class);
                } catch (InterruptedException ex) { throw new AssertionError(ex); }
                return result;
            }));
            assertThat(waiting.get(1,java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(42);
        }
    }

    @Test void aFailedCheckpointCannotPublishAPartialDayOrStopAppending() throws Exception {
        try (var db=PgFixture.open(dir); var maintenance=PgFixture.maintenance(dir);
             var s=maintenance.createStatement()) {
            var ledger=new UsageDatabase(db);
            long now=System.currentTimeMillis();
            ledger.start(now);
            var rollup=new UsageRollup(db,ZONE,()->0);
            assertThat(rollup.advance(true)).isFalse();
            ledger.append(List.of(item("a",USER,now,1)),now,null,null);
            s.executeUpdate("ALTER TABLE llm.usage_rollup_state ADD CONSTRAINT paused CHECK (applied=0)");
            assertThatThrownBy(() -> rollup.advance(false)).isInstanceOf(java.sql.SQLException.class);
            assertThat(UsageDatabase.number(s,"SELECT count(*) FROM llm.usage_user_day")).isZero();
            assertThat(UsageDatabase.number(s,"SELECT applied FROM llm.usage_rollup_state")).isZero();
            ledger.append(List.of(item("b",USER,now,1)),now,null,null);
            assertThat(UsageDatabase.number(s,"SELECT count(*) FROM llm.usage_calls")).isEqualTo(2);
            s.executeUpdate("ALTER TABLE llm.usage_rollup_state DROP CONSTRAINT paused");
            assertThat(rollup.advance(true)).isFalse();
            // Simulate loss of the COMMIT acknowledgement, discarding all process-local progress.
            assertThat(new UsageRollup(db,ZONE,()->0).advance(true)).isFalse();
            assertThat(UsageDatabase.number(s,"SELECT sum(completed) FROM llm.usage_user_day")).isEqualTo(2);
        }
    }

    @Test void timedOutAnalysisReleasesTheExecutionSlotAndTransaction() throws Exception {
        try (var db=PgFixture.open(dir); var store=new UsageStore(db,ZONE)) {
            awaitProjection(store);
            String marker="SELECT pg_sleep(8) /* timeout proof */";
            assertThatThrownBy(() -> store.read(true,c -> {
                try (var s=c.createStatement()) { return s.execute(marker); }
            })).hasMessageContaining("usage_query_timeout");
            long running=store.read(true,c -> {
                try (var q=c.prepareStatement("SELECT count(*) FROM pg_stat_activity WHERE "+
                        "datname=current_database() AND state<>'idle' AND query=?")) {
                    q.setString(1,marker);
                    try (var r=q.executeQuery()) { r.next(); return r.getLong(1); }
                }
            });
            assertThat(running).isZero();
        }
    }

    @Test void boundedPersonalAnalysisRespectsExplicitIoSettingsAndLeavesThePoolUnchanged() throws Exception {
        try (var db=PgFixture.open(dir); var store=new UsageStore(db,ZONE)) {
            awaitProjection(store);
            var q=new UsageQueries(store,null);
            var me=UsageTest.user(USER,false,"chat.use");
            var params=Map.of("view","analysis","period","15m");
            store.read(true, c -> {
                try (var s=c.createStatement()) {
                    long initial=UsageDatabase.number(s,"SHOW effective_io_concurrency");
                    q.new Filter(c,me,params,null,UsageQueries.View.ANALYSIS);
                    assertThat(UsageDatabase.number(s,"SHOW effective_io_concurrency")).isEqualTo(initial==1 ? 4 : initial);
                    s.execute("SET LOCAL effective_io_concurrency=0");
                    q.new Filter(c,me,params,null,UsageQueries.View.ANALYSIS);
                    assertThat(UsageDatabase.number(s,"SHOW effective_io_concurrency")).isZero();
                    c.rollback();
                    assertThat(UsageDatabase.number(s,"SHOW effective_io_concurrency")).isEqualTo(initial);
                }
                return null;
            });
        }
    }

    @Test void sparseFiltersCannotTurnAnUnboundedReportIntoAnApparentlyCheapQuery() throws Exception {
        try (var db=PgFixture.open(dir); var maintenance=PgFixture.maintenance(dir); var s=maintenance.createStatement()) {
            long now=System.currentTimeMillis();
            s.executeUpdate("""
                    INSERT INTO llm.usage_calls(call_id,user_id,started,finished,duration,outcome,pricing,model)
                    SELECT gen_random_uuid(),'1001',1,%d,1,'completed','unpriced',CASE WHEN i=1 THEN 'rare' END
                    FROM generate_series(1,%d) i
                    """.formatted(now,UsageQueries.MAX_ANALYSIS));
            try (var store=new UsageStore(db,ZONE)) {
                awaitProjection(store);
                var q=new UsageQueries(store,null);
                var me=UsageTest.user(USER,false,"chat.use");
                var original=q.statistics(me,Map.of("model","rare","view","analysis"));
                assertThat(original.totals().requests()).isOne();
                s.executeUpdate("INSERT INTO llm.usage_calls(call_id,user_id,started,finished,duration,outcome,pricing) "+
                        "VALUES(gen_random_uuid(),'1001',1,"+now+",1,'completed','unpriced')");
                awaitProjection(store);
                // A dimension switch is still inside the first report's 50,000-candidate budget.
                var pinned=q.statistics(me,Map.of("model","rare","view","analysis","groupBy","key",
                        "snapshot",original.snapshot()));
                assertThat(pinned.totals()).isEqualTo(original.totals());
                assertThatThrownBy(() -> q.statistics(me,Map.of("model","rare","view","analysis")))
                        .hasMessageContaining("usage_analysis_too_large");
                assertThatThrownBy(() -> q.statistics(me,Map.of("model","rare")))
                        .hasMessageContaining("invalid_usage_query");
                // A sparse detail search gets an explicit refusal, never a false empty page.
                assertThatThrownBy(() -> q.history(me,Map.of("model","rare")))
                        .hasMessageContaining("usage_history_too_sparse");
                var first=q.history(me,Map.of("outcome","completed","limit","1"));
                var second=q.history(me,Map.of("outcome","completed","limit","1","cursor",first.nextCursor()));
                assertThat(first.rows().getFirst().callId()).isNotEqualTo(second.rows().getFirst().callId());
                try (var row=s.executeQuery("SELECT call_id FROM llm.usage_calls WHERE model='rare'")) {
                    assertThat(row.next()).isTrue();
                    assertThat(q.history(me,Map.of("model","rare","callId",row.getString(1))).rows()).hasSize(1);
                }
                var other=UsageTest.user("1002",false,"chat.use");
                assertThat(q.statistics(other,Map.of("view","analysis")).totals().requests()).isZero();
                assertThat(q.history(other,Map.of("model","rare")).rows()).isEmpty();
                // A report must still work when the original ledger cannot be opened.
                maintenance.setAutoCommit(false);
                s.execute("LOCK TABLE llm.usage_calls IN ACCESS EXCLUSIVE MODE");
                var report=q.statistics(me,Map.of("period","month"));
                assertThat(report.totals().completed()).isEqualTo(UsageQueries.MAX_ANALYSIS+1);
                assertThat(report.totals().firstP90()).isNull();
                assertThat(report.totals().consumptionPoints()).isNull();
                maintenance.rollback();
                assertThat(q.history(me,Map.of("limit","1")).rows()).hasSize(1);
            }
        }
    }

    @Test void dailyTotalsRespectTheLast62LocalDatesAndTheRepeatedDaylightHour() throws Exception {
        var zone=ZoneId.of("America/New_York");
        var day=LocalDate.now(zone).minusDays(61);
        long t=day.atStartOfDay(zone).toInstant().toEpochMilli();
        try (var db=PgFixture.open(dir)) {
            var ledger=new UsageDatabase(db);
            ledger.start(t);
            ledger.append(List.of(item("in",USER,t,1),item("out",USER,t-1,1)),t,null,null);
            try (var store=new UsageStore(db,zone)) {
                awaitProjection(store);
                var q=new UsageQueries(store,null);
                var me=UsageTest.user(USER,false,"chat.use");
                var end=day.plusDays(62).toString();
                var r=q.statistics(me,Map.of("from",day.toString(),"to",end));
                assertThat(r.trend()).hasSize(62);
                assertThat(r.totals().requests()).isOne();
                assertThat(q.history(me,Map.of("callId",callId("out"))).rows()).hasSize(1);
                assertThatThrownBy(() -> q.history(me,Map.of("from",day.minusDays(1).toString(),"to",end)))
                        .hasMessageContaining("usage_date_range");
                var dst=LocalDate.of(2026,11,1);
                var b=new UsageQueries.Boundary(0,dst.atStartOfDay(zone).toInstant().toEpochMilli(),
                        dst.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli(),0,0);
                assertThat(q.timeline(b,true).starts()).hasSize(1);
                assertThat(q.timeline(b,false).starts()).hasSize(25);
            }
        }
    }

    @Test void rebuildCanRestartWhileLateCallsAndSequenceGapsStayExact() throws Exception {
        try (var db=PgFixture.open(dir); var maintenance=PgFixture.maintenance(dir)) {
            long midnight=LocalDate.now(ZONE).atStartOfDay(ZONE).toInstant().toEpochMilli();
            var ledger=new UsageDatabase(db);
            ledger.start(midnight);
            try (var s=maintenance.createStatement()) {
                s.executeUpdate("""
                        INSERT INTO llm.usage_calls(call_id,user_id,started,finished,duration,outcome,pricing,amount,
                            consumption_pricing,consumption_amount,input,output)
                        SELECT gen_random_uuid(),'1001',1,%d,1,'completed','estimated',100,'estimated',1,7,3
                        FROM generate_series(1,%d)
                        """.formatted(midnight,UsageRollup.BATCH+1));
            }
            var builder=new UsageRollup(db,ZONE,()->0);
            assertThat(builder.advance(true)).isTrue();
            assertThat(builder.advance(false)).isTrue();
            assertThat(builder.health().through()).isNull();
            try (var c=db.connection()) {
                assertThatThrownBy(() -> builder.progress(c)).hasMessageContaining("usage_building");
            }
            var late=item("later",USER,midnight-1,1);
            ledger.append(List.of(late,late,item("now",USER,midnight,1)),midnight,null,null);
            var recovery=new UsageRollup(db,ZONE,()->0);
            assertThat(recovery.advance(true)).isTrue();
            assertThat(recovery.health().through()).isEqualTo(UsageRollup.BATCH+1);
            assertThat(recovery.advance(false)).isFalse();
            assertThat(recovery.health().through()).isEqualTo(UsageRollup.BATCH+4);
            assertThat(recovery.advance(true)).isFalse();
            try (var s=maintenance.createStatement();
                 var r=s.executeQuery("SELECT report_day,requests,consumption,cache_samples FROM llm.usage_user_day ORDER BY 1")) {
                assertThat(r.next()).isTrue();
                assertThat(r.getObject(1,LocalDate.class)).isEqualTo(LocalDate.now(ZONE).minusDays(1));
                assertThat(r.getLong(2)).isOne();
                assertThat(r.next()).isTrue();
                assertThat(r.getLong(2)).isEqualTo(UsageRollup.BATCH+2);
                assertThat(r.getLong(4)).isOne();
                assertThat(r.next()).isFalse();
            }
            var changedZone=new UsageRollup(db,ZoneOffset.UTC,()->0);
            assertThat(changedZone.advance(true)).isTrue();
            while (changedZone.advance(false)) { /* resume */ }
            try (var s=maintenance.createStatement()) {
                assertThat(UsageDatabase.number(s,"SELECT count(*) FROM llm.usage_user_day")).isOne();
                assertThat(UsageDatabase.number(s,"SELECT sum(requests) FROM llm.usage_user_day")).isEqualTo(UsageRollup.BATCH+3);
            }
        }
    }
}
