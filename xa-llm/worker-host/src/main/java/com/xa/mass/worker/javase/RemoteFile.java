package com.xa.mass.worker.javase;

import com.xa.mass.workerdelivery.json.Jsons;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

import static com.xa.mass.worker.javase.ProviderConfig.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.*;

/** One writer across atomic replacements. Administrative input never contains a path or secret. */
final class RemoteFile implements AutoCloseable {
    private final Path path;
    private FileChannel lockChannel;
    private FileLock lock;
    private byte[] original;
    private Map<String, Object> document;
    private String readOnly;
    private ChatHostConfig config;

    static boolean enabled(Object value) {
        if (!(value instanceof Map<?, ?> m) || !(m.get("enabled") instanceof Boolean flag))
            throw invalid("management");
        fields(m, "enabled", "revision", "lastOperationId", "lastDigest");
        if (!(m.get("revision") instanceof Long revision) || revision < 1 || revision > 9007199254740990L)
            throw invalid("management.revision");
        if (m.containsKey("lastOperationId") || m.containsKey("lastDigest")) {
            HostManagement.uuid(m.get("lastOperationId"));
            if (!text(m.get("lastDigest")).matches("[a-f0-9]{64}")) throw invalid("lastDigest");
        }
        return flag;
    }

    RemoteFile(Path source) throws IOException {
        path = source.toAbsolutePath().normalize();
        try {
            if (!Files.isRegularFile(path, NOFOLLOW_LINKS) || !Files.isWritable(path)
                    || !Files.isWritable(path.getParent())) readOnly = "file_read_only";
            else {
                var guard = path.resolveSibling("." + path.getFileName() + ".management.lock");
                try {
                    lockChannel = FileChannel.open(guard, CREATE, WRITE, NOFOLLOW_LINKS);
                    lock = lockChannel.tryLock();
                } catch (AccessDeniedException e) { readOnly = "file_read_only"; }
                if (lock == null && readOnly == null) throw invalid("management lock");
            }
            original = Files.readAllBytes(path);
            document = object(new String(original, StandardCharsets.UTF_8));
            config = ChatHostConfig.parse(path, document, true);
            if (!config.managed()) throw invalid("management");
            if (providers().values().stream().anyMatch(p -> p.containsKey("apiKeys"))) readOnly = "inline_credentials";
        } catch (IOException | RuntimeException failure) {
            close();
            throw failure;
        }
    }

    ChatHostConfig config() { return config; }
    @SuppressWarnings("unchecked")
    private Map<String, Map<String, Object>> providers() {
        return (Map<String, Map<String, Object>>) document.get("providers");
    }
    private Map<?, ?> management() { return (Map<?, ?>) document.get("management"); }
    long revision() { return (long) management().get("revision"); }
    String lastOperation() { return (String) management().get("lastOperationId"); }
    boolean strict() { return Boolean.TRUE.equals(document.get("requireQualifiedChannels")); }
    boolean enabled(String id) { return !Boolean.FALSE.equals(providers().get(id).get("enabled")); }

    String restriction(String id) {
        if (readOnly != null) return readOnly;
        var p = providers().get(id);
        if (p.containsKey("clientWorkerKeys")) return "custom_identity";
        if (!p.containsKey("apiProvider")) return "inline_provider";
        var channel = (Map<?, ?>) ((Map<?, ?>) document.get("apiProviders")).get(p.get("apiProvider"));
        // A protocol map has already validated authentication for every selected route.
        if (!p.containsKey("apiKeyFile") && !channel.containsKey("protocols")
                && !"none".equals(channel.get("authentication"))) return "implicit_auth";
        return null;
    }

    void checkSource() {
        if (readOnly != null) return;
        try {
            if (lock.isValid() && Files.isRegularFile(path, NOFOLLOW_LINKS)
                    && Arrays.equals(original, Files.readAllBytes(path))) return;
        } catch (IOException ignored) { /* A lost source cannot be recreated from a stale snapshot. */ }
        readOnly = "source_changed";
    }

    private static String digest(Map<String, Object> command) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(
                    Jsons.toJson(new TreeMap<>(command)).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    boolean repeated(Map<String, Object> command) {
        return command.get("operationId").equals(lastOperation()) && digest(command).equals(management().get("lastDigest"));
    }

    void save(String id, Map<String, Object> command) throws IOException {
        if (strict() && "CONFIGURE".equals(command.get("operation")) && !command.containsKey("modelsByProtocol"))
            throw invalid("immutable instance");
        if (restriction(id) != null || !Long.valueOf(revision()).equals(command.get("expectedRevision")))
            throw invalid("write conflict");
        var change = InstanceChange.apply(providers().get(id), (String) command.get("operation"), command);
        var all = new LinkedHashMap<>(providers());
        all.put(id, change);
        var next = new LinkedHashMap<>(document);
        next.put("providers", all);
        next.put("management", Map.of("enabled", true, "revision", revision() + 1,
                "lastOperationId", command.get("operationId"), "lastDigest", digest(command)));
        var parsed = ChatHostConfig.parse(path, next, true);
        byte[] data = new com.google.gson.GsonBuilder().setPrettyPrinting().disableHtmlEscaping()
                .create().toJson(next).getBytes(StandardCharsets.UTF_8);
        Path temp = Files.createTempFile(path.getParent(), ".llm-host-", ".tmp");
        try {
            var posix = Files.getFileAttributeView(path, PosixFileAttributeView.class, NOFOLLOW_LINKS);
            if (posix != null) {
                var attrs = posix.readAttributes();
                if (!attrs.owner().equals(Files.getOwner(temp))) throw new IOException("owner");
                Files.getFileAttributeView(temp, PosixFileAttributeView.class).setGroup(attrs.group());
                Files.setPosixFilePermissions(temp, attrs.permissions());
            } else {
                var acl = Files.getFileAttributeView(path, AclFileAttributeView.class, NOFOLLOW_LINKS);
                if (acl == null || !acl.getOwner().equals(Files.getOwner(temp))) throw new IOException("permissions");
                Files.getFileAttributeView(temp, AclFileAttributeView.class).setAcl(acl.getAcl());
            }
            try (var channel = FileChannel.open(temp, WRITE, NOFOLLOW_LINKS)) {
                var buffer = ByteBuffer.wrap(data);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            checkSource();
            if (readOnly != null) throw new IOException("source changed");
            Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            original = data;
            document = next;
            config = parsed;
        } catch (AtomicMoveNotSupportedException unsupported) {
            readOnly = "file_read_only";
            throw unsupported;
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    @Override public void close() throws IOException {
        if (lockChannel != null) lockChannel.close();
    }
}
