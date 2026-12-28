package com.xa.mass.worker.javase;

import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;

/** One live Key, shared across policy revisions. No I/O or historical queries under this monitor. */
public final class KeySpend {
    public record KeySpendView(String trackingSince, String reportingDay, String reportingZone, String dailyUsd,
                       String totalUsd, int activeCalls, String lastUsedAt, boolean available) {}

    private final Clock clock;
    private final long since;
    private BigDecimal total, daily;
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
    static BigDecimal units(String usd) { return usd == null ? null : new BigDecimal(usd).movePointRight(16); }
    static String usd(BigDecimal units) { return units.movePointLeft(16).stripTrailingZeros().toPlainString(); }

    private BigDecimal on(LocalDate today) {
        return day == null || day.isBefore(today) ? BigDecimal.ZERO : daily;
    }
    synchronized KeySpendView view() {
        var today = LocalDate.now(clock);
        return new KeySpendView(total == null ? null : Instant.ofEpochMilli(since).toString(),today.toString(),
                clock.getZone().getId(),total == null ? null : usd(on(today)),total == null ? null : usd(total),
                active,lastUsed == null ? null : lastUsed.toString(),total != null);
    }
    void acquire(Consumption.PersonalKey key, boolean paid, Runnable reserve) {
        if (key.maxConcurrency()!=null && active>=key.maxConcurrency()) throw new Failure(429,"key_concurrency_exceeded");
        Instant now = clock.instant();
        if (paid) {
            if (total == null) throw new Failure(503,"settlement_unavailable");
            if (revision != key.revision()) {
                dailyLimit = units(key.dailyLimitUsd());
                totalLimit = units(key.totalLimitUsd());
                revision = key.revision();
            }
            if (totalLimit != null && total.compareTo(totalLimit)>=0) throw new Failure(402,"key_total_limit_reached");
            if (dailyLimit != null && on(LocalDate.ofInstant(now,clock.getZone())).compareTo(dailyLimit)>=0)
                throw new Failure(402,"key_daily_limit_reached");
        }
        reserve.run();
        active++;
        lastUsed = now;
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
