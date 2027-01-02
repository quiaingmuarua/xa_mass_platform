package com.xa.mass.worker.javase;

import com.xa.mass.shortsse.InstanceCooldownController.Instance;
import com.xa.mass.shortsse.ProviderQuotaSource;
import com.xa.mass.shortsse.SupplyPolicy;
import com.xa.mass.shortsse.ProviderQuotaSource.Unavailable;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import okhttp3.Call;
import okhttp3.OkHttpClient;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** One trusted in-process Host. No credential leaves the installed Messages provider. */
public final class OfficialQuotas implements AutoCloseable {
    private final SupplyPolicy policy;
    private final Clock clock;
    private final OkHttpClient client;
    private volatile Map<Instance, Reader> readers = Map.of();
    private volatile Runnable changed = () -> {};

    public OfficialQuotas(SupplyPolicy policy) {
        this(policy, Clock.systemUTC(), policy != null && policy.enabled() && policy.httpEnabled()
                ? ManagedOrigin.client() : null);
    }

    OfficialQuotas(SupplyPolicy policy, Clock clock, OkHttpClient transport) {
        this.policy = policy;
        this.clock = clock;
        client = transport == null ? null : ManagedOrigin.singleGet(transport, 5);
    }

    public List<SupplyPolicy.Threshold> thresholds() { return policy == null ? List.of() : policy.thresholds(); }

    public boolean allowed() { return client != null; }
    boolean officialEnabled() { return allowed() && policy.officialEnabled(); }
    boolean magpieAllowed(ApiProviderConfig channel) {
        return allowed() && channel.protocols.size() == 1 && !channel.single().hostAddress()
                && "bearer".equals(channel.single().authentication())
                && channel.single().endpoint().getRawPath().equals("/v1/messages")
                && policy.magpieOrigins().contains(ManagedOrigin.origin(channel.single().endpoint()));
    }
    boolean enabled(ProviderConfig config) {
        return config.quota().magpie() ? magpieAllowed(config.upstream().channel) : officialEnabled();
    }
    public Map<Instance, Reader> readers() { return readers; }
    public void onChange(Runnable signal) { changed = signal; }

    void validate(String host, String id, QuotaSettings settings) {
        if (!settings.mode().equals("off") && policy != null && policy.instances().stream()
                .anyMatch(b -> b.builtIn() && b.hostKey().equals(host) && b.providerId().equals(id)))
            throw ProviderConfig.invalid("duplicate quota sources for " + id);
    }

    void retireChanged(String host, Map<String, ProviderConfig> next) {
        readers.forEach((id, reader) -> {
            if (id.hostKey().equals(host) && reader.config != next.get(id.providerId())) reader.retire();
        });
    }

    // Called after durable save, never under an HTTP call. Reuse unchanged readers across unrelated edits.
    void install(String host, Map<String, ProviderConfig> providers, java.util.function.Predicate<String> enabled) {
        install(host, providers, enabled, ignored -> null);
    }

    void install(String host, Map<String, ProviderConfig> providers, java.util.function.Predicate<String> enabled,
                 java.util.function.Function<String, String> binding) {
        var next = new LinkedHashMap<Instance, Reader>();
        providers.forEach((id, config) -> {
            var key = new Instance(host, id, true);
            if (!config.quota().mode().equals("off") && enabled(config) && enabled.test(id)) {
                var prior = readers.get(key);
                next.put(key, prior != null && prior.config == config ? prior : new Reader(config, binding.apply(id)));
            }
        });
        readers.forEach((id, reader) -> { if (next.get(id) != reader) reader.retire(); });
        readers = Collections.unmodifiableMap(next);
        changed.run();
    }

    public void cancel() {
        if (client != null) client.dispatcher().cancelAll();
    }

    @Override public void close() {
        readers.values().forEach(Reader::retire);
        readers = Map.of();
        if (client != null) MessagesProvider.close(client);
    }

    public final class Reader implements ProviderQuotaSource {
        private final ProviderConfig config;
        private volatile boolean current = true;
        private Call call;
        private final String binding;
        private volatile MagpieAllowance.Sample sample;
        private Instant newest;
        private boolean changedAccount;
        Reader(ProviderConfig config, String binding) { this.config = config; this.binding = binding; }
        public String preset() { return settings().magpie() ? "magpie" : QuotaSettings.preset(config.upstream().channel); }
        public boolean together(Reader other) {
            return settings().magpie() && other.settings().magpie() && config.upstream().sharesGateway(other.config.upstream());
        }
        public MagpieAllowance.Details details() {
            var latest = sample;
            return latest == null ? null : latest.details();
        }

        synchronized String confirm(List<String> selected, Object confirmation) {
            var latest = sample;
            var now = clock.instant();
            if (!current || latest == null || !latest.details().confirmation().equals(confirmation)
                    || latest.details().readAt() == null || latest.details().readAt().isAfter(now)
                    || !latest.details().readAt().isAfter(now.minus(policy.checkInterval().multipliedBy(2)))
                    || !latest.details().candidates().stream().filter(w -> w.resetAt().isAfter(now))
                    .map(Window::id).toList().containsAll(selected))
                throw new ManagedBuiltInChatHost.Failure(409, "magpie_confirmation");
            return latest.binding();
        }

        // The scheduler confines one batch to a single HTTP job. No raw directories survive that job.
        public final class Batch {
            private MagpieAllowance.Directory directory;
            private String failure;
            private final Set<Reader> members;
            public Batch(List<Reader> group) {
                members = Set.copyOf(group);
                if (members.stream().anyMatch(r -> !together(r))) throw new IllegalArgumentException("Different Gateway");
            }
            private JsonNode fetch(boolean accounts) throws Unavailable {
                // A key may be replaced while the first GET is in flight. Only this round's peers can keep it live.
                if (members.stream().noneMatch(Reader::current)) throw new Unavailable("disabled");
                var request = config.upstream().magpieDirectory(accounts);
                return Decoder.JSON.readTree(get(client.newCall(request), 4 * 1024 * 1024));
            }
            private void load() throws Unavailable {
                if (directory != null) return;
                if (failure != null) throw new Unavailable(failure);
                try {
                    directory = new MagpieAllowance.Directory(fetch(true), fetch(false));
                } catch (Unavailable e) {
                    failure = e.getMessage();
                    throw e;
                } catch (RuntimeException e) {
                    failure = "invalid_response";
                    throw new Unavailable(failure);
                }
            }
        }

        public Quota read(Batch batch) throws IOException {
            if (!settings().magpie()) return read();
            try {
                if (!current || !batch.members.contains(this)) throw new Unavailable("disabled");
                batch.load();
                synchronized (this) {
                    if (!current) throw new Unavailable("disabled");
                    var next = batch.directory.match(config, changedAccount ? "" : binding, clock.instant(), sample);
                    if ("account_changed".equals(next.issue())) changedAccount = true;
                    var at = next.details().readAt();
                    if (at != null && (at.isAfter(clock.instant()) || newest != null && at.isBefore(newest)))
                        throw new Unavailable("stale");
                    if (at != null) newest = at;
                    sample = next;
                }
            } catch (Unavailable failure) {
                sample = null;
                throw failure;
            } catch (RuntimeException malformed) {
                sample = null;
                throw new Unavailable("invalid_response");
            }
            if (sample.issue() != null) throw new Unavailable(sample.issue());
            return sample.quota();
        }
        public QuotaSettings settings() { return config.quota(); }
        public boolean current() { return current; }

        private synchronized void retire() {
            current = false;
            if (call != null) call.cancel();
        }

        @Override public Quota read() throws IOException {
            if (settings().magpie()) return read(new Batch(List.of(this)));
            Call request;
            synchronized (this) {
                if (!current || !allowed() || call != null) throw new Unavailable("disabled");
                request = call = client.newCall(config.upstream().quotaRequest());
            }
            try {
                return parse(preset(), settings(), get(request, 65536), clock.instant());
            } catch (RuntimeException malformed) {
                throw new Unavailable("invalid_response");
            } finally {
                synchronized (this) { call = null; }
            }
        }
    }

    private static byte[] get(Call request, int limit) throws ProviderQuotaSource.Unavailable {
        try (var response = request.execute()) {
            if (response.code() != 200) throw new Unavailable(switch (response.code()) {
                case 401 -> "authentication";
                case 403 -> "access";
                case 429 -> "rate_limit";
                default -> "upstream";
            });
            var body = response.body();
            if (body == null || body.contentType() == null || !body.contentType().subtype().endsWith("json"))
                throw new Unavailable("invalid_response");
            var bytes = body.byteStream().readNBytes(limit + 1);
            if (bytes.length > limit) throw new Unavailable("oversize");
            return bytes;
        } catch (Unavailable e) {
            throw e;
        } catch (InterruptedIOException e) {
            throw new Unavailable("timeout");
        } catch (IOException e) {
            throw new Unavailable("network");
        } catch (RuntimeException malformed) {
            throw new Unavailable("invalid_response");
        }
    }

    private static final class Decoder {
        static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    }

    static ProviderQuotaSource.Quota parse(String preset, QuotaSettings settings, byte[] bytes, Instant now)
            throws ProviderQuotaSource.Unavailable {
        var data = Decoder.JSON.readTree(bytes);
        if (preset.equals("deepseek")) {
            var available = data.path("is_available");
            var rows = data.path("balance_infos");
            require(available.isBoolean() && rows.isArray() && rows.size() <= 2);
            var balances = new LinkedHashMap<String, ProviderQuotaSource.Money>();
            for (var row : rows) {
                String currency = text(row, "currency");
                require(Set.of("CNY", "USD").contains(currency) && !balances.containsKey(currency));
                balances.put(currency, new ProviderQuotaSource.Money(currency, money(row, "total_balance"),
                        money(row, "granted_balance"), money(row, "topped_up_balance")));
            }
            require(!balances.isEmpty() || !available.asBoolean());
            var selected = balances.get(settings.currency());
            var balance = selected == null ? null : new ProviderQuotaSource.Balance(selected.total(), settings.referenceBalance());
            return new ProviderQuotaSource.Quota(now, List.of(), balance, available.asBoolean(),
                    List.copyOf(balances.values()), List.of());
        }
        require(preset.equals("opencode-go"));
        var windows = new ArrayList<ProviderQuotaSource.Window>();
        var limited = new ArrayList<String>();
        for (String name : List.of("rolling", "weekly", "monthly")) {
            var row = data.path("usage").path(name);
            String status = text(row, "status");
            var percent = row.path("percent");
            Instant reset = Instant.parse(text(row, "resetsAt"));
            require(percent.isIntegralNumber() && percent.canConvertToInt() && percent.asInt() >= 0
                    && percent.asInt() <= 100 && reset.isAfter(now) && Set.of("ok", "rate-limited").contains(status));
            String id = name.equals("rolling") ? "5h" : name;
            if (status.equals("rate-limited")) limited.add(id);
            windows.add(new ProviderQuotaSource.Window(id, BigDecimal.valueOf(100 - percent.asInt()),
                    BigDecimal.valueOf(100), reset));
        }
        return new ProviderQuotaSource.Quota(now, windows, null, limited.isEmpty(), List.of(), limited);
    }

    private static BigDecimal money(JsonNode row, String field) throws ProviderQuotaSource.Unavailable {
        String raw = text(row, field);
        require(raw.matches("[0-9]{1,24}([.][0-9]{1,12})?"));
        return new BigDecimal(raw);
    }

    private static String text(JsonNode row, String name) throws ProviderQuotaSource.Unavailable {
        var value = row.path(name);
        require(value.isString());
        return value.asString();
    }

    private static void require(boolean ok) throws ProviderQuotaSource.Unavailable {
        if (!ok) throw new ProviderQuotaSource.Unavailable("invalid_response");
    }
}
