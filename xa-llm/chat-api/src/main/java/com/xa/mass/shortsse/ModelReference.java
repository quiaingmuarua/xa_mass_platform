package com.xa.mass.shortsse;

import static com.xa.mass.shortsse.UsagePricing.*;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.List;
import com.xa.mass.worker.javase.ModelProfile;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/** The library and Usage share one immutable deployment snapshot. No network or disk reads per call. */
final class ModelReference {
    private record Key(String maker, String id) {}
    private final Map<String,Object> document;
    private record Entry(Price price, ModelProfile profile) {}
    private static final Entry UNKNOWN = new Entry(NONE,null);
    private final Map<Key,Entry> index;
    private final Map<Key,Entry> officialNames;

    static ModelReference load(String path) throws IOException {
        try (var input = path.isBlank() ? ModelReference.class.getResourceAsStream("/models.catalog")
                : Files.newInputStream(Path.of(path))) {
            if (input == null) throw new IOException("Missing XA LLM model reference");
            byte[] data = input.readNBytes(20_000_001);
            if (data.length > 20_000_000) throw new IOException("Oversized XA LLM model reference");
            return new ModelReference(data);
        }
    }

    ModelReference(byte[] data) {
        var json = new ObjectMapper();
        document = Map.copyOf(json.readValue(data, new TypeReference<Map<String,Object>>() {}));
        if (!Integer.valueOf(1).equals(document.get("format")) ||
                !(document.get("models") instanceof Map<?,?> models) || models.isEmpty())
            throw new IllegalArgumentException("Invalid model reference");
        long date = Long.parseLong(LocalDate.parse((String)document.get("date")).toString().replace("-", ""));
        var prices = new HashMap<Key,Entry>();
        var names = new HashMap<Key,Entry>();
        for (var entry : models.entrySet()) {
            String canonical = (String)entry.getKey();
            int slash = canonical.indexOf('/');
            if (slash < 1 || slash == canonical.length()-1) throw new IllegalArgumentException("Invalid model ID");
            String lab = canonical.substring(0, slash);
            String maker = switch (lab) {
                case "moonshotai" -> "moonshot";
                case "zhipuai" -> "zhipu";
                case "alibaba" -> "qwen";
                default -> lab;
            };
            var offers = ((Map<?,?>)entry.getValue()).get("prices");
            var rates = new java.util.HashSet<Rates>();
            var upstreams = new java.util.HashSet<String>();
            boolean conditional=false, unknown=false;
            if (offers instanceof java.util.List<?> list) for (var item : list) {
                var offer = (Map<?,?>)item;
                if (!lab.equals(offer.get("provider"))) throw new IllegalArgumentException("Wrong price provider");
                if (offer.get("conditional") instanceof Boolean limited) conditional|=limited;
                else unknown=true;
                rates.add(json.convertValue(offer.get("rates"), Rates.class));
                if (offer.get("upstream") instanceof String name && !name.isBlank()) upstreams.add(name);
            }
            var price = rates.size() == 1 ? new Price(date, rates.iterator().next(),
                    conditional ? Boolean.TRUE : unknown ? null : Boolean.FALSE) : NONE;
            var match = new Entry(price, facts((Map<?,?>)entry.getValue()));
            for (String id : List.of(canonical, canonical.substring(slash+1)))
                prices.merge(new Key(maker,id), match, (a,b) -> UNKNOWN);
            // A second canonical target is ambiguous even if today's rates happen to agree.
            for (String id : upstreams) names.merge(new Key(maker,id), match, (a,b) -> UNKNOWN);
        }
        index = Map.copyOf(prices);
        officialNames = Map.copyOf(names);
    }

    Map<String,Object> document() { return document; }

    private static Integer limit(Object raw) {
        return raw instanceof Integer n && n > 0 ? n : null;
    }

    private static ModelProfile facts(Map<?,?> m) {
        // An imprecise release month or a zero sentinel is not a published day or limit.
        String date = m.get("released") instanceof String s && s.length() == 10 ? s : null;
        var inputs = m.get("images") instanceof Boolean images ?
                (images ? List.of("text","image") : List.of("text")) : null;
        var limits = new ModelProfile.ProfileSpecifications(limit(m.get("context")), null, limit(m.get("output")),
                null, null, null, null);
        var features = new ModelProfile.ProfileCapabilities((Boolean)m.get("reasoning"),(Boolean)m.get("tools"),null,null);
        return new ModelProfile((String)m.get("family"),date,inputs,List.of("text"),limits,features,null);
    }

    Price price(String maker, String id) { return lookup(maker,id).price; }

    ModelProfile profile(String maker, String id, ModelProfile local) {
        var base = lookup(maker,id).profile;
        if (base == null) return local;
        if (local == null) return base;
        var s = local.specifications();
        var c = local.capabilities();
        return new ModelProfile(prefer(local.family(),base.family()), prefer(local.releasedAt(),base.releasedAt()),
                prefer(local.inputModalities(),base.inputModalities()), prefer(local.outputModalities(),base.outputModalities()),
                s == null ? base.specifications() : new ModelProfile.ProfileSpecifications(
                        prefer(s.contextWindow(),base.specifications().contextWindow()),s.maxInputTokens(),
                        prefer(s.maxOutputTokens(),base.specifications().maxOutputTokens()),null,null,null,null),
                c == null ? base.capabilities() : new ModelProfile.ProfileCapabilities(
                        prefer(c.reasoning(),base.capabilities().reasoning()),prefer(c.toolCalling(),base.capabilities().toolCalling()),
                        c.structuredOutput(),null), local.source());
    }

    private static <T> T prefer(T local, T base) { return local == null ? base : local; }

    private Entry lookup(String maker, String id) {
        if (maker == null || id == null) return UNKNOWN;
        String owner = maker.toLowerCase(Locale.ROOT);
        var key = new Key(owner, id);
        var exact = index.get(key);
        if (exact != null) return exact;
        if (id.endsWith("-coding")) {
            var base = index.get(new Key(owner, id.substring(0, id.length()-7)));
            if (base != null) return base;
        }
        return officialNames.getOrDefault(key, UNKNOWN);
    }
}
