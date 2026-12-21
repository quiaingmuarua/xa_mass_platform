package com.xa.mass.worker.javase;

import java.io.IOException;
import java.util.concurrent.TimeUnit;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;
import okhttp3.Dns;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;

/** Only the online Host accepts network destinations from a browser. */
final class ManagedOrigin {
    private ManagedOrigin() {}

    static void validate(URI uri) {
        // Require a public DNS name. Literal and alternate numeric IP spellings can bypass OkHttp DNS.
        String host = uri.getHost();
        if (!"https".equals(uri.getScheme()) || host == null || !host.contains(".")
                || !host.matches("[a-zA-Z0-9.-]+") || host.endsWith(".") || !host.matches(".*[.][a-zA-Z][a-zA-Z0-9-]*")
                || uri.getPort() != -1 && uri.getPort() != 443 || uri.toASCIIString().length() > 2048
                || uri.getRawUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                || !uri.getRawPath().endsWith("/v1/messages"))
            throw ProviderConfig.invalid("endpoint");
        var url = HttpUrl.get(uri.toASCIIString());
        if (!url.host().equalsIgnoreCase(host) || !url.encodedPath().equals(uri.getRawPath()))
            throw ProviderConfig.invalid("endpoint");
    }

    static List<InetAddress> resolve(Dns dns, String host) throws UnknownHostException {
        var addresses = List.copyOf(dns.lookup(host));
        if (addresses.isEmpty() || addresses.stream().anyMatch(a -> !publicAddress(a)))
            throw new UnknownHostException("Restricted destination");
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
        return MessagesProvider.http().newBuilder().proxy(Proxy.NO_PROXY)
                .dns(host -> resolve(Dns.SYSTEM, host)).build();
    }
}
