package com.xa.mass.server.user;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.concurrent.ConcurrentHashMap;

/** Session reads are lock free. Only issuance and revocation maintain the eviction indexes. */
final class BrowserSessions {
    static final Duration TTL = Duration.ofDays(7);
    private static final SecureRandom RANDOM = new SecureRandom();
    private final Clock clock;
    private final int capacity;
    private final ConcurrentHashMap<String, Login> active = new ConcurrentHashMap<>();
    private final LinkedHashMap<String, Long> expiry = new LinkedHashMap<>();
    private final HashMap<String, LinkedHashSet<String>> owners = new HashMap<>();

    record Login(String userId, String provider, String instance, String csrf, long expiresAt) {
        @Override public String toString() { return "BrowserLogin"; }
    }
    record Issued(String token, Login login) {
        @Override public String toString() { return "IssuedLogin"; }
    }

    BrowserSessions() { this(Clock.systemUTC(), 50_000); }
    BrowserSessions(Clock clock, int capacity) {
        this.clock = clock;
        this.capacity = capacity;
    }

    static String random() {
        var bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    Login lookup(String token) {
        if (token == null || token.length() != 43) return null;
        var login = active.get(UserDirectory.hash(token));
        return login != null && clock.millis() < login.expiresAt() ? login : null;
    }

    synchronized Issued issue(String id, String provider, String previous) {
        var now = clock.millis();
        while (!expiry.isEmpty() && expiry.firstEntry().getValue() <= now) remove(expiry.firstEntry().getKey());
        if (previous != null) remove(UserDirectory.hash(previous));
        var user = owners.get(id);
        if (user != null && user.size() >= 10) remove(user.getFirst());
        if (active.size() >= capacity) throw new IllegalStateException("Browser session capacity reached");
        var token = random();
        var key = UserDirectory.hash(token);
        var login = new Login(id, provider, random(), random(), now + TTL.toMillis());
        owners.computeIfAbsent(id, ignored -> new LinkedHashSet<>()).add(key);
        expiry.put(key, login.expiresAt());
        active.put(key, login);
        return new Issued(token, login);
    }

    synchronized void logout(String token) {
        if (token != null) remove(UserDirectory.hash(token));
    }

    synchronized void revoke(String id, String provider) {
        var user = owners.get(id);
        if (user == null) return;
        for (var key : java.util.List.copyOf(user))
            if (provider == null || active.get(key).provider().equals(provider)) remove(key);
    }

    private void remove(String key) {
        var login = active.remove(key);
        if (login == null) return;
        expiry.remove(key);
        var user = owners.get(login.userId());
        user.remove(key);
        if (user.isEmpty()) owners.remove(login.userId());
    }
}
