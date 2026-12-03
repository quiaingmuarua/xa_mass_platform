package com.xa.mass.batchchecks.proof;

import static com.xa.mass.batchchecks.proof.ProofSupport.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.apache.commons.csv.CSVFormat;

/** Independent input/answer oracle. Never calls a Scenario contract or Simulator calculation. */
final class TemplateOracle {
    private TemplateOracle() { }
    static String digest(String algorithm, String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
    }
    private static byte[] framedHash(List<String> fields) {
        try {
            var hash = MessageDigest.getInstance("SHA-256");
            for (String field : fields) {
                byte[] bytes = field.getBytes(StandardCharsets.UTF_8);
                hash.update(ByteBuffer.allocate(4).putInt(bytes.length).array()); hash.update(bytes);
            }
            return hash.digest();
        } catch (java.security.NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
    }
    static Map<String,List<String>> groups(String seedType, List<String> seeds, int size) {
        require(size > 0 && size <= 100, "invalid-group-size");
        var result = new LinkedHashMap<String,List<String>>();
        for (int start = 0; start < seeds.size(); start += size) {
            var members = List.copyOf(seeds.subList(start, Math.min(seeds.size(), start + size)));
            var fields = new ArrayList<String>();
            boolean phone = seedType.equals("phonenumber");
            fields.add(size == 1 ? "batch-checks/v1/" + (phone ? "number" : "text") : "batch-checks/v1/seed-group");
            if (size > 1) fields.add(seedType);
            fields.addAll(members);
            String prefix = size > 1 ? "group-" : phone ? "number-" : "seed-";
            require(result.put(prefix + HexFormat.of().formatHex(framedHash(fields)), members) == null, "duplicate-input-group");
        }
        return result;
    }
    private static long bucket(String domain, String worker, String salt, String seed, long modulo) {
        long bits = ByteBuffer.wrap(framedHash(List.of("batch-checks/v1/" + domain, worker, salt, seed))).getLong();
        return Long.remainderUnsigned(bits, modulo);
    }
    record Answer(boolean matched, String detail) { }
    static Answer md5(String seed, Map<String,Object> actual) {
        String digest = digest("MD5", seed);
        require(seed.equals(actual.get("input")) && Boolean.TRUE.equals(actual.get("valid")) && digest.equals(actual.get("md5")), "md5-answer");
        return new Answer(digest.startsWith("0"), digest);
    }
    static Answer registration(String worker, String salt, String seed, Map<String,Object> parameters, Map<String,Object> actual) {
        long outcome = bucket("outcome", worker, salt, seed, 1000);
        var ranges = object(parameters.get("ranges"));
        var failed = array(ranges.get("failed"));
        require(outcome < number(failed.getFirst()) || outcome >= number(failed.get(1)), "success-in-failure-range");
        var positive = array(ranges.get("registered"));
        boolean registered = number(positive.getFirst()) <= outcome && outcome < number(positive.get(1));
        var delay = array(parameters.get("delayMs"));
        long expectedDelay = number(delay.getFirst()) + bucket("delay", worker, salt, seed,
                number(delay.get(1)) - number(delay.getFirst()) + 1);
        require(Objects.equals(actual.get("registered"), registered) && number(actual.get("simulatedDelayMillis")) == expectedDelay,
                "registration-answer-or-delay");
        return new Answer(registered, registered ? "已注册" : "未注册");
    }
    static List<List<String>> csv(String source) throws Exception {
        if (source.startsWith("\ufeff")) source = source.substring(1);
        try (var parser = CSVFormat.RFC4180.parse(new java.io.StringReader(source))) {
            var rows = new ArrayList<List<String>>();
            parser.forEach(record -> rows.add(record.toList())); return rows;
        }
    }
    static String csvHash(List<List<String>> rows) {
        require(!rows.isEmpty(), "missing-csv-header");
        var sorted = new ArrayList<>(rows.subList(1, rows.size()));
        sorted.sort(Comparator.comparing(row -> com.xa.mass.workerdelivery.json.Jsons.toJson(row)));
        var all = new ArrayList<List<String>>(); all.add(rows.getFirst()); all.addAll(sorted); return hash(all);
    }
    static List<String> phones(long start, int count) {
        return java.util.stream.LongStream.range(start, start + count).mapToObj(n -> "+86" + n).toList();
    }
    static List<String> md5Seeds() {
        var seeds = new ArrayList<>(List.of("a", "abc", "中文", "XA-Mass-Nightly"));
        for (int i = 0; i < 996; i++) seeds.add(String.format(Locale.ROOT, "nightly-md5-seed-%06d", i));
        return List.copyOf(seeds);
    }
}
