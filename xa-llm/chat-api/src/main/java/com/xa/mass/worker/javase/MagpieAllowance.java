package com.xa.mass.worker.javase;

import com.xa.mass.shortsse.ProviderQuotaSource.*;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import tools.jackson.databind.JsonNode;

/** Only the normalized observation outlives a single directory read. Never expose a card or pin. */
public final class MagpieAllowance {
    private MagpieAllowance() {}

    @io.swagger.v3.oas.annotations.media.Schema(name = "LlmMagpieObservation")
    public record Extra(String reason, BigDecimal remaining) {}
    @io.swagger.v3.oas.annotations.media.Schema(name = "LlmMagpieDetails")
    public record Details(String provider, Instant readAt, List<Window> candidates, List<Extra> other,
                          BigDecimal balance, String confirmation) {}
    record Sample(String binding, Details details, Quota quota, String issue) {}
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final Map<String, String> NAMES = Map.of(
            "5 hours", "5h", "5h", "5h", "1 day", "daily", "daily", "daily", "7 days", "weekly", "weekly", "weekly");

    static String provider(MessagesProvider upstream) {
        String provider = null;
        for (String model : upstream.models()) {
            String target = upstream.channel.single().modelMapping().get(model);
            int slash = target.indexOf('/');
            if (slash <= 0 || slash == target.length() - 1) return null;
            String prefix = target.substring(0, slash);
            if (!ApiProviderConfig.validId(prefix) || Set.of("auto", "group").contains(prefix)
                    || provider != null && !prefix.equals(provider)) return null;
            provider = prefix;
        }
        return provider;
    }

    // Group once for all instances covered by this credential. This object is never cached across polls.
    static final class Directory {
        private final Map<String, List<JsonNode>> accounts = new HashMap<>();
        private final Map<String, List<JsonNode>> cards = new HashMap<>();
        Directory(JsonNode roster, JsonNode quotas) throws Unavailable {
            for (var row : rows(roster)) {
                if (!row.path("on").isBoolean()) throw new Unavailable("invalid_response");
                if (row.path("on").asBoolean())
                    accounts.computeIfAbsent(string(row, "provider"), k -> new ArrayList<>()).add(row);
            }
            for (var row : rows(quotas)) {
                if (row.path("pin").isString())
                    cards.computeIfAbsent(row.path("pin").asString(), k -> new ArrayList<>()).add(row);
            }
        }

        Sample match(ProviderConfig config, String expected, Instant now, Sample prior) throws Unavailable {
            var upstream = config.upstream();
            String provider = provider(upstream);
            if (provider == null) throw new Unavailable("model_scope");
            var matches = accounts.getOrDefault(provider, List.of());
            if (matches.size() != 1) throw new Unavailable("account_ambiguous");
            var account = matches.getFirst();
            var models = new HashSet<String>();
            if (!account.path("models").isArray()) throw new Unavailable("model_scope");
            for (var m : account.path("models")) {
                if (!m.isString()) throw new Unavailable("model_scope");
                models.add(provider + "/" + m.asString());
            }
            var mappings = new TreeMap<String, String>();
            for (var id : upstream.models()) {
                String target = upstream.channel.single().modelMapping().get(id);
                if (!models.contains(target)) throw new Unavailable("model_scope");
                mappings.put(id, target);
            }
            String pin = string(account, "pin");
            var found = cards.getOrDefault(pin, List.of());
            if (!pin.equals(provider + "/" + string(account, "id")) || found.size() != 1)
                throw new Unavailable("account_ambiguous");
            var row = found.getFirst();
            if (!provider.equals(string(row, "provider")) || row.has("from") || row.has("sharedBalance")
                    || row.has("creditsPool")) throw new Unavailable("account_ambiguous");
            if (row.has("readError") || row.has("error")) throw new Unavailable("upstream");
            return normalize(row, provider, digest(pin, mappings), expected, config.quota().accountWindows(), now, prior);
        }

        private static JsonNode rows(JsonNode response) throws Unavailable {
            var rows = response.path("data");
            if (!rows.isArray() || rows.size() > 10_000) throw new Unavailable("invalid_response");
            return rows;
        }
    }

    private static String digest(String pin, Map<String, String> mappings) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            for (var e : mappings.entrySet()) {
                digest.update((e.getKey() + "\n" + e.getValue() + "\n").getBytes(StandardCharsets.UTF_8));
            }
            return HexFormat.of().formatHex(digest.digest(pin.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private static Sample normalize(JsonNode row, String provider, String binding, String expected, List<String> required,
                                    Instant now, Sample prior) throws Unavailable {
        var at = row.has("readAt") ? Instant.parse(string(row, "readAt")) : null;
        var windows = row.path("windows");
        if (!windows.isArray() || windows.size() > 32) throw new Unavailable("invalid_response");
        var candidates = new LinkedHashMap<String, Window>();
        var other = new ArrayList<Extra>();
        var seen = new HashSet<String>();
        for (var w : windows) {
            String id = NAMES.get(string(w, "name").toLowerCase(Locale.ROOT));
            if (id != null && !seen.add(id)) throw new Unavailable("invalid_response");
            if (w.has("notReadSince") || w.has("text") || w.has("unlimited")) {
                other.add(new Extra(w.has("notReadSince") ? "pending" : w.has("unlimited") ? "unlimited" : "text", null));
                continue;
            }
            BigDecimal left = percent(w.path("remaining"));
            if (left.add(percent(w.path("used"))).subtract(HUNDRED).abs().compareTo(new BigDecimal("0.000000001")) > 0)
                throw new Unavailable("invalid_response");
            if (id == null || w.has("pool") || w.has("lane") || w.has("model") || w.has("forModels")
                    || w.has("models") || w.has("aside") || w.has("apart") || w.has("credits") || w.has("group")
                    || w.has("balance") || w.has("free") || w.has("marker")) {
                other.add(new Extra("limited_scope", left));
                continue;
            }
            Instant reset = w.has("resetsAt") ? Instant.parse(string(w, "resetsAt")) : null;
            if (reset == null || !reset.isAfter(now)) {
                other.add(new Extra("pending", null));
                continue;
            }
            candidates.put(id, new Window(id, left, HUNDRED, reset));
        }
        String raw = row.path("balance").asString("");
        BigDecimal balance = raw.matches("[0-9]{1,16}([.][0-9]{1,8})?") ? new BigDecimal(raw) : null;
        String issue = at == null ? "missing_time" : candidates.isEmpty() ? "display_only"
                : expected != null && !binding.equals(expected) ? "account_changed"
                : !candidates.keySet().containsAll(required) ? "incomplete_windows" : null;
        var all = List.copyOf(candidates.values());
        var selected = required.isEmpty() ? all : required.stream().map(candidates::get).toList();
        var quota = issue == null ? new Quota(at, selected, null) : null;
        String confirmation = prior != null && binding.equals(prior.binding) ? prior.details.confirmation()
                : UUID.randomUUID().toString();
        return new Sample(binding, new Details(provider, at, all, List.copyOf(other), balance, confirmation), quota, issue);
    }

    private static BigDecimal percent(JsonNode value) throws Unavailable {
        if (!value.isNumber()) throw new Unavailable("invalid_response");
        BigDecimal n = value.decimalValue();
        if (n.signum() < 0 || n.compareTo(HUNDRED) > 0 || n.scale() > 48 || n.scale() < -48)
            throw new Unavailable("invalid_response");
        return n;
    }

    private static String string(JsonNode row, String field) throws Unavailable {
        if (!row.path(field).isString() || row.path(field).asString().isBlank()) throw new Unavailable("invalid_response");
        return row.path(field).asString();
    }
}
