package com.xa.mass.llm.perf;

import com.google.gson.*;
import java.util.*;
import static com.xa.mass.llm.perf.Data.*;
import static java.nio.charset.StandardCharsets.UTF_8;

final class Workload {
    static final JsonObject CONFIG = resource("profiles.json");
    static final JsonObject SPEC = CONFIG.getAsJsonObject("delivery");
    static final int SEED = num(CONFIG, "seed");
    static final String SHORT = "short-stream-v1", A = "model-a", B = "model-b", C = "model-c";
    static final String[] TOOLS = {"read_file", "search", "read_log", "compare"};
    static final Map<String, Profile> PROFILES = profiles();

    record Profile(int input, double first, double duration, int hz, int size, int count, String tool) {
        boolean tools() {
            return tool != null;
        }

        String fragment(String cid, int i) {
            String s = sha(cid + ":" + i).repeat((size + 63) / 64).substring(0, size);
            if (tools() && i == 0)
                s = "{\"value\":\"" + s.substring(10);
            if (tools() && i == count - 1)
                s = s.substring(0, size - 2) + "\"}";
            return s;
        }

        JsonObject block(String id) {
            return tools() ? obj("type", "tool_use", "id", "tool_" + id, "name", tool, "input", obj())
                           : obj("type", "text", "text", "");
        }

        JsonObject answer(String id) {
            var text = new StringBuilder();
            for (int i = 0; i < count; i++)
                text.append(fragment(id, i));
            var result = block(id);
            if (tools())
                result.add("input", parse(text.toString()));
            else
                result.addProperty("text", text.toString());
            return result;
        }
    }

    static Map<String, Profile> profiles() {
        var result = new LinkedHashMap<String, Profile>();
        CONFIG.getAsJsonObject("profiles").entrySet().forEach(e -> {
            var p = e.getValue().getAsJsonObject();
            int first = num(p, "firstMs"), ms = num(p, "durationMs"), hz = num(p, "hz");
            result.put(e.getKey(),
                    new Profile(num(p, "inputKiB"), first, ms, hz, num(p, "size"),
                            (int) Math.ceil((ms - first) * hz / 1000.0), yes(p, "tool") ? "submit" : null));
        });
        result.put(SHORT, new Profile(1, 1, 8, 250, 64, 2, null));
        for (int kb : List.of(4, 128))
            result.put("context" + kb, new Profile(kb, 300, 2000, 20, 256, 34, null));
        for (int hz : List.of(5, 20, 80))
            result.put(hz == 5         ? "low"
                            : hz == 20 ? "medium"
                                       : "high",
                    new Profile(32, 300, 2000, hz, 5120 / hz, hz * 8 / 5, null));
        for (int s : List.of(2, 10, 30))
            for (int hz : List.of(1, 20))
                result.put("hold" + s + "-" + hz,
                        new Profile(32, 500, s * 1000, hz, 256, (int) Math.ceil((s - .5) * hz), null));
        return Map.copyOf(result);
    }

    static String mix(ReplayRandom rng) {
        double v = rng.fraction() * 100;
        for (var e : CONFIG.getAsJsonObject("mix").entrySet())
            if ((v -= e.getValue().getAsInt()) < 0)
                return e.getKey();
        throw new Failure("mix_weights");
    }

    record Position(int shard, int index, int kind, int parent, String id, double due) {}
    record Job(
            int rate, int seconds, int guard, int recovery, int speed, int shards, boolean multi, String nonce) {
        List<Position> plan() {
            return plan(false);
        }

        List<Position> plan(boolean manual) {
            int count = (seconds + guard * 2) * rate;
            List<Position> positions = new ArrayList<>(count);
            if (!multi) {
                for (int i = 0; i < count; i++)
                    positions.add(new Position(Math.floorMod(i % shards - i / shards, shards), i, -1, -1,
                            manual ? nonce + HexFormat.of().toHexDigits(i) : nonce + "-" + i, i / (double) rate));
                return positions;
            }
            int tail = speed == 10 ? 1 : 10;
            int gap = shards * Math.max(1, (int) Math.rint(rate * 8.0 / (5 * shards)));
            ReplayRandom rng = new ReplayRandom(SEED);
            for (int g = 0; g < (count + tail * recovery) / 5; g++) {
                int[] kinds = {0, 1, 1, 1, 2};
                rng.shuffle(kinds);
                for (int j = 0; j < 5; j++) {
                    int n = g * 5 + j;
                    positions.add(new Position(g % shards, g, kinds[j],
                            kinds[j] == 0 && (g / gap) % 2 != 0 ? g - gap : -1, nonce + "-" + g + "-" + j,
                            Math.min(n, count) / (double) rate + Math.max(0, n - count) / (double) tail));
                }
            }
            return positions;
        }
    }

    static JsonObject template(int kind) { return SPEC.getAsJsonArray("tasks").get(kind).getAsJsonObject(); }
    static int rounds(int kind) { return kind < 0 ? 1 : template(kind).getAsJsonArray("rounds").size(); }

    static ReplayRandom timing(String id, String phase) {
        String[] parts = id.substring(id.lastIndexOf('/') + 1).split("-");
        String pair = parts.length == 1 ? parts[0] : parts[parts.length - 2] + "', '" + parts[parts.length - 1];
        return new ReplayRandom(SEED + ":" + phase + ":['" + pair + "']");
    }

    static double toolWait(String id, int speed) { return (.2 + 1.8 * timing(id, "tool").fraction()) / speed; }
    static Profile profile(String cid) {
        String[] parts = cid.split("\\.");
        int n = parts.length;
        int kind = Integer.parseInt(parts[n - 3]), step = Integer.parseInt(parts[n - 2]),
            speed = Integer.parseInt(parts[n - 1]);
        check(speed == 1 || speed == 10, "load_speed");
        double first = (150 + timing(cid, "first").below(651)) / (double) speed;
        double duration = template(kind).getAsJsonArray("rounds").get(step).getAsDouble() * 1000 / speed;
        return new Profile(0, first, duration, 20, 64, (int) Math.ceil((duration - first) * 20 / 1000),
                step + 1 < rounds(kind) ? TOOLS[step] : null);
    }

    static JsonObject initial(String task, int kind) {
        var spec = template(kind);
        String text = task + " " + str(spec, "name") + " inspect the fixture project. ";
        return obj("role", "user", "content", text + "x".repeat(num(spec, "inputKiB") * 1024 - text.length()));
    }

    static void history(JsonArray messages, JsonObject block) {
        messages.add(obj("role", "assistant", "content", List.of(block)));
        if (str(block, "type").equals("tool_use")) {
            String id = str(block, "id");
            messages.add(obj("role", "user", "content",
                    List.of(obj("type", "tool_result", "tool_use_id", id, "content", "fixture-result-" + id))));
        }
    }

    static JsonObject schema() { return obj("type", "object", "properties", obj("value", obj("type", "string"))); }
    static byte[] request(String cid, String model, JsonArray messages, Profile p) {
        var body = obj("model", model, "max_tokens", 8192, "stream", true, "messages", messages, "metadata",
                obj("user_id", cid));
        if (p.tools())
            body.add("tools",
                    JSON.toJsonTree(List.of(
                            obj("name", p.tool, "description", "Inspect a fixture", "input_schema", schema()))));
        var bytes = JSON.toJson(body).getBytes(UTF_8);
        check(bytes.length <= 262144, "request_too_large");
        return bytes;
    }
    // Rebuild independently of the actual caller transcript, also when switching Providers.
    static void verifyHistory(String cid, JsonArray messages) {
        var parts = cid.split("\\.");
        String task = parts[0];
        int kind = Integer.parseInt(parts[1]), step = Integer.parseInt(parts[2]);
        var expected = new JsonArray();
        String[] pair = task.split("/");
        if (pair.length == 2) {
            String prior = pair[0] + ".0.0." + parts[3];
            expected.add(initial(pair[0], 0));
            history(expected, profile(prior).answer(prior));
        }

        expected.add(initial(pair[pair.length - 1], kind));
        for (int i = 0; i < step; i++) {
            String previous = task + "." + kind + "." + i + "." + parts[3];
            history(expected, profile(previous).answer(previous));
        }

        check(messages.equals(expected), "origin_history");
    }

    static byte[] payload(String cid, String model, String name, String mode) {
        Profile p = PROFILES.get(name);
        String prefix = cid + ":" + name + ":" + mode + ":";
        JsonObject message = obj("role", "user", "content", prefix);
        var body = obj("model", model, "max_tokens", 8192, "stream", true);
        var messages = new JsonArray();
        messages.add(message);
        body.add("messages", messages);
        if (p.tools()) {
            var schema = schema();
            schema.add("required", JSON.toJsonTree(List.of("value")));
            body.add("tools",
                    JSON.toJsonTree(List.of(obj("name", "submit", "description", "Return the fixture value",
                            "input_schema", schema))));
            body.add("tool_choice", obj("type", "tool", "name", "submit"));
        }

        int size = p.input * 1024;
        message.addProperty("content", prefix + "x".repeat(size - JSON.toJson(body).getBytes(UTF_8).length));
        byte[] data = JSON.toJson(body).getBytes(UTF_8);
        check(data.length == size, "request_size");
        return data;
    }
}
