package com.xa.mass.shortsse;

import com.xa.mass.server.assembly.controlplane.PgFixture;
import com.xa.mass.server.credits.PlatformWallet;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.SQLException;
import java.time.*;
import java.util.*;

import static com.xa.mass.shortsse.UsageStoreTest.*;
import static org.assertj.core.api.Assertions.*;

class UsageReconciliationTest {
    @TempDir Path root;
    static final TaskCaller OWNER=UsageTest.user("1000",true,"chat.use","credits.view","credits.manage");
    static final TaskCaller MANAGER=UsageTest.user("lead",false,"chat.use","projects.manage");
    static final TaskCaller VIEWER=UsageTest.user("lead",false,"chat.use","runtime.view");

    @Test void allThreeViewsIncludeTheLongTailAndTreatActualPairsAsIdentities() throws Exception {
        try (var db=PgFixture.open(root);var maintenance=PgFixture.maintenance(root);var sql=maintenance.createStatement();
             var store=new UsageStore(db,ZONE)) {
            awaitProjection(store);
            var q=new UsageQueries(store,null);
            var reports=q.reconciliation;
            var today=LocalDate.now(ZONE);
            var ms=today.atStartOfDay(ZONE).toInstant().toEpochMilli();
            sql.execute("""
                INSERT INTO platform.users(user_id,ordinal,display_name,role_id,all_projects)
                SELECT 'usr'||n,10000+n,'Test'||n,'member',false FROM generate_series(1001,1130)n;
                INSERT INTO llm.customers SELECT 'usr'||n FROM generate_series(1001,1128)n;
                INSERT INTO llm.customer_agents SELECT 'usr'||n,'1000',CASE WHEN n=1127 THEN %1$d+500 ELSE 0 END,'1000'
                    FROM generate_series(1001,1127)n;
                INSERT INTO llm.usage_calls(call_id,user_id,started,finished,duration,host,instance,prior_host,prior_instance,
                    outcome,input,output,cache_read,cache_write,pricing,amount,consumption_pricing,consumption_amount,
                    debit_status,debited,streaming,final_output,conditional_price,price_currency)
                SELECT gen_random_uuid(),'usr'||n,%1$d,%1$d+n,1,CASE WHEN n<1130 THEN 'host'||n END,
                    CASE WHEN n<1130 THEN 'same' END,'wanted','not-used','completed',1,2,3,0,
                    'priced',1000000000000,'priced',6000000000000000,'observation_only',0,true,true,n=1128,'USD'
                FROM generate_series(1001,1130)n
                """.formatted(ms));
            var first=reports.report(MANAGER,Map.of("limit","100"));
            assertThat(first.matches()).isEqualTo(130);
            assertThat(first.rows()).hasSize(100);
            assertThat(first.global().requests()).isEqualTo(130);
            assertThat(first.global().valuePoints()).isEqualTo("130");
            assertThat(first.global().consumptionPoints()).isEqualTo("78");
            assertThat(first.global().debitedPoints()).isEqualTo("0");
            assertThat(first.global().conditionalCount()).isOne();
            assertThat(first.global().cacheWrite()).isEqualTo(new UsageReconciliation.Portion("0",130));
            assertThat(first.global().unattributed()).isOne();
            assertThat(first.differences()).isEmpty();
            assertThat(first.users()).isEqualTo(first.agents()).isEqualTo(first.instances());
            var second=reports.report(MANAGER,Map.of("limit","100","cursor",first.nextCursor()));
            assertThat(second.rows()).hasSize(30).doesNotContainAnyElementsOf(first.rows());
            assertThat(second.global()).isEqualTo(first.global());
            // The browser resolves month-to-date after the very first response and
            // sends both dates on the next page, including across local midnight.
            var explicit=reports.report(MANAGER,Map.of("limit","100","cursor",first.nextCursor(),
                    "from",first.period().from().toString(),"to",first.period().to().toString()));
            assertThat(explicit.rows()).isEqualTo(second.rows());
            assertThatThrownBy(()->reports.report(MANAGER,Map.of("limit","100","cursor",first.nextCursor(),
                    "from",first.period().from().minusDays(1).toString(),"to",first.period().to().toString())))
                    .isInstanceOf(Failure.class);
            assertThatThrownBy(()->reports.report(MANAGER,Map.of("limit","100","cursor",first.nextCursor(),
                    "issue","unpriced"))).isInstanceOf(Failure.class);
            var agent=reports.report(MANAGER,Map.of("groupBy","agent","snapshot",first.snapshot()));
            assertThat(agent.rows()).extracting(r->r.subject().kind())
                    .containsExactlyInAnyOrder("agent","unknown","direct","other");
            var roster=reports.report(MANAGER,Map.of("groupBy","agent","agentId","1000"));
            assertThat(roster.matches()).isEqualTo(126);
            assertThat(roster.selected().totals().requests()).isEqualTo(126);
            assertThat(roster.trend().getLast().totals().valuePoints()).isEqualTo("126");
            var instances=reports.report(MANAGER,Map.of("groupBy","instance","search","host1128"));
            assertThat(instances.matches()).isOne();
            assertThat(instances.rows().getFirst().subject().instance()).isEqualTo("same");
            assertThat(instances.instances().requests()).isEqualTo(130);
            var focused=reports.report(MANAGER,Map.of("groupBy","instance","host","host1128","instance","same"));
            assertThat(focused.selected().totals().requests()).isOne();
            var example=first.trend().getLast().example();
            var line=q.history(MANAGER,Map.of("reconciliation",first.snapshot(),"day",today.toString(),
                    "example",example,"issue","unattributed")).rows().getFirst();
            assertThat(line.call().userId()).isEqualTo("usr1130");
            assertThat(line.call().provider()).isNull();
            assertThat(line.call().preferredProvider()).isNull();
            assertThat(line.agency()).isEqualTo("other");
            assertThatThrownBy(()->q.history(MANAGER,Map.of("reconciliation",first.snapshot(),"day","+999999999-12-31")))
                    .isInstanceOf(Failure.class);
            assertThat(q.history(MANAGER,Map.of("reconciliation",first.snapshot(),"customerKind","unknown"))
                    .rows().getFirst().call().userId()).isEqualTo("usr1127");
            assertThatThrownBy(()->q.history(VIEWER,Map.of("reconciliation",first.snapshot()))).isInstanceOf(RuntimeException.class);
            assertThatThrownBy(()->reports.report(VIEWER,Map.of())).isInstanceOf(RuntimeException.class);
            assertThatThrownBy(()->reports.report(OWNER,Map.of("snapshot",first.snapshot()))).isInstanceOf(Failure.class);
            assertThatThrownBy(()->reports.report(MANAGER,Map.of("limit","100","groupBy","agent","cursor",first.nextCursor())))
                    .isInstanceOf(Failure.class);
            awaitProjection(store);
            var persisted=reports.report(MANAGER,Map.of("snapshot",first.snapshot()));
            assertThat(persisted.global()).isEqualTo(first.global());
            assertThat(persisted.differences()).isEmpty();
            sql.execute("DELETE FROM llm.usage_instance_day WHERE host='host1128'");
            var broken=reports.report(MANAGER,Map.of());
            assertThat(broken.differences()).anySatisfy(d->{
                assertThat(d.day()).isEqualTo(today);
                assertThat(d.view()).isEqualTo("instance");
                assertThat(d.field()).isEqualTo("service_points");
                assertThat(d.actual()).isEqualTo("129");
            });
        }
    }

    static Map<String,String> day(LocalDate d) {
        return new HashMap<>(Map.of("from",d.toString(),"to",d.plusDays(1).toString()));
    }

    @Test void oldPeriodsResumeAndLateRowsInvalidateOnlyTheirOwnPeriod() throws Exception {
        var old=LocalDate.now(ZONE).minusDays(132);
        long start=old.atStartOfDay(ZONE).toInstant().toEpochMilli();
        try (var db=PgFixture.open(root);var c=PgFixture.maintenance(root);var sql=c.createStatement()) {
            var ledger=new UsageDatabase(db);
            ledger.start(start-1);
            sql.execute("""
                INSERT INTO llm.usage_calls(call_id,user_id,started,finished,duration,outcome,pricing,amount,streaming)
                SELECT gen_random_uuid(),'1001',1,%d,1,'completed','estimated',17,true FROM generate_series(1,16385)
                """.formatted(start));
            var rollup=new UsageRollup(db,ZONE,()->0);
            assertThat(rollup.advance(true)).isTrue();
            assertThat(rollup.advance(false)).isTrue();
            assertThat(rollup.health().coveredFrom()).isEqualTo(old.plusDays(1));
            try(var conn=db.connection()){
                var state=rollup.progress(conn);
                state.requireDay(LocalDate.now(ZONE));
                assertThatThrownBy(()->state.requireDay(old)).hasMessageContaining("usage_building");
            }
            var late=item("late",USER,start,1);
            ledger.append(List.of(late,late),1L,null,null);
            var resumed=new UsageRollup(db,ZONE,()->0);
            while(resumed.advance(false)) { /* process the late row exactly once */ }
            assertThat(resumed.health().coveredFrom()).isNull();
            assertThat(UsageDatabase.number(sql,"SELECT sum(requests) FROM llm.usage_instance_day")).isEqualTo(16386);
            try(var store=new UsageStore(db,ZONE)){
                awaitProjection(store);
                var q=new UsageQueries(store,null);
                var options=day(old);
                var first=q.reconciliation.report(OWNER,options);
                assertThat(first.global().legacyMeter()).isEqualTo(16385);
                assertThat(first.global().legacyValueUsd()).isEqualTo("0.000000278545");
                assertThat(first.global().legacyDebit()).isEqualTo(16385);
                assertThat(first.global().input().samples()).isOne();
                assertThat(first.global().debitedPoints()).isEqualTo("0");
                var raw=q.history(OWNER,Map.of("reconciliation",first.snapshot(),"issue","legacy","limit","2"));
                assertThat(raw.rows()).hasSize(2).allSatisfy(line->{
                    assertThat(line.finalOutput()).isNull();
                    assertThat(line.valuePoints()).isNull();
                assertThat(line.originalValue()).isEqualTo("0.000000000017");
                    assertThat(line.debitedPoints()).isNull();
                });
                var other=item("today",USER,System.currentTimeMillis(),1);
                ledger.append(List.of(other),1L,null,null);
                options.put("snapshot",first.snapshot());
                assertThat(q.reconciliation.report(OWNER,options).global()).isEqualTo(first.global());
                ledger.append(List.of(item("another",USER,start+99,1)),1L,null,null);
                assertThatThrownBy(()->q.reconciliation.report(OWNER,options)).hasMessageContaining("usage_snapshot_changed");
                assertThat(q.history(OWNER,Map.of("reconciliation",first.snapshot(),"issue","legacy","limit","2",
                        "cursor",raw.nextCursor())).rows()).hasSize(2).doesNotContainAnyElementsOf(raw.rows());
            }
        }
    }

    @Test void boundedObservationDoesNotReplaceExactOrAuthorizedReads() throws Exception {
        try (var db=PgFixture.open(root);var store=new UsageStore(db,ZONE)) {
            var q=new UsageQueries(store,null);
            var observe=Map.of("observe","true","scope","global");
            var first=q.history(MANAGER,observe);
            assertThat(first.rows()).isEmpty();
            var one=item("new",USER,System.currentTimeMillis(),1);
            new UsageDatabase(db).append(List.of(one),1L,null,null);
            assertThat(q.history(MANAGER,observe)).isSameAs(first);
            assertThatThrownBy(()->q.history(VIEWER,observe)).isInstanceOf(RuntimeException.class);
            var visibility=UsageTest.user("lead",false,"chat.use","projects.manage","runtime.view");
            assertThat(q.history(visibility,observe).rows().getFirst().call().workerId()).isEqualTo("worker");
            assertThat(q.history(MANAGER,Map.of("scope","global")).rows()).hasSize(1);
            assertThat(q.history(MANAGER,Map.of("scope","global","callId",one.id(),"observe","true")).rows()).hasSize(1);
            assertThat(q.history(MANAGER,Map.of("scope","global","observe","true","user",USER)).rows()).hasSize(1);
        }
    }

    @Test void observedTimeWalletTimeAndPostingTimeHaveSeparateEvidence() throws Exception {
        try (var db=PgFixture.open(root);var c=PgFixture.maintenance(root);var sql=c.createStatement()) {
            var wallet=new PlatformWallet(db,Optional.of(new PlatformWallet.InitialZone(ZoneId.of("UTC+08:00"))));
            sql.execute("UPDATE platform.credit_calendar SET first_day=first_day-12,started=started-interval '12 days'");
            var day=LocalDate.now(ZoneId.of("UTC")).minusDays(2);
            long midnight=day.atStartOfDay(ZoneId.of("UTC")).toInstant().toEpochMilli();
            var storage=new UsageDatabase(db,wallet,ZONE);
            storage.start(midnight-86400000);
            // In the wallet zone two calls finish on the selected day. Only one finishes
            // there in UTC. A third call finishes earlier and all three post together.
            sql.execute("""
                 INSERT INTO llm.usage_calls(call_id,user_id,started,finished,duration,host,instance,outcome,
                         pricing,amount,consumption_pricing,consumption_amount,debit_status,debited,final_output)
                 SELECT gen_random_uuid(),'1001',1,%d+n*3600000,1,'local','one','completed','priced',1000000000000,
                         'priced',10000000000000000,'charged',10000000000000000,true FROM unnest(ARRAY[-10,-2,1]) n;
                 INSERT INTO llm.credit_dates VALUES (date '%s',1)
                 """.formatted(midnight,day));
            storage.finish(midnight,null,null);
            try(var store=new UsageStore(db,ZoneId.of("UTC"),wallet)){
                awaitProjection(store);
                var q=new UsageQueries(store,null);
                var filter=day(day); filter.put("user",USER);
                var report=q.reconciliation.report(OWNER,filter);
                var movement=report.wallet();
                assertThat(movement.status()).isEqualTo("ready");
                assertThat(movement.businessPoints()).isEqualTo("1");
                assertThat(movement.completedPoints()).isEqualTo("2");
                assertThat(movement.postedPoints()).isEqualTo("3");
                assertThat(movement.calendarDifferencePoints()).isEqualTo("1");
                assertThat(movement.postedFromOutsidePoints()).isEqualTo("1");
                assertThat(movement.postingDifferencePoints()).isEqualTo("1");
                assertThat(q.history(OWNER,Map.of("reconciliation",report.snapshot(),"user",USER))
                        .rows().getFirst().postingDay()).isEqualTo(day);
                assertThat(q.reconciliation.report(MANAGER,filter).wallet()).isNull();
                var earlier=day(day.minusDays(20)); earlier.put("user",USER);
                assertThat(q.reconciliation.report(OWNER,earlier).wallet().status()).isEqualTo("partial");
                sql.execute("UPDATE llm.usage_instance_day SET dollars=dollars+"+
                        "CASE WHEN report_day=date '"+day+"' THEN 1 ELSE -1 END");
                var both=q.reconciliation.report(OWNER,Map.of("from",day.minusDays(1).toString(),"to",day.plusDays(1).toString()));
                assertThat(both.global().valuePoints()).isEqualTo(both.instances().valuePoints());
                assertThat(both.differences()).filteredOn(d->d.field().equals("dollars"))
                        .extracting(UsageReconciliation.Difference::day).containsExactly(day.minusDays(1),day);
            }
        }
    }

    @Test void aSparseSearchCanContinueAndAProjectionFailureDoesNotStrandWalletProgress() throws Exception {
        try (var db=PgFixture.open(root);var c=PgFixture.maintenance(root);var sql=c.createStatement()) {
            var wallet=new PlatformWallet(db);
            var time=LocalDate.now(ZONE).atStartOfDay(ZONE).toInstant().toEpochMilli();
            var rollup=new UsageRollup(db,ZONE,()->0);
            assertThat(rollup.advance(true)).isFalse();
            sql.execute("""
                    INSERT INTO llm.usage_calls(call_id,user_id,started,finished,duration,host,instance,
                        outcome,pricing,debited,debit_status,consumption_pricing,streaming,final_output)
                    SELECT gen_random_uuid(),'1001',1,%d+n,1,'actual',case when n=1 then 'rare' else 'busy' end,
                        'completed','priced',case when n=1 then 1000000 else 0 end,'charged','priced',true,true
                    FROM generate_series(1,50001)n;
                    INSERT INTO llm.credit_dates SELECT first_day,1 FROM platform.credit_calendar;
                    ALTER TABLE llm.usage_instance_day ADD CONSTRAINT fail_projection CHECK(false)
                    """.formatted(time));
            assertThatThrownBy(()->rollup.advance(false)).isInstanceOf(SQLException.class);
            assertThat(UsageDatabase.number(sql,"SELECT applied FROM llm.credit_progress")).isEqualTo(UsageRollup.BATCH);
            assertThat(UsageDatabase.number(sql,"SELECT count(*) FROM llm.usage_user_day")).isZero();
            assertThat(UsageDatabase.number(sql,"SELECT applied FROM llm.usage_rollup_state")).isZero();
            try(var store=new UsageStore(db,ZONE,wallet)){
                var q=new UsageQueries(store,null);
                var delayed=q.reconciliation.report(OWNER,Map.of());
                assertThat(delayed.period().catchingUp()).isTrue();
                assertThat(delayed.differences()).isEmpty();
                sql.execute("ALTER TABLE llm.usage_instance_day DROP CONSTRAINT fail_projection");
                awaitProjection(store);
                var report=q.reconciliation.report(OWNER,Map.of());
                assertThat(report.global().requests()).isEqualTo(50001);
                assertThat(report.differences()).isEmpty();
                assertThat(UsageDatabase.number(sql,"SELECT sum(calls) FROM llm.credit_totals")).isOne();
                var query=new HashMap<>(Map.of("reconciliation",report.snapshot(),"host","actual","instance","rare"));
                var first=q.history(OWNER,query);
                assertThat(first.scanLimited()).isTrue();
                assertThat(first.rows()).isEmpty();
                assertThat(first.nextCursor()).isNotBlank();
                query.put("cursor",first.nextCursor());
                var last=q.history(OWNER,query);
                assertThat(last.rows()).hasSize(1);
                assertThat(last.rows().getFirst().call().provider()).isEqualTo("actual/rare");
                assertThat(last.nextCursor()).isNull();
                query.put("host","elsewhere");
                assertThatThrownBy(()->q.history(OWNER,query)).isInstanceOf(Failure.class);
            }
        }
    }
}
