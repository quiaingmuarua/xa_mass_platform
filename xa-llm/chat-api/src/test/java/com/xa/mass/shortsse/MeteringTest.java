package com.xa.mass.shortsse;

import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

import static com.xa.mass.shortsse.Metering.*;
import static com.xa.mass.shortsse.UsagePricing.*;
import static org.assertj.core.api.Assertions.*;

class MeteringTest {
    private final AtomicLong clock = new AtomicLong();
    private final Metering meters = new Metering(clock::get);
    private final Route sse = new Route("model","channel",true);
    private static final String MISSING = "missing_final_usage";

    private void miss(Route route) {
        meters.missing(route,MISSING,new ProviderAffinity.Provider("lab","a"),20261224);
    }

    @Test void windowSlidesAcrossSparseFailuresAndAHealthyCompletionResetsTheStreak() {
        for(int i=0;i<20;i++){
            miss(sse);
            meters.requireOpen(sse);
            clock.addAndGet(50_000_000_000L);
        }
        meters.valid(sse);
        miss(sse);
        clock.addAndGet(WINDOW);
        for(int i=0;i<4;i++) miss(sse);
        meters.requireOpen(sse);
        meters.valid(sse);
        for(int i=0;i<4;i++) miss(sse);
        assertThat(meters.health().routes().getFirst().consecutive()).isEqualTo(4);
        meters.requireOpen(sse);
        meters.missing(sse,"missing_cache_read_price",null,1L);
        assertThat(meters.health().routes().getFirst().reasons())
                .containsEntry(MISSING,4).containsEntry("missing_cache_read_price",1);
        assertThatThrownBy(()->meters.requireOpen(sse)).isInstanceOf(Paused.class);
    }

    @Test void fixedDeadlineSeparatesModesAndSurvivesInFlightSuccessLateFailureAndDiagnosticEviction() {
        for(int i=0;i<5;i++) miss(sse);
        for(var route:List.of(new Route("model","channel",false),new Route("other","channel",true),
                new Route("model","another",true))) meters.requireOpen(route);
        clock.addAndGet(22_000_000_000L);
        meters.valid(sse);
        for(int i=0;i<8;i++) miss(sse);
        assertThatThrownBy(()->meters.requireOpen(sse)).isInstanceOfSatisfying(Paused.class,
                e->assertThat(e.seconds).isEqualTo(38));
        var row=meters.health().routes().getFirst();
        assertThat(row.host()).isEqualTo("lab");
        assertThat(row.instance()).isEqualTo("a");
        assertThat(row.remainingMs()).isEqualTo(38_000);
        for(int i=0;i<300;i++){
            var route=new Route("m"+i,"p",false);
            miss(route);
            meters.valid(route);
        }
        assertThat(meters.health().truncated()).isTrue();
        assertThat(meters.health().routes()).hasSize(20);
        assertThat(meters.health().total()).isEqualTo(257);
        assertThat(meters.health().paused()).isOne();
        clock.set(PAUSE-1);
        assertThatThrownBy(()->meters.requireOpen(sse)).isInstanceOfSatisfying(Paused.class,
                e->assertThat(e.seconds).isOne());
        clock.incrementAndGet();
        meters.requireOpen(sse);
        assertThat(meters.health().paused()).isZero();
        clock.addAndGet(600_000_000_000L);
        assertThat(meters.health().total()).isZero();
    }

    @Test void concurrentCompletionsLeaveOnePauseAndThenARecentDiagnostic() throws Exception {
        try(var pool=Executors.newFixedThreadPool(5)){
            var calls=java.util.stream.IntStream.range(0,50).mapToObj(i->pool.submit(()->miss(sse))).toList();
            for(var f:calls) f.get();
        }
        assertThat(meters.health().paused()).isOne();
        assertThat(meters.health().routes().getFirst().consecutive()).isEqualTo(5);
        clock.set(PAUSE);
        meters.requireOpen(sse);
        assertThat(meters.health().routes().getFirst().status()).isEqualTo("resumed");
        miss(sse);
        assertThat(meters.health().routes().getFirst().consecutive()).isOne();
    }

    @Test void missingAndZeroAreDifferentAndArithmeticFailureHasItsOwnCause() {
        var price=new Price(2,new Rates("1","5",null,null));
        var completed=CallObserver.Outcome.completed;
        assertThat(value(completed,new CallObserver.Tokens(null,null,5L,5L),price).reason())
                .isEqualTo("missing_input_tokens");
        assertThat(value(completed,new CallObserver.Tokens(1L,null,5L,5L),price).reason())
                .isEqualTo("missing_output_tokens");
        assertThat(value(completed,new CallObserver.Tokens(1L,0L,5L,5L),price).reason())
                .isEqualTo("missing_cache_read_price");
        assertThat(value(completed,new CallObserver.Tokens(1L,0L,0L,5L),price).reason())
                .isEqualTo("missing_cache_write_price");
        assertThat(value(completed,new CallObserver.Tokens(1L,0L,0L,0L),price).status()).isEqualTo(Status.priced);
        assertThat(value(completed,new CallObserver.Tokens(1L,0L,null,null),price).status()).isEqualTo(Status.estimated);
        assertThat(value(completed,new CallObserver.Tokens(Long.MAX_VALUE,0L,null,null),price).reason())
                .isEqualTo("amount_overflow");
        var call=UsageStoreTest.item("test","1001",1,1,"key",false,null).call();
        var decision=decision(call,price,SettlementTest.PAID,true);
        assertThat(decision.standard().reason()).isEqualTo(MISSING);
        assertThat(decision.debit()).isZero();
    }
}
