package com.xa.mass.transport.client;

import java.time.Duration;
import java.util.Objects;

/**
 * Bounded reconnect attempts for one text-message endpoint.
 */
public final class TextMessageReconnectPolicy {

    private static final TextMessageReconnectPolicy DEFAULT = of(
            20,
            Duration.ofMillis(500),
            Duration.ofSeconds(10)
    );

    private final int maxUnstableAttempts;
    private final int attemptsPerStep;
    private final Duration reconnectInterval;
    private final Duration stableConnectionDuration;

    private TextMessageReconnectPolicy(
            int maxUnstableAttempts,
            int attemptsPerStep,
            Duration reconnectInterval,
            Duration stableConnectionDuration
    ) {
        if (maxUnstableAttempts <= 0) {
            throw new IllegalArgumentException(
                    "maxUnstableAttempts must be positive"
            );
        }
        if (attemptsPerStep <= 0) {
            throw new IllegalArgumentException("attemptsPerStep must be positive");
        }
        this.maxUnstableAttempts = maxUnstableAttempts;
        this.attemptsPerStep = attemptsPerStep;
        this.reconnectInterval = requirePositive(
                reconnectInterval,
                "reconnectInterval"
        );
        this.stableConnectionDuration = requirePositive(
                stableConnectionDuration,
                "stableConnectionDuration"
        );
        // Check the longest wait at configuration time, before any disconnect.
        if (maxUnstableAttempts > 1) reconnectDelayMillis(maxUnstableAttempts - 1);
    }

    public static TextMessageReconnectPolicy of(
            int maxUnstableAttempts,
            Duration reconnectInterval,
            Duration stableConnectionDuration
    ) {
        return new TextMessageReconnectPolicy(
                maxUnstableAttempts,
                maxUnstableAttempts,
                reconnectInterval,
                stableConnectionDuration
        );
    }

    /** Increase the delay by one base interval after each group of failures. */
    public static TextMessageReconnectPolicy stepped(
            int maxUnstableAttempts,
            int attemptsPerStep,
            Duration reconnectInterval,
            Duration stableConnectionDuration
    ) {
        return new TextMessageReconnectPolicy(
                maxUnstableAttempts, attemptsPerStep, reconnectInterval, stableConnectionDuration
        );
    }

    public static TextMessageReconnectPolicy defaults() {
        return DEFAULT;
    }

    public int maxUnstableAttempts() {
        return maxUnstableAttempts;
    }

    /** Base interval, also the fixed delay for policies created with of(). */
    public Duration reconnectInterval() {
        return reconnectInterval;
    }

    /** Delay after a one-based failure count while the endpoint still has attempts left. */
    public long reconnectDelayMillis(int failures) {
        if (failures < 1 || failures >= maxUnstableAttempts) {
            throw new IllegalArgumentException("No retry at this failure count");
        }
        return Math.multiplyExact(reconnectInterval.toMillis(), 1L + (failures - 1) / attemptsPerStep);
    }

    public Duration stableConnectionDuration() {
        return stableConnectionDuration;
    }

    private static Duration requirePositive(Duration value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isZero() || value.isNegative() || value.toMillis() <= 0) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return value;
    }
}
