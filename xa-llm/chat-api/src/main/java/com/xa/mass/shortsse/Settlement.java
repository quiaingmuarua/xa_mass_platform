package com.xa.mass.shortsse;

import com.xa.mass.server.credits.PlatformWallet;
import com.xa.mass.worker.javase.Consumption.Terms;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import com.xa.mass.shortsse.Metering.Route;

/** Application admission is local. Seats are per user, independent of keys and group changes. */
final class Settlement {
    static final Set<String> UNAVAILABLE=Set.of("wallet_reconciling","key_spend_unavailable","runtime_not_admitting",
            "usage_disabled","writer_unavailable","settlement_capacity","writer_queue_capacity",
            "settlement_overdue","settlement_unconfirmed");
    static final Set<String> REASONS=Set.of("settlement_unavailable","user_concurrency_exceeded",
            "insufficient_credits","model_price_unavailable","metering_unavailable",
            "key_daily_limit_reached","key_total_limit_reached","key_concurrency_exceeded");
    static String publicReason(String reason) {
        if (reason==null || !UNAVAILABLE.contains(reason)) return reason;
        return switch (reason) {
            case "wallet_reconciling","key_spend_unavailable","usage_disabled" -> reason;
            default -> "settlement_unavailable";
        };
    }

    private final UsageStore store;
    private final PlatformWallet accounts;
    private final ConcurrentHashMap<String,User> users=new ConcurrentHashMap<>();
    final Metering metering = new Metering(System::nanoTime);
    private static final class User { volatile int active; }

    Settlement(UsageStore store, PlatformWallet accounts) {
        this.store=store;
        this.accounts=accounts;
    }

    int active(String id) { var user=users.get(id); return user==null ? 0 : user.active; }

    /** Video occupies the same user slots for submission only. No price, wallet ticket or chat Usage. */
    Runnable reserveVideo(String user, Terms terms) {
        var state = users.computeIfAbsent(user, k -> new User());
        synchronized (state) {
            if (state.active >= terms.userConcurrency()) throw new Failure(429, "user_concurrency_exceeded");
            state.active++;
        }
        return () -> { synchronized (state) { state.active--; } };
    }

    Ticket admit(String user, String model, String channel, boolean streaming, UsagePricing.Price price, Terms terms) {
        boolean paid=terms.multiplierUnits()!=0 && !UsagePricing.free(price);
        if (paid && price.rates()==null) throw new Failure(503,"model_price_unavailable");
        var state=users.computeIfAbsent(user,k->new User());
        var route=new Route(model,channel,streaming);
        synchronized (state) {
            if (state.active>=terms.userConcurrency()) throw new Failure(429,"user_concurrency_exceeded");
            if (paid) {
                metering.requireOpen(route);
                switch (accounts.admission(user)) {
                    case RECONCILING -> throw new Failure(503,"wallet_reconciling");
                    case RUNTIME_NOT_ADMITTING -> throw new Failure(503,"runtime_not_admitting");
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
        synchronized CallObserver.Finished complete(String id, CallObserver.Finished call, UsagePricing.Price price, Terms terms,
                                   boolean finalOutput, com.xa.mass.worker.javase.Consumption.Selection key) {
            if (finished) return null;
            finished=true;
            try {
                if (!owner.equals(call.userId())) throw new IllegalStateException("Mismatched charge owner");
                var decision=UsagePricing.decision(call,price,terms,true,finalOutput);
                if (paid) {
                    if (decision.debit().signum()>0) {
                        accounts.pending(owner,decision.debit());
                        if (key != null) key.debit(call.finishedAt(),decision.debit());
                    }
                    if (decision.status().equals("unbillable")) {
                        call = call.unbillable(decision.standard().reason());
                        metering.missing(route,call.reason(),call.provider(),price.revision());
                    } else if (decision.status().equals("charged") || decision.status().equals("free")) {
                        metering.valid(route);
                    }
                }
                store.complete(new UsageStore.Item(id,call,price,terms,decision,paid));
                return call;
            } catch (RuntimeException failure) {
                if (paid) store.halt();
                throw failure;
            } finally {
                synchronized (state) { state.active--; }
            }
        }
    }
}
