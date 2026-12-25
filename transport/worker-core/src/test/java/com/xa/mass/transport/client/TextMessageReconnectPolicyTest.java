package com.xa.mass.transport.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import java.time.Duration;

class TextMessageReconnectPolicyTest {

    @Test
    void defaultsBoundOneEndpointRun() {
        TextMessageReconnectPolicy policy =
                TextMessageReconnectPolicy.defaults();

        assertEquals(20, policy.maxUnstableAttempts());
        assertEquals(500, policy.reconnectDelayMillis(1));
        assertEquals(500, policy.reconnectDelayMillis(19));
        assertEquals(
                Duration.ofMillis(500),
                policy.reconnectInterval()
        );
        assertEquals(
                Duration.ofSeconds(10),
                policy.stableConnectionDuration()
        );
    }

    @Test
    void steppedDelayOnlyAppliesBeforeExhaustion() {
        Duration base = Duration.ofMillis(250);
        Duration stable = Duration.ofSeconds(10);
        var policy = TextMessageReconnectPolicy.stepped(6, 2, base, stable);
        assertEquals(250, policy.reconnectDelayMillis(2));
        assertEquals(500, policy.reconnectDelayMillis(3));
        assertEquals(750, policy.reconnectDelayMillis(5));
        assertThrows(IllegalArgumentException.class, () -> policy.reconnectDelayMillis(0));
        assertThrows(IllegalArgumentException.class, () -> policy.reconnectDelayMillis(6));
        assertThrows(IllegalArgumentException.class, () -> TextMessageReconnectPolicy.stepped(6, 0, base, stable));
        assertThrows(ArithmeticException.class, () ->
                TextMessageReconnectPolicy.stepped(6, 2, Duration.ofMillis(Long.MAX_VALUE), stable));
    }
}
