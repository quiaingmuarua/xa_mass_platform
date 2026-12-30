package com.xa.mass.shortsse;

import static com.xa.mass.shortsse.UsagePricing.*;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/** The library and Usage share one immutable deployment snapshot. No network or disk reads per call. */
final class ModelReference {
    private record Key(String maker, String id) {}
    private final Map<String,Object> document;
    private final Map<Key,Price> index;
    private final Map<Key,Price> officialNames;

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
        var prices = new HashMap<Key,Price>();
        var names = new HashMap<Key,Price>();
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
            for (String id : java.util.List.of(canonical, canonical.substring(slash+1)))
                prices.merge(new Key(maker,id), price, (a,b) -> NONE);
            // A second canonical target is ambiguous even if today's rates happen to agree.
            for (String id : upstreams) names.merge(new Key(maker,id), price, (a,b) -> NONE);
        }
        index = Map.copyOf(prices);
        officialNames = Map.copyOf(names);
    }

    Map<String,Object> document() { return document; }

    Price price(String maker, String id) {
        if (maker == null || id == null) return NONE;
        String owner = maker.toLowerCase(Locale.ROOT);
        var key = new Key(owner, id);
        var exact = index.get(key);
        if (exact != null) return exact;
        if (id.endsWith("-coding")) {
            var base = index.get(new Key(owner, id.substring(0, id.length()-7)));
            if (base != null) return base;
        }
        return officialNames.getOrDefault(key, NONE);
    }
}
