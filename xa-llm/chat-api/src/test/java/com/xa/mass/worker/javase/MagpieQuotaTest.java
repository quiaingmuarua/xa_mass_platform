package com.xa.mass.worker.javase;

import com.xa.mass.server.delivery.adapter.builtin.BuiltInWorkerHost;
import com.xa.mass.shortsse.ChatResources;
import com.xa.mass.shortsse.ProviderQuotaSource.Unavailable;
import com.xa.mass.shortsse.SupplyPolicy;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import okhttp3.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static com.xa.mass.worker.javase.ManagedBuiltInChatHost.Operation.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class MagpieQuotaTest {
    static final String ORIGIN = "https://magpie.example.com";
    static final String ROSTER = "/v1/magpie/accounts?models=1";
    static final String KEPT = "/v1/magpie/quotas?kept=1&holds=0";
    static final String ACCOUNT = """
            {"provider":"demo","pin":"demo/one","id":"one","on":true,"models":["a","b"],"user":"private"}""";
    static final String WINDOW = """
            {"name":"5 hours","used":80.002,"remaining":19.998,"resetsAt":"2026-01-01T01:00:00Z"}""";
    static final String CARD = """
            {"provider":"demo","pin":"demo/one","kind":"balance","balance":"0.00","user":"private",
             "readAt":"2026-01-01T07:59:00+08:00","windows":[%s]}""".formatted(WINDOW);
    static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    static final SupplyPolicy POLICY = new SupplyPolicy(true, false, Duration.ofMinutes(1),
            null, List.of(), List.of(ORIGIN));
    static final Map<String, Object> CHANNEL = Map.of("endpoint", ORIGIN + "/v1/messages", "authentication",
            "bearer", "modelMapping", Map.of("actual", "demo/a", "second", "demo/b"));
    static final Map<String, Object> WATCH = Map.of("mode", "observe", "source", "magpie");

    String roster = ACCOUNT;
    String cards = CARD;
    int status = 200;
    Runnable onRoster = () -> {};
    List<String> requests = new ArrayList<>();
    @TempDir Path dir;
    private LlmTestDatabase fixture;
    private LlmTestDatabase pg() {
        if (fixture==null) fixture = new LlmTestDatabase(dir);
        return fixture;
    }
    @org.junit.jupiter.api.AfterEach void closeDatabase() { if (fixture!=null) fixture.close(); }

    OfficialQuotas open() {
        var client = ManagedOrigin.client().newBuilder().addInterceptor(chain -> {
            var req = chain.request();
            assertThat(req.method()).isEqualTo("GET");
            assertThat(req.header("Authorization")).startsWith("Bearer fake-");
            assertThat(req.url().toString()).isIn(ORIGIN + ROSTER, ORIGIN + KEPT);
            requests.add(req.url().toString().substring(ORIGIN.length()));
            if (req.url().toString().endsWith(ROSTER)) onRoster.run();
            var data = req.url().toString().endsWith(ROSTER) ? roster : cards;
            return new Response.Builder().request(req).code(status).message("redacted").protocol(Protocol.HTTP_1_1)
                    .header("Location", "https://other.example.com/").header("Retry-After", "0")
                    .body(ResponseBody.create("{\"data\":[" + data + "]}", MediaType.get("application/json"))).build();
        }).build();
        return new OfficialQuotas(POLICY, CLOCK, client);
    }

    ProviderConfig config(String key) {
        var channels = ApiProviderConfig.read(Map.of("apiProviders", Map.of("gateway", CHANNEL)));
        return ProviderConfig.configured("test", "seat", Map.of("apiProvider", "gateway",
                "models", List.of("actual","second"), "maxParallel", 20L, "quota", WATCH), channels, 0, key);
    }

    @Test void tenInstancesAndTwoHundredWorkersShareOnePairWithoutSharingFailuresAcrossCredentials() throws Exception {
        try (var quotas = open()) {
            var configs = new LinkedHashMap<String, ProviderConfig>();
            for (int i=0; i<10; i++) configs.put("p"+i, config("fake-a"));
            quotas.install("test", configs, id -> true);
            var readers = List.copyOf(quotas.readers().values());
            var batch = readers.getFirst().new Batch(readers);
            for (var reader : readers) {
                assertThat(reader.together(readers.getFirst())).isTrue();
                var q = reader.read(batch);
                assertThat(q.observedAt()).isEqualTo(NOW.minusSeconds(60));
                assertThat(q.windows().getFirst().remaining()).isEqualByComparingTo("19.998");
                assertThat(q.balance()).isNull();
                assertThat(reader.details().balance()).isZero();
                assertThat(reader.details().toString()).doesNotContain("private","demo/one","fake-a");
            }
            assertThat(requests).containsExactly(ROSTER, KEPT);
            configs.put("other", config("fake-b"));
            quotas.install("test", configs, id -> true);
            var other = quotas.readers().values().stream().filter(r -> !r.together(readers.getFirst())).findFirst().orElseThrow();
            assertThatThrownBy(() -> other.read(batch)).hasMessage("disabled");
            other.read();
            assertThat(requests).containsExactly(ROSTER, KEPT, ROSTER, KEPT);
            for (int code : List.of(302,401,403,429,503)) {
                status = code;
                requests.clear();
                var failed = readers.getFirst().new Batch(readers);
                for (var reader : readers)
                    assertThatThrownBy(() -> reader.read(failed)).isInstanceOf(Unavailable.class);
                assertThat(requests).containsExactly(ROSTER);
            }
        }
    }

    @Test void retiredKeysStopAfterRosterButAnUnchangedPeerCanFinishTheBatch() throws Exception {
        try (var quotas = open()) {
            var peer = config("fake-a");
            quotas.install("test", Map.of("a", config("fake-a"), "b", peer), id -> true);
            var readers = List.copyOf(quotas.readers().values());
            var old = quotas.readers().get(new com.xa.mass.shortsse.InstanceCooldownController.Instance("test", "a", true));
            var batch = old.new Batch(readers);
            onRoster = () -> quotas.install("test", Map.of("b", peer), id -> true);
            assertThatThrownBy(() -> old.read(batch)).hasMessage("disabled");
            var live = quotas.readers().values().iterator().next();
            assertThat(live.read(batch).windows()).hasSize(1);
            assertThat(requests).containsExactly(ROSTER, KEPT);
            requests.clear();
            onRoster = () -> quotas.install("test", Map.of("b", config("fake-b")), id -> true);
            assertThatThrownBy(live::read).hasMessage("disabled");
            assertThat(requests).containsExactly(ROSTER);
        }
    }

    @Test void ambiguousOrIncompleteIdentityCanNeverQualify() {
        try (var quotas = open()) {
            quotas.install("test", Map.of("seat", config("fake-a")), id -> true);
            var reader = quotas.readers().values().iterator().next();
            for (var bad : List.of("",ACCOUNT+","+ACCOUNT, ACCOUNT.replace("true","false"),
                    ACCOUNT.replace("\"b\"","\"c\""), ACCOUNT.replace("demo/one","demo/other"))) {
                roster = bad;
                assertThatThrownBy(reader::read).isInstanceOf(Unavailable.class);
            }
            roster = ACCOUNT;
            for (var bad : List.of("",CARD+","+CARD,CARD.replace("demo/one","demo/other"),
                    CARD.replace("\"demo\"","\"other\""),CARD.replace("\"user\"","\"from\""),
                    CARD.replace("\"user\"","\"readError\""), CARD.replace("19.998","20"),
                    CARD.replace(WINDOW, WINDOW+","+WINDOW), CARD.replace("07:59","08:01"),
                    CARD.replace("80.002","-12"), CARD.replace("\"windows\"","\"other\""),
                    CARD.replace("\"pin\"","\"user\""),"\""+ "x".repeat(4*1024*1024)+"\"")) {
                cards = bad;
                assertThatThrownBy(reader::read).isInstanceOf(Unavailable.class);
                assertThat(reader.details()).isNull();
            }
        }
    }

    @Test void displaySignalsNeverBecomeLimitsAndOldSamplesNeverBecomeFresh() throws Exception {
        try (var quotas = open()) {
            quotas.install("test", Map.of("seat", config("fake-a")), id -> true);
            var reader = quotas.readers().values().iterator().next();
            for (String marker : List.of("pool","lane","group","text","unlimited","aside","credits","apart","forModels","notReadSince")) {
                cards = CARD.replace("\"name\"", "\""+marker+"\":true,\"name\"");
                assertThatThrownBy(reader::read).hasMessage("display_only");
                assertThat(reader.details().candidates()).isEmpty();
                assertThatThrownBy(() -> reader.confirm(List.of("5h"),reader.details().confirmation()))
                        .isInstanceOf(ManagedBuiltInChatHost.Failure.class);
            }
            cards = CARD.replace("\"readAt\"", "\"lastServedAt\"");
            assertThatThrownBy(reader::read).hasMessage("missing_time");
            cards = CARD.replace("80.002","79.999999999999999").replace("19.998","20.000000000000001");
            assertThat(reader.read().windows().getFirst().remaining()).isGreaterThan(java.math.BigDecimal.valueOf(20));
            cards = CARD;
            var t = reader.read().observedAt();
            assertThat(reader.read().observedAt()).isEqualTo(t);
            cards = CARD.replace("07:59","07:58");
            assertThatThrownBy(reader::read).hasMessage("stale");
        }
    }

    @Test void confirmationIsBoundToCurrentAccountAndRequiresNoReinstall() throws Exception {
        var routes = mock(BuiltInWorkerHost.Routes.class);
        when(routes.observe(anyString())).thenReturn(BuiltInWorkerHost.Observation.ABSENT);
        doAnswer(c -> { c.<Runnable>getArgument(1).run(); return null; }).when(routes).install(any(),any());
        var resources = ChatResources.declare("actual",List.of(
                new ChatResources.Declaration("actual", false,null)),32,64,60000);
        var initial = """
                {"schemaVersion":1,"hostKey":"test","revision":1,"providers":{},
                 "apiProviders":{"gateway":{"endpoint":"%s/v1/messages","authentication":"bearer","modelMapping":{"actual":"demo/a"}}}}
                """.formatted(ORIGIN);
        pg().seed(initial);
        var protect = Map.of("mode","protect","source","magpie","accountWindows",List.of("5h"));
        try (var quotas = open();
             var host = pg().host(resources,"test",pg().consumption(pg().definitions(),null),quotas,ManagedSupplyTest.network())) {
            host.started(routes);
            host.apply(CREATE,null,Map.of("revision",1L,"id","a","apiProvider","gateway","models",List.of("actual"),
                    "apiKey","fake-test","maxParallel",1L,"quota",WATCH));
            when(routes.observe("xa-llm/test/a")).thenReturn(BuiltInWorkerHost.Observation.ABSENT,
                    new BuiltInWorkerHost.Observation(1,1,false));
            host.apply(ENABLE,"a",Map.of("revision",2L));
            var reader = quotas.readers().values().iterator().next();
            reader.read();
            String confirmation=reader.details().confirmation();
            assertThatThrownBy(()->host.apply(CONFIGURE,"a",Map.of("revision",3L,"quota",protect,"confirmation","wrong")))
                    .isInstanceOf(ManagedBuiltInChatHost.Failure.class);
            host.apply(CONFIGURE,"a",Map.of("revision",3L,"quota",protect,"confirmation",confirmation));
            assertThat(reader.current()).isFalse();
            var active=quotas.readers().values().iterator().next();
            assertThat(active.read().windows()).hasSize(1);
            cards=CARD.replace("5 hours","7 days");
            assertThatThrownBy(active::read).hasMessage("incomplete_windows");
            cards=CARD.replace("demo/one","demo/two");
            roster=ACCOUNT.replace("one","two");
            assertThatThrownBy(active::read).hasMessage("account_changed");
            cards=CARD;
            roster=ACCOUNT;
            assertThatThrownBy(active::read).hasMessage("account_changed");
            verify(routes,times(1)).install(any(),any());
            verify(routes,never()).withdraw(anyString(),anyBoolean());
            host.apply(CONFIGURE,"a",Map.of("revision",4L,"quota",Map.of("mode","off")));
            assertThat(quotas.readers()).isEmpty();
        }
    }
}
