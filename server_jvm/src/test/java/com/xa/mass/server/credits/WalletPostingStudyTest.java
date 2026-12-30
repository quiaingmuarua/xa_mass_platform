package com.xa.mass.server.credits;

import com.xa.mass.server.assembly.controlplane.PgFixture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.Statement;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Opt-in PG comparison. The same source also runs against the preceding wallet implementation. */
@EnabledIfEnvironmentVariable(named="XA_CREDITS_STUDY", matches="1")
class WalletPostingStudyTest {
    @TempDir Path root;
    private static long number(Statement s,String sql) throws Exception {
        try (var r=s.executeQuery(sql)) { r.next(); return r.getLong(1); }
    }

    @Test void batchCost() throws Exception {
        try (var db=PgFixture.open(root);var admin=PgFixture.maintenance(root);var s=admin.createStatement()) {
            s.execute("""
                    INSERT INTO platform.users(user_id,ordinal,display_name,role_id,all_projects)
                    SELECT 'load'||i,100+i,'load'||i,'member',false FROM generate_series(1,10000)i;
                    INSERT INTO platform.credit_accounts(user_id,balance,updated_at)
                    SELECT 'load'||i,10000000000000000000,1 FROM generate_series(1,10000)i;
                    ANALYZE platform.credit_accounts
                    """);
            var wallet=new PlatformWallet(db);
            boolean dates=number(s,"SELECT count(*) FROM pg_catalog.pg_class WHERE oid=to_regclass('platform.credit_days')")>0;
            for (int size:new int[]{1,10,100}) {
                var charges=new LinkedHashMap<String,BigDecimal>();
                for (int i=1;i<=size;i++) charges.put("load"+i,BigDecimal.ONE);
                for (String mode:dates && size==100 ? new String[]{"same","one","all"} : new String[]{"same"}) {
                    long[] times=new long[mode.equals("same") ? 600 : 60];
                    long[] queries=new long[times.length];
                    long wal=0,bytes=0,days=0;
                    for (int i=-100;i<times.length;i++) {
                        if (i>=0 && !mode.equals("same")) {
                            // Move the synthetic active date before measuring. The database
                            // control statement is excluded from both latency and WAL.
                            s.execute("UPDATE platform.credit_accounts SET posting_day=current_date-"+((mode.equals("one") ? 140 : 70)-i)+
                                    " WHERE "+(mode.equals("one") ? "user_id='load1'" : "posting_day IS NOT NULL"));
                        }
                        if (i==0 && dates) {
                            days=number(s,"SELECT count(*) FROM platform.credit_days");
                            bytes=number(s,"SELECT pg_total_relation_size('platform.credit_days')");
                        }
                        long begin=i<0 ? 0 : number(s,"SELECT pg_wal_lsn_diff(pg_current_wal_insert_lsn(),'0/0')");
                        long start=System.nanoTime();
                        long query=db.inTransaction(c -> {
                            db.requireOwner(c);
                            long beginSql=System.nanoTime();
                            wallet.debit(c,charges);
                            return TimeUnit.NANOSECONDS.toMicros(System.nanoTime()-beginSql);
                        });
                        if (i>=0) {
                            queries[i]=query;
                            times[i]=TimeUnit.NANOSECONDS.toMicros(System.nanoTime()-start);
                            wal+=number(s,"SELECT pg_wal_lsn_diff(pg_current_wal_insert_lsn(),'0/0')")-begin;
                        }
                    }
                    Arrays.sort(times); Arrays.sort(queries);
                    long archived=dates ? number(s,"SELECT count(*) FROM platform.credit_days")-days : 0;
                    assertThat(archived).isEqualTo(mode.equals("same") ? 0 : mode.equals("one") ? 60 : 6000);
                    System.out.printf("WALLET mode=%s users=%d batches=%d p50us=%d p95us=%d p99us=%d walletP50us=%d walletP95us=%d walPerBatch=%d archived=%d historyBytes=%d%n",
                            mode,size,times.length,times[times.length/2],times[times.length*95/100],times[times.length*99/100],
                            queries[queries.length/2],queries[queries.length*95/100],wal/times.length,archived,dates ? number(s,"SELECT pg_total_relation_size('platform.credit_days')")-bytes : 0);
                }
            }
            assertThat(number(s,"SELECT sum(10000000000000000000-balance) FROM platform.credit_accounts"))
                    .isEqualTo(700L*111+(dates ? 32000 : 0));
        }
    }
}
