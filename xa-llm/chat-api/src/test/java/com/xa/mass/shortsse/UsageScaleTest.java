package com.xa.mass.shortsse;

import java.nio.file.Path;
import java.time.Instant;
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

    @Test void scale() throws Exception {
        try (var path = com.xa.mass.server.assembly.controlplane.PgFixture.open(tmp)) {
        long base=Instant.parse("2026-01-01T00:00:00Z").toEpochMilli();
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
                for (int rate : new int[]{200,1000}) {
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
                while(next<1036000L && System.nanoTime()<deadline) {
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
            for (var scope : List.of("me","global")) for (int days : List.of(7,30,90)) {
                if (days==90 && scope.equals("me")) continue;
                var filter=Map.of("scope",scope,"from","2026-01-01","to",
                        java.time.LocalDate.parse("2026-01-01").plusDays(days).toString(),
                        "groupBy",scope.equals("me") ? "model" : "user");
                var times=new ArrayList<Long>();
                for(int n=0;n<(days==90?2:20);n++) {
                    long t=System.nanoTime();
                    UsageQueries.Report r;
                    try { r=q.statistics(admin,filter); }
                    catch(com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure timeout) {
                        if(days!=90 || System.nanoTime()-t<9_900_000_000L) throw timeout;
                        System.out.println("usage 90 days query aborted at deadline");
                        break;
                    }
                    times.add((System.nanoTime()-t)/1_000_000);
                    assertThat(r.totals().completed()).isPositive();
                    assertThat(r.totals().consumptionUsd()).isEqualTo(r.totals().valueUsd());
                    assertThat(r.totals().consumptionValued()).isEqualTo(r.totals().completed());
                }
                Collections.sort(times);
                System.out.println("usage "+scope+" "+days+" days ms "+times);
            }
            worker.join();
            observer.join();
            assertThat(delays).hasSize(36000);
            Collections.sort(delays);
            System.out.println("usage visible age P99 ms "+delays.get((int)(delays.size()*.99))+" samples "+delays.size());
            assertThat(store.health().dropped()).isZero();
        }
        try (var store = new UsageStore(path, ZONE)) {
            long count=store.read(c -> {
                try(var s=c.createStatement()) {return UsageDatabase.number(s,"SELECT count(*) FROM llm.usage_calls");}
            });
            assertThat(count).isEqualTo(1036000L);
        }
        }
    }
}
