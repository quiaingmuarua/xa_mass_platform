package com.xa.mass.server.user;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import java.time.Clock;
import org.junit.jupiter.api.Test;

class BrowserSessionsTest {
    @Test void fixedLifetimeLocalRevocationAndNoGlobalEviction() {
        var clock = mock(Clock.class);
        when(clock.millis()).thenReturn(0L);
        var sessions = new BrowserSessions(clock, 11);
        var first = sessions.issue("alice", "github", null);
        var second = sessions.issue("alice", "google", null);
        for (int i = 0; i < 9; i++) sessions.issue("alice", "github", null);
        var bob = sessions.issue("bob", "google", null);
        assertThat(sessions.lookup(first.token())).isNull();
        assertThatThrownBy(() -> sessions.issue("other", "github", null)).isInstanceOf(IllegalStateException.class);
        sessions.revoke("alice", "github");
        assertThat(sessions.lookup(second.token())).isEqualTo(second.login());
        sessions.revoke("alice", null);
        assertThat(sessions.lookup(second.token())).isNull();
        assertThat(sessions.lookup(bob.token())).isEqualTo(bob.login());
        var replacement = sessions.issue("bob", "google", bob.token());
        assertThat(sessions.lookup(bob.token())).isNull();
        when(clock.millis()).thenReturn(BrowserSessions.TTL.toMillis());
        assertThat(sessions.lookup(replacement.token())).isNull();
        sessions.issue("other", "github", null);
    }
}
