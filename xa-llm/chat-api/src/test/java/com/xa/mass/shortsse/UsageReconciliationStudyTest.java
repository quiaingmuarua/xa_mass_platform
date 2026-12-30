package com.xa.mass.shortsse;

import com.xa.mass.server.assembly.controlplane.PgFixture;
import com.xa.mass.server.credits.PlatformWallet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.*;
import java.util.*;

import static com.xa.mass.shortsse.UsageDatabase.number;
import static com.xa.mass.shortsse.UsageStoreTest.*;
import static org.assertj.core.api.Assertions.*;

/** Opt-in reporting study. Compressed synthetic payloads, real PG statements and limits. */
@EnabledIfEnvironmentVariable(named="XA_USAGE_RECONCILIATION_STUDY",matches="1")
class UsageReconciliationStudyTest {
    @TempDir Path root;
    private static long ms(long tick) { return (System.nanoTime()-tick)/1_000_000; }

    @Test void twoThousandUsers() throws Exception {
        try(var db=PgFixture.open(root);var c=PgFixture.maintenance(root);var s=c.createStatement()){
            var wallet=new PlatformWallet(db);
            var today=LocalDate.now(ZONE);
            long epoch=today.minusDays(61).atStartOfDay(ZONE).toInstant().toEpochMilli();
            var ledger=new UsageDatabase(db);
            ledger.start(epoch-1);
            ledger.finish(epoch,null,null);
            s.execute("""
                INSERT INTO platform.users(user_id,ordinal,display_name,role_id,all_projects)
                    SELECT 'load'||n,100+n,'Test'||n,'member',false FROM generate_series(1,2000)n;
                INSERT INTO llm.customers SELECT 'load'||n FROM generate_series(1,2000)n;
                INSERT INTO llm.customer_agents SELECT 'load'||n,'load'||(1+n%20),1,'1000' FROM generate_series(21,2000)n
                """);
            long wal=number(s,"SELECT pg_wal_lsn_diff(pg_current_wal_lsn(),'0/0')");
            try(var insert=c.prepareStatement("""
                INSERT INTO llm.usage_calls(call_id,user_id,started,finished,duration,outcome,input,output,cache_read,
                    cache_write,host,instance,pricing,amount,consumption_pricing,consumption_amount,debited,
                    debit_status,multiplier_units,charge_credits,streaming,final_output)
                SELECT gen_random_uuid(),'load'||(1+n%2000),ms+n,ms+n,1,'completed',1000,100,4,0,
                       CASE WHEN n=0 AND ms=? THEN 'rare' ELSE 'host'||(n%5) END,
                       'provider'||(n/5%20),'priced',1000000000,'priced',6000000000000,0,
                       'observation_only',6000,false,true,true
                FROM (SELECT ?::bigint AS ms) u,generate_series(?::integer,?::integer)n
                """)) {
                for (int i=0;i<62;i++) {
                    for (int j=0;j<(i==61?100:1);j++) {
                        insert.setLong(1,epoch); insert.setLong(2,epoch+86400000L*i);
                        insert.setInt(3,j*10000); insert.setInt(4,i==61?(j+1)*10000-1:1999);
                        insert.executeUpdate();
                    }
                }
            }
            s.execute("ANALYZE llm.usage_calls");
            long posted=number(s,"SELECT pg_wal_lsn_diff(pg_current_wal_lsn(),'0/0')");
            var consumer=new UsageRollup(db,ZONE,()->0);
            long tick=System.nanoTime();
            int batches=0;
            while(consumer.advance(++batches==1)) { /* bound each batch */ }
            long build=ms(tick);
            long done=number(s,"SELECT pg_wal_lsn_diff(pg_current_wal_lsn(),'0/0')");
            s.execute("ANALYZE llm.usage_user_day; ANALYZE llm.usage_instance_day");
            System.out.printf("STUDY rows=1122000 users=2000 buildMs=%d batches=%d writeWal=%d buildWal=%d%n",
                    build,batches,posted-wal,done-posted);
            for(String table:List.of("usage_calls","usage_user_day","usage_instance_day"))
                System.out.printf("STUDY %s bytes=%d rows=%d%n",table,
                        number(s,"SELECT pg_total_relation_size('llm."+table+"')"),number(s,"SELECT count(*) FROM llm."+table));
            try(var store=new UsageStore(db,ZONE,wallet)){
                awaitProjection(store);
                var queries=new UsageQueries(store,null);
                var user=UsageReconciliationTest.OWNER;
                for(int days:new int[]{7,30,62}) {
                    var parameters=new HashMap<>(Map.of("from",today.minusDays(days-1).toString(),"to",today.plusDays(1).toString()));
                    for(var axis:List.of("user","agent","instance","selected")){
                        parameters.put("groupBy",axis.equals("selected")?"user":axis);
                        if(axis.equals("selected")) parameters.put("user","load1");
                        var samples=new ArrayList<Long>();
                        for(int i=0;i<4;i++){
                            tick=System.nanoTime();
                            var result=queries.reconciliation.report(user,parameters);
                            samples.add(ms(tick));
                            assertThat(result.differences()).isEmpty();
                            assertThat(result.global().requests()).isEqualTo(1000000L+(days-1)*2000L);
                            if (axis.equals("selected")) assertThat(result.selected().totals().requests()).isEqualTo(500+days-1);
                        }
                        System.out.printf("STUDY %d %s ms=%s%n",days,axis,samples);
                    }
                }
                var report=queries.reconciliation.report(user,UsageReconciliationTest.day(today.minusDays(61)));
                tick=System.nanoTime();
                var rare=queries.history(user,Map.of("reconciliation",report.snapshot(),"host","rare","instance","provider0"));
                assertThat(rare.rows()).hasSize(1);
                System.out.printf("STUDY rareByDayMs=%d%n",ms(tick));
                var observation=Map.of("scope","global","observe","true","limit","50");
                var page=queries.history(user,observation);
                tick=System.nanoTime();
                for (int i=0;i<1000;i++) assertThat(queries.history(user,observation)).isSameAs(page);
                System.out.printf("STUDY 1000 cached reads ms=%d%n",ms(tick));
                var walletReports=new com.xa.mass.server.credits.WalletReconciliation(db,wallet);
                var month=Map.of("from",today.minusDays(61).toString(),"to",today.plusDays(1).toString());
                try (var pool=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()){
                    for(int i=0;i<4;i++){
                        long launched=System.nanoTime();
                        var busy=pool.submit(()->queries.reconciliation.report(user,month));
                        var sample=UsageTest.user("load1",false,"chat.use");
                        // Run separate personal and wallet reads during the bulk operation.
                        int overlaps=0;
                        long history=0, funds=0;
                        while(!busy.isDone() && overlaps<6){
                            long reading=System.nanoTime();
                            assertThat(queries.history(sample,Map.of("limit","50")).rows()).hasSize(50);
                            history=Math.max(history,ms(reading));
                            reading=System.nanoTime();
                            walletReports.statement("load1",today.minusDays(61),today);
                            funds=Math.max(funds,ms(reading));
                            overlaps++;
                        }
                        assertThat(busy.get().global().requests()).isEqualTo(1122000);
                        System.out.printf("STUDY mixedMs=%d concurrentPairs=%d maxHistoryMs=%d maxWalletMs=%d%n",
                                ms(launched),overlaps,history,funds);
                    }
                }
                var incremental=store.rollup;
                for(int instances:List.of(10,100,1000)) {
                    var times=new ArrayList<Long>();
                    long extra=0;
                    for (int round=0;round<4;round++){
                        s.executeUpdate("""
                            INSERT INTO llm.usage_calls(call_id,user_id,started,finished,duration,outcome,host,instance,pricing,
                                input,output,amount,consumption_pricing,consumption_amount,debited,debit_status,final_output)
                            SELECT gen_random_uuid(),'load'||(n%%2000+1),%1$d,%1$d,1,'completed','more','p'||(n%%%2$d),
                                'estimated',10,2,1000,'estimated',10000000,0,'observation_only',true
                            FROM generate_series(1,16000)n
                            """.formatted(epoch,instances));
                        var startWal=number(s,"SELECT pg_wal_lsn_diff(pg_current_wal_lsn(),'0/0')");
                        tick=System.nanoTime();
                        assertThat(incremental.advance(false)).isFalse();
                        times.add(ms(tick));
                        extra+=number(s,"SELECT pg_wal_lsn_diff(pg_current_wal_lsn(),'0/0')")-startWal;
                    }
                    System.out.printf("STUDY 16k users=2000 instances=%d mergeMs=%s avgWal=%d%n",instances,times,extra/4);
                }
                assertThat(queries.reconciliation.report(user,month).differences()).isEmpty();
            }
        }
    }
}
