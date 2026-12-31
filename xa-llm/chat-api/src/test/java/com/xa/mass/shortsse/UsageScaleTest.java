package com.xa.mass.shortsse;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import static com.xa.mass.shortsse.UsageStoreTest.*;
import static org.assertj.core.api.Assertions.assertThat;

/** Opt-in local component study. No external network, model calls or scheduling. */
@EnabledIfEnvironmentVariable(named="XA_USAGE_SCALE",matches="1")
class UsageScaleTest {
    @TempDir Path tmp;

    private record Cost(long pgMillis,long javaMillis,long reads,long hits,long temp) {
        static Cost current(java.sql.Statement s) throws java.sql.SQLException {
            long pid=UsageDatabase.number(s,"SELECT pg_backend_pid()");
            long cpu=ProcessHandle.of(pid).orElseThrow().parent().orElseThrow().children()
                    .mapToLong(p->p.info().totalCpuDuration().orElse(java.time.Duration.ZERO).toMillis()).sum();
            try (var r=s.executeQuery("SELECT blks_read,blks_hit,temp_bytes FROM pg_stat_database WHERE datname=current_database()")) {
                r.next();
                return new Cost(cpu,ProcessHandle.current().info().totalCpuDuration().orElseThrow().toMillis(),
                        r.getLong(1),r.getLong(2),r.getLong(3));
            }
        }
        Cost since(Cost first) {
            return new Cost(pgMillis-first.pgMillis,javaMillis-first.javaMillis,reads-first.reads,
                    hits-first.hits,temp-first.temp);
        }
    }

    // Compress one tenth of a day into 36 applications of the continuous-traffic timer.
    // Separate projection WAL from the inserts. No sleep, server throughput or wall-clock delivery claim.
    @Test void incremental() throws Exception {
        int rate = "3".equals(System.getenv("XA_USAGE_RATE_FACTOR")) ? 3_000_000 : 1_000_000;
        long start=java.time.LocalDate.now(ZONE).minusDays(1).atStartOfDay(ZONE).toInstant().toEpochMilli();
        try (var path=com.xa.mass.server.assembly.controlplane.PgFixture.open(tmp);
             var rollup=new UsageRollup(path,ZONE,() -> 0)) {
            var db=new UsageDatabase(path);
            db.start(start);
            assertThat(rollup.advance(true)).isFalse();
            var random=new Random(17);
            var durations=new ArrayList<Long>();
            long inserts=0, projection=0, touched=0;
            int calls=0;
            try (var c=path.connection(); var s=c.createStatement()) {
                String lsn="SELECT pg_wal_lsn_diff(pg_current_wal_insert_lsn(),'0/0')";
                var beforeCost=Cost.current(s);
                long startNanos=System.nanoTime();
                for (int window=1;window<=36;window++) {
                    var users=new HashSet<String>();
                    long before=UsageDatabase.number(s,lsn);
                    var batch=new ArrayList<UsageStore.Item>(100);
                    int until=rate*window/360;
                    while (calls<until) {
                        String user=String.valueOf(1000+random.nextInt(1800));
                        users.add(user);
                        long time=start+calls*86_400_000L/rate;
                        batch.add(item("daily-"+calls++,user,time,1));
                        if (batch.size()==100 || calls==until) {
                            db.append(batch,time,null,null);
                            batch.clear();
                        }
                    }
                    long written=UsageDatabase.number(s,lsn);
                    long begin=System.nanoTime();
                    boolean more=rollup.advance(false);
                    durations.add((System.nanoTime()-begin)/1_000_000);
                    projection+=UsageDatabase.number(s,lsn)-written;
                    inserts+=written-before;
                    touched+=users.size();
                    assertThat(more).isFalse();
                    assertThat(rollup.health().through()).isEqualTo((long)calls);
                }
                assertThat(calls).isEqualTo(rate/10);
                assertThat(UsageDatabase.number(s,"SELECT sum(completed) FROM llm.usage_user_day")).isEqualTo(calls);
                assertThat(UsageDatabase.number(s,"SELECT sum(tokens) FROM llm.usage_user_day")).isEqualTo(102000L*calls);
                assertThat(UsageDatabase.number(s,"SELECT sum(consumption)/10000 FROM llm.usage_user_day"))
                        .isEqualTo(29_000_000_000L*calls);
                System.out.println("usage incremental elapsed ms "+(System.nanoTime()-startNanos)/1_000_000+
                        " "+Cost.current(s).since(beforeCost));
            }
            db.finish(start+calls*86_400_000L/rate,null,null);
            Collections.sort(durations);
            System.out.printf("usage incremental calls %d user-days touched %d insert WAL %d projection WAL %d ms %s%n",
                    calls,touched,inserts,projection,durations);
        }
    }

    @Test void scale() throws Exception {
        int multiplier = "3".equals(System.getenv("XA_USAGE_RATE_FACTOR")) ? 3 : 1;
        int writes=36000*multiplier;
        try (var path = com.xa.mass.server.assembly.controlplane.PgFixture.open(tmp)) {
        var startDay=java.time.LocalDate.now(ZONE).minusDays(90);
        long base=startDay.atStartOfDay(ZONE).toInstant().toEpochMilli();
        long now=System.nanoTime();
        {
            var db = new UsageDatabase(path);
            db.start(base);
            for (int i=0;i<1000000;i+=2000) {
                List<UsageStore.Item> batch = new ArrayList<>();
                for(int j=i;j<i+2000;j++)
                    batch.add(item(UUID.randomUUID().toString(),String.valueOf(1000+j%100),base+j*7776L,1+j%31));
                db.append(batch,base+i*7776L,null,null);
            }
            db.finish(base+999999L*7776L,null,null);
        }
        System.out.println("usage million insert ms "+(System.nanoTime()-now)/1e6);
        try (var store = new UsageStore(path,ZONE)) {
            awaitProjection(store);
            var q = new UsageQueries(store,null);
            var admin = UsageTest.user("1001",true,"chat.use","runtime.view");
            System.out.println("usage bytes "+store.health().bytes());
            store.read(c -> {
                try (var stmt=c.createStatement()) {
                    for (String filter : List.of(""," AND user_id='1001'")) {
                        try(var plan=stmt.executeQuery("EXPLAIN (ANALYZE, BUFFERS) SELECT sum(amount),sum(consumption_amount) "+
                                "FROM llm.usage_calls WHERE finished>="+base+" AND finished<"+(base+30*86400000L)+" AND seq<=1000000"+filter)) {
                            while(plan.next()) System.out.println("usage plan "+plan.getString(1));
                        }
                    }
                    try(var r=stmt.executeQuery("SELECT relname,pg_relation_size(oid) FROM pg_class WHERE relnamespace='llm'::regnamespace")) {
                        while(r.next()) System.out.println("usage size "+r.getString(1)+" "+r.getLong(2));
                    }
                } catch (java.sql.SQLException unsupported) { System.out.println("usage plan unavailable"); }
                return null;
            });
            var worker=Thread.ofPlatform().start(() -> {
                for (int rate : new int[]{200*multiplier,1000*multiplier}) {
                    long start = System.nanoTime();
                    for(int i=0;i<rate*30;i++) {
                        LockSupport.parkNanos(start + i*1_000_000_000L/rate-System.nanoTime());
                        store.offer(item("write-"+rate+"-"+i,"1001",System.currentTimeMillis(),1));
                    }
                }
            });
            var delays = new ArrayList<Long>();
            var observer = java.util.concurrent.CompletableFuture.runAsync(() -> {
                long next=1000000L;
                long deadline = System.nanoTime() + 80_000_000_000L;
                while(next<1000000L+writes && System.nanoTime()<deadline) {
                    long floor = next;
                    next=store.read(c -> {
                        long seq=floor;
                        try(var p=c.prepareStatement("SELECT seq,finished FROM llm.usage_calls WHERE seq>? ORDER BY seq")) {
                            p.setLong(1,floor);
                            try(var r=p.executeQuery()) {
                                long observed=System.currentTimeMillis();
                                while(r.next()) {
                                    seq=r.getLong(1);
                                    delays.add(observed-r.getLong(2));
                                }
                            }
                        }
                        return seq;
                    });
                    LockSupport.parkNanos(50_000_000);
                }
            });
            for (var scope : List.of("me","global")) for (int days : List.of(7,30,62)) {
                var filter=Map.of("scope",scope,"from",startDay.plusDays(91-days).toString(),
                        "to",startDay.plusDays(91).toString());
                var times=new ArrayList<Long>();
                for(int n=0;n<20;n++) {
                    long t=System.nanoTime();
                    var r=q.statistics(admin,filter);
                    times.add((System.nanoTime()-t)/1_000_000);
                    assertThat(r.totals().completed()).isPositive();
                    assertThat(r.totals().consumptionPoints()).isEqualTo(r.totals().valuePoints());
                    assertThat(r.totals().consumptionValued()).isEqualTo(r.totals().completed());
                }
                Collections.sort(times);
                System.out.println("usage "+scope+" "+days+" days ms "+times);
            }
            worker.join();
            observer.join();
            assertThat(delays).hasSize(writes);
            Collections.sort(delays);
            System.out.println("usage visible age P99 ms "+delays.get((int)(delays.size()*.99)-1)+" samples "+delays.size());
            awaitProjection(store);
            assertThat(store.rollup.health().through()).isEqualTo(1000000L+writes);
            assertThat(store.health().dropped()).isZero();
        }
        try (var store = new UsageStore(path, ZONE)) {
            long count=store.read(c -> {
                try(var s=c.createStatement()) {return UsageDatabase.number(s,"SELECT count(*) FROM llm.usage_calls");}
            });
            assertThat(count).isEqualTo(1000000L+writes);
        }
        }
    }
}
