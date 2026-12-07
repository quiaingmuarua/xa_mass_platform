package com.xa.mass.scenario.batchchecks;

import com.xa.mass.workerdelivery.json.Jsons;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.NoSuchFileException;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;
import tools.jackson.databind.json.JsonMapper;

/** One local configuration owner. No Runtime identities or execution records are stored here. */
final class BatchCheckConfigurationStore implements AutoCloseable {
    // Opening and closing a competing channel can release this JVM's existing POSIX file lock.
    // Reserve the canonical path before opening any channel, including during initialization.
    private static final Set<Path> OWNED_FILES = ConcurrentHashMap.newKeySet();
    record Snapshot(String fingerprint, BatchCheckSettings configuration) {
        Snapshot(BatchCheckSettings configuration) { this(fingerprintOf(configuration), configuration); }
        Map<String, Object> toMap() { return Map.of("fingerprint", fingerprint, "configuration", configuration.toMap()); }
    }
    private final Path path;
    private final FileChannel lockChannel;
    private final FileLock lock;
    private final FilePublication files;
    private volatile Snapshot effective;
    private final BatchCheckContracts contracts;
    private boolean closed;

    BatchCheckConfigurationStore(Path path, Supplier<String> seed, BatchCheckContracts contracts) {
        this(path, seed, contracts, new FilePublication());
    }

    BatchCheckConfigurationStore(Path path, Supplier<String> seed, BatchCheckContracts contracts, FilePublication files) {
        this.contracts = Objects.requireNonNull(contracts);
        this.files = Objects.requireNonNull(files);
        FileChannel opened = null;
        Path reserved = null;
        try {
            Path absolute = path.toAbsolutePath().normalize();
            Files.createDirectories(absolute.getParent());
            Path resolved = absolute.getParent().toRealPath().resolve(absolute.getFileName());
            this.path = Files.exists(resolved, java.nio.file.LinkOption.NOFOLLOW_LINKS) ? resolved.toRealPath() : resolved;
            if (!OWNED_FILES.add(this.path)) throw new IOException("Configuration file is already owned by this process");
            reserved = this.path;
            // The lock is never renamed or deleted with the document: every process locks the same file.
            opened = FileChannel.open(this.path.resolveSibling(this.path.getFileName() + ".lock"),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            lockChannel = opened;
            lock = opened.tryLock();
            if (lock == null) throw new IOException("Configuration file is already owned by another process");
            Snapshot existing;
            try { existing = read(); }
            catch (NoSuchFileException missing) {
                var initial = BatchCheckSettings.parse(Jsons.parseObject(seed.get()), contracts);
                publish(initial);
                existing = read();
            }
            effective = existing;
        } catch (IOException | RuntimeException | Error failure) {
            if (opened != null) try { opened.close(); } catch (IOException close) { failure.addSuppressed(close); }
            if (reserved != null) OWNED_FILES.remove(reserved);
            if (failure instanceof Error error) throw error;
            throw BatchCheckConfigurationException.unavailable("open", failure);
        }
    }

    Snapshot effective() { return effective; }

    synchronized Map<String, Object> view() {
        try { return view(read()); }
        catch (IOException | RuntimeException failure) { throw BatchCheckConfigurationException.unavailable("load", failure); }
    }

    synchronized Map<String, Object> save(String expectedFingerprint, Object document) {
        final BatchCheckSettings settings;
        try {
            if (expectedFingerprint == null || !expectedFingerprint.matches("[0-9a-f]{64}"))
                throw new IllegalArgumentException("expectedFingerprint 必须是读取到的 SHA-256 指纹");
            settings = BatchCheckSettings.parse(document, contracts);
        }
        catch (IllegalArgumentException invalid) {
            throw new BatchCheckConfigurationException(400, BatchCheckConfigurationException.Code.INVALID_CONFIGURATION,
                    "save", invalid.getMessage(), invalid);
        }
        try {
            // The process lock and this instance's gate cover comparison and complete publication.
            var previous = read();
            if (!previous.fingerprint().equals(expectedFingerprint)) throw conflict();
            var next = new Snapshot(settings);
            if (previous.fingerprint().equals(next.fingerprint())) return view(previous);
            publish(settings);
            return view(next);
        } catch (BatchCheckConfigurationException known) { throw known;
        } catch (IOException | RuntimeException failure) {
            throw BatchCheckConfigurationException.unavailable("save", failure);
        }
    }

    synchronized Map<String, Object> activate(
            String expectedFingerprint,
            Consumer<BatchCheckSettings> hostValidator,
            Consumer<List<String>> projectGroupUpdater) {
        if (expectedFingerprint == null || !expectedFingerprint.matches("[0-9a-f]{64}")) {
            throw new BatchCheckConfigurationException(400, BatchCheckConfigurationException.Code.INVALID_CONFIGURATION,
                    "activate", "expectedFingerprint 必须是读取到的 SHA-256 指纹", null);
        }
        final Snapshot saved;
        try {
            saved = read();
        } catch (IOException | RuntimeException failure) {
            throw BatchCheckConfigurationException.unavailable("activate", failure);
        }
        if (!saved.fingerprint().equals(expectedFingerprint)) {
            throw conflict();
        }
        if (saved.fingerprint().equals(effective.fingerprint())) {
            return view(saved);
        }
        try {
            hostValidator.accept(saved.configuration());
        } catch (BatchCheckConfigurationException known) {
            throw known;
        } catch (IllegalArgumentException unsatisfied) {
            throw new BatchCheckConfigurationException(400,
                    BatchCheckConfigurationException.Code.ACTIVATION_DEPENDENCY_UNSATISFIED,
                    "activate", unsatisfied.getMessage(), unsatisfied);
        } catch (RuntimeException unavailable) {
            throw BatchCheckConfigurationException.unavailable("activate", unavailable);
        }
        try {
            projectGroupUpdater.accept(saved.configuration().workerGroupIds());
        } catch (RuntimeException failure) {
            throw BatchCheckConfigurationException.unavailable("activate", failure);
        }
        effective = saved;
        return view(saved);
    }

    private Snapshot read() throws IOException {
        if (closed) throw new IOException("Store is closed");
        return new Snapshot(BatchCheckSettings.parse(Jsons.parseObject(Files.readString(path, StandardCharsets.UTF_8)), contracts));
    }

    private void publish(BatchCheckSettings settings) throws IOException {
        byte[] document = (JsonMapper.builder().build().writerWithDefaultPrettyPrinter()
                .writeValueAsString(canonical(settings.toMap())) + "\n").getBytes(StandardCharsets.UTF_8);
        Path pending = Files.createTempFile(path.getParent(), path.getFileName() + ".", ".tmp");
        try {
            files.write(pending, document);
            files.replace(pending, path);
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    /** Package-local file boundary for real-file publication fault proofs. No independent state or lifecycle. */
    static class FilePublication {
        void write(Path pending, byte[] document) throws IOException {
            try (var output = FileChannel.open(pending, StandardOpenOption.WRITE)) {
                var bytes = ByteBuffer.wrap(document);
                while (bytes.hasRemaining()) output.write(bytes);
                output.force(true);
            }
        }

        void replace(Path pending, Path target) throws IOException {
            Files.move(pending, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String fingerprintOf(BatchCheckSettings settings) {
        try {
            byte[] canonical = Jsons.toJson(canonical(settings.toMap())).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical));
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException("SHA-256 is required", impossible); }
    }

    private static Object canonical(Object value) {
        if (value instanceof Map<?, ?> map) {
            var sorted = new TreeMap<String, Object>();
            map.forEach((key, item) -> sorted.put((String) key, canonical(item)));
            return sorted;
        }
        if (value instanceof List<?> list) return list.stream().map(BatchCheckConfigurationStore::canonical).toList();
        if (value instanceof Number number) return new BigDecimal(number.toString()).stripTrailingZeros();
        return value;
    }

    private Map<String, Object> view(Snapshot saved) {
        return Map.of("saved", saved.toMap(), "effective", effective.toMap(),
                "restartRequired", !saved.fingerprint().equals(effective.fingerprint()),
                "checkTypes", contracts.descriptions());
    }

    private static BatchCheckConfigurationException conflict() {
        return new BatchCheckConfigurationException(409, BatchCheckConfigurationException.Code.CONFIGURATION_CONFLICT,
                "save", "配置内容已变化，请重新读取后核对；本次未覆盖配置", null);
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        try {
            try { lock.release(); }
            finally { lockChannel.close(); }
        } catch (IOException failure) { throw BatchCheckConfigurationException.unavailable("close", failure); }
        finally { OWNED_FILES.remove(path); }
    }
}
