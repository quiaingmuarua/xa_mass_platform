package com.xa.mass.shortsse;

import com.xa.mass.server.assembly.controlplane.PgFixture;
import com.xa.mass.server.credits.PlatformWallet;
import com.xa.mass.server.credits.WalletReconciliation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static com.xa.mass.shortsse.UsageDatabase.number;

/** 2,000 wallets per day. The last day has 1M real PG receipts, earlier days have 2,000 each.
 * This is a report/read study. No claim about model throughput or the size of an uncompressed 62M-row ledger. */
@EnabledIfEnvironmentVariable(named="XA_CREDITS_STUDY", matches="1")
class WalletReportStudyTest {
    @TempDir Path root;

    @Test void periodAndRecovery() throws Exception {
        try (var db=PgFixture.open(root);var maintenance=PgFixture.maintenance(root);var s=maintenance.createStatement()) {
            new PlatformWallet(db);
            s.execute("UPDATE platform.credit_calendar SET first_day=first_day-64,started=started-interval '64 days'");
            var wallet=new PlatformWallet(db);
            var reports=new WalletReconciliation(db,wallet);
            LocalDate end=reports.overview("root",null,null,"all",null,null,10).period().to();
            LocalDate start=end.minusDays(61);
            s.execute("""
                    SET TIME ZONE 'Asia/Shanghai';
                    CREATE TEMP TABLE dates AS SELECT date '%s'+i AS day,i FROM generate_series(0,61)i;
                    INSERT INTO platform.users(user_id,ordinal,display_name,role_id,all_projects)
                      SELECT 'load'||n,100+n,'load'||n,'member',false FROM generate_series(1,2000)n;
                    INSERT INTO platform.credit_accounts(user_id,balance,updated_at,baseline,posting_day,opening,outgoing,start_version,version)
                      SELECT 'load'||n,993800000000000000,1,1000000000000000000,day,993900000000000000,
                             100000000000000,61,62 FROM generate_series(1,2000)n,dates WHERE i=61;
                    INSERT INTO platform.credit_days(user_id,posting_day,opening,incoming,outgoing,closing,start_version,version)
                      SELECT 'load'||n,day,1000000000000000000-i::bigint*100000000000000,0,100000000000000,
                             1000000000000000000-(i+1)::bigint*100000000000000,i,i+1
                      FROM dates,generate_series(1,2000)n WHERE i<61;
                    """.formatted(start));
            // Keep setup within the migrator connection's production socket deadline.
            // Sequence order is explicit, including each of the one million final-day calls.
            try (var q=maintenance.prepareStatement("""
                    INSERT INTO llm.usage_calls(call_id,user_id,started,finished,duration,outcome,pricing,debited,debit_status,charge_credits)
                    SELECT gen_random_uuid(),'load'||(1+(n-1)%2000),ms,ms,1,'completed','priced',?,'debited',true
                    FROM (SELECT (extract(epoch FROM day::timestamptz)*1000)::bigint AS ms FROM dates WHERE i=?) t,
                         generate_series(1,?)n
                    """)) {
                for (int i=0;i<62;i++) {
                    q.setLong(1,i==61 ? 200000000000L : 100000000000000L);
                    q.setInt(2,i);
                    q.setInt(3,i==61 ? 10_000 : 2000);
                    for (int part=0;part<(i==61 ? 100 : 1);part++) q.executeUpdate();
                }
            }
            s.execute("""
                    INSERT INTO llm.credit_dates SELECT day,i*2000+1 FROM dates;
                    ANALYZE platform.credit_accounts;
                    ANALYZE platform.credit_days;
                    ANALYZE llm.usage_calls;
                    ANALYZE llm.credit_dates
                    """);
            assertThat(number(s,"SELECT count(*) FROM llm.usage_calls")).isEqualTo(1_122_000);
            assertThat(reports.statement("load1",start,end).period().catchingUp()).isTrue();
            var worker=new UsageRollup(db,ZoneId.of("Asia/Shanghai"),()->0);
            long tick=System.nanoTime();
            int batches=0;
            while (worker.advance(++batches==1)) { /* bootstrap and independent catch-up */ }
            long build=(System.nanoTime()-tick)/1000000;
            assertThat(number(s,"SELECT count(*) FROM llm.credit_totals")).isEqualTo(124_000);
            s.execute("ANALYZE llm.credit_totals");
            long[] all=new long[7],account=new long[7],detail=new long[7];
            for(int i=0;i<all.length;i++) {
                tick=System.nanoTime();
                var period=reports.overview("root",start,end,"difference",null,null,20);
                all[i]=(System.nanoTime()-tick)/1000000;
                assertThat(period.totals().outgoingPoints()).isEqualTo("1240");
                assertThat(period.totals().expectedClosingPoints()).isEqualTo("198760");
                assertThat(period.discrepancies()).isZero();
                tick=System.nanoTime();
                var one=reports.statement("load1000",start,end);
                account[i]=(System.nanoTime()-tick)/1000000;
                assertThat(one.days()).hasSize(62);
                assertThat(one.account().amounts().outgoingPoints()).isEqualTo("0.62");
                tick=System.nanoTime();
                var raw=reports.receipts("root","load1000",end,"llm",null,20);
                detail[i]=(System.nanoTime()-tick)/1000000;
                assertThat(raw.rawDebitPoints()).isEqualTo("0.01").isEqualTo(raw.projectedDebitPoints());
                assertThat(raw.nextCursor()).isNotNull();
            }
            Arrays.sort(all);Arrays.sort(account);Arrays.sort(detail);
            s.execute("DELETE FROM llm.credit_progress");
            tick=System.nanoTime();
            while (worker.advance(false)) { /* same writer checkpoint remains unchanged */ }
            long rebuild=(System.nanoTime()-tick)/1000000;
            assertThat(reports.overview("root",start,end,"all",null,null,20).discrepancies()).isZero();
            System.out.printf("REPORT bootstrapMs=%d batches=%d rebuildMs=%d allMs=%s accountMs=%s detailMs=%s historyBytes=%d creditProjectionBytes=%d usageBytes=%d%n",
                    build,batches,rebuild,Arrays.toString(all),Arrays.toString(account),Arrays.toString(detail),
                    number(s,"SELECT pg_total_relation_size('platform.credit_days')"),
                    number(s,"SELECT pg_total_relation_size('llm.credit_totals')"),
                    number(s,"SELECT pg_total_relation_size('llm.usage_calls')"));
        }
    }
}
