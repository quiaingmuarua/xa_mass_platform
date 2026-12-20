package com.xa.mass.llm.perf;

import com.google.gson.*;
import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import static java.nio.charset.StandardCharsets.UTF_8;

/** All public artifacts are written from explicit aggregate fields. */
final class Data {
    static final Gson JSON = new GsonBuilder().disableHtmlEscaping().serializeNulls().create();
    static JsonObject obj(Object... pairs) {
        var o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) {
            Object value = pairs[i + 1];
            o.add((String) pairs[i], value instanceof JsonElement e ? e : JSON.toJsonTree(value));
        }

        return o;
    }

    static JsonObject parse(String s) { return JsonParser.parseString(s).getAsJsonObject(); }
    static String str(JsonObject o, String key) {
        return !o.has(key) || o.get(key).isJsonNull() ? "" : o.get(key).getAsString();
    }

    static int num(JsonObject o, String key) { return o.get(key).getAsInt(); }
    static double d(JsonObject o, String key) { return o.get(key).getAsDouble(); }
    static boolean yes(JsonObject o, String key) { return o.has(key) && o.get(key).getAsBoolean(); }
    static JsonObject read(Path file) throws IOException { return parse(Files.readString(file)); }
    static void write(Path file, Object value) throws IOException {
        Path tmp = Files.createTempFile(file.getParent(), ".writing-", ".tmp");
        Files.writeString(tmp, JSON.toJson(value) + "\n");
        Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    static void append(Path file, Object value) throws IOException {
        Files.writeString(file, JSON.toJson(value) + "\n", StandardOpenOption.APPEND, StandardOpenOption.CREATE);
    }

    static List<JsonObject> lines(Path file) throws IOException {
        try (var input = Files.lines(file)) {
            return input.map(Data::parse).toList();
        }
    }

    static void check(boolean ok, String kind) {
        if (!ok)
            throw new Failure(kind);
    }

    static final class Failure extends RuntimeException {
        Failure(String category) { super(category); }
    }

    static double now() { return System.nanoTime() / 1e9; }
    static void until(double due) throws InterruptedException {
        long left;
        while ((left = (long) ((due - now()) * 1e9)) > 0) {
            LockSupport.parkNanos(left);
            if (Thread.interrupted())
                throw new InterruptedException();
        }
    }

    static byte[] hash(String algorithm, byte[] value) {
        try {
            return MessageDigest.getInstance(algorithm).digest(value);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String sha(byte[] bytes) { return HexFormat.of().formatHex(hash("SHA-256", bytes)); }
    static String sha(String text) { return sha(text.getBytes(UTF_8)); }
    static String digest(Path path) throws IOException { return sha(Files.readAllBytes(path)); }
    static JsonObject resource(String file) {
        try (var in = Data.class.getResourceAsStream("/" + file)) {
            return parse(new String(Objects.requireNonNull(in).readAllBytes(), UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static void count(Map<String, Integer> counts, String key) { counts.merge(key, 1, Integer::sum); }
    static double round(double n, int digits) {
        double scale = Math.pow(10, digits);
        return Math.rint(n * scale) / scale;
    }

    static void stop(Process p) throws InterruptedException {
        if (p.isAlive()) {
            p.destroy();
            if (!p.waitFor(5, TimeUnit.SECONDS))
                p.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
        }

        check(!p.isAlive(), "process_survived");
    }
}
