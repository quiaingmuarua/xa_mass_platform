package com.xa.mass.worker.javase;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.*;

/** One writer. Plaintext never reaches the filesystem. A missing half of an existing pair is fatal. */
final class ManagedSupplyStore implements AutoCloseable {
    private static final Set<Path> OWNED = ConcurrentHashMap.newKeySet();
    private static final int MAX_BYTES = 16 * 1024 * 1024;
    private static final SecureRandom RANDOM = new SecureRandom();
    private final String name;
    private final byte[] associated;
    private final Path dir, master, document, sentinel;
    private final boolean posix;
    private final UserPrincipal user;
    private FileChannel channel;
    private FileLock lock;
    private final Object lockFileKey;
    private byte[] key, fingerprint;

    ManagedSupplyStore(Path directory, String host, byte[] empty) throws IOException, GeneralSecurityException {
        this(directory, "supply", "xa-llm:supply:v1:" + host, empty);
    }

    static ManagedSupplyStore consumption(Path directory, byte[] empty) throws IOException, GeneralSecurityException {
        return new ManagedSupplyStore(directory, "consumption", "xa-llm:consumption:v1", empty);
    }

    static ManagedSupplyStore definitions(Path directory, byte[] empty) throws IOException, GeneralSecurityException {
        return new ManagedSupplyStore(directory, "definitions", "xa-llm:definitions:v1", empty);
    }

    private ManagedSupplyStore(Path directory, String name, String context, byte[] empty)
            throws IOException, GeneralSecurityException {
        this.name = name;
        associated = context.getBytes(StandardCharsets.UTF_8);
        if (!directory.isAbsolute()) throw new IOException();
        dir = directory.normalize();
        user = dir.getFileSystem().getUserPrincipalLookupService()
                .lookupPrincipalByName(System.getProperty("user.name"));
        posix = dir.getFileSystem().supportedFileAttributeViews().contains("posix");
        master = dir.resolve(name + ".key");
        document = dir.resolve(name + ".enc");
        sentinel = dir.resolve(name + ".lock");
        if (!OWNED.add(dir)) throw new IOException();
        try {
            if (Files.notExists(dir, NOFOLLOW_LINKS)) Files.createDirectory(dir, permissions(true));
            check(dir, true);
            if (!dir.toRealPath().equals(dir)) throw new IOException();
            boolean fresh;
            try (var children = Files.list(dir)) { fresh = children.findAny().isEmpty(); }
            if (fresh) Files.createFile(sentinel, permissions(false));
            check(sentinel, false);
            lockFileKey = Files.readAttributes(sentinel, BasicFileAttributes.class, NOFOLLOW_LINKS).fileKey();
            channel = FileChannel.open(sentinel, WRITE, NOFOLLOW_LINKS);
            lock = channel.tryLock();
            if (lock == null) throw new IOException();
            if (fresh) {
                key = new byte[32];
                RANDOM.nextBytes(key);
                Files.createFile(master, permissions(false));
                forceWrite(master, key);
                write(empty);
            } else {
                check(master, false);
                check(document, false);
                if (Files.size(master) != 32) throw new IOException();
                key = Files.readAllBytes(master);
            }
        } catch (IOException | GeneralSecurityException | RuntimeException failure) {
            close();
            throw failure;
        }
    }

    private FileAttribute<?> permissions(boolean directory) {
        if (posix) return PosixFilePermissions.asFileAttribute(
                PosixFilePermissions.fromString(directory ? "rwx------" : "rw-------"));
        var owner = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(user)
                .setPermissions(EnumSet.allOf(AclEntryPermission.class)).build();
        return new FileAttribute<List<AclEntry>>() {
            public String name() { return "acl:acl"; }
            public List<AclEntry> value() { return List.of(owner); }
        };
    }

    private void check(Path file, boolean directory) throws IOException {
        if (!(directory ? Files.isDirectory(file, NOFOLLOW_LINKS) : Files.isRegularFile(file, NOFOLLOW_LINKS))
                || !Files.getOwner(file, NOFOLLOW_LINKS).equals(user)) throw new IOException();
        if (posix) {
            for (var permission : Files.getPosixFilePermissions(file, NOFOLLOW_LINKS))
                if (!permission.name().startsWith("OWNER_")) throw new IOException();
        } else {
            for (var entry : Files.getFileAttributeView(file, AclFileAttributeView.class, NOFOLLOW_LINKS).getAcl())
                if (entry.type() == AclEntryType.ALLOW && !entry.principal().equals(user)
                        && !Set.of("NT AUTHORITY\\SYSTEM", "BUILTIN\\Administrators").contains(entry.principal().getName()))
                    throw new IOException();
        }
    }

    private Cipher cipher(int mode, byte[] nonce) throws GeneralSecurityException {
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
        cipher.updateAAD(associated);
        return cipher;
    }

    private byte[] read() throws IOException {
        check(document, false);
        if (Files.size(document) > MAX_BYTES) throw new IOException();
        return Files.readAllBytes(document);
    }

    byte[] load() throws IOException, GeneralSecurityException {
        byte[] bytes = read();
        if (bytes.length < 29 || bytes[0] != 1) throw new IOException();
        fingerprint = digest(bytes);
        return cipher(Cipher.DECRYPT_MODE, Arrays.copyOfRange(bytes, 1, 13)).doFinal(bytes, 13, bytes.length - 13);
    }

    void verify() throws IOException, GeneralSecurityException {
        check(dir, true);
        check(sentinel, false);
        check(master, false);
        if (!lock.isValid() || !dir.toRealPath().equals(dir) ||
                !Objects.equals(lockFileKey, Files.readAttributes(sentinel, BasicFileAttributes.class, NOFOLLOW_LINKS).fileKey()) ||
                Files.size(master) != 32 ||
                !MessageDigest.isEqual(key, Files.readAllBytes(master)) ||
                !MessageDigest.isEqual(fingerprint, digest(read()))) throw new IOException();
    }

    private static byte[] digest(byte[] bytes) throws GeneralSecurityException {
        return MessageDigest.getInstance("SHA-256").digest(bytes);
    }

    private static void forceWrite(Path file, byte[] data) throws IOException {
        try (var out = FileChannel.open(file, WRITE, NOFOLLOW_LINKS)) {
            ByteBuffer buffer = ByteBuffer.wrap(data);
            while (buffer.hasRemaining()) out.write(buffer);
            out.force(true);
        }
    }

    // Preserve the exact ciphertext before a deliberate schema cutover. Never overwrite a different backup.
    void backupLegacy() throws IOException, GeneralSecurityException {
        backup("v1");
    }

    void backup(String version) throws IOException, GeneralSecurityException {
        verify();
        var backup = dir.resolve(name + "." + version + ".enc");
        if (Files.notExists(backup, NOFOLLOW_LINKS)) {
            Files.createFile(backup, permissions(false));
            check(backup, false);
            forceWrite(backup, read());
        }
        check(backup, false);
        if (Files.size(backup) > MAX_BYTES || !MessageDigest.isEqual(fingerprint, digest(Files.readAllBytes(backup))))
            throw new IOException("Legacy backup differs");
    }

    void write(byte[] plain) throws IOException, GeneralSecurityException {
        if (fingerprint != null) verify();
        byte[] nonce = new byte[12];
        RANDOM.nextBytes(nonce);
        var encrypted = cipher(Cipher.ENCRYPT_MODE, nonce).doFinal(plain);
        if (encrypted.length > MAX_BYTES - 13) throw new IOException();
        byte[] bytes = ByteBuffer.allocate(encrypted.length + 13).put((byte) 1).put(nonce).put(encrypted).array();
        var next = digest(bytes);
        var pending = Files.createTempFile(dir, name + "-", ".tmp", permissions(false));
        try {
            check(pending, false);
            forceWrite(pending, bytes);
            Files.move(pending, document, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            fingerprint = next;
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    @Override public void close() {
        if (key != null) Arrays.fill(key, (byte) 0);
        try { if (channel != null) channel.close(); }
        catch (IOException ignored) { /* Ownership remains protected by the OS lock. */ }
        OWNED.remove(dir);
    }
}
