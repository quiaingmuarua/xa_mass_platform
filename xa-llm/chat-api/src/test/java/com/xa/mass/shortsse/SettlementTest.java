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
                UsagePricing.decision(sample.call(),sample.price(),PAID,true),true);
    }

    private static CallObserver.Finished missing(UsageStore.Item sample) {
        return UsageStoreTest.item("incomplete",sample.call().userId(),sample.call().finishedAt(),1,
                sample.call().consumptionKeyId(),false,sample.call().provider()).call();
    }

    @Test void standardMeterAndPriceStayIndependentOfTheCommercialTerms() throws Exception {
        var sample=charge("meter-policies");
        var price=new UsagePricing.Price(20261224L,sample.price().rates(),true);
        var rows=new java.util.ArrayList<UsageStore.Item>();
        var choices=List.of(new Terms(PAID.groupIdentity(),"test","Paid",10000,true,1), PAID,
                new Terms(PAID.groupIdentity(),"test","Free",0,true,1),
                new Terms(PAID.groupIdentity(),"test","Observe",10000,false,1));
        for (var policy:choices) {
            var ok=UsagePricing.decision(sample.call(),price,policy,policy.chargeCredits());
            assertThat(UsagePricing.usd(ok.standard().amount())).isEqualTo("0.029");
            assertThat(UsagePricing.usd(ok.consumption().amount(),16)).isEqualTo(switch(policy.multiplierUnits()){
                case 0 -> "0"; case 6000 -> "0.0174"; default -> "0.029";
            });
            assertThat(ok.debit()).isEqualByComparingTo(policy.chargeCredits()?ok.consumption().amount():java.math.BigDecimal.ZERO);
            var fact=missing(sample);
            var failed=UsagePricing.decision(fact,price,policy,policy.chargeCredits());
            assertThat(failed.standard().reason()).isEqualTo("missing_final_usage");
            assertThat(failed.standard().amount()).isNull();
            assertThat(failed.debit()).isZero();
            assertThat(failed.status()).isEqualTo(!policy.chargeCredits()?"observation_only":
                    policy.multiplierUnits()==0?"free":"unbillable");
            if(policy.multiplierUnits()==0) assertThat(failed.consumption().amount()).isZero();
            else assertThat(failed.consumption().amount()).isNull();
            rows.add(new UsageStore.Item(UUID.randomUUID().toString(),fact,price,policy,failed,false));
        }
        try(var db=PgFixture.open(root)) {
            var ledger=new UsageDatabase(db);
            ledger.start(1L);
            ledger.append(rows,1L,null,null);
            try(var store=new UsageStore(db,UsageStoreTest.ZONE)){
                UsageStoreTest.awaitProjection(store);
                var q=new UsageQueries(store,null);
                var result=q.reconciliation.report(UsageReconciliationTest.OWNER,java.util.Map.of());
                assertThat(result.global().missingFinal()).isEqualTo(4);
                assertThat(result.global().output().samples()).isZero();
                assertThat(result.global().output().tokens()).isNull();
                assertThat(result.global().input().samples()).isEqualTo(4);
                assertThat(result.global().valuePoints()).isNull();
                assertThat(result.global().consumptionPoints()).isEqualTo("0");
                assertThat(result.global().debitedPoints()).isEqualTo("0");
                assertThat(result.differences()).isEmpty();
            }
            try(var c=db.connection();var sql=c.createStatement()){
                assertThat(UsageDatabase.number(sql,"SELECT count(*) FROM llm.usage_calls WHERE NOT final_output AND "+
                        "pricing_reason='missing_final_usage' AND conditional_price AND pricing='incomplete' "+
                        "AND amount IS NULL AND debit_status IS NOT NULL AND debited=0 AND outcome='completed'")).isEqualTo(4);
            }
        }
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
                    var ticket = gate.admit("1001","model","channel",true,good.price(),PAID);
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
                    ticket.complete(UUID.randomUUID().toString(),fact,good.price(),PAID,null);
                }
                assertThat(gate.active("1001")).isZero();
                assertThat(accounts.balance("1001").availablePoints()).isEqualTo("1");
                for(int i=0;i<5;i++){
                    var ticket = gate.admit("1001","model","channel",true,good.price(),PAID);
                    ticket.complete(UsageStoreTest.callId("missing-"+i),missing(good),good.price(),PAID,null);
                }
                assertThatThrownBy(()->gate.admit("1001","model","channel",true,good.price(),PAID))
                        .hasMessageContaining("metering_unavailable");
                var other = gate.admit("1001","model","other",true,good.price(),PAID);
                other.complete(good.id(),good.call(),good.price(),PAID,null);
                assertThat(accounts.balance("1001").availablePoints()).isEqualTo("0.9826");
            }
            try(var c=db.connection(); var query=c.createStatement()){
                assertThat(UsageDatabase.number(query,"SELECT count(*) FROM llm.usage_calls WHERE outcome='interrupted' AND debited=0")).isEqualTo(5);
            }
        }
    }

    @Test void exactDebitsAndReasonsSurviveRestartWithoutRestoringTemporaryPauses() throws Exception {
        var terms = new Terms(UUID.randomUUID(),"price","Price",10000,true,2);
        var one = new UsagePricing.Price(1,new UsagePricing.Rates("100","0","0","0"));
        var two = new UsagePricing.Price(1,new UsagePricing.Rates("200","0","0","0"));
        var now = System.currentTimeMillis();
        try(var db=PgFixture.open(root)){
            var accounts = new PlatformWallet(db);
            topup(accounts,"100");
            try(var c=db.connection(); var s=c.createStatement()) {
                s.execute("""
                    INSERT INTO llm.personal_keys(id,user_id,credential_hash,name,revision,created_at)
                        VALUES ('key-1001','1001',repeat('a',64),'A',1,'2026-01-01T00:00:00Z');
                    INSERT INTO llm.key_spend(key_id,user_id,tracking_since) VALUES ('key-1001','1001',0)
                    """);
            }
            try(var store=new UsageStore(db,ZoneId.of("UTC"),accounts)){
                var gate=store.settlement;
                var first=item("first","1001",now,1);
                var ok=gate.admit("1001","model","channel",true,one,terms);
                ok.complete(first.id(),first.call(),one,terms,null);
                for (int i=0; i<5; i++) {
                    var sample=item("incomplete-"+i,"1001",now,1);
                    var ticket=gate.admit("1001","model","channel",true,one,terms);
                    var live=ticket.complete(sample.id(),missing(sample),one,terms,null);
                    assertThat(live.reason()).isEqualTo("missing_final_usage");
                    assertThat(ticket.complete(sample.id(),missing(sample),one,terms,null)).isNull();
                    assertThat(gate.metering.health().routes().getFirst().consecutive()).isEqualTo(i+1);
                }
                for(String user:List.of("1001","1002"))
                    assertThatThrownBy(()->gate.admit(user,"model","channel",true,one,terms))
                            .isInstanceOf(Metering.Paused.class);
                assertThat(gate.active("1001")).isZero();
                var rejected=new MessageObservation(new CallObserver() {
                    @Override public void onFinished(Finished call) {
                        store.offer(new UsageStore.Item(UsageStoreTest.callId("blocked"),call,one,terms));
                    }
                },"1001");
                rejected.keyId="key-1001";
                rejected.fail(CallObserver.Outcome.rejected,"metering_unavailable");
                rejected.finish(503);
                var freeTerms=new Terms(UUID.randomUUID(),"free","Free",0,true,2);
                var free=gate.admit("1001","model","channel",true,UsagePricing.NONE,freeTerms);
                var noCharge=item("free","1001",now,1);
                free.complete(noCharge.id(),noCharge.call(),UsagePricing.NONE,freeTerms,null);
                var other=item("other","1001",now,1);
                gate.admit("1001","model","other",true,two,terms).complete(other.id(),other.call(),two,terms,null);
                assertThat(store.health().metering().paused()).isOne();
                assertThat(accounts.balance("1001").availablePoints()).isEqualTo("97");
            }
        }
        try(var db=PgFixture.open(root); var c=db.connection(); var s=c.createStatement();
            var store=new UsageStore(db,ZoneId.of("UTC"),new PlatformWallet(db))) {
            assertThat(store.health().metering().total()).isZero();
            assertThat(store.balance("1001").settledPoints()).isEqualTo("97");
            assertThat(UsageDatabase.number(s,"""
                SELECT count(*) FROM llm.usage_calls WHERE reason='metering_unavailable' AND outcome='rejected'
                AND debit_status='not_admitted' AND debited=0 AND NOT submitted
                """)).isOne();
            assertThat(UsageDatabase.number(s,"SELECT total_debited FROM llm.key_spend WHERE key_id='key-1001'"))
                    .isEqualTo(30_000_000_000_000_000L);
            assertThat(UsageDatabase.number(s,"""
                SELECT count(*) FROM llm.usage_calls WHERE reason='missing_final_usage' AND outcome='completed'
                AND debit_status='unbillable' AND debited=0 AND input=10000 AND output=2000
                """)).isEqualTo(5);
        }
    }

    @Test void distinctQueueAndOutstandingLimitsUseTheSameDiagnosticAsAdmission() throws Exception {
        try(var db=PgFixture.open(root)) {
            var accounts=new PlatformWallet(db);
            for(int capacity:List.of(2,8192)) {
                try(var store=new UsageStore(db,ZoneId.of("UTC"),capacity,accounts)){
                    for(int i=0;i<Math.min(2048,capacity);i++) store.reserve();
                    String reason = capacity==2 ? "writer_queue_capacity" : "settlement_capacity";
                    assertThat(store.settlementHealth().reason()).isEqualTo(reason);
                    assertThatThrownBy(store::reserve).hasMessageContaining(reason);
                    assertThat(store.settlementHealth().maxOutstanding()).isEqualTo(2048);
                    assertThat(store.settlementHealth().maxWaitMs()).isEqualTo(5000);
                    store.halt();
                    assertThat(store.settlementHealth().reason()).isEqualTo("settlement_unconfirmed");
                }
            }
        }
    }

    @Test void sharedAdmissionPendingDebtAndRecovery() throws Exception {
        var sample=charge("first");
        try (var db=PgFixture.open(root)) {
            var accounts=new PlatformWallet(db);
            var clock=new java.util.concurrent.atomic.AtomicLong();
            try (var store=new UsageStore(db,ZoneId.of("UTC"),2,accounts,clock::get)) {
                var gate=store.settlement;
                assertThatThrownBy(()->gate.admit("1001","model","channel",true,sample.price(),PAID))
                        .hasMessageContaining("insufficient_credits");
                var free=new Terms(PAID.groupIdentity(),"test","Free",0,true,1);
                var ticket=gate.admit("1001","model","channel",true,UsagePricing.NONE,free);
                ticket.complete(UsageStoreTest.callId("free"),sample.call(),UsagePricing.NONE,free,null);
                topup(accounts,"0.01");
                var first=gate.admit("1001","model","channel",true,sample.price(),PAID);
                assertThatThrownBy(()->gate.admit("1001","other","another",true,sample.price(),PAID))
                        .hasMessageContaining("user_concurrency_exceeded");
                assertThatThrownBy(()->gate.admit("1002","model","channel",true,UsagePricing.NONE,PAID))
                        .hasMessageContaining("model_price_unavailable");
                try (var c=PgFixture.maintenance(root);var sql=c.createStatement()) {
                    c.setAutoCommit(false);
                    sql.execute("LOCK TABLE platform.credit_accounts IN ACCESS EXCLUSIVE MODE");
                    first.complete(sample.id(),sample.call(),sample.price(),PAID,null);
                    first.complete(sample.id(),sample.call(),sample.price(),PAID,null);
                    assertThat(accounts.balance("1001").availablePoints()).isEqualTo("-0.0074");
                    assertThat(accounts.balance("1001").pendingPoints()).isEqualTo("0.0174");
                    assertThatThrownBy(()->gate.admit("1001","model","channel",true,sample.price(),PAID))
                            .hasMessageContaining("insufficient_credits");
                    clock.set(5_000_000_000L);
                    assertThat(store.settlementHealth().reason()).isEqualTo("settlement_overdue");
                    assertThatThrownBy(store::reserve).hasMessageContaining("settlement_overdue");
                    clock.set(0);
                    long deadline=System.nanoTime()+5_000_000_000L;
                    while (!store.settlementHealth().status().equals("paused") && System.nanoTime()<deadline) Thread.sleep(20);
                    assertThat(store.settlementHealth().reason()).isEqualTo("writer_unavailable");
                    assertThat(store.settlementHealth().status()).isEqualTo("paused");
                    assertThat(store.settlementHealth().waiting()).isOne();
                    c.rollback();
                }
                long deadline=System.nanoTime()+5_000_000_000L;
                while (store.settlementHealth().waiting()>0 && System.nanoTime()<deadline) Thread.sleep(10);
                assertThat(accounts.balance("1001").settledPoints()).isEqualTo("-0.0074");
                topup(accounts,"1");
                assertThat(accounts.balance("1001").availablePoints()).isEqualTo("0.9926");
            }
        }
        try (var db=PgFixture.open(root)) {
            assertThat(new PlatformWallet(db).balance("1001").availablePoints()).isEqualTo("0.9926");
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
            var wrong=UsageStoreTest.item("one","1001",one.call().finishedAt(),1,"key-1001",true,
                    new ProviderAffinity.Provider("other","p1")).call();
            assertThatThrownBy(()->usage.append(List.of(new UsageStore.Item(one.id(),wrong,one.price(),PAID,
                    one.decision(),true)),3L,null,null)).isInstanceOf(SQLException.class);
            var t=new Terms(PAID.groupIdentity(),"test","Paid",8000,true,1);
            var conflict=new UsageStore.Item(one.id(),one.call(),one.price(),t,
                    UsagePricing.decision(one.call(),one.price(),t,true),true);
            assertThatThrownBy(()->usage.append(List.of(charge("third"),conflict),3L,null,null))
                    .isInstanceOf(SQLException.class);
            try (var c=PgFixture.maintenance(root);var sql=c.createStatement()) {
                sql.execute("ALTER TABLE platform.credit_accounts ADD CONSTRAINT fault CHECK(balance>=99600000000000000)");
                assertThatThrownBy(()->usage.append(List.of(charge("fail")),4L,null,null))
                        .isInstanceOf(SQLException.class);
                assertThat(UsageDatabase.number(sql,"select count(*) from llm.usage_calls")).isEqualTo(2);
                assertThat(UsageDatabase.number(sql,"select balance from platform.credit_accounts")).isEqualTo(99652000000000000L);
            }
            assertThat(UsagePricing.decision(missing(one),one.price(),PAID,true).status()).isEqualTo("unbillable");
        }
    }

    @Test void spendIsIdempotentAcrossMidnightAndRevocationDoesNotPoisonTheBatch() throws Exception {
        try (var db=PgFixture.open(root)) {
            var wallet=new PlatformWallet(db);
            topup(wallet,"100");
            var ledger=new UsageDatabase(db,wallet,ZoneId.of("Asia/Shanghai"));
            ledger.start(1L);
            try(var c=db.connection(); var s=c.createStatement()){
                s.execute("""
                    INSERT INTO llm.personal_keys(id,user_id,credential_hash,name,revision,created_at)
                    VALUES ('key-1001','1001',repeat('a',64),'A',1,'2026-01-01T00:00:00Z'),
                           ('key-1002','1002',repeat('b',64),'B',1,'2026-01-01T00:00:00Z');
                    INSERT INTO llm.key_spend(key_id,user_id,tracking_since) SELECT id,user_id,0 FROM llm.personal_keys
                    """);
                long midnight = java.time.Instant.parse("2026-12-30T16:00:00Z").toEpochMilli();
                var old=chargedAt("old","1001",midnight-1);
                var fresh=chargedAt("new","1001",midnight);
                var late=chargedAt("late","1001",midnight-2);
                ledger.append(List.of(fresh,old),midnight,null,null);
                ledger.append(List.of(old,fresh,late),midnight,null,null);
                assertThat(UsageDatabase.number(s,"SELECT total_debited FROM llm.key_spend WHERE key_id='key-1001'")).isEqualTo(522000000000000L);
                assertThat(UsageDatabase.number(s,"SELECT day_debited FROM llm.key_spend WHERE key_id='key-1001' AND reporting_day='2026-12-31'")).isEqualTo(174000000000000L);
                var after=chargedAt("after","1001",midnight+1);
                var revoked=chargedAt("revoked","1002",midnight+2);
                s.execute("DELETE FROM llm.key_spend WHERE key_id='key-1002'");
                assertThatThrownBy(()->ledger.append(List.of(after,revoked),midnight,null,null)).isInstanceOf(SQLException.class);
                assertThat(UsageDatabase.number(s,"SELECT count(*) FROM llm.usage_calls")).isEqualTo(3);
                assertThat(UsageDatabase.number(s,"SELECT balance FROM platform.credit_accounts WHERE user_id='1001'")).isEqualTo(999478000000000000L);
                s.execute("DELETE FROM llm.personal_keys WHERE id='key-1002'");
                ledger.append(List.of(after,revoked),midnight,null,null);
                ledger.append(List.of(after,revoked),midnight,null,null);
                assertThat(UsageDatabase.number(s,"SELECT count(*) FROM llm.usage_calls")).isEqualTo(5);
                assertThat(UsageDatabase.number(s,"SELECT balance FROM platform.credit_accounts WHERE user_id='1002'")).isEqualTo(-174000000000000L);
                assertThat(UsageDatabase.number(s,"SELECT count(*) FROM llm.key_spend")).isOne();
                assertThat(UsageDatabase.number(s,"SELECT total_debited FROM llm.key_spend")).isEqualTo(696000000000000L);
            }
        }
    }

    @Test void walletDatesIgnoreSequenceHolesReplaysAndFinishedDaysAndSurviveIndependentRebuild() throws Exception {
        try (var db=PgFixture.open(root); var owner=PgFixture.maintenance(root); var s=owner.createStatement()) {
            new PlatformWallet(db);
            s.execute("UPDATE platform.credit_calendar SET started=started-interval '100 days',first_day=first_day-100");
            var wallet=new PlatformWallet(db);
            var reports=new com.xa.mass.server.credits.WalletReconciliation(db,wallet);
            var zone=ZoneId.of("Asia/Shanghai");
            var day=reports.overview("admin",null,null,"all",null,null,10).period().to();
            var before=day.minusDays(80);
            var ledger=new UsageDatabase(db,wallet,zone);
            ledger.start(1L);
            topup(wallet,"10");
            var original=chargedAt("paid-then","1001",before.atStartOfDay(zone).toInstant().toEpochMilli());
            ledger.append(List.of(original),1L,null,null);
            // Controlled prior activity beyond the 62-day service-time bootstrap window.
            s.execute("UPDATE llm.credit_dates SET posting_day=posting_day-80;"+
                    "UPDATE platform.credit_adjustments SET posting_day=posting_day-80;"+
                    "UPDATE platform.credit_accounts SET posting_day=posting_day-80");
            var late=chargedAt("late-today","1001",before.atStartOfDay(zone).toInstant().toEpochMilli()+1);
            ledger.append(List.of(original),2L,null,null);
            assertThat(UsageDatabase.number(s,"SELECT count(*) FROM llm.credit_dates")).isOne();
            ledger.append(List.of(original,late),3L,null,null);
            ledger.append(List.of(late),4L,null,null);
            assertThat(UsageDatabase.number(s,"SELECT count(*) FROM llm.credit_dates")).isEqualTo(2);
            assertThat(UsageDatabase.number(s,"SELECT max(first_seq) FROM llm.credit_dates")).isEqualTo(4);
            var today=reports.statement("1001",day,day);
            assertThat(today.account().amounts().finishedOutsidePoints()).isEqualTo("0.0174");
            assertThat(today.account().amounts().discrepancyDays()).isZero();
            assertThat(reports.statement("1001",before,before).account().amounts().postedOutsidePoints()).isEqualTo("0.0174");
            var receipt=reports.receipts("admin","1001",day,"llm",null,20);
            assertThat(receipt.rows()).hasSize(1);
            assertThat(receipt.rows().getFirst().id()).isEqualTo(late.id());
            assertThat(receipt.projectedDebitPoints()).isEqualTo("0.0174");
            assertThat(reports.receipts("admin","1001",before,"finished",null,20).rows()).hasSize(2);
            var worker=new UsageRollup(db,zone,()->0);
            while(worker.advance(true)) { /* drain */ }
            assertThat(UsageDatabase.number(s,"SELECT sum(calls) FROM llm.credit_totals")).isEqualTo(2);
            assertThat(reports.statement("1001",day,day).days()).isEqualTo(today.days());
            s.execute("UPDATE llm.credit_totals SET debited=1");
            var damaged=reports.receipts("admin","1001",day,"llm",null,20);
            assertThat(damaged.rawDebitPoints()).isEqualTo("0.0174").isNotEqualTo(damaged.projectedDebitPoints());
            assertThat(reports.statement("1001",day,day).account().amounts().discrepancyDays()).isOne();
            s.execute("DELETE FROM llm.credit_progress");
            while(worker.advance(true)) { /* bounded financial rebuild */ }
            assertThat(reports.statement("1001",day,day).days()).isEqualTo(today.days());
            assertThat(reports.statement("1001",before,before).account().amounts().discrepancyDays()).isZero();
            // The regular Usage projection can move time zones or be rebuilt independently.
            var changed=new UsageRollup(db,ZoneId.of("UTC"),()->0);
            while(changed.advance(true)) { /* drain */ }
            assertThat(UsageDatabase.number(s,"SELECT sum(calls) FROM llm.credit_totals")).isEqualTo(2);
            s.execute("INSERT INTO llm.usage_calls(call_id,user_id,started,finished,duration,outcome,pricing)"+
                    " SELECT gen_random_uuid(),'1001',1,1,1,'completed','missing' FROM generate_series(1,16385)");
            var behind=reports.statement("1001",day,day);
            assertThat(behind.period().catchingUp()).isTrue();
            assertThat(behind.account().amounts().outgoingDifferencePoints()).isNull();
            assertThat(behind.account().amounts().discrepancyDays()).isZero();
            while(changed.advance(true)) { /* catch up */ }
            assertThat(reports.statement("1001",day,day).days()).isEqualTo(today.days());
        }
    }

    private static UsageStore.Item chargedAt(String id,String owner,long when) {
        var sample=item(id,owner,when,1);
        return new UsageStore.Item(sample.id(),sample.call(),sample.price(),PAID,
                UsagePricing.decision(sample.call(),sample.price(),PAID,true),true);
    }
}
