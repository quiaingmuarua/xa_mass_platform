package com.xa.mass.shortsse;

import com.xa.mass.server.assembly.controlplane.PgFixture;
import com.xa.mass.server.credits.PlatformWallet;
import com.xa.mass.worker.javase.Consumption.Terms;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static com.xa.mass.shortsse.UsageStoreTest.item;
import static org.assertj.core.api.Assertions.*;

class SettlementTest {
    @TempDir Path root;
    static final Terms PAID=new Terms(UUID.randomUUID(),"test","Paid",6000,true,1);
    private static void topup(PlatformWallet accounts,String value) {
        accounts.adjust("1001","1000",new PlatformWallet.Adjustment(UUID.randomUUID().toString(),"topup",value,"test",null));
    }
    private static UsageStore.Item charge(String id) {
        var sample=item(id,"1001",System.currentTimeMillis(),1);
        return new UsageStore.Item(sample.id(),sample.call(),sample.price(),PAID,
                UsagePricing.decision(sample.call(),sample.price(),PAID,true,true),true);
    }

    @Test void interruptedOutputNeverPenalizesTheUserAndMeteringFaultsRemainRouteScoped() throws Exception {
        var good = charge("meter");
        try (var db = PgFixture.open(root)) {
            var accounts = new PlatformWallet(db);
            topup(accounts, "1");
            try (var store = new UsageStore(db,ZoneId.of("UTC"),32,accounts)) {
                var gate = store.settlement;
                var text = tools.jackson.databind.json.JsonMapper.builder().build().createObjectNode()
                        .put("type","text_delta").put("text","test");
                for (String reason : List.of("worker-disconnected","shutdown","cancelled","worker-disconnected","shutdown")) {
                    var ticket = gate.admit("1001","model","channel",good.price(),PAID);
                    var facts = new java.util.ArrayList<CallObserver.Finished>();
                    var observation = new MessageObservation(new CallObserver() {
                        @Override public void onFinished(Finished call) { facts.add(call); }
                    },"1001");
                    observation.submitted = true;
                    observation.model = "model";
                    observation.streaming = true;
                    observation.flushedDelta(text);
                    observation.failure(reason);
                    observation.finish(502);
                    var fact = facts.getFirst();
                    assertThat(fact.outcome()).isEqualTo(CallObserver.Outcome.interrupted);
                    assertThat(fact.firstTextNanos()).isNotNull();
                    ticket.complete(UUID.randomUUID().toString(),fact,good.price(),PAID,false);
                }
                assertThat(gate.active("1001")).isZero();
                assertThat(accounts.balance("1001").availableUsd()).isEqualTo("1");
                for(int i=0;i<5;i++){
                    var ticket = gate.admit("1001","model","channel",good.price(),PAID);
                    ticket.complete(UsageStoreTest.callId("missing-"+i),good.call(),good.price(),PAID,false);
                }
                assertThatThrownBy(()->gate.admit("1001","model","channel",good.price(),PAID))
                        .hasMessageContaining("metering_unavailable");
                var other = gate.admit("1001","model","other",good.price(),PAID);
                other.complete(good.id(),good.call(),good.price(),PAID,true);
                assertThat(accounts.balance("1001").availableUsd()).isEqualTo("0.9826");
            }
            try(var c=db.connection(); var query=c.createStatement()){
                assertThat(UsageDatabase.number(query,"SELECT count(*) FROM llm.usage_calls WHERE outcome='interrupted' AND debited=0")).isEqualTo(5);
            }
        }
    }

    @Test void sharedAdmissionPendingDebtAndRecovery() throws Exception {
        var sample=charge("first");
        try (var db=PgFixture.open(root)) {
            var accounts=new PlatformWallet(db);
            try (var store=new UsageStore(db,ZoneId.of("UTC"),2,accounts)) {
                var gate=store.settlement;
                assertThatThrownBy(()->gate.admit("1001","model","channel",sample.price(),PAID))
                        .hasMessageContaining("insufficient_credits");
                var free=new Terms(PAID.groupIdentity(),"test","Free",0,true,1);
                var ticket=gate.admit("1001","model","channel",UsagePricing.NONE,free);
                ticket.complete(UsageStoreTest.callId("free"),sample.call(),UsagePricing.NONE,free,true);
                topup(accounts,"0.01");
                var first=gate.admit("1001","model","channel",sample.price(),PAID);
                assertThatThrownBy(()->gate.admit("1001","other","another",sample.price(),PAID))
                        .hasMessageContaining("user_concurrency_exceeded");
                assertThatThrownBy(()->gate.admit("1002","model","channel",UsagePricing.NONE,PAID))
                        .hasMessageContaining("model_price_unavailable");
                try (var c=PgFixture.maintenance(root);var sql=c.createStatement()) {
                    c.setAutoCommit(false);
                    sql.execute("LOCK TABLE platform.credit_accounts IN ACCESS EXCLUSIVE MODE");
                    first.complete(sample.id(),sample.call(),sample.price(),PAID,true);
                    first.complete(sample.id(),sample.call(),sample.price(),PAID,true);
                    assertThat(accounts.balance("1001").availableUsd()).isEqualTo("-0.0074");
                    assertThat(accounts.balance("1001").pendingUsd()).isEqualTo("0.0174");
                    assertThatThrownBy(()->gate.admit("1001","model","channel",sample.price(),PAID))
                            .hasMessageContaining("insufficient_credits");
                    long deadline=System.nanoTime()+5_000_000_000L;
                    while (!store.settlementHealth().status().equals("paused") && System.nanoTime()<deadline) Thread.sleep(20);
                    assertThat(store.settlementHealth().status()).isEqualTo("paused");
                    assertThat(store.settlementHealth().waiting()).isOne();
                    c.rollback();
                }
                long deadline=System.nanoTime()+5_000_000_000L;
                while (store.settlementHealth().waiting()>0 && System.nanoTime()<deadline) Thread.sleep(10);
                assertThat(accounts.balance("1001").settledUsd()).isEqualTo("-0.0074");
                topup(accounts,"1");
                assertThat(accounts.balance("1001").availableUsd()).isEqualTo("0.9926");
            }
        }
        try (var db=PgFixture.open(root)) {
            assertThat(new PlatformWallet(db).balance("1001").availableUsd()).isEqualTo("0.9926");
        }
    }

    @Test void duplicateBatchConflictingEvidenceAndAtomicRollback() throws Exception {
        try (var db=PgFixture.open(root)) {
            var accounts=new PlatformWallet(db);
            topup(accounts,"10");
            var usage=new UsageDatabase(db,accounts);
            usage.start(1L);
            var one=charge("one");
            var two=charge("two");
            usage.append(List.of(one),1L,null,null);
            usage.append(List.of(one,two),2L,null,null);
            var t=new Terms(PAID.groupIdentity(),"test","Paid",8000,true,1);
            var conflict=new UsageStore.Item(one.id(),one.call(),one.price(),t,
                    UsagePricing.decision(one.call(),one.price(),t,true,true),true);
            assertThatThrownBy(()->usage.append(List.of(charge("third"),conflict),3L,null,null))
                    .isInstanceOf(SQLException.class);
            try (var c=PgFixture.maintenance(root);var sql=c.createStatement()) {
                sql.execute("ALTER TABLE platform.credit_accounts ADD CONSTRAINT fault CHECK(balance>=99600000000000000)");
                assertThatThrownBy(()->usage.append(List.of(charge("fail")),4L,null,null))
                        .isInstanceOf(SQLException.class);
                assertThat(UsageDatabase.number(sql,"select count(*) from llm.usage_calls")).isEqualTo(2);
                assertThat(UsageDatabase.number(sql,"select balance from platform.credit_accounts")).isEqualTo(99652000000000000L);
            }
            assertThat(UsagePricing.decision(one.call(),one.price(),PAID,true,false).status()).isEqualTo("unbillable");
        }
    }
}
