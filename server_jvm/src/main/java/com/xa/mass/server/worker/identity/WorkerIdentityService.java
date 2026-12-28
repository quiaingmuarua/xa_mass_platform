package com.xa.mass.server.worker.identity;

import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.jspecify.annotations.Nullable;

public final class WorkerIdentityService {

    private final WorkerIdentityRegistry registry;

    /** Read-only upgrade inspection, repeated after stop. No registration keys, Worker IDs or credentials leave this scan. */
    public static java.util.Set<String> registeredProviders(com.xa.mass.kernel.redis.RedisKeyspace scope, String url) {
        if (url == null || url.isBlank()) throw new IllegalArgumentException("Provide the previous deployment Redis URL for account preflight");
        var owners = new java.util.TreeSet<String>();
        var client = io.lettuce.core.RedisClient.create(url);
        try (var connection = client.connect()) {
            var redis = connection.sync();
            var keys = new io.lettuce.core.ScanArgs().match(RedisWorkerIdentityRegistry.registrationPrefix(scope)+"*").limit(500);
            var fields = new io.lettuce.core.ScanArgs().match("owner:*").limit(500);
            var cursor = io.lettuce.core.ScanCursor.INITIAL;
            do {
                var page = redis.scan(cursor, keys);
                for (String key : page.getKeys()) {
                    var offset = io.lettuce.core.ScanCursor.INITIAL;
                    do {
                        var entries = redis.hscan(key, offset, fields);
                        for (String owner : entries.getMap().values()) {
                            if (!owner.matches("[1-9a-z][0-9a-z]{3,8}")) throw new IllegalArgumentException("Invalid Worker owner");
                            owners.add(owner);
                        }
                        offset = entries;
                    } while (!offset.isFinished());
                }
                cursor = page;
            } while (!cursor.isFinished());
        } finally { client.shutdown(); }
        return owners;
    }
    WorkerIdentityService(WorkerIdentityRegistry registry) {
        this.registry = Objects.requireNonNull(registry, "registry");
    }

    /** Prepare has already checked Group and default Endpoint before entering here. */
    public List<String> registerAll(String workerGroupId, List<String> registrationKeys) {
        return registerAll(workerGroupId, registrationKeys, null);
    }

    public List<String> registerAll(String workerGroupId, List<String> registrationKeys, @Nullable String providerUserId) {
        String operation = "workerIdentity.registerAll";
        requireNonBlank(workerGroupId, "workerGroupId", operation);
        if (registrationKeys == null || registrationKeys.isEmpty() || registrationKeys.size() > 100
                || new java.util.HashSet<>(registrationKeys).size() != registrationKeys.size()) {
            throw failure(ServerErrorCode.INVALID_WORKER_IDENTITY_REQUEST, operation,
                    "registrationKeys must contain 1..100 unique keys", null);
        }
        registrationKeys.forEach(key -> requireNonBlank(key, "registrationKey", operation));
        try {
            List<String> workerIds = providerUserId == null ? registry.registerAll(workerGroupId, registrationKeys)
                    : registry.registerAll(workerGroupId, registrationKeys, providerUserId);
            if (workerIds.size() != registrationKeys.size()
                    || workerIds.stream().anyMatch(id -> !isCanonicalUuid(id))) {
                throw failure(ServerErrorCode.WORKER_IDENTITY_CONFLICT, operation,
                        "Stored Worker identity is invalid", null);
            }
            return List.copyOf(workerIds);
        } catch (ServerException error) {
            throw error;
        } catch (RuntimeException error) {
            throw failure(ServerErrorCode.WORKER_IDENTITY_UNAVAILABLE, operation, null, error);
        }
    }

    /** Missing entries denote trusted Host identities. Called with descriptor-confirmed, bounded IDs. */
    public CompletableFuture<Map<String, String>> providerOwners(String group, List<String> workerIds) {
        return registry.providerOwners(group, workerIds);
    }

    /** Read-only identity check. Never allocate a missing coordinate during discovery. */
    public boolean matchesProviderClient(String group, String user, String clientKey, String worker) {
        return registry.matches(group, user, clientKeyRegistrationKey(clientKey), worker);
    }

    public void deleteGroup(String workerGroupId) {
        String operation = "workerIdentity.deleteGroup";
        requireNonBlank(workerGroupId, "workerGroupId", operation);
        try {
            registry.deleteGroup(workerGroupId);
        } catch (RuntimeException error) {
            throw failure(ServerErrorCode.WORKER_IDENTITY_UNAVAILABLE, operation, null, error);
        }
    }

    public String registrationKey(
            WorkerRegistrationKind workerKind,
            Map<String, Object> workerProperties
    ) {
        String operation = "workerIdentity.registrationKey";
        Objects.requireNonNull(workerKind, "workerKind");
        if (workerProperties == null) {
            throw failure(
                    ServerErrorCode.INVALID_WORKER_IDENTITY_REQUEST,
                    operation,
                    "workerProperties must be present",
                    null
            );
        }
        return switch (workerKind) {
            case CLIENT_KEY -> clientKeyRegistrationKey(
                    requireClientWorkerKey(workerProperties, operation)
            );
            case SCENARIO_LAB -> scenarioLabRegistrationKey(
                    workerProperties,
                    operation
            );
        };
    }

    private static String scenarioLabRegistrationKey(
            Map<String, Object> workerProperties,
            String operation
    ) {
        if (workerProperties.containsKey("clientWorkerKey")) {
            throw failure(
                    ServerErrorCode.INVALID_WORKER_IDENTITY_REQUEST,
                    operation,
                    "SCENARIO_LAB workerProperties must not contain clientWorkerKey",
                    null
            );
        }
        Object rawInventoryKey = workerProperties.get("labInventoryKey");
        if (!(rawInventoryKey instanceof String inventoryKey)
                || inventoryKey.isBlank()) {
            throw failure(
                    ServerErrorCode.INVALID_WORKER_IDENTITY_REQUEST,
                    operation,
                    "workerProperties.labInventoryKey must be a non-blank string",
                    null
            );
        }
        Object rawLine = workerProperties.get("labInventoryLine");
        int line;
        try {
            if (!(rawLine instanceof String value) || !value.matches("[0-9]+")) {
                throw new IllegalArgumentException("Expected decimal string");
            }
            line = Integer.parseInt(value);
        } catch (IllegalArgumentException error) {
            throw failure(
                    ServerErrorCode.INVALID_WORKER_IDENTITY_REQUEST,
                    operation,
                    "workerProperties.labInventoryLine must be a decimal string",
                    error
            );
        }
        if (line < 1L || line > 100L) {
            throw failure(
                    ServerErrorCode.INVALID_WORKER_IDENTITY_REQUEST,
                    operation,
                    "workerProperties.labInventoryLine must be between 1 and 100",
                    null
            );
        }
        return "scenario-lab:"
                + inventoryKey.length()
                + ":"
                + inventoryKey
                + ":"
                + line;
    }

    private static String clientKeyRegistrationKey(String clientWorkerKey) {
        return "client-key:"
                + clientWorkerKey.length()
                + ":"
                + clientWorkerKey;
    }

    private static void requireNonBlank(
            String value,
            String name,
            String operation
    ) {
        if (value == null || value.isBlank()) {
            throw failure(
                    ServerErrorCode.INVALID_WORKER_IDENTITY_REQUEST,
                    operation,
                    name + " must be non-blank",
                    null
            );
        }
    }

    private static String requireClientWorkerKey(
            Map<String, Object> workerProperties,
            String operation
    ) {
        Object value = workerProperties.get("clientWorkerKey");
        if (!(value instanceof String key) || key.isBlank()) {
            throw failure(
                    ServerErrorCode.INVALID_WORKER_IDENTITY_REQUEST,
                    operation,
                    "workerProperties.clientWorkerKey must be a "
                            + "non-blank string",
                    null
            );
        }
        return key;
    }

    private static boolean isCanonicalUuid(String value) {
        if (value == null) {
            return false;
        }
        try {
            return UUID.fromString(value).toString().equals(value);
        } catch (IllegalArgumentException error) {
            return false;
        }
    }

    private static ServerException failure(
            ServerErrorCode errorCode,
            String operation,
            String message,
            Throwable cause
    ) {
        return new ServerException(errorCode, operation, message, cause);
    }
}
