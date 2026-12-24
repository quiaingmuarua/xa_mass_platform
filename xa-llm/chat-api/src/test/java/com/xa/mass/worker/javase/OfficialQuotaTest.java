package com.xa.mass.worker.javase;

import com.xa.mass.shortsse.ChatResources;
import com.xa.mass.shortsse.ProviderQuotaSource;
import com.xa.mass.shortsse.SupplyPolicy;
import com.xa.mass.server.delivery.adapter.builtin.BuiltInWorkerHost;
import java.math.BigDecimal;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static com.xa.mass.worker.javase.ManagedBuiltInChatHost.Operation.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class OfficialQuotaTest {
    static final String GO = "https://opencode.ai/inference/go/anthropic/v1/messages";
    static final String DEEP = "https://api.deepseek.com/anthropic/v1/messages";
    static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    static final SupplyPolicy ENABLED = new SupplyPolicy(true, true, Duration.ofMinutes(1), null, List.of(), List.of());
    static final String MONEY = """
        {"is_available":true,"balance_infos":[
          {"currency":"USD","total_balance":"0.0420","topped_up_balance":"0.04","granted_balance":"0.0020"},
          {"currency":"CNY","total_balance":"128.40","topped_up_balance":"125.40","granted_balance":"3.00"}]}
        """;
    static final String WINDOWS = """
        {"usage":{"rolling":{"status":"ok","percent":82,"resetsAt":"2026-01-01T03:00:00Z"},
                  "weekly":{"status":"rate-limited","percent":100,"resetsAt":"2026-01-05T00:00:00Z"},
                  "monthly":{"status":"ok","percent":33,"resetsAt":"2026-02-01T00:00:00Z"}}}
        """;
    @TempDir Path dir;
    private LlmTestDatabase fixture;
    private LlmTestDatabase pg() {
        if (fixture==null) fixture = new LlmTestDatabase(dir);
        return fixture;
    }
    @org.junit.jupiter.api.AfterEach void closeDatabase() { if (fixture!=null) fixture.close(); }

    static ProviderConfig provider(String endpoint, String mode, String token) {
        return ProviderConfig.configured("test", "seat", Map.of("endpoint", endpoint, "authentication", "bearer",
                "models", List.of("actual"), "maxParallel", 200L, "quota", Map.of("mode",mode)), Map.of(), 0, token);
    }

    @Test void onlyExactOfficialTargetsCanReceiveCredentials() throws Exception {
        for (String endpoint : List.of(DEEP + "/", DEEP.replace(".com", ".com.example.com"),
                DEEP.replace("https:", "http:"), GO.replace("/go/", "/zen/"), GO.replace(".ai/", ".ai:8443/")))
            assertThatThrownBy(() -> provider(endpoint, "observe", "dummy")).isInstanceOf(IllegalArgumentException.class);
        for (String endpoint : List.of(GO, DEEP)) {
            var p = provider(endpoint,"observe","private-value");
            var request = p.upstream().quotaRequest();
            assertThat(request.url().toString()).isEqualTo(endpoint.equals(GO) ?
                    "https://opencode.ai/inference/go/v1/usage" : "https://api.deepseek.com/user/balance");
            assertThat(request.header("Authorization")).isEqualTo("Bearer private-value");
            assertThat(request.method()).isEqualTo("GET");
            assertThat(request.body()).isNull();
            assertThat(p.toString()).doesNotContain("private-value");
        }
        Files.writeString(dir.resolve("key"), "offline-credential");
        var file = dir.resolve("host.json");
        Files.writeString(file, """
            {"hostKey":"test","providers":{"seat":{"endpoint":"%s","authentication":"bearer","apiKeyFile":"key",
             "models":["actual"],"maxParallel":200,"quota":{"mode":"protect","referenceBalance":2.50,"currency":"USD"}}}}
            """.formatted(DEEP));
        assertThat(BuiltInHostConfig.read(file.toString()).providers().get("seat").quota().referenceBalance())
                .isEqualByComparingTo("2.50");
    }

    @Test void oneGetPerInstanceAndSafeFailures() throws Exception {
        for (int status : List.of(200, 302, 401, 403, 429, 503, -1, -2, -3)) {
            var attempts = new AtomicInteger();
            var http = ManagedOrigin.client().newBuilder().addInterceptor(chain -> {
                attempts.incrementAndGet();
                assertThat(chain.request().header("Authorization")).isEqualTo("Bearer secret");
                if (status == -1) throw new java.net.SocketTimeoutException("private");
                String body = status == -2 ? "x".repeat(65537) : status == 200 ? WINDOWS : "private";
                return new Response.Builder().request(chain.request()).code(status < 0 ? 200 : status)
                        .protocol(Protocol.HTTP_1_1).message("private")
                        .body(ResponseBody.create(body, MediaType.get("application/json"))).build();
            }).build();
            try (var quotas = new OfficialQuotas(ENABLED, CLOCK, http)) {
                quotas.install("test", Map.of("seat",provider(GO,"observe","secret")), id -> true);
                var reader = quotas.readers().values().iterator().next();
                if (status == 200) {
                    var quota = reader.read();
                    assertThat(quota.limited()).containsExactly("weekly");
                    assertThat(quota.windows()).hasSize(3);
                    assertThat(quota.windows().getFirst().remaining()).isEqualByComparingTo("18");
                } else {
                    assertThatThrownBy(reader::read).isInstanceOf(ProviderQuotaSource.Unavailable.class)
                            .hasMessage(switch (status) {
                                case 401 -> "authentication"; case 403 -> "access"; case 429 -> "rate_limit";
                                case -1 -> "timeout"; case -2 -> "oversize"; case -3 -> "invalid_response";
                                default -> "upstream";
                            });
                }
                assertThat(attempts.get()).isOne();
            }
        }
    }

    @Test void validatesCurrenciesWindowsAndTypes() throws Exception {
        var settings = new QuotaSettings("protect","USD",BigDecimal.TEN);
        var quota = OfficialQuotas.parse("deepseek", settings, MONEY.getBytes(), NOW);
        assertThat(quota.available()).isTrue();
        assertThat(quota.balances()).hasSize(2);
        assertThat(quota.balance().remaining()).isEqualByComparingTo("0.0420");
        assertThat(OfficialQuotas.parse("deepseek", QuotaSettings.OFF, MONEY.getBytes(), NOW).balance()).isNull();
        var empty = OfficialQuotas.parse("deepseek", settings, MONEY.replace("true","false").getBytes(), NOW);
        assertThat(empty.available()).isFalse();
        assertThat(empty.balance().remaining()).isPositive();
        for (String bad : List.of(MONEY.replace("USD","CNY"), MONEY.replace("true","1"),
                MONEY.replace("0.04","-1"), MONEY.replace("balance_infos","unknown"), MONEY+"{}"))
            assertThatThrownBy(() -> OfficialQuotas.parse("deepseek",settings,bad.getBytes(),NOW));
        for (String bad : List.of(WINDOWS.replace("weekly","extra"), WINDOWS.replace("ok","invalid"),
                WINDOWS.replace("2026","2024"), WINDOWS.replace("82","101"), WINDOWS.replace("82","1.2"),
                WINDOWS.replace("monthly","rolling")))
            assertThatThrownBy(() -> OfficialQuotas.parse("opencode-go",settings,bad.getBytes(),NOW));
    }

    @Test void managedChangesKeepWorkersAndInvalidateReadersIndependently() throws Exception {
        var routes = mock(BuiltInWorkerHost.Routes.class);
        when(routes.observe(anyString())).thenReturn(BuiltInWorkerHost.Observation.ABSENT);
        doAnswer(call -> { call.<Runnable>getArgument(1).run(); return null; }).when(routes).install(any(),any());
        var resources = ChatResources.declare("actual", List.of(
                new ChatResources.Declaration("actual", false, null)),32,64,60000);
        String initial = """
                {"schemaVersion":1,"hostKey":"test","revision":1,"providers":{},
                 "apiProviders":{"go":{"endpoint":"%s","authentication":"bearer","modelMapping":{"actual":"actual"}}}}
                """.formatted(GO);
        pg().seed(initial);
        try (var quotas = new OfficialQuotas(ENABLED);
             var host = pg().host(resources,"test",pg().consumption(pg().definitions(),null),quotas,ManagedSupplyTest.network())) {
            host.started(routes);
            host.apply(CREATE,null,Map.of("revision",1L,"id","a","apiProvider","go","models",List.of("actual"),
                    "apiKey","fake-test","maxParallel",1L,"quota",Map.of("mode","observe")));
            assertThat(quotas.readers()).isEmpty();
            when(routes.observe("xa-llm/test/a")).thenReturn(BuiltInWorkerHost.Observation.ABSENT,
                    new BuiltInWorkerHost.Observation(1,1,false));
            host.apply(ENABLE,"a",Map.of("revision",2L));
            var first = quotas.readers().values().iterator().next();
            host.apply(CREATE,null,Map.of("revision",3L,"id","b","apiProvider","go",
                    "models",List.of("actual"),"apiKey","fake-b","maxParallel",1L));
            assertThat(quotas.readers().values()).containsExactly(first);
            host.apply(CONFIGURE,"a",Map.of("revision",4L,"quota",Map.of("mode","protect")));
            assertThat(first.current()).isFalse();
            assertThatThrownBy(first::read).hasMessage("disabled");
            assertThat(host.view().providers().get("a").quota().mode()).isEqualTo("protect");
            verify(routes,times(1)).install(any(),any());
            verify(routes,never()).withdraw(anyString(),anyBoolean());
            host.apply(CONFIGURE,"a",Map.of("revision",5L,"quota",Map.of("mode","off")));
            assertThat(quotas.readers()).isEmpty();
        }
    }
}
