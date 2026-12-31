package com.xa.mass.shortsse;

import com.xa.mass.server.assembly.controlplane.PgFixture;
import com.xa.mass.server.assembly.controlplane.RuntimeDatabase;
import com.xa.mass.server.credits.PlatformWallet;
import com.xa.mass.server.credits.WalletReconciliation;
import com.xa.mass.worker.javase.Consumption;
import java.nio.file.Path;
import java.sql.Statement;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import static com.xa.mass.shortsse.VideoSettlementTest.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** Opt-in local PostgreSQL study. Measures business transactions, not upstream rendering or RPC. */
@EnabledIfEnvironmentVariable(named="XA_CREDITS_STUDY", matches="1")
class VideoCostStudyTest {
    @TempDir Path dir;

    @Test void compareHoldsAndRestartAtEqualActivity() throws Exception {
        try(var db=PgFixture.open(dir);var connection=db.connection();var sql=connection.createStatement()) {
            sql.execute("""
                INSERT INTO llm.personal_keys(id,user_id,credential_hash,name,revision,created_at)
                    VALUES ('key-1001','1001',repeat('a',64),'A',1,'2026-01-01T00:00:00Z');
                INSERT INTO llm.key_spend(key_id,user_id,tracking_since) VALUES ('key-1001','1001',0)
                """);
            var wallet=new PlatformWallet(db);
            wallet.adjust("1001","1000",new PlatformWallet.Adjustment(UUID.randomUUID().toString(),"grant",
                    "10000","local study",null));
            // The two cases have the same tariff, channel, user, native intent, outcome and Token count.
            for(boolean paid:new boolean[]{false,true}) run(db,sql,paid,50,false);
            for(int n:new int[]{1,100,1000}) {
                run(db,sql,false,n,true);
                run(db,sql,true,n,true);
            }
            long charges=UsageDatabase.number(sql,"SELECT count(*) FROM llm.video_receipts WHERE debited>0");
            assertThat(charges).isEqualTo(1151);
            assertThat(UsageDatabase.number(sql,"SELECT count(*) FROM platform.credit_holds")).isZero();
            assertThat(UsageDatabase.number(sql,"SELECT count(*) FROM llm.usage_calls")).isZero();
            assertThat(UsageDatabase.number(sql,"SELECT count(*) FROM llm.key_spend WHERE total_debited="
                    + "(SELECT sum(debited) FROM llm.video_receipts)")).isOne();
        }
    }

    private static long wal(Statement q) throws Exception {
        return UsageDatabase.number(q,"SELECT pg_wal_lsn_diff(pg_current_wal_insert_lsn(),'0/0')");
    }

    private static String distribution(long[] samples) {
        Arrays.sort(samples);
        return samples[samples.length/2]/1000+"/"+samples[samples.length*95/100]/1000+"/"+
                samples[samples.length*99/100]/1000;
    }

    private static void run(RuntimeDatabase db,Statement sql,boolean paid,int n,boolean measure) throws Exception {
        // The meter callback is outside this PG comparison. SQL still writes a real active Key.
        var groups=mock(Consumption.class);
        var account=new PlatformWallet(db);
        var store=new VideoTaskStore(db,4096,account,new UsageDatabase(db,account,ZoneId.of("UTC")),groups);
        var price=VideoPricing.quote("movie",FAST,base,terms(paid,10000));
        var before=wal(sql);
        long[] creation=new long[n],finish=new long[n],link=new long[n];
        for(int i=0;i<n;i++) {
            long tick=System.nanoTime();
            var job=store.begin("1001",KEY,"movie","alias","channel",base,price,null,1024,()->{});
            creation[i]=System.nanoTime()-tick;
            tick=System.nanoTime();
            store.submitted(job,origin,UUID.randomUUID().toString(),null);
            link[i]=System.nanoTime()-tick;
        }
        long written=wal(sql)-before;
        long tick=System.nanoTime();
        var restored=new PlatformWallet(db);
        var recovery=new VideoTaskStore(db,4096,restored,new UsageDatabase(db,restored,ZoneId.of("UTC")),groups);
        var active=recovery.restore();
        long restore=System.nanoTime()-tick;
        assertThat(active).hasSize(n);
        assertThat(UsageDatabase.number(sql,"SELECT count(*) FROM platform.credit_holds")).isEqualTo(paid?n:0);
        var success=result("succeeded",40594L);
        before=wal(sql);
        java.time.LocalDate day=null;
        for(int i=0;i<n;i++) {
            tick=System.nanoTime();
            var settled=recovery.advance(active.get(i),success);
            finish[i]=System.nanoTime()-tick;
            day=settled.receipt().postingDay();
            assertThat(settled.receipt().debitedPoints()).isEqualTo(paid?"1.501978":"0");
        }
        long settledBytes=wal(sql)-before;
        assertThat(restored.balance("1001").heldPoints()).isEqualTo("0");
        long report=0,drill=0;
        if(paid) {
            var reports=new WalletReconciliation(db,restored);
            tick=System.nanoTime();
            var statement=reports.statement("1001",day.minusDays(61),day);
            report=System.nanoTime()-tick;
            assertThat(statement.account().amounts().discrepancyDays()).isZero();
            tick=System.nanoTime();
            var page=reports.receipts("admin","1001",day,"video",null,50);
            drill=System.nanoTime()-tick;
            assertThat(page.rows()).isNotEmpty();
        }
        if(measure) System.out.printf("VIDEO paid=%b active=%d intentUs=%s linkUs=%s finishUs=%s restoreUs=%d createWal=%d finishWal=%d reportUs=%d drillUs=%d%n",
                paid,n,distribution(creation),distribution(link),distribution(finish),restore/1000,
                written/n,settledBytes/n,report/1000,drill/1000);
    }
}
