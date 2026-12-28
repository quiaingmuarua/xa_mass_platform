package com.xa.mass.shortsse;

import com.xa.mass.server.credits.PlatformWallet;
import com.xa.mass.worker.javase.Consumption.Terms;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/** Application admission is local. Seats are per user, independent of keys and group changes. */
final class Settlement {
    static final Set<String> REASONS=Set.of("settlement_unavailable","user_concurrency_exceeded",
            "insufficient_credits","model_price_unavailable","metering_unavailable",
            "key_daily_limit_reached","key_total_limit_reached","key_concurrency_exceeded");
    private final UsageStore store;
    private final PlatformWallet accounts;
    private final ConcurrentHashMap<String,User> users=new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Route,Cooldown> meters=new ConcurrentHashMap<>();
    private record Route(String model,String channel) {}
    private static final class Cooldown {
        private int consecutive;
        private volatile long until;
        synchronized void missingMeter() {
            if (++consecutive>=5) {
                consecutive=0;
                until=System.nanoTime()+TimeUnit.SECONDS.toNanos(60);
            }
        }
        boolean blocked() { return until!=0 && until-System.nanoTime()>0; }
    }
    private static final class User { volatile int active; }

    Settlement(UsageStore store, PlatformWallet accounts) {
        this.store=store;
        this.accounts=accounts;
    }

    int active(String id) { var user=users.get(id); return user==null ? 0 : user.active; }

    Ticket admit(String user, String model, String channel, UsagePricing.Price price, Terms terms) {
        boolean paid=terms.multiplierUnits()!=0 && !UsagePricing.free(price);
        if (paid && price.rates()==null) throw new Failure(503,"model_price_unavailable");
        var state=users.computeIfAbsent(user,k->new User());
        var route=new Route(model,channel);
        synchronized (state) {
            if (state.active>=terms.userConcurrency()) throw new Failure(429,"user_concurrency_exceeded");
            if (paid) {
                var meter=meters.get(route);
                if (meter!=null && meter.blocked()) throw new Failure(503,"metering_unavailable");
                switch (accounts.admission(user)) {
                    case UNAVAILABLE -> throw new Failure(503,"settlement_unavailable");
                    case INSUFFICIENT -> throw new Failure(402,"insufficient_credits");
                    case READY -> store.reserve();
                }
            }
            state.active++;
            return new Ticket(state,route,paid,user);
        }
    }

    final class Ticket {
        private final User state;
        private final Route route;
        private final boolean paid;
        private final String owner;
        private boolean finished;
        private Ticket(User state,Route route,boolean paid,String owner) {
            this.state=state;
            this.route=route;
            this.paid=paid;
            this.owner=owner;
        }
        void complete(String id, CallObserver.Finished call, UsagePricing.Price price, Terms terms, boolean finalOutput) {
            complete(id, call, price, terms, finalOutput, null);
        }
        synchronized void complete(String id, CallObserver.Finished call, UsagePricing.Price price, Terms terms,
                                   boolean finalOutput, com.xa.mass.worker.javase.Consumption.Selection key) {
            if (finished) return;
            finished=true;
            try {
                if (!owner.equals(call.userId())) throw new IllegalStateException("Mismatched charge owner");
                var decision=UsagePricing.decision(call,price,terms,true,finalOutput);
                if (paid) {
                    if (decision.debit().signum()>0) {
                        accounts.pending(owner,decision.debit());
                        if (key != null) key.debit(call.finishedAt(),decision.debit());
                    }
                    if (decision.status().equals("unbillable")) meters.computeIfAbsent(route,k->new Cooldown()).missingMeter();
                    else if (call.outcome()==CallObserver.Outcome.completed) meters.remove(route);
                }
                store.complete(new UsageStore.Item(id,call,price,terms,decision,paid));
            } catch (RuntimeException failure) {
                if (paid) store.halt();
                throw failure;
            } finally {
                synchronized (state) { state.active--; }
            }
        }
    }
}
