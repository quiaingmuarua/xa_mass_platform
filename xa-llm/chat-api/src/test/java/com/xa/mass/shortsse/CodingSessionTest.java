package com.xa.mass.shortsse;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;
import static org.assertj.core.api.Assertions.*;

class CodingSessionTest {
    private static ChatResources.Model model(String id, List<String> sources) {
        return ChatResources.declare(id, List.of(new ChatResources.Declaration(id, null, false, sources)),
                32, 64, 60000).models().getFirst();
    }
    private static MockHttpServletRequest session(String id) {
        var request = new MockHttpServletRequest();
        request.addHeader("X-XA-Session-Id", id);
        return request;
    }

    @Test void firstDeliveryWinsOnlyForThatCallerModelAndClient() throws Exception {
        var cache = new SourcePreferences(System::nanoTime);
        var model = model("x", List.of("a", "b"));
        var request = session("id");
        var first = cache.select(model, "me", request);
        var second = cache.select(model, "me", request);
        assertThat(second.preferred()).isNull();
        try (var writers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var gate = new java.util.concurrent.CyclicBarrier(2);
            var left = writers.submit(() -> { gate.await(); first.delivered("a"); return true; });
            var right = writers.submit(() -> { gate.await(); second.delivered("b"); return true; });
            left.get();
            right.get();
        }
        var winner = cache.select(model, "me", request);
        assertThat(winner.preferred()).isIn("a", "b");
        var other = "a".equals(winner.preferred()) ? "b" : "a";
        assertThat(winner.classification(other)).isEqualTo("borrowed");
        winner.delivered(other);
        assertThat(cache.select(model, "me", request).preferred()).isEqualTo(winner.preferred());
        assertThat(cache.select(model, "you", request).preferred()).isNull();
        assertThat(cache.select(model("y", model.sources()), "me", request).preferred()).isNull();
        assertThat(cache.select(model, "me", new MockHttpServletRequest()).classification("a")).isEqualTo("independent");
        request.addHeader("User-Agent", "claude-cli/2.1");
        assertThat(cache.select(model, "me", request).classification("b")).isEqualTo("independent");
        request.addHeader("x-claude-code-session-id", "id");
        assertThat(cache.select(model, "me", request).preferred()).isNull();
        request.addHeader("x-claude-code-session-id", "other");
        assertThatThrownBy(() -> cache.select(model, "me", request)).isInstanceOf(ResponseStatusException.class);
        assertThat(model("x", List.of()).allows("me")).isFalse();
        assertThatThrownBy(() -> model("x", List.of("a", "a"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> model("x", List.of("https://host"))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void staleWriterCannotReattachAfterIdleExpiryOrCapacityEviction() {
        var clock = new AtomicLong();
        var cache = new SourcePreferences(clock::get);
        var model = model("x", List.of("a", "b"));
        var old = cache.select(model, "me", session("old"));
        for (int i = 0; i < 12000; i++) cache.select(model, "me", session("s" + i)).delivered("a");
        assertThat(cache.size()).isEqualTo(4096);
        var recent = cache.select(model, "me", session("old"));
        old.delivered("b");
        assertThat(cache.select(model, "me", session("old")).preferred()).isNull();
        clock.addAndGet(TimeUnit.MINUTES.toNanos(30));
        cache.select(model, "me", session("old")).delivered("a");
        recent.delivered("b");
        assertThat(cache.select(model, "me", session("old")).preferred()).isEqualTo("a");
        assertThat(cache.size()).isEqualTo(1);
    }

    private static MockHttpServletRequest body(int length, int actual) {
        var request = new MockHttpServletRequest() {
            @Override public long getContentLengthLong() { return length; }
        };
        request.setContent(new byte[actual]);
        return request;
    }

    @Test void pendingBytesAreChargedOnceThroughHandoffOrTermination() throws Exception {
        var inputs = new MessageInputs(16000, 20000);
        try (var sessions = new ShortSseSessions(); var owner = inputs.new Admission()) {
            var session = sessions.prepare(UUID.randomUUID(), "owner", "task");
            assertThat(owner.read(body(-1, 12000))).hasSize(12000);
            sessions.register(session, () -> owner.transfer(Map.of()), null);
            assertThat(inputs.used()).isEqualTo(12000);
            for (int declared : List.of(9000, -1)) {
                try (var another = inputs.new Admission()) {
                    assertThatThrownBy(() -> another.read(body(declared, 9000)))
                            .isInstanceOfSatisfying(ResponseStatusException.class,
                                    e -> assertThat(e.getStatusCode().value()).isEqualTo(429));
                }
                assertThat(inputs.used()).isEqualTo(12000);
            }
            session.failed("deadline");
            session.writerExited();
            assertThat(inputs.used()).isZero();
        }
        for (int declared : List.of(16001, -1, 15999)) {
            try (var bad = inputs.new Admission()) {
                assertThatThrownBy(() -> bad.read(body(declared, declared == 15999 ? 1 : 16001)))
                        .isInstanceOfSatisfying(ResponseStatusException.class,
                                e -> assertThat(e.getStatusCode().value()).isEqualTo(declared == 15999 ? 400 : 413));
            }
            assertThat(inputs.used()).isZero();
        }
        try (var body = inputs.new Admission()) {
            assertThat(body.read(body(16000, 16000))).hasSize(16000);
            try (var wire = body.transfer(Map.of("private", true))) {
                assertThat(inputs.used()).isEqualTo(16000);
                assertThat(wire.fields()).containsKey("private");
            }
            assertThat(inputs.used()).isZero();
        }
    }
}
