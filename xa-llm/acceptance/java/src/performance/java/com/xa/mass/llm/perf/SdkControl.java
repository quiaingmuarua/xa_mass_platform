package com.xa.mass.llm.perf;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.http.Interceptor;
import com.anthropic.errors.*;
import com.anthropic.helpers.MessageAccumulator;
import com.anthropic.models.messages.*;
import java.time.Duration;
import static com.xa.mass.llm.perf.Data.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Low-rate SDK control only. The hook runs before the connection sends headers. */
final class SdkControl implements AutoCloseable {
    private final ThreadLocal<Attempt> current = new ThreadLocal<>();
    private final AnthropicClient sdk;
    SdkControl(Transport transport, Transport.Target target) {
        sdk = AnthropicOkHttpClient.builder()
                      .baseUrl(target.url())
                      .authToken(target.key())
                      .sslSocketFactory(transport.tls)
                      .trustManager(transport.trust)
                      .maxRetries(0)
                      .timeout(Duration.ofSeconds(76))
                      .addInterceptor(Interceptor.syncOnly((next, request, options) -> {
                          var r = current.get();
                          check(r.wire == 0, "sdk_replay");
                          var buffered = request.buffered();
                          r.input = Math.toIntExact(buffered.body().orElseThrow().contentLength());
                          r.wire = now();
                          return next.execute(buffered, options);
                      }))
                      .build();
    }

    void send(Attempt r, byte[] body) {
        current.set(r);
        r.outcome = "incomplete";
        var text = parse(new String(body, UTF_8)).getAsJsonArray("messages").get(0).getAsJsonObject();
        var request = MessageCreateParams.builder()
                              .model(r.model)
                              .maxTokens(8192)
                              .addUserMessage(str(text, "content"))
                              .putAdditionalHeader("X-XA-Probe", r.cid)
                              .build();
        try (var response = sdk.messages().withRawResponse().createStreaming(request)) {
            r.head = now();
            r.http = 200;
            r.mid = response.headers().values("x-xa-message-id").stream().findFirst().orElse(null);
            r.worker = response.headers().values("x-xa-worker-id").stream().findFirst().orElse(null);
            var acc = MessageAccumulator.create();
            try (var events = response.parse()) {
                for (var it = events.stream().iterator(); it.hasNext();) {
                    var event = it.next();
                    check(r.stop == 0, "sdk_after_stop");
                    acc.accumulate(event);
                    r.events++;
                    if (event.isContentBlockDelta()) {
                        String piece = event.asContentBlockDelta().delta().asText().text();
                        check(piece.equals(r.profile.fragment(r.cid, r.events - 3)), "sdk_delta");
                        if (r.first == 0)
                            r.first = now();
                        r.last = now();
                        r.bytes += piece.length();
                    }
                    if (event.isMessageStop())
                        r.stop = now();
                }
            }
            var msg = acc.message();
            check(msg.id().equals("msg_" + r.cid) && msg.model().asString().equals(r.model)
                            && msg.stopReason().orElseThrow().equals(StopReason.END_TURN) && r.stop > 0
                            && r.events == 7 && r.bytes == 128,
                    "sdk_response");
            r.outcome = "complete";
        } catch (AnthropicServiceException e) {
            r.http = e.statusCode();
            r.outcome = "http_" + r.http;
            r.mid = e.headers().values("x-xa-message-id").stream().findFirst().orElse(null);
            r.worker = e.headers().values("x-xa-worker-id").stream().findFirst().orElse(null);
        } finally {
            r.end = now();
            current.remove();
        }
    }

    public void close() { sdk.close(); }
}
