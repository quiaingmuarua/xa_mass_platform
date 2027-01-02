package com.xa.mass.worker.javase;

import java.io.IOException;
import java.util.concurrent.TimeUnit;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;
import java.util.regex.Pattern;
import okhttp3.Dns;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.UpstreamAccess;

/** Only the online Host accepts network destinations from a browser. */
record ManagedOrigin(UpstreamAccess access, Dns dns) {
    private enum Range { PUBLIC, LOOPBACK, PRIVATE, RESERVED, PROXY }
    private static final class Denied extends UnknownHostException {
        Denied(String reason) { super(reason); }
    }

    private static final ManagedOrigin PUBLIC = new ManagedOrigin(UpstreamAccess.PUBLIC_ONLY, Dns.SYSTEM);
    private static final Pattern NUMERIC = Pattern.compile("(?i)(?:0x[0-9a-f]+|[0-9]+)(?:\\.(?:0x[0-9a-f]+|[0-9]+))*");
    private static final Pattern IPV4 = Pattern.compile("(?:0|[1-9][0-9]{0,2})(?:\\.(?:0|[1-9][0-9]{0,2})){3}");
    private static final byte[] MAPPED_PREFIX = {0,0,0,0,0,0,0,0,0,0,-1,-1};

    static String origin(URI url) {
        String root = HttpUrl.get(url).resolve("/").toString();
        return root.substring(0, root.length() - 1);
    }

    static void validate(URI uri) {
        validate(uri, false);
    }

    // Validate the saved shape even if this deployment no longer permits its use.
    static void validate(URI uri, boolean local) {
        String host = uri.getHost();
        int port = uri.getPort();
        if (!"https".equals(uri.getScheme()) && !(local && "http".equals(uri.getScheme()))
                || host == null || host.endsWith(".") || host.contains("%")
                || !local && (!host.matches(".*[.][a-zA-Z][a-zA-Z0-9-]*") || port != -1 && port != 443)
                || port == 0 || port > 65535 || uri.toASCIIString().length() > 2048
                || uri.getRawUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                || !uri.getRawAuthority().equals(host + (port < 0 ? "" : ":" + port))
                || !uri.getRawPath().endsWith("/v1/messages") && !ApiProviderConfig.responsesEndpoint(uri)
                && (local || !ApiProviderConfig.videoEndpoint(uri)))
            throw ProviderConfig.invalid("endpoint");
        var url = HttpUrl.get(uri.toASCIIString());
        if (!url.encodedPath().equals(uri.getRawPath())
                || !host.startsWith("[") && !url.host().equalsIgnoreCase(host))
            throw ProviderConfig.invalid("endpoint");
        if (host.startsWith("[") && !url.host().contains(":")) throw ProviderConfig.invalid("endpoint");
        literal(url.host());
    }

    // OkHttp can connect to IP literals without ever invoking Dns.lookup.
    private static InetAddress literal(String host) {
        try {
            if (!host.contains(":")) {
                if (!NUMERIC.matcher(host).matches()) return null;
                if (!IPV4.matcher(host).matches()) throw ProviderConfig.invalid("endpoint");
                var bytes = new byte[4];
                var parts = host.split("\\.");
                for (int i = 0; i < 4; i++) {
                    int value = Integer.parseInt(parts[i]);
                    if (value > 255) throw ProviderConfig.invalid("endpoint");
                    bytes[i] = (byte) value;
                }
                return InetAddress.getByAddress(bytes);
            }
            // IPv6 is already parsed and canonicalized by HttpUrl above.
            var result = InetAddress.getByName(host);
            if (result.getAddress().length != 16) throw ProviderConfig.invalid("endpoint");
            return result;
        } catch (UnknownHostException invalid) {
            throw ProviderConfig.invalid("endpoint");
        }
    }

    private static Range range(InetAddress a) {
        byte[] b = a.getAddress();
        if (b.length == 16 && java.util.Arrays.equals(b, 0, 12, MAPPED_PREFIX, 0, 12)) {
            try { return range(InetAddress.getByAddress(java.util.Arrays.copyOfRange(b, 12, 16))); }
            catch (UnknownHostException invalid) { return Range.RESERVED; }
        }
        if (a.isLoopbackAddress()) return Range.LOOPBACK;
        if (b.length == 4) {
            if ((b[0] & 255) == 198 && (b[1] & 254) == 18) return Range.PROXY;
            if (a.isSiteLocalAddress()) return Range.PRIVATE;
            if ((b[0] & 255) == 168 && b[1] == 63 && (b[2] & 255) == 129 && b[3] == 16) return Range.RESERVED;
        } else if ((b[0] & 254) == 252) {
            // The EC2 instance and container metadata endpoints also have ULA addresses.
            if ((b[0] & 255) == 253 && b[1] == 0 && b[2] == 14 && (b[3] & 255) == 194) return Range.RESERVED;
            return Range.PRIVATE;
        }
        return publicAddress(a) ? Range.PUBLIC : Range.RESERVED;
    }

    private static Range expected(String host, boolean local) {
        if (!local) return Range.PUBLIC;
        var ip = literal(host);
        return "localhost".equals(host) || ip != null && ip.isLoopbackAddress() ? Range.LOOPBACK : Range.PRIVATE;
    }

    String restriction(URI endpoint, boolean local) {
        if (!local) return null;
        if (access == UpstreamAccess.PUBLIC_ONLY) return "private_disabled";
        if ("http".equals(endpoint.getScheme()) && access != UpstreamAccess.PRIVATE_HTTP
                && expected(HttpUrl.get(endpoint).host(), true) != Range.LOOPBACK) return "private_http_disabled";
        return null;
    }

    void check(URI endpoint, boolean local) {
        try { validate(endpoint, local); }
        catch (IllegalArgumentException invalid) { throw new Failure(400, "endpoint_invalid"); }
        String denied = restriction(endpoint, local);
        if (denied != null) throw new Failure(400, denied);
        String host = HttpUrl.get(endpoint).host();
        try { resolve(dns, host, expected(host, local)); }
        catch (UnknownHostException error) { throw new Failure(400, reason(error)); }
    }

    static String reason(UnknownHostException error) {
        return error instanceof Denied ? error.getMessage() : "dns_unresolved";
    }

    static List<InetAddress> resolve(Dns dns, String host) throws UnknownHostException {
        return resolve(dns, host, Range.PUBLIC);
    }

    private static List<InetAddress> resolve(Dns dns, String host, Range wanted) throws UnknownHostException {
        var ip = literal(host);
        var addresses = ip == null ? List.copyOf(dns.lookup(host)) : List.of(ip);
        if (addresses.isEmpty()) throw new Denied("dns_unresolved");
        Range first = range(addresses.getFirst());
        for (int i = 1; i < addresses.size(); i++)
            if (range(addresses.get(i)) != first) throw new Denied("address_mixed");
        if (first == Range.PROXY) throw new Denied("dns_proxy");
        if (first != wanted) throw new Denied(wanted == Range.PUBLIC && first != Range.RESERVED
                ? "address_private" : "address_restricted");
        return addresses;
    }

    // Reject special-use networks even when InetAddress doesn't classify them as site-local.
    static boolean publicAddress(InetAddress address) {
        byte[] b = address.getAddress();
        int first = b[0] & 255, second = b[1] & 255, third = b[2] & 255;
        if (b.length == 4) {
            return !(first == 0 || first == 10 || first == 127 || first >= 224
                    || first == 100 && second >= 64 && second <= 127
                    || first == 169 && second == 254 || first == 172 && second >= 16 && second <= 31
                    || first == 192 && (second == 168 || second == 0 && (third == 0 || third == 2)
                    || second == 88 && third == 99 || second == 31 && third == 196
                    || second == 52 && third == 193 || second == 175 && third == 48)
                    || first == 198 && (second == 18 || second == 19 || second == 51 && third == 100)
                    || first == 203 && second == 0 && third == 113);
        }
        int fourth = b[3] & 255;
        return (first & 0xe0) == 0x20 && !(first == 0x20 && (second == 2 ||
                second == 1 && (third < 2 || third == 0xd && fourth == 0xb8))
                || first == 0x26 && second == 0x20 && third == 0 && fourth == 0x4f
                || first == 0x3f && second == 0xff && third < 0x10);
    }

    static OkHttpClient singleGet(OkHttpClient transport, int seconds) {
        return transport.newBuilder().callTimeout(seconds, TimeUnit.SECONDS)
                .readTimeout(seconds, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false)
                .retryOnConnectionFailure(false)
                // OkHttp can otherwise follow a 503 Retry-After: 0 even with connection retry off.
                .addNetworkInterceptor(chain -> {
                    var guard = chain.request().tag(java.util.concurrent.atomic.AtomicBoolean.class);
                    if (guard == null || !guard.compareAndSet(false, true)) throw new IOException("Repeated metadata GET");
                    return chain.proceed(chain.request());
                }).build();
    }

    static OkHttpClient client() {
        return PUBLIC.transport(Range.PUBLIC);
    }

    OkHttpClient client(URI endpoint, boolean local) {
        check(endpoint, local);
        return transport(expected(HttpUrl.get(endpoint).host(), local));
    }

    // The instance has one client. Re-check each DNS answer against that address's
    // own range, even when the same instance mixes local and public protocols.
    OkHttpClient client(MessagesProvider upstream) {
        var allowed = new java.util.HashMap<String,Range>();
        for (String protocol : upstream.modelsByProtocol.keySet()) {
            var route = upstream.channel.protocols.get(protocol);
            check(route.endpoint(), route.hostAddress());
            var host = HttpUrl.get(route.endpoint()).host();
            var range = expected(host, route.hostAddress());
            var previous = allowed.put(host, range);
            if (previous != null && previous != range) throw new Failure(400, "address_mixed");
        }
        return MessagesProvider.http().newBuilder().proxy(Proxy.NO_PROXY).dns(host -> {
            var range = allowed.get(host);
            if (range == null) throw new Denied("address_restricted");
            return resolve(dns, host, range);
        }).build();
    }

    private OkHttpClient transport(Range range) {
        return MessagesProvider.http().newBuilder().proxy(Proxy.NO_PROXY)
                .dns(host -> resolve(dns, host, range)).build();
    }
}
