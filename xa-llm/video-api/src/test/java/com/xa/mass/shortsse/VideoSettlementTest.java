package com.xa.mass.shortsse;

import com.xa.mass.server.assembly.controlplane.PgFixture;
import com.xa.mass.server.assembly.controlplane.RuntimeDatabase;
import com.xa.mass.server.credits.PlatformWallet;
import com.xa.mass.server.credits.WalletReconciliation;
import com.xa.mass.worker.javase.Consumption;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class VideoSettlementTest {
    static final String STANDARD="doubao-seedance-2-0-260128";
    static final String FAST="doubao-seedance-2-0-fast-260128";
    static final String FLASH="doubao-seedance-2-5-flash-261115";
    static final String NEXT="doubao-seedance-2-5-260628";
    static final String MINI="doubao-seedance-2-0-mini-260615";
    static final String KEY="key-1001";
    static final Map<String,Object> base=Map.of("duration",4,"ratio","16:9","resolution","480p");
    static final Map<String,Object> multi=Map.of("duration",4,"ratio","16:9","resolution","480p",
            "content",List.of(Map.of("type","video_url"),Map.of("type","video_url")));
    static final VideoExchange.Origin origin=new VideoExchange.Origin("local","first","channel","movie");
    @TempDir Path dir;
    final Consumption group=mock(Consumption.class);
    static Consumption.Terms terms(boolean paid,int multiplier) {
        return new Consumption.Terms(UUID.randomUUID(),"video","video",multiplier,paid,4);
    }
    static VideoPricing.Quote quote(String model,Map<String,Object> input) {
        return VideoPricing.quote("movie",model,input,terms(true,10000));
    }
    static SeedanceProtocol.Status result(String state,Long tokens) {
        return new SeedanceProtocol.Status(state,0,0,Map.of("resolution","480p"),tokens,tokens,null,Map.of());
    }
    static VideoTaskStore.Task begin(VideoTaskStore store,VideoPricing.Quote price,VideoTaskStore.Request request) {
        return store.once("1001",KEY,request,
                ()->store.begin("1001",KEY,"movie","alias","channel",base,price,request,4,()->{}));
    }
    static VideoTaskStore.Task queued(VideoTaskStore store,VideoPricing.Quote quote) {
        var task=begin(store,quote,null);
        return store.submitted(task,origin,UUID.randomUUID().toString(),null);
    }
    VideoTaskStore tasks(RuntimeDatabase db,PlatformWallet wallet) {
        return new VideoTaskStore(db,8,wallet,new UsageDatabase(db,wallet,ZoneId.of("Asia/Shanghai")),group);
    }
    private static void seed(PlatformWallet wallet,String amount) {
        wallet.adjust("1001","1000",new PlatformWallet.Adjustment(UUID.randomUUID().toString(),"grant",amount,"fixture",null));
    }

    @Test void referenceNumbersDoNotUseSupplierDiscountsOrCurrencyConversion() {
        var ref=quote(STANDARD,multi);
        assertThat(ref.inputSecondsLimit()).isEqualTo(15);
        assertThat(ref.minimumTokens()).isEqualTo(70308);
        assertThat(ref.estimatedTokens()).isEqualTo(191255);
        assertThat(PlatformWallet.points(ref.standard(80770L))).isEqualTo("2.26156");
        assertThat(PlatformWallet.points(VideoPricing.quote("movie",STANDARD,multi,terms(true,9000))
                .consumption(80770L))).isEqualTo("2.035404");
        assertThat(PlatformWallet.points(quote(FAST,base).consumption(40594L))).isEqualTo("1.501978");
        assertThat(PlatformWallet.points(quote(FLASH,base).consumption(38830L))).isEqualTo("1.78618");
        assertThat(PlatformWallet.points(quote(NEXT,Map.of("draft",true,"resolution","480p","duration",4))
                .consumption(38830L))).isEqualTo("2.7181");
        assertThat(quote(MINI,base).unitPricePoints()).isEqualTo("23");
        assertThat(quote(NEXT,multi).minimumTokens()).isEqualTo(67253);
        assertThat(quote(NEXT,Map.of("duration",-1)).outputSecondsLimit()).isEqualTo(30);
        assertThatThrownBy(()->quote("unknown",base)).isInstanceOf(Failure.class);
        assertThatThrownBy(()->quote(FAST,Map.of("resolution","1080p"))).isInstanceOf(Failure.class);
        assertThatThrownBy(()->VideoPricing.quote(STANDARD,NEXT,base,terms(true,10000))).isInstanceOf(Failure.class);
        assertThat(VideoPricing.quote("movie","unknown",base,terms(false,10000)).reservedPoints()).isEqualTo("0");
        assertThat(VideoPricing.quote("movie","unknown",base,terms(true,0)).consumption(null)).isZero();
    }

    @Test void intentAndChargeSurviveRestartAndLateReplaysDoNotChargeTwice() throws Exception {
        var request=new VideoTaskStore.Request("same","body");
        var price=quote(STANDARD,multi);
        String id;
        try(var db=PgFixture.open(dir)) {
            var wallet=new PlatformWallet(db);
            seed(wallet,"10");
            db.inTransaction(c->{
                c.createStatement().execute("""
                    INSERT INTO llm.personal_keys(id,user_id,credential_hash,name,revision,created_at)
                    VALUES ('key-1001','1001',repeat('a',64),'A',1,'2026-01-01T00:00:00Z');
                    INSERT INTO llm.key_spend(key_id,user_id,tracking_since) VALUES ('key-1001','1001',0)
                    """);
                return null;
            });
            var store=tasks(db,wallet);
            var original=begin(store,price,request);
            id=original.id();
            assertThat(original.state()).isEqualTo("submitting");
            var again=begin(store,price,request);
            assertThat(again.id()).isEqualTo(id);
            assertThatThrownBy(()->begin(store,price,new VideoTaskStore.Request("same","different")))
                    .isInstanceOfSatisfying(Failure.class,e->assertThat(e.status).isEqualTo(409));
            assertThat(wallet.balance("1001").heldPoints()).isEqualTo(price.reservedPoints());
            assertThatThrownBy(()->begin(store,price,null)).isInstanceOfSatisfying(Failure.class,
                    e->assertThat(e.status).isEqualTo(402));
            store.submitted(original,origin,"up",null);
        }
        try(var db=PgFixture.open(dir)) {
            var wallet=new PlatformWallet(db);
            var store=tasks(db,wallet);
            assertThat(store.restore()).extracting(VideoTaskStore.Task::id).containsExactly(id);
            assertThat(wallet.balance("1001").heldPoints()).isEqualTo(price.reservedPoints());
            var job=store.get(id);
            var success=result("succeeded",80770L);
            var done=store.advance(job,success);
            assertThat(done.receipt().debitedPoints()).isEqualTo("2.26156");
            assertThat(store.get(id)).isEqualTo(done);
            assertThat(store.advance(job,success).receipt()).isEqualTo(done.receipt());
            assertThat(store.advance(done,result("succeeded",90000L)).late()).isTrue();
            assertThat(store.get(id).completion()).isEqualTo(80770);
            assertThat(store.get(id).receipt()).isEqualTo(done.receipt());
            assertThat(store.restore()).isEmpty();
            assertThat(wallet.balance("1001").availablePoints()).isEqualTo("7.73844");
            try (var c=db.connection();var q=c.createStatement()) {
                assertThat(UsageDatabase.number(q,"SELECT count(*) FROM llm.usage_calls")).isZero();
                assertThat(UsageDatabase.number(q,"SELECT count(*) FROM llm.video_receipts")).isOne();
                assertThat(UsageDatabase.number(q,"SELECT total_debited FROM llm.key_spend")).isEqualTo(22615600000000000L);
            }
            var report=new WalletReconciliation(db,wallet);
            var day=done.receipt().postingDay();
            var amounts=report.statement("1001",day,day).account().amounts();
            assertThat(amounts.discrepancyDays()).isZero();
            assertThat(amounts.sourcesPoints()).containsEntry("video","-2.26156");
            store.hide(done);
            assertThat(store.statement("1001",id).deleted()).isTrue();
            assertThat(store.statement("1001",id).receipt()).isEqualTo(done.receipt());
            assertThatThrownBy(()->store.owned("1001",null,id)).isInstanceOf(Failure.class);
            assertThat(report.receipts("admin","1001",day,"video",null,5).rows())
                    .extracting(WalletReconciliation.Receipt::id).containsExactly(id);
            assertThat(wallet.balance("1001").heldPoints()).isEqualTo("0");
            assertThat(store.replay("1001",KEY,request).id()).isEqualTo(id);
        }
    }

    @Test void aBlockedWalletCannotSerializeOtherOwnersOrAllowSameUsersToExceedCapacity() throws Exception {
        try(var db=PgFixture.open(dir);var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var wallet=new PlatformWallet(db);
            seed(wallet,"12");
            wallet.adjust("1002","1000",new PlatformWallet.Adjustment(UUID.randomUUID().toString(),"grant","10","test",null));
            var store=new VideoTaskStore(db,2,wallet,new UsageDatabase(db,wallet,ZoneId.of("UTC")),group);
            try (var messages=new UsageStore(db,ZoneId.of("UTC"),wallet)) {
                var locked=new CountDownLatch(1);
                var release=new CountDownLatch(1);
                var arrived=new CountDownLatch(1);
                var point=new java.math.BigDecimal("10000000000000000");
                var blocker=pool.submit(()->wallet.reserve(new PlatformWallet.Hold("test","busy","1001",point),c->{
                    locked.countDown();
                    try { if(!release.await(10,TimeUnit.SECONDS)) throw new java.sql.SQLException("Test timeout"); }
                    catch(InterruptedException e) {throw new java.sql.SQLException(e);}
                    return true;
                }));
                var price=quote(FAST,base);
                assertThat(locked.await(3,TimeUnit.SECONDS)).isTrue();
                var a=pool.submit(()->store.begin("1001","a","movie","alias","channel",base,price,null,1,arrived::countDown));
                try {
                    assertThat(arrived.await(3,TimeUnit.SECONDS)).isTrue();
                    var independent=pool.submit(()->store.begin("1002","b","movie","alias","channel",base,price,null,1,()->{}));
                    var other=independent.get(3,TimeUnit.SECONDS);
                    assertThat(a.isDone()).isFalse();
                    // Deliberately retain the wallet's control lock and its open PG transaction.
                    // A funded Messages admission on this same wallet must still be memory-only.
                    var text=pool.submit(()->{
                        var call=UsageStoreTest.item("parallel","1001",System.currentTimeMillis(),1);
                        var terms=terms(true,10000);
                        var ticket=messages.settlement.admit("1001","model","channel",true,call.price(),terms);
                        return ticket.complete(call.id(),call.call(),call.price(),terms,null);
                    });
                    assertThat(text.get(3,TimeUnit.SECONDS)).isNotNull();
                    assertThat(blocker.isDone()).isFalse();
                    assertThat(wallet.balance("1002").heldPoints()).isEqualTo(price.reservedPoints());
                    assertThatThrownBy(()->store.begin("1001","another","movie","alias","channel",base,price,null,1,()->{}))
                            .isInstanceOfSatisfying(Failure.class,e->assertThat(e.reason).isEqualTo("user_concurrency_exceeded"));
                    assertThatThrownBy(()->store.begin("1002","third","movie","alias","channel",base,price,null,2,()->{}))
                            .isInstanceOfSatisfying(Failure.class,e->assertThat(e.reason).isEqualTo("video_capacity"));
                    store.submitted(other,null,null,"video_not_dispatched");
                    assertThat(wallet.balance("1002").heldPoints()).isEqualTo("0");
                    assertThatThrownBy(()->store.begin("1002","b","movie","alias","channel",base,price,null,1,
                            ()->{throw new Failure(403,"key_required");})).hasMessageContaining("key_required");
                    assertThat(store.begin("1002","b","movie","alias","channel",base,price,null,1,()->{}).state()).isEqualTo("submitting");
                } finally {release.countDown();}
                assertThat(blocker.get()).isTrue();
                assertThat(a.get().state()).isEqualTo("submitting");
                assertThat(tasks(db,wallet).restore()).hasSize(2);
            }
            assertThat(wallet.balance("1001").settledPoints()).isEqualTo("11.971");
        }
    }

    @Test void aConcurrentIdempotentRequestAdmitsOneIntentAndReservesOnce() throws Exception {
        try(var db=PgFixture.open(dir);var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var wallet=new PlatformWallet(db);
            seed(wallet,"100");
            var store=tasks(db,wallet);
            var price=quote(FAST,base);
            var creations=new java.util.concurrent.atomic.AtomicInteger();
            var request=new VideoTaskStore.Request("same","same");
            var futures=java.util.stream.IntStream.range(0,32).mapToObj(i->pool.submit(()->
                    store.once("1001",KEY,request,()->store.begin("1001",KEY,"movie","alias","channel",
                            base,price,request,4,creations::incrementAndGet)))).toList();
            var results=new java.util.ArrayList<VideoTaskStore.Task>();
            for(var future:futures) results.add(future.get(10,TimeUnit.SECONDS));
            assertThat(creations.get()).isOne();
            assertThat(results).extracting(t->t.id()).containsOnly(results.getFirst().id());
            assertThat(wallet.balance("1001").heldPoints()).isEqualTo(price.reservedPoints());
        }
    }

    private static void loseCommitReply(RuntimeDatabase live, RuntimeDatabase writer) throws Exception {
        var real=live.connection();
        var connection=mock(java.sql.Connection.class,org.mockito.AdditionalAnswers.delegatesTo(real));
        doAnswer(invocation->{
            real.commit();
            throw new java.sql.SQLException("Commit reply lost","40003");
        }).when(connection).commit();
        doReturn(connection).when(writer).connection();
    }

    @Test void restartUsesBothCommittedIntentAndReceiptWhenTheirCommitRepliesAreLost() throws Exception {
        var price=quote(FAST,base);
        String chargedId;
        try(var db=PgFixture.open(dir)) {
            var owner=spy(db);
            var wallet=new PlatformWallet(owner);
            seed(wallet,"10");
            var store=tasks(owner,wallet);
            loseCommitReply(db,owner);
            assertThatThrownBy(()->begin(store,price,null)).hasMessageContaining("video_submission_unknown");
            assertThat(wallet.balance("1001").reconciling()).isTrue();
        }
        try(var db=PgFixture.open(dir)) {
            var owner=spy(db);
            var wallet=new PlatformWallet(owner);
            var store=tasks(owner,wallet);
            var restored=store.restore();
            assertThat(restored).hasSize(1);
            assertThat(restored.getFirst().billing()).isEqualTo("review");
            assertThat(restored.getFirst().upstream()).isNull();
            assertThat(wallet.balance("1001").heldPoints()).isEqualTo(price.reservedPoints());
            store.waive(store.checked(restored.getFirst()),new VideoTaskStore.Waiver(UUID.randomUUID(),"1000","no upstream identity"));
            var task=queued(store,price);
            chargedId=task.id();
            loseCommitReply(db,owner);
            assertThatThrownBy(()->store.advance(task,result("succeeded",40594L)))
                    .hasMessageContaining("settlement_unconfirmed");
            assertThat(wallet.balance("1001").reconciling()).isTrue();
        }
        try(var db=PgFixture.open(dir)) {
            var wallet=new PlatformWallet(db);
            var store=tasks(db,wallet);
            assertThat(store.restore()).isEmpty();
            var finalTask=store.get(chargedId);
            assertThat(finalTask.receipt().debitedPoints()).isEqualTo("1.501978");
            assertThat(store.advance(finalTask,result("succeeded",40594L))).isEqualTo(finalTask);
            assertThat(wallet.balance("1001").heldPoints()).isEqualTo("0");
            assertThat(wallet.balance("1001").availablePoints()).isEqualTo("8.498022");
        }
    }

    @Test void repeatedLookupFailuresNeedReviewAndNeverSettleFromAnEstimate() throws Exception {
        try(var db=PgFixture.open(dir)) {
            var wallet=new PlatformWallet(db);
            seed(wallet,"10");
            var store=tasks(db,wallet);
            var price=quote(FAST,base);
            var task=queued(store,price);
            var exchange=mock(VideoExchange.class);
            when(exchange.singleLookup("channel")).thenReturn(true);
            when(exchange.query(eq(origin),eq("lookup"),eq(List.of(task.upstream()))))
                    .thenReturn(new VideoExchange.Reply(404,0,""))
                    .thenReturn(new VideoExchange.Reply(404,0,""))
                    .thenReturn(new VideoExchange.Reply(404,0,""))
                    .thenReturn(new VideoExchange.Reply(200,0,SeedanceProtocol.JSON.writeValueAsString(
                            Map.of("id",task.upstream(),"status","succeeded"))))
                    .thenReturn(new VideoExchange.Reply(200,0,SeedanceProtocol.JSON.writeValueAsString(
                            Map.of("id",task.upstream(),"status","succeeded","usage",Map.of("completion_tokens",40594)))));
            try (var lookup=new VideoLookup(store,exchange,mock(com.xa.mass.worker.javase.ManagedBuiltInChatHost.class))) {
                lookup.tick();
                lookup.tick();
                assertThat(store.get(task.id()).billing()).isEqualTo("reserved");
                lookup.tick();
                var review=store.get(task.id());
                assertThat(review.review()).isEqualTo("lookup_missing");
                assertThat(review.checked()).isNull();
                var noMeter=lookup.recheck(review);
                assertThat(noMeter.review()).isEqualTo("missing_usage");
                assertThat(noMeter.state()).isEqualTo("succeeded");
                assertThat(noMeter.checked()).isNotNull();
                assertThat(wallet.balance("1001").heldPoints()).isEqualTo(price.reservedPoints());
                var finalReceipt=lookup.recheck(noMeter);
                assertThat(finalReceipt.receipt().debitedPoints()).isEqualTo("1.501978");
                assertThat(wallet.balance("1001").heldPoints()).isEqualTo("0");
                assertThat(wallet.balance("1001").availablePoints()).isEqualTo("8.498022");
                verify(exchange,times(5)).query(any(),eq("lookup"),any());
            }
        }
    }

    @Test void aLateMeterUsesTheOriginalCompletionDayAndTheActualPostingDay() throws Exception {
        try(var db=PgFixture.open(dir);var admin=PgFixture.maintenance(dir);var sql=admin.createStatement()) {
            new PlatformWallet(db,java.util.Optional.of(new PlatformWallet.InitialZone(ZoneId.of("UTC"))));
            sql.execute("UPDATE platform.credit_calendar SET started=started-interval '5 days',first_day=first_day-5");
            var wallet=new PlatformWallet(db);
            seed(wallet,"10");
            sql.execute("""
                    INSERT INTO llm.personal_keys(id,user_id,credential_hash,name,revision,created_at)
                        VALUES ('key-1001','1001',repeat('a',64),'A',1,'2026-01-01T00:00:00Z');
                    INSERT INTO llm.key_spend(key_id,user_id,tracking_since) VALUES ('key-1001','1001',0)
                    """);
            var store=tasks(db,wallet);
            var task=queued(store,quote(FAST,base));
            var finished=java.time.LocalDate.now(ZoneId.of("UTC")).minusDays(2);
            var moment=finished.atTime(20,0).atZone(ZoneId.of("UTC")).toEpochSecond();
            var unconfirmed=store.advance(task,new SeedanceProtocol.Status("succeeded",moment-90,moment,
                    Map.of("resolution","480p"),null,null,null,Map.of()));
            assertThat(unconfirmed.billing()).isEqualTo("review");
            var paid=store.advance(unconfirmed,result("succeeded",40594L));
            assertThat(paid.finished()).isEqualTo(moment*1000L);
            var posted=paid.receipt().postingDay();
            assertThat(posted).isAfter(finished);
            try(var rs=sql.executeQuery("SELECT reporting_day FROM llm.key_spend WHERE key_id='key-1001'")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getObject(1,java.time.LocalDate.class)).isEqualTo(finished.plusDays(1));
            }
            var reports=new WalletReconciliation(db,wallet);
            var old=reports.statement("1001",finished,finished).account().amounts();
            assertThat(old.postedOutsidePoints()).isEqualTo("1.501978");
            assertThat(old.outgoingPoints()).isEqualTo("0");
            var booked=reports.statement("1001",posted,posted).account().amounts();
            assertThat(booked.finishedOutsidePoints()).isEqualTo("1.501978");
            assertThat(booked.outgoingPoints()).isEqualTo("1.501978");
            assertThat(reports.receipts("admin","1001",finished,"finished",null,50).rows())
                    .extracting(WalletReconciliation.Receipt::id).containsExactly(task.id());
            assertThat(reports.receipts("admin","1001",posted,"video",null,50).rows())
                    .extracting(WalletReconciliation.Receipt::id).containsExactly(task.id());
            var full=reports.statement("1001",finished,posted).account().amounts();
            assertThat(full.postedOutsidePoints()).isEqualTo("0");
            assertThat(full.finishedOutsidePoints()).isEqualTo("0");
            assertThat(full.discrepancyDays()).isZero();
        }
    }

    @Test void aLateDatabaseFailureRollsBackTheHoldDebitKeyAndBusinessOutcome() throws Exception {
        try (var db=PgFixture.open(dir)) {
            var wallet=new PlatformWallet(db);
            seed(wallet,"2");
            var store=tasks(db,wallet);
            var price=quote(FAST,base);
            var task=queued(store,price);
            // A still-valid Key without its expected meter forces a failure at the last write.
            db.inTransaction(c->{
                c.createStatement().execute("""
                    INSERT INTO llm.personal_keys(id,user_id,credential_hash,name,revision,created_at)
                        VALUES ('key-1001','1001',repeat('a',64),'A',1,'2026-01-01T00:00:00Z')
                    """);
                return null;
            });
            assertThatThrownBy(()->store.advance(task,result("succeeded",80000L))).isInstanceOf(Failure.class);
            assertThat(store.get(task.id()).state()).isEqualTo("queued");
            assertThat(store.get(task.id()).receipt()).isNull();
            assertThat(wallet.balance("1001").settledPoints()).isEqualTo("2");
            assertThat(wallet.balance("1001").heldPoints()).isEqualTo(price.reservedPoints());
            db.inTransaction(c->{
                c.createStatement().execute("DELETE FROM llm.personal_keys WHERE id='key-1001'");
                return null;
            });
            var paid=store.advance(task,result("succeeded",80000L));
            assertThat(paid.receipt().debitedPoints()).isEqualTo("2.96");
            assertThat(wallet.balance("1001").heldPoints()).isEqualTo("0");
            assertThat(wallet.balance("1001").availablePoints()).isEqualTo("-0.96");
            assertThat(wallet.admission("1001")).isEqualTo(PlatformWallet.Admission.INSUFFICIENT);
            assertThatThrownBy(()->begin(store,price,null)).isInstanceOfSatisfying(Failure.class,
                    f->assertThat(f.status).isEqualTo(402));
            try(var c=db.connection();var q=c.createStatement()) {
                assertThat(UsageDatabase.number(q,"SELECT count(*) FROM llm.key_spend")).isZero();
                assertThat(UsageDatabase.number(q,"SELECT count(*) FROM llm.video_receipts")).isOne();
            }
            var day=paid.receipt().postingDay();
            var report=new WalletReconciliation(db,wallet);
            assertThat(report.statement("1001",day,day).account().amounts().discrepancyDays()).isZero();
            try(var admin=PgFixture.maintenance(dir);var q=admin.createStatement()) {
                q.execute("DELETE FROM llm.video_receipts");
            }
            var divergence=report.statement("1001",day,day).account().amounts();
            assertThat(divergence.discrepancyDays()).isOne();
            assertThat(divergence.outgoingDifferencePoints()).isEqualTo("2.96");
        }
    }

    @Test void uncertainAndMissingMetersStayHeldUntilVerifiedOrAudited() throws Exception {
        try(var db=PgFixture.open(dir)){
            var wallet=new PlatformWallet(db);
            seed(wallet,"20");
            var store=tasks(db,wallet);
            var price=quote(FAST,base);
            var uncertain=store.submitted(begin(store,price,null),origin,null,"video_submission_unknown");
            var missing=store.advance(queued(store,price),result("succeeded",null));
            assertThat(missing.billing()).isEqualTo("review");
            assertThat(missing.state()).isEqualTo("succeeded");
            assertThat(store.restore()).hasSize(2);
            assertThat(wallet.balance("1001").settledPoints()).isEqualTo("20");
            var waiver=new VideoTaskStore.Waiver(UUID.randomUUID(),"1000","checked original");
            assertThatThrownBy(()->store.waive(uncertain,waiver)).isInstanceOf(Failure.class);
            var waived=store.waive(store.checked(uncertain),waiver);
            assertThat(waived.state()).isEqualTo("uncertain");
            assertThat(waived.receipt().status()).isEqualTo("waived");
            assertThat(store.waive(waived,waiver).receipt()).isEqualTo(waived.receipt());
            assertThat(store.restore()).hasSize(1);
            var charged=store.advance(missing,result("succeeded",40594L));
            assertThat(charged.receipt().debitedPoints()).isEqualTo("1.501978");
            var refused=store.submitted(begin(store,price,null),null,null,"video_not_dispatched");
            assertThat(refused.billing()).isEqualTo("released");
            assertThat(store.advance(queued(store,price),result("failed",null)).billing()).isEqualTo("released");
            var unmetered=store.advance(queued(store,price),result("succeeded",null));
            var decision=new VideoTaskStore.Waiver(UUID.randomUUID(),"1000","no upstream meter");
            store.waive(store.checked(unmetered),decision);
            var late=store.advance(unmetered,result("succeeded",40594L));
            assertThat(late.late()).isTrue();
            assertThat(late.billing()).isEqualTo("waived");
            assertThat(wallet.balance("1001").availablePoints()).isEqualTo("18.498022");
            assertThat(wallet.balance("1001").heldPoints()).isEqualTo("0");
        }
    }
}
