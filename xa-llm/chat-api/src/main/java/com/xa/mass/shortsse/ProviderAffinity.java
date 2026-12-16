package com.xa.mass.shortsse;

import com.xa.mass.kernel.assignment.WorkerQuery;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** A hint for the next Item. No input, credentials, Worker reservations or persistent state. */
final class ProviderAffinity {
    static final int MAX = 4096;
    private static final long TTL = TimeUnit.MINUTES.toNanos(30);
    private final SecretKeySpec key;
    private final LongSupplier clock;
    private final boolean enabled;
    private final LinkedHashMap<String, Slot> slots = new LinkedHashMap<>(64, .75f, true);

    private static final class Slot {
        long accessed;
        final AtomicReference<Provider> provider = new AtomicReference<>();
    }

    ProviderAffinity(boolean enabled, LongSupplier clock) {
        this.enabled = enabled;
        this.clock = clock;
        byte[] secret = new byte[32];
        new SecureRandom().nextBytes(secret);
        key = new SecretKeySpec(secret, "HmacSHA256");
    }

    record Provider(String hostKey, String providerId) {
        String header() {
            return java.net.URLEncoder.encode(hostKey, StandardCharsets.UTF_8).replace("+", "%20") + "/" + providerId;
        }
    }

    record Selection(ChatResources.Model model, boolean enabled, Slot slot, Provider preferred) {
        WorkerQuery selector() {
            if (slot == null) return new WorkerQuery(model.queryFunction(), model.target());
            var input = new LinkedHashMap<String, Object>(model.target());
            input.put("$order", preferred == null ? Map.of("random", true)
                    : Map.of("preferred", Map.of("host", preferred.hostKey(), "provider", preferred.providerId())));
            return new WorkerQuery(model.queryFunction(), input);
        }

        String classification(Provider actual) {
            if (slot == null) return "independent";
            if (preferred == null) return "initial";
            return preferred.equals(actual) ? "reused" : "borrowed";
        }

        void delivered(Provider actual) {
            // Eviction detaches this object. A late writer cannot update a replacement slot.
            if (slot != null) slot.provider.compareAndSet(null, actual);
        }
    }

    Selection select(ChatResources.Model model, String caller, HttpServletRequest request) {
        if (!enabled) return new Selection(model, false, null, null);
        String header = sessionHeader(request);
        var values = Collections.list(request.getHeaders(header));
        if (values.isEmpty()) return new Selection(model, true, null, null);
        String id = values.getFirst();
        if (values.size() != 1 || id.isBlank() || id.length() > 512 || id.indexOf(',') >= 0
                || id.chars().anyMatch(Character::isISOControl))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var slot = access(digest(caller, ChatChannel.PROJECT, header, id, model.modelId()));
        return new Selection(model, true, slot, slot.provider.get());
    }

    static String sessionHeader(HttpServletRequest request) {
        var agents = Collections.list(request.getHeaders("User-Agent"));
        if (agents.size() == 1) {
            var agent = agents.getFirst();
            if (agent.startsWith("claude-cli/")) return "x-claude-code-session-id";
            if (agent.toLowerCase(Locale.ROOT).startsWith("opencode/")) return "x-opencode-session";
        }
        return "X-XA-Session-Id";
    }

    private String digest(String... parts) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            for (String part : parts) {
                mac.update(part.getBytes(StandardCharsets.UTF_8));
                mac.update((byte) 0);
            }
            return HexFormat.of().formatHex(mac.doFinal());
        } catch (GeneralSecurityException unavailable) {
            throw new IllegalStateException("Session digest unavailable", unavailable);
        }
    }

    private synchronized Slot access(String id) {
        long now = clock.getAsLong();
        while (!slots.isEmpty() && now - slots.firstEntry().getValue().accessed >= TTL) slots.pollFirstEntry();
        var slot = slots.computeIfAbsent(id, ignored -> new Slot());
        slot.accessed = now;
        if (slots.size() > MAX) slots.pollFirstEntry();
        return slot;
    }

    synchronized int size() { return slots.size(); }
}
