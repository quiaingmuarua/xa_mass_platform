package com.xa.mass.llm.perf;

import com.google.gson.*;
import okhttp3.*;
import javax.net.SocketFactory;
import javax.net.ssl.*;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static com.xa.mass.llm.perf.Data.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** HTTP/1.1 with one physical send. The SDK's message accumulator does not expose SSE framing. */
final class Transport implements AutoCloseable {
    record Target(String url, String key) {
        Target {
            var u = URI.create(url);
            check((url.startsWith("http://127.0.0.1:") && "127.0.0.1".equals(u.getHost())
                          || url.startsWith("https://localhost:") && "localhost".equals(u.getHost()))
                            && u.getPort() > 0 && u.getRawUserInfo() == null && u.getQuery() == null
                            && u.getFragment() == null,
                    "non_fixture_target");
        }
        @Override
        public String toString() {
            return "fixture";
        }
    }

    final OkHttpClient client;
    final int idleConnections;
    private final OkHttpClient slow;
    private final PressureSockets sockets = new PressureSockets();
    final X509TrustManager trust;
    final SSLSocketFactory tls;

    Transport(Path ca) throws Exception {
        this(ca, 256);
    }

    Transport(Path ca, int idleConnections) throws Exception {
        this.idleConnections = idleConnections;
        var ks = KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        if (ca != null)
            try (var file = Files.newInputStream(ca)) {
                ks.setCertificateEntry(
                        "fixture", CertificateFactory.getInstance("X.509").generateCertificate(file));
            }
        var manager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        manager.init(ks);
        trust = (X509TrustManager) manager.getTrustManagers()[0];
        var context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[] {trust}, null);
        tls = context.getSocketFactory();
        client = new OkHttpClient.Builder()
                         .proxy(Proxy.NO_PROXY)
                         .sslSocketFactory(tls, trust)
                         .protocols(List.of(Protocol.HTTP_1_1))
                         .retryOnConnectionFailure(false)
                         .followRedirects(false)
                         .followSslRedirects(false)
                         .connectionPool(new ConnectionPool(idleConnections, 90, TimeUnit.SECONDS))
                         .callTimeout(Duration.ofSeconds(76))
                         .readTimeout(Duration.ofSeconds(76))
                         .writeTimeout(Duration.ofSeconds(76))
                         .connectTimeout(Duration.ofSeconds(76))
                         .eventListener(new okhttp3.EventListener() {
                             @Override
                             public void secureConnectStart(Call call) {
                                 Attempt r = call.request().tag(Attempt.class);
                                 if (r != null) r.handshake = true;
                             }
                             @Override
                             public void requestHeadersEnd(Call call, Request request) {
                                 Attempt r = request.tag(Attempt.class);
                                 if (r != null) {
                                     check(r.wire == 0, "repeated_submission");
                                     r.wire = now();
                                 }
                             }
                         })
                         .build();
        slow = client.newBuilder()
                       .socketFactory(sockets)
                       .connectionPool(new ConnectionPool(0, 1, TimeUnit.SECONDS))
                       .build();
    }

    static final class PressureSockets extends SocketFactory {
        final ThreadLocal<Socket> open = new ThreadLocal<>();
        @Override
        public Socket createSocket() throws IOException {
            Socket s = new Socket();
            s.setReceiveBufferSize(4096);
            open.set(s);
            return s;
        }
        @Override
        public Socket createSocket(String h, int p) {
            throw new UnsupportedOperationException();
        }
        @Override
        public Socket createSocket(String h, int p, InetAddress a, int l) {
            throw new UnsupportedOperationException();
        }
        @Override
        public Socket createSocket(InetAddress h, int p) {
            throw new UnsupportedOperationException();
        }
        @Override
        public Socket createSocket(InetAddress h, int p, InetAddress a, int l) {
            throw new UnsupportedOperationException();
        }
    }

    static Request.Builder request(Target target, String path) {
        return new Request.Builder()
                .url(target.url + path)
                .header("Authorization", "Bearer " + target.key)
                .header("Accept-Encoding", "identity")
                .header("anthropic-version", "2023-06-01");
    }

    static RequestBody body(byte[] data) { return RequestBody.create(data, MediaType.get("application/json")); }

    void denied(Target target, int status) throws IOException {
        var req = request(target, "/v1/messages").post(body("{}".getBytes(UTF_8))).build();
        try (var response = client.newCall(req).execute()) {
            check(response.code() == status && response.header("x-xa-message-id") == null, "admission");
        }
    }

    JsonObject send(Target target, Attempt r, byte[] data, double deadline) throws Exception {
        r.input = data.length;
        r.outcome = "incomplete";
        var builder = request(target, "/v1/messages")
                              .header("Accept", "text/event-stream")
                              .header("X-XA-Probe", r.cid)
                              .tag(Attempt.class, r)
                              .post(body(data));
        if (r.session != null)
            builder.header("User-Agent", "claude-cli/xa-nightly").header("x-claude-code-session-id", r.session);
        boolean pressure = r.mode.equals("stall") || r.mode.equals("slow");
        var call = (pressure ? slow : client).newCall(builder.build());
        if (Double.isFinite(deadline)) {
            if (deadline <= now()) {
                r.outcome = "client_timeout";
                r.end = now();
                return null;
            }
            call.timeout().timeout(Math.max(1, (long) ((deadline - now()) * 1e9)), TimeUnit.NANOSECONDS);
        }

        try (var response = call.execute()) {
            r.head = now();
            r.http = response.code();
            r.mid = response.header("x-xa-message-id");
            r.worker = response.header("x-xa-worker-id");
            r.selection = response.header("x-xa-selection");
            if (r.http != 200) {
                r.outcome = "http_" + r.http;
                response.body().bytes();
                return null;
            }
            check(response.body().contentType() != null
                            && response.body().contentType().subtype().equals("event-stream"),
                    "sse_type");
            JsonObject answer = Sse.read(response.body().byteStream(), r, sockets.open.get());
            if (answer == null)
                call.cancel();
            return answer;
        } catch (InterruptedIOException e) {
            r.outcome = "client_timeout";
        } catch (IOException e) {
            if (!r.complete())
                r.outcome = "incomplete";
        } finally {
            r.end = now();
            sockets.open.remove();
        }

        return null;
    }

    public void close() {
        slow.connectionPool().evictAll();
        client.connectionPool().evictAll();
        client.dispatcher().executorService().shutdownNow();
    }
}
