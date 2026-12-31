package com.xa.mass.worker.javase;

import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;

/** One live Key, shared across policy revisions. No I/O or historical queries under this monitor. */
public final class KeySpend {
    public record KeySpendView(String trackingSince, String reportingDay, String reportingZone, String dailyPoints,
                       String totalPoints, String reservedPoints, int activeCalls, String lastUsedAt, boolean available) {}

    private final Clock clock;
    private final long since;
    private BigDecimal total, daily;
    private BigDecimal held=BigDecimal.ZERO;
    private LocalDate day;
    private int active;
    private Instant lastUsed;
    private long revision;
    private BigDecimal dailyLimit, totalLimit;

    KeySpend(Clock clock, long since) {
        this(clock, since, BigDecimal.ZERO, null, BigDecimal.ZERO);
    }
    KeySpend(Clock clock, long since, BigDecimal total, LocalDate day, BigDecimal daily) {
        this.clock = clock;
        this.since = since;
        this.total = total;
        this.day = day;
        this.daily = daily;
    }
    static KeySpend unknown(Clock clock) { return new KeySpend(clock, 0, null, null, null); }
    static BigDecimal units(String points) { return points == null ? null : new BigDecimal(points).movePointRight(16); }
    static String points(BigDecimal units) { return units.movePointLeft(16).stripTrailingZeros().toPlainString(); }

    private BigDecimal on(LocalDate today) {
        return day == null || day.isBefore(today) ? BigDecimal.ZERO : daily;
    }
    synchronized KeySpendView view() {
        var today = LocalDate.now(clock);
        return new KeySpendView(total == null ? null : Instant.ofEpochMilli(since).toString(),today.toString(),
                clock.getZone().getId(),total == null ? null : points(on(today)),total == null ? null : points(total),points(held),
                active,lastUsed == null ? null : lastUsed.toString(),total != null);
    }
    void acquire(Consumption.PersonalKey key, boolean paid, Runnable reserve) {
        if (key.maxConcurrency()!=null && active>=key.maxConcurrency()) throw new Failure(429,"key_concurrency_exceeded");
        Instant now = clock.instant();
        if (paid) {
            if (total == null) throw new Failure(503,"key_spend_unavailable");
            if (revision != key.revision()) {
                dailyLimit = units(key.dailyLimitPoints());
                totalLimit = units(key.totalLimitPoints());
                revision = key.revision();
            }
            if (totalLimit != null && occupied(total).compareTo(totalLimit)>=0) throw new Failure(402,"key_total_limit_reached");
            if (dailyLimit != null && occupied(on(LocalDate.ofInstant(now,clock.getZone()))).compareTo(dailyLimit)>=0)
                throw new Failure(402,"key_daily_limit_reached");
        }
        reserve.run();
        active++;
        lastUsed = now;
    }
    private BigDecimal occupied(BigDecimal spend) { return held.signum()==0?spend:spend.add(held); }
    synchronized void hold(BigDecimal units) { held=held.add(units); }
    synchronized void resolve(BigDecimal release,BigDecimal debit,long finished) {
        if (release.signum()<0 || held.compareTo(release)<0) throw new IllegalStateException("Unmatched Key reservation");
        held=held.subtract(release);
        if (debit.signum()>0 && total!=null) debit(finished,debit);
    }
    synchronized void debit(long finished, BigDecimal amount) {
        LocalDate date = LocalDate.ofInstant(Instant.ofEpochMilli(finished),clock.getZone());
        total = total.add(amount);
        if (day == null || day.isBefore(date)) {
            day = date;
            daily = amount;
        } else if (day.equals(date)) daily = daily.add(amount);
    }
    synchronized void release() {
        if (active <= 0) throw new IllegalStateException("Unmatched personal Key release");
        active--;
    }
}
