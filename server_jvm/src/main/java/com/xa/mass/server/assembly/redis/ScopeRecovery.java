package com.xa.mass.server.assembly.redis;

import com.xa.mass.kernel.redis.RedisKeyspace;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RestoreArgs;
import io.lettuce.core.ScanArgs;
import io.lettuce.core.ScanCursor;
import io.lettuce.core.api.sync.RedisCommands;
import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.HexFormat;

/** Offline only. The caller holds the stopped deployment lock and has verified its scope. */
public final class ScopeRecovery {
    private ScopeRecovery() {}
    private static final String FORMAT = "xa-mass-scope/1";

    public static void run(String deployment, RedisKeyspace scope, String url, String[] args) throws Exception {
        boolean restore = args[1].equals("restore-scope");
        if (args.length != (restore ? 4 : 3) || url == null || url.isBlank())
            throw new IllegalArgumentException("Expected Redis URL, recovery file and restore checksum");
        Path file = Path.of(args[2]);
        String prefix = scope.base() + ":";
        var scan = new ScanArgs().match(prefix + "*").limit(500);
        var client = RedisClient.create(url);
        try (var connection = client.connect()) {
            var redis = connection.sync();
            if (restore) {
                if (!checksum(file).equals(args[3])) throw new IOException("Scope recovery checksum mismatch");
                // Validate the entire stream and the empty destination before the first write.
                read(file, deployment, prefix, null);
                walk(redis, scan, key -> { throw new IOException("Restore requires an empty Redis scope"); });
                read(file, deployment, prefix, redis);
            } else {
                Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
                try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(file)))) {
                    out.writeUTF(FORMAT);
                    out.writeUTF(deployment);
                    out.writeUTF(prefix);
                    walk(redis, scan, key -> {
                        long expiry = redis.pexpiretime(key);
                        if (expiry == -2) return;
                        byte[] data = redis.dump(key);
                        if (data == null) return;
                        out.writeUTF(key);
                        out.writeLong(expiry);
                        out.writeInt(data.length);
                        out.write(data);
                    });
                    out.writeUTF("");
                }
                System.out.println("Redis scope SHA-256 " + checksum(file));
            }
        } finally { client.shutdown(); }
    }

    private static void read(Path file, String deployment, String prefix, RedisCommands<String, String> redis)
            throws IOException {
        try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            if (!FORMAT.equals(in.readUTF()) || !deployment.equals(in.readUTF()) || !prefix.equals(in.readUTF()))
                throw new IOException("Scope recovery binding mismatch");
            for (String key = in.readUTF(); !key.isEmpty(); key = in.readUTF()) {
                long expiry = in.readLong();
                int length = in.readInt();
                if (!key.startsWith(prefix) || expiry < -1 || length <= 0) throw new IOException("Invalid scope record");
                if (redis == null || expiry >= 0 && expiry <= System.currentTimeMillis()) {
                    in.skipNBytes(length);
                } else {
                    byte[] data = in.readNBytes(length);
                    if (data.length != length) throw new EOFException();
                    if (expiry == -1) redis.restore(key, 0, data);
                    else redis.restore(key, data, new RestoreArgs().ttl(expiry).absttl());
                }
            }
            if (in.read() != -1) throw new IOException("Unexpected trailing data in scope recovery");
        }
    }

    @FunctionalInterface
    private interface Visit { void accept(String key) throws IOException; }

    private static void walk(RedisCommands<String, String> redis, ScanArgs args, Visit visit) throws IOException {
        ScanCursor cursor = ScanCursor.INITIAL;
        do {
            var page = redis.scan(cursor, args);
            for (String key : page.getKeys()) visit.accept(key);
            cursor = page;
        } while (!cursor.isFinished());
    }

    private static String checksum(Path file) throws Exception {
        var digest = MessageDigest.getInstance("SHA-256");
        try (var input = new java.security.DigestInputStream(Files.newInputStream(file), digest)) {
            input.transferTo(OutputStream.nullOutputStream());
        }
        return HexFormat.of().formatHex(digest.digest());
    }
}
