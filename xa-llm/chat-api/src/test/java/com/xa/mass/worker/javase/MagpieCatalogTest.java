package com.xa.mass.worker.javase;

import static org.assertj.core.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.*;
import org.junit.jupiter.api.Test;

class MagpieCatalogTest {
    private static final String KEY = "private-gateway-credential";
    private static final String ENDPOINT = "https://gateway.example.com/v1/messages";
    private static final String MODELS = """
            {"data":[
              {"id":"copilot/m","owned_by":"copilot","display_name":"Friendly"},
              {"id":"copilot/m"},{"id":"gemini/m","owned_by":"gemini","kind":"chat"},
              {"id":"google/models/g","display_name":"private-gateway-credential"},
              {"id":"group/any"},{"id":"auto/g"},{"id":"plain"},{"id":"bad//name"},
              {"id":"copilot/img","kind":"image"},{"id":"gemini/x","owned_by":"other"},
              {"id":"copilot/private-gateway-credential"},{"id":42}
            ]}
            """;

    @Test void fixedOriginOnly() {
        assertThat(MagpieCatalog.endpoint("https://GATEWAY.example.com:443/")).hasToString(ENDPOINT);
        for (String address : List.of("http://gateway.example.com","https://localhost","https://127.0.0.1",
                "https://gateway.example.com:444","https://gateway.example.com/another",
                "https://gateway.example.com/?query","https://name@gateway.example.com",
                "https://gateway.example.com/#secret","https://[::1]","https://gateway.example.com:")) {
            assertThatThrownBy(() -> MagpieCatalog.endpoint(address)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> MagpieCatalog.discover(Map.of("gatewayUrl","https://gateway.example.com",
                "apiKey",KEY,"headers",List.of()), ManagedSupplyTest.network())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void strictFilteringKeepsFullModelNamesAndNoOpaqueData() {
        var result = parse(MODELS);
        assertThat(result.providers()).extracting(MagpieCatalog.MagpieProvider::id)
                .containsExactly("copilot", "gemini", "google");
        assertThat(result.excluded()).isEqualTo(9);
        assertThat(result.toString()).contains("Friendly", "copilot/m", "gemini/m", "google/models/g").doesNotContain(KEY);
        for (String data : List.of("bad", "{}", MODELS + "{}", "{\"data\":[],\"data\":[]}"))
            assertThatThrownBy(() -> parse(data)).hasMessageContaining("magpie_invalid");
        assertThatThrownBy(() -> parse("{\"data\":[]}")).hasMessageContaining("magpie_empty");
        assertThatThrownBy(() -> parse("{\"data\":[" + "0,".repeat(10000) + "0]}")).hasMessageContaining("magpie_limit");
    }

    @Test void loopbackDirectoryUsesOnlyTheConfirmedOriginAndNeverFollowsRedirects() throws Exception {
        var address = new java.net.InetSocketAddress("127.0.0.1", 0);
        var server = com.sun.net.httpserver.HttpServer.create(address, 0);
        var calls = new AtomicInteger();
        var auth = new AtomicInteger();
        String root = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/", exchange -> {
            try (exchange) {
                int n = calls.incrementAndGet();
                if ("GET".equals(exchange.getRequestMethod()) && "/v1/models".equals(exchange.getRequestURI().toString())
                        && ("Bearer " + KEY).equals(exchange.getRequestHeaders().getFirst("Authorization")))
                    auth.incrementAndGet();
                if (n == 1) {
                    byte[] body = MODELS.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200,body.length);
                    exchange.getResponseBody().write(body);
                } else {
                    exchange.getResponseHeaders().set("Location",root + "/other");
                    exchange.sendResponseHeaders(302,-1);
                }
            }
        });
        server.start();
        try {
            var policy = new ManagedOrigin(ManagedBuiltInChatHost.UpstreamAccess.PRIVATE, Dns.SYSTEM);
            var input = Map.<String,Object>of("apiKey", KEY, "addressMode", "host", "gatewayUrl", root);
            assertThatThrownBy(() -> MagpieCatalog.discover(input, ManagedSupplyTest.network()))
                    .hasMessageContaining("private_disabled").hasMessageNotContaining(KEY);
            assertThatThrownBy(() -> MagpieCatalog.discover(Map.of("gatewayUrl",root,"addressMode","host"),policy))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(calls).hasValue(0);
            var found = MagpieCatalog.discover(input, policy);
            assertThat(found.endpoint()).isEqualTo(root + "/v1/messages");
            assertThat(found.toString()).doesNotContain(KEY);
            assertThatThrownBy(() -> MagpieCatalog.discover(input, policy)).hasMessageContaining("magpie_upstream");
            assertThat(calls).hasValue(2);
            assertThat(auth).hasValue(2);
        } finally { server.stop(0); }
    }

    private static MagpieCatalog parse(String raw) {
        return MagpieCatalog.parse(ENDPOINT, KEY, raw.getBytes(StandardCharsets.UTF_8));
    }

    @Test void onlyOneGetAndBoundedSanitizedFailures() {
        var cases = Map.of(200,"ok", 302,"upstream", 401,"authentication", 403,"denied",
                429,"rate_limit", 503,"upstream", -1,"timeout", -2,"limit", -3,"invalid");
        cases.forEach((status, reason) -> {
            var calls = new AtomicInteger();
            var http = ManagedOrigin.singleGet(ManagedOrigin.client().newBuilder().addInterceptor(chain -> {
                calls.incrementAndGet();
                assertThat(chain.request().url()).hasToString("https://gateway.example.com/v1/models");
                assertThat(chain.request().method()).isEqualTo("GET");
                assertThat(chain.request().header("Authorization")).isEqualTo("Bearer " + KEY);
                assertThat(chain.request().header("x-api-key")).isNull();
                if (status == -1) throw new java.net.SocketTimeoutException(KEY);
                String body = status == -2 ? "x".repeat(4194305) : status == 200 ? MODELS : KEY;
                return new Response.Builder().request(chain.request()).code(status < 0 ? 200 : status)
                        .protocol(Protocol.HTTP_1_1).message(KEY)
                        .body(ResponseBody.create(body, MediaType.get("application/json"))).build();
            }).build(), 10);
            try {
                assertThat(http.followRedirects()).isFalse();
                if (status == 200) assertThat(MagpieCatalog.fetch(http, MagpieCatalog.endpoint("https://gateway.example.com"), KEY))
                        .isEqualTo(parse(MODELS));
                else assertThatThrownBy(() -> MagpieCatalog.fetch(http, java.net.URI.create(ENDPOINT), KEY))
                        .hasMessageContaining("magpie_" + reason).hasMessageNotContaining(KEY);
                assertThat(calls.get()).isOne();
            } finally {
                MessagesProvider.close(http);
            }
        });
    }
}
