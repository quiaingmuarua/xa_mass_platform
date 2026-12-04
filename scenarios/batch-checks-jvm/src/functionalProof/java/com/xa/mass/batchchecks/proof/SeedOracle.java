package com.xa.mass.batchchecks.proof;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Independent of the Server parser, Simulator Handlers and SDK request serialization. */
final class SeedOracle {
    private SeedOracle() {}
    record Answer(boolean matched, Map<String,Object> details) {}

    static long bucket(String domain, String worker, String salt, String seed, long modulo) {
        var digest = framed(List.of("batch-checks/v1/" + domain, worker, salt, seed));
        return Long.remainderUnsigned(ByteBuffer.wrap(digest).getLong(), modulo);
    }

    static Map<String,List<String>> groups(String seedType, List<String> seeds, int size) {
        var groups = new LinkedHashMap<String,List<String>>();
        for (int i = 0; i < seeds.size(); i += size) {
            var group = seeds.subList(i, Math.min(seeds.size(), i + size));
            var fields = new ArrayList<String>();
            String prefix;
            if (size > 1) {
                fields.add("batch-checks/v1/seed-group");
                fields.add(seedType);
                prefix = "group-";
            } else if (seedType.equals("text")) {
                fields.add("batch-checks/v1/text");
                prefix = "seed-";
            } else {
                fields.add("batch-checks/v1/number");
                prefix = "number-";
            }
            fields.addAll(group);
            groups.put(prefix + HexFormat.of().formatHex(framed(fields)), List.copyOf(group));
        }
        return groups;
    }

    private static MessageDigest digest(String algorithm) {
        try { return MessageDigest.getInstance(algorithm); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private static byte[] framed(List<String> fields) {
        var hash = digest("SHA-256");
        for (String field : fields) {
            byte[] bytes = field.getBytes(StandardCharsets.UTF_8);
            hash.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
            hash.update(bytes);
        }
        return hash.digest();
    }

    static Map<String, Answer> vectors(String check) {
        var values = new LinkedHashMap<String, Answer>();
        switch (check) {
            case "original-carrier" -> {
                values.put("+8613800000000", carrier(true, "China Mobile", "IDENTIFIED"));
                values.put("+8618612345678", carrier(true, "China Unicom", "IDENTIFIED"));
                values.put("+861065000000", carrier(false, "", "NO_CARRIER_MAPPING"));
                values.put("+86123", carrier(false, "", "INVALID_PHONE_NUMBER"));
                for (int i = 200; i < 300; i++) values.put("+86" + i, carrier(false, "", "INVALID_PHONE_NUMBER"));
            }
            case "uint32-prime" -> {
                var composite = new boolean[104];
                composite[0] = composite[1] = true;
                for (int i = 2; i < composite.length; i++) {
                    if (!composite[i]) {
                        for (int j = i * 2; j < composite.length; j += i) composite[j] = true;
                    }
                }
                for (int i = 0; i < composite.length; i++) values.put(Integer.toString(i), prime(!composite[i]));
                values.put("017", prime(true));
                values.put("4294967291", prime(true));
                values.put("4294967295", prime(false));
            }
            case "md5-prefix" -> {
                var seeds = new ArrayList<>(List.of("a", "abc", "中文", "A", "=comma,\"双引号\""));
                for (int i = 0; i < 100; i++) seeds.add("text-seed-" + i);
                for (var seed : seeds) {
                    String hash = HexFormat.of().formatHex(digest("MD5").digest(seed.getBytes(StandardCharsets.UTF_8)));
                    values.put(seed, new Answer(hash.startsWith("0"), Map.of("md5", hash)));
                }
            }
            default -> throw new IllegalArgumentException("Unknown proof check");
        }
        return values;
    }

    private static Answer carrier(boolean matched, String name, String reason) {
        return new Answer(matched, Map.of("originalCarrier", name, "reason", reason));
    }

    private static Answer prime(boolean matched) { return new Answer(matched, Map.of("isPrime", matched)); }
}
