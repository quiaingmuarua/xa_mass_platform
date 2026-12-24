package com.xa.mass.server.pool;

import com.xa.mass.server.assembly.controlplane.RuntimeDatabase;
import java.io.IOException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

/**
 * Package-local PostgreSQL persistence adapter for {@link PoolInstanceDirectory}.
 *
 * <p>Used only during startup load and infrequent admin Pool Instance mutations. All runtime reads
 * and scheduling operations are served from immutable in-memory snapshots with zero PostgreSQL I/O.</p>
 */
class PostgresPoolDirectoryStore {
    private static final System.Logger LOG = System.getLogger(PostgresPoolDirectoryStore.class.getName());

    private final @Nullable RuntimeDatabase database;
    private final @Nullable ObjectMapper mapper;
    private final @Nullable ObjectReader reader;

    private PostgresPoolDirectoryStore(@Nullable RuntimeDatabase database, @Nullable ObjectMapper mapper) {
        this.database = database;
        this.mapper = mapper;
        this.reader = mapper == null ? null : mapper.readerFor(StoredPoolDefinition.class)
                .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    }

    static PostgresPoolDirectoryStore readOnly() {
        return new PostgresPoolDirectoryStore(null, null);
    }

    static PostgresPoolDirectoryStore backedBy(RuntimeDatabase database, ObjectMapper mapper) {
        Objects.requireNonNull(database, "database");
        Objects.requireNonNull(mapper, "mapper");
        return new PostgresPoolDirectoryStore(database, mapper);
    }

    boolean isWritable() {
        return database != null;
    }

    List<PoolInstanceDefinition> loadAll() throws IOException {
        if (database == null) {
            return List.of();
        }
        List<String[]> rawRows = run("load control-plane pools", () -> database.inTransaction(connection -> {
            var rows = new ArrayList<String[]>();
            try (var statement = connection.createStatement();
                 var rs = statement.executeQuery(
                         "SELECT pool_name, definition_json FROM platform.pools ORDER BY ordinal ASC")) {
                while (rs.next()) {
                    rows.add(new String[]{rs.getString(1), rs.getString(2)});
                }
            }
            return List.copyOf(rows);
        }));
        var loaded = new ArrayList<PoolInstanceDefinition>(rawRows.size());
        for (String[] row : rawRows) {
            loaded.add(deserialize(row[0], row[1]));
        }
        LOG.log(System.Logger.Level.INFO, "Loaded pool directory from control-plane PostgreSQL ({0} dynamic pools)",
                loaded.size());
        return List.copyOf(loaded);
    }

    PoolRefillDirectory.Saved loadPolicy(ManagedRefillService service) throws IOException {
        if (database == null) return null;
        return run("load refill policy", () -> database.inTransaction(connection -> {
            try (var query = connection.prepareStatement("""
                    SELECT revision, policy_json, modified_by, modified_at FROM platform.pool_refill_policies
                    WHERE service = ? AND worker_group = ? AND pool = ?
                    """)) {
                query.setString(1, service.project());
                query.setString(2, service.group());
                query.setString(3, service.original().poolName());
                try (var rows = query.executeQuery()) {
                    if (!rows.next()) return null;
                    var policy = mapper.readerFor(PoolRefillDirectory.Policy.class)
                            .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                            .<PoolRefillDirectory.Policy>readValue(rows.getString(2));
                    if (policy.revision() != rows.getLong(1)) throw new SQLException("Invalid policy revision");
                    return new PoolRefillDirectory.Saved(policy, rows.getString(3), rows.getLong(4));
                }
            }
        }));
    }

    boolean savePolicy(ManagedRefillService service, PoolRefillDirectory.Saved next) throws IOException {
        String json = mapper.writeValueAsString(next.policy());
        return run("store refill policy", () -> database.inTransaction(connection -> {
            try (var save = connection.prepareStatement("""
                    INSERT INTO platform.pool_refill_policies(service, worker_group, pool, revision, policy_json, modified_by, modified_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(service, worker_group, pool) DO UPDATE SET revision=excluded.revision,
                      policy_json=excluded.policy_json, modified_by=excluded.modified_by, modified_at=excluded.modified_at
                    WHERE platform.pool_refill_policies.revision = excluded.revision - 1
                    """)) {
                save.setString(1, service.project());
                save.setString(2, service.group());
                save.setString(3, service.original().poolName());
                save.setLong(4, next.policy().revision());
                save.setString(5, json);
                save.setString(6, next.modifiedBy());
                save.setLong(7, next.modifiedAt());
                return save.executeUpdate() == 1;
            }
        }));
    }

    void createPool(PoolInstanceDefinition definition) throws IOException {
        Objects.requireNonNull(definition, "definition");
        if (database == null) {
            throw new IllegalStateException("Pool directory store is read-only");
        }
        String json = serialize(definition);
        run("create control-plane pool", () -> database.inTransaction(connection -> {
            int nextOrdinal;
            try (var statement = connection.createStatement();
                 var rows = statement.executeQuery("SELECT COALESCE(MAX(ordinal), -1) + 1 FROM platform.pools")) {
                rows.next();
                nextOrdinal = rows.getInt(1);
            }
            try (var insert = connection.prepareStatement("""
                    INSERT INTO platform.pools(pool_name, ordinal, definition_json)
                    VALUES (?, ?, ?)
                    """)) {
                insert.setString(1, definition.poolName());
                insert.setInt(2, nextOrdinal);
                insert.setString(3, json);
                insert.executeUpdate();
            }
            return null;
        }));
    }

    void deletePool(String poolName) throws IOException {
        Objects.requireNonNull(poolName, "poolName");
        if (database == null) {
            throw new IllegalStateException("Pool directory store is read-only");
        }
        run("delete control-plane pool", () -> database.inTransaction(connection -> {
            try (var delete = connection.prepareStatement("DELETE FROM platform.pools WHERE pool_name = ?")) {
                delete.setString(1, poolName);
                if (delete.executeUpdate() != 1) {
                    throw new SQLException("Control-plane pool not found: " + poolName);
                }
            }
            return null;
        }));
    }

    private String serialize(PoolInstanceDefinition definition) throws IOException {
        assert mapper != null;
        try {
            var stored = new StoredPoolDefinition(
                    definition.poolName(),
                    definition.type().name(),
                    definition.functionName(),
                    definition.workerGroupIds(),
                    definition.spec()
            );
            return mapper.writeValueAsString(stored);
        } catch (RuntimeException error) {
            throw new IOException("Failed to serialize control-plane pool " + definition.poolName(), error);
        }
    }

    private PoolInstanceDefinition deserialize(String expectedPoolName, String json) throws IOException {
        assert reader != null;
        try {
            StoredPoolDefinition stored = reader.readValue(json);
            if (stored == null || !expectedPoolName.equals(stored.poolName())) {
                throw new IOException("Corrupt control-plane pool row for " + expectedPoolName);
            }
            return PoolInstanceDefinition.create(
                    stored.poolName(),
                    stored.type(),
                    stored.functionName(),
                    stored.workerGroupIds(),
                    stored.spec()
            );
        } catch (IOException error) {
            throw error;
        } catch (RuntimeException error) {
            throw new IOException("Corrupt control-plane pool JSON for " + expectedPoolName, error);
        }
    }

    private static <T> T run(String operation, SqlOperation<T> work) throws IOException {
        try {
            return work.execute();
        } catch (SQLException failure) {
            throw new IOException("PostgreSQL error during " + operation, failure);
        }
    }

    @FunctionalInterface
    private interface SqlOperation<T> {
        T execute() throws SQLException, IOException;
    }

    record StoredPoolDefinition(
            String poolName,
            String type,
            String functionName,
            List<String> workerGroupIds,
            Map<String, Object> spec
    ) {}
}
