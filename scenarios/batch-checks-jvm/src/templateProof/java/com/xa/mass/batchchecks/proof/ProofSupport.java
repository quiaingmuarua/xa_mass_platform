package com.xa.mass.batchchecks.proof;

import com.xa.mass.workerdelivery.json.Jsons;
import java.nio.file.*;
import java.util.*;

/** Small, scenario-local evidence helpers; deliberately not an Integration framework. */
final class ProofSupport {
    private ProofSupport() { }
    static void require(boolean value, String code) { if (!value) throw new Failure(code); }
    static final class Failure extends IllegalStateException {
        Failure(String code) { super(code); }
    }
    @SuppressWarnings("unchecked") static Map<String,Object> object(Object value) {
        require(value instanceof Map<?,?>, "expected-object"); return (Map<String,Object>) value;
    }
    static List<?> array(Object value) { require(value instanceof List<?>, "expected-array"); return (List<?>) value; }
    static String text(Object value) { require(value instanceof String, "expected-string"); return (String) value; }
    static long number(Object value) { require(value instanceof Number, "expected-number"); return ((Number) value).longValue(); }
    static Map<String,Object> read(Path path) throws Exception { return Jsons.parseObject(Files.readString(path)); }
    static void write(Path path, Object value) throws Exception {
        Files.createDirectories(path.getParent());
        Path temp = path.resolveSibling(path.getFileName() + ".tmp");
        Files.writeString(temp, Jsons.toJson(value) + "\n");
        Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }
    static Object canonical(Object value) {
        if (value instanceof Map<?,?> map) {
            var sorted = new TreeMap<String,Object>();
            map.forEach((key, child) -> sorted.put((String) key, canonical(child))); return sorted;
        }
        if (value instanceof Collection<?> list) return list.stream().map(ProofSupport::canonical).toList();
        return value;
    }
    static String hash(Object value) { return TemplateOracle.digest("SHA-256", Jsons.toJson(canonical(value))); }
    static boolean equal(Object left, Object right) { return hash(left).equals(hash(right)); }
}
