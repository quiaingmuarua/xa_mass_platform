package com.xa.mass.shortsse;

import com.xa.mass.server.assembly.controlplane.PgFixture;
import com.xa.mass.server.assembly.controlplane.RuntimeDatabase;
import com.xa.mass.server.credits.PlatformWallet;
import com.xa.mass.worker.javase.Consumption.Terms;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.*;

/** Fixed-rate completion/settlement comparison. Does not measure HTTP, scheduling or model throughput. */
@EnabledIfEnvironmentVariable(named="XA_CREDITS_STUDY", matches="1")
class CreditWriterStudyTest {
    @TempDir Path root;
    @Test void compare() throws Exception {
        try (var db=PgFixture.open(root);var admin=PgFixture.maintenance(root);var s=admin.createStatement()) {
            s.execute("""
                INSERT INTO platform.users(user_id,ordinal,display_name,role_id,all_projects)
                SELECT 'load'||i,100+i,'load'||i,'member',false FROM generate_series(1,10000)i;
                INSERT INTO platform.credit_accounts(user_id,balance,updated_at)
                SELECT 'load'||i,10000000000000000000,1 FROM generate_series(1,10000)i;
                INSERT INTO llm.personal_keys(id,user_id,credential_hash,name,revision,created_at)
                SELECT 'key-load'||i||'-'||k,'load'||i, 'hash-'||i||'-'||k, 'Key',1,now()::text
                FROM generate_series(1,10000)i CROSS JOIN generate_series(0,2)k;
                INSERT INTO llm.key_spend(key_id,user_id) SELECT id,user_id FROM llm.personal_keys;
                ANALYZE llm.key_spend
                """);
            long t=System.nanoTime();
            var accounts=new PlatformWallet(db);
            System.out.println("Restored 10000 balances ms="+(System.nanoTime()-t)/1e6);
            measure(db,accounts,1,1,false);
            measure(db,accounts,1,1,true);
            measure(db,accounts,1,3,true);
            measure(db,accounts,1000,3,false);
            measure(db,accounts,1000,3,true);
            assertThat(UsageDatabase.number(s,"""
                SELECT count(*) FROM llm.key_spend a LEFT JOIN
                (SELECT key_id,sum(debited) total FROM llm.usage_calls GROUP BY key_id) d USING(key_id)
                WHERE a.total_debited<>coalesce(total,0)
                """)).isZero();
            System.out.printf("Key rows=%d bytes=%d%n",
                    UsageDatabase.number(s,"SELECT count(*) FROM llm.key_spend"),
                    UsageDatabase.number(s,"SELECT pg_total_relation_size('llm.key_spend')"));
            assertThat(UsageDatabase.number(s,"SELECT count(*) FROM platform.credit_accounts WHERE balance<0")).isZero();
            assertThat(UsageDatabase.number(s,"""
                SELECT count(*) FROM platform.credit_accounts a LEFT JOIN
                (SELECT user_id,sum(debited) total FROM llm.usage_calls GROUP BY user_id) d USING(user_id)
                WHERE a.balance+coalesce(total,0)<>10000000000000000000
                """)).isZero();
        }
    }

    private static void measure(RuntimeDatabase db,PlatformWallet accounts,int users,int keys,boolean paid) throws Exception {
        final int n=10000;
        var terms=new Terms(UUID.randomUUID(),"group","study",6000,paid,512);
        try(var store=new UsageStore(db,ZoneId.of("UTC"),accounts);
            var c=db.connection();var s=c.createStatement();var workers=Executors.newFixedThreadPool(16)) {
            long high=UsageDatabase.number(s,"SELECT coalesce(max(seq),0) FROM llm.usage_calls");
            long wal=UsageDatabase.number(s,"SELECT pg_wal_lsn_diff(pg_current_wal_lsn(),'0/0')");
            var latency=new ArrayList<Long>();
            var futures=new ArrayList<Future<?>>();
            var os=(com.sun.management.OperatingSystemMXBean)java.lang.management.ManagementFactory.getOperatingSystemMXBean();
            var alloc=(com.sun.management.ThreadMXBean)java.lang.management.ManagementFactory.getThreadMXBean();
            long[] admission=new long[n],allocated=new long[n];
            long cpu=os.getProcessCpuTime();
            long start=System.nanoTime();
            int peak=0;
            for (int i=0; i<n || latency.size()<n; i+=20) {
                long wait=start+i*1_000_000L-System.nanoTime();
                if(wait>0) LockSupport.parkNanos(wait);
                if (System.nanoTime()-start>20_000_000_000L) fail("Writer did not drain");
                if(i<n) for(int step=0;step<20;step++) {
                    int k=i+step;
                    futures.add(workers.submit(() -> {
                        String owner="load"+(k%users+1);
                        var call=UsageStoreTest.item(paid+"-"+users+"-"+keys+"-"+k,owner,System.currentTimeMillis(),
                                1,"key-"+owner+"-"+(k/users%keys));
                        if (paid) {
                            long memory=alloc.getCurrentThreadAllocatedBytes();
                            long before=System.nanoTime();
                            var ticket=store.settlement.admit(owner,"model","channel",true,call.price(),terms);
                            admission[k]=System.nanoTime()-before;
                            allocated[k]=alloc.getCurrentThreadAllocatedBytes()-memory;
                            ticket.complete(call.id(),call.call(),call.price(),terms,null);
                        }
                        else store.offer(new UsageStore.Item(call.id(),call.call(),call.price(),terms));
                    }));
                }
                peak=Math.max(peak,store.pending());
                try(var rows=s.executeQuery("SELECT seq,finished FROM llm.usage_calls WHERE seq>"+high+" ORDER BY seq")) {
                    long now=System.currentTimeMillis();
                    while(rows.next()) { high=rows.getLong(1);latency.add(now-rows.getLong(2)); }
                }
            }
            for(var f:futures) f.get();
            if(paid) {
                Arrays.sort(admission);
                Arrays.sort(allocated);
                System.out.printf("ADMIT users=%d keys=%d n=%d p50ns=%d p95ns=%d p99ns=%d alloc50=%d alloc95=%d%n",
                        users,users*keys,n,admission[n/2],admission[n*95/100],admission[n*99/100],
                        allocated[n/2],allocated[n*95/100]);
            }
            latency.sort(null);
            assertThat(latency).hasSize(n);
            assertThat(store.health().dropped()).isZero();
            long bytes=UsageDatabase.number(s,"SELECT pg_wal_lsn_diff(pg_current_wal_lsn(),'0/0')")-wal;
            System.out.printf("CREDITS users=%d keys=%d cpuMs=%d paid=%b n=%d elapsed=%.3f visibleP99=%d peak=%d wal=%d%n",
                    users,users*keys,(os.getProcessCpuTime()-cpu)/1_000_000,paid,n,(System.nanoTime()-start)/1e9,latency.get(9899),peak,bytes);
        }
    }
}
