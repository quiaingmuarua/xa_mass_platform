package com.xa.mass.shortsse;

import com.xa.mass.workermatching.buckets.TupleBuckets.Dimension;
import com.xa.mass.workermatching.buckets.TupleBuckets.Source;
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
    private static final ProviderAffinity.Provider A = new ProviderAffinity.Provider("host-a", "p");
    private static final ProviderAffinity.Provider B = new ProviderAffinity.Provider("host-b", "p");

    private static ChatResources.Model model(String id) {
        return ChatResources.declare(id, List.of(new ChatResources.Declaration(id, null, false, null)),
                32, 64, 60000).models().getFirst();
    }
    @Test void onlyTheCompleteWorkerDeclarationEnablesAffinity() {
        var model = new Dimension("model", Source.WORKER, "chat.models", true, true);
        var host = new Dimension("host", Source.WORKER, "llm.hostKey", true);
        var provider = new Dimension("provider", Source.WORKER, "llm.providerId", true);
        assertThat(ChatScenarioConfiguration.providerAffinity(List.of(model))).isFalse();
        assertThat(ChatScenarioConfiguration.providerAffinity(List.of(model, provider, host))).isTrue();
        for (var dims : List.of(List.of(model, host), List.of(model, provider),
                List.of(model, host, new Dimension("provider", Source.WORKER, "wrong", true)),
                List.of(model, host, new Dimension("provider", Source.WORKER, "llm.providerId", false)),
                List.of(model, host, new Dimension("provider", Source.WORKER, "llm.providerId", true, true)),
                List.of(model, host, new Dimension("provider", Source.PLATFORM, "llm.providerId", true))))
            assertThatThrownBy(() -> ChatScenarioConfiguration.providerAffinity(dims))
                    .isInstanceOf(IllegalArgumentException.class);
    }

    private static MockHttpServletRequest session(String id) {
        var request = new MockHttpServletRequest();
        request.addHeader("X-XA-Session-Id", id);
        return request;
    }

    @Test void firstDeliveryWinsOnlyForThatCallerModelAndClient() throws Exception {
        var cache = new ProviderAffinity(true, System::nanoTime);
        var model = model("x");
        var request = session("id");
        var first = cache.select(model, "me", request);
        var second = cache.select(model, "me", request);
        assertThat(second.preferred()).isNull();
        try (var writers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var gate = new java.util.concurrent.CyclicBarrier(2);
            var left = writers.submit(() -> { gate.await(); first.delivered(A); return true; });
            var right = writers.submit(() -> { gate.await(); second.delivered(B); return true; });
            left.get();
            right.get();
        }
        var winner = cache.select(model, "me", request);
        assertThat(winner.preferred()).isIn(A, B);
        var other = A.equals(winner.preferred()) ? B : A;
        assertThat(winner.classification(other)).isEqualTo("borrowed");
        winner.delivered(other);
        assertThat(cache.select(model, "me", request).preferred()).isEqualTo(winner.preferred());
        assertThat(cache.select(model, "you", request).preferred()).isNull();
        assertThat(cache.select(model("y"), "me", request).preferred()).isNull();
        assertThat(cache.select(model, "me", new MockHttpServletRequest()).classification(A)).isEqualTo("independent");
        request.addHeader("User-Agent", "claude-cli/2.1");
        assertThat(cache.select(model, "me", request).classification(B)).isEqualTo("independent");
        request.addHeader("x-claude-code-session-id", "id");
        assertThat(cache.select(model, "me", request).preferred()).isNull();
        request.addHeader("x-claude-code-session-id", "other");
        assertThatThrownBy(() -> cache.select(model, "me", request)).isInstanceOf(ResponseStatusException.class);
        var openCode = session("id");
        openCode.addHeader("User-Agent", "opencode/1");
        openCode.addHeader("x-opencode-session", "id");
        assertThat(cache.select(model, "me", openCode).preferred()).isNull();
        assertThat(model.selector(winner.preferred()).input()).isEqualTo(Map.of("model", List.of("x"), "$order",
                Map.of("random", true, "preferred", Map.of("host", winner.preferred().hostKey(), "provider", "p"))));
    }

    @Test void statelessCallsUseTheSameWeightedQueryWithoutRememberingAnyProvider() {
        var model = model("x");
        var expected = Map.of("model", List.of("x"), "$order", Map.of("random", true));
        for (boolean enabled : List.of(true, false)) {
            var cache = new ProviderAffinity(enabled, System::nanoTime);
            for (var provider : List.of(A, B)) {
                var single = cache.select(model, "me", new MockHttpServletRequest());
                assertThat(single.classification(provider)).isEqualTo("independent");
                assertThat(model.selector(single.preferred()).input()).isEqualTo(expected);
                single.delivered(provider);
                assertThat(cache.size()).isZero();
            }
            var first = cache.select(model, "me", session("id"));
            assertThat(model.selector(first.preferred()).input()).isEqualTo(expected);
            assertThat(first.classification(A)).isEqualTo(enabled ? "initial" : "independent");
            assertThat(cache.size()).isEqualTo(enabled ? 1 : 0);
            first.delivered(A);
            var next = cache.select(model, "me", new MockHttpServletRequest());
            assertThat(next.preferred()).isNull();
            assertThat(model.selector(next.preferred()).input()).isEqualTo(expected);
        }
    }

    @Test void staleWriterCannotReattachAfterIdleExpiryOrCapacityEviction() {
        var clock = new AtomicLong();
        var cache = new ProviderAffinity(true, clock::get);
        var model = model("x");
        var old = cache.select(model, "me", session("old"));
        for (int i = 0; i < 12000; i++) cache.select(model, "me", session("s" + i)).delivered(A);
        assertThat(cache.size()).isEqualTo(4096);
        var recent = cache.select(model, "me", session("old"));
        old.delivered(B);
        assertThat(cache.select(model, "me", session("old")).preferred()).isNull();
        clock.addAndGet(TimeUnit.MINUTES.toNanos(30));
        cache.select(model, "me", session("old")).delivered(A);
        recent.delivered(B);
        assertThat(cache.select(model, "me", session("old")).preferred()).isEqualTo(A);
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
