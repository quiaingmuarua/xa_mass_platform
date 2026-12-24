package com.xa.mass.server.project;

import com.xa.mass.server.assembly.controlplane.RuntimeDatabase;
import java.io.IOException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.UnaryOperator;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

/**
 * Package-local PostgreSQL persistence adapter for {@link ProjectDirectory}.
 *
 * <p>Used only during startup load/bootstrap and infrequent admin Project mutations. Request admission
 * and directory reads are served from {@link ProjectDirectory}'s immutable in-memory snapshot with
 * zero PostgreSQL I/O.
 */
class PostgresProjectDirectoryStore implements ProjectDirectoryStore {
    private static final System.Logger LOG = System.getLogger(PostgresProjectDirectoryStore.class.getName());

    private final RuntimeDatabase database;
    private final ObjectMapper mapper;
    private final ObjectReader definitionReader;

    PostgresProjectDirectoryStore(RuntimeDatabase database, ObjectMapper mapper) {
        this.database = Objects.requireNonNull(database, "database");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        this.definitionReader = this.mapper.readerFor(StoredDefinition.class)
                .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    }

    @Override
    public boolean isWritable() {
        return true;
    }

    @Override
    public List<ProjectDefinition> load(
            List<ProjectDefinition> bootstrapSeed,
            UnaryOperator<List<ProjectDefinition>> validator) throws IOException {
        if (isInitialized()) {
            List<ProjectDefinition> loaded = validator.apply(loadAll());
            LOG.log(System.Logger.Level.INFO, "Loaded project directory from control-plane PostgreSQL ({0} projects)",
                    loaded.size());
            return loaded;
        }
        List<ProjectDefinition> validated = validator.apply(bootstrapSeed);
        bootstrap(validated);
        LOG.log(System.Logger.Level.INFO,
                "Bootstrapped control-plane PostgreSQL project directory from host configuration ({0} projects)",
                validated.size());
        return validated;
    }

    @Override
    public void createProject(ProjectDefinition definition) throws IOException {
        Objects.requireNonNull(definition, "definition");
        String json = serialize(definition);
        run("create control-plane project", () -> database.inTransaction(connection -> {
            int nextOrdinal;
            try (var statement = connection.createStatement();
                 var rows = statement.executeQuery("SELECT COALESCE(MAX(ordinal), -1) + 1 FROM platform.projects")) {
                rows.next();
                nextOrdinal = rows.getInt(1);
            }
            try (var insert = connection.prepareStatement("""
                    INSERT INTO platform.projects(project_id, ordinal, definition_json)
                    VALUES (?, ?, ?)
                    """)) {
                insert.setString(1, definition.projectId());
                insert.setInt(2, nextOrdinal);
                insert.setString(3, json);
                insert.executeUpdate();
            }
            return null;
        }));
    }

    @Override
    public void updateProject(ProjectDefinition definition) throws IOException {
        Objects.requireNonNull(definition, "definition");
        String json = serialize(definition);
        run("update control-plane project", () -> database.inTransaction(connection -> {
            try (var update = connection.prepareStatement("""
                    UPDATE platform.projects
                    SET definition_json = ?
                    WHERE project_id = ?
                    """)) {
                update.setString(1, json);
                update.setString(2, definition.projectId());
                if (update.executeUpdate() != 1) {
                    throw new SQLException("Control-plane project not found: " + definition.projectId());
                }
            }
            return null;
        }));
    }

    @Override
    public void deleteProject(String projectId) throws IOException {
        Objects.requireNonNull(projectId, "projectId");
        run("delete control-plane project", () -> database.inTransaction(connection -> {
            try (var delete = connection.prepareStatement("DELETE FROM platform.projects WHERE project_id = ?")) {
                delete.setString(1, projectId);
                if (delete.executeUpdate() != 1) {
                    throw new SQLException("Control-plane project not found: " + projectId);
                }
            }
            return null;
        }));
    }

    private boolean isInitialized() throws IOException {
        return run("check control-plane project directory state", () -> database.inTransaction(connection -> {
            try (var statement = connection.createStatement();
                 var rows = statement.executeQuery("SELECT EXISTS(SELECT 1 FROM platform.project_bootstrap)")) {
                rows.next();
                return rows.getBoolean(1);
            }
        }));
    }

    List<ProjectDefinition> loadAll() throws IOException {
        return run("load control-plane project directory", () -> database.inTransaction(connection -> {
            var projects = new ArrayList<ProjectDefinition>();
            try (var statement = connection.createStatement();
                 var rows = statement.executeQuery(
                         "SELECT project_id, definition_json FROM platform.projects ORDER BY ordinal ASC")) {
                while (rows.next()) {
                    String projectId = rows.getString(1);
                    StoredDefinition stored = definitionReader.readValue(rows.getString(2));
                    projects.add(new ProjectDefinition(
                            projectId,
                            stored.poolBindings(),
                            stored.targetedBindings(),
                            stored.exclusiveInputOwner()
                    ));
                }
            }
            return List.copyOf(projects);
        }));
    }

    private void bootstrap(List<ProjectDefinition> definitions) throws IOException {
        run("bootstrap control-plane project directory", () -> database.inTransaction(connection -> {
            try (var mark = connection.createStatement()) {
                mark.executeUpdate("INSERT INTO platform.project_bootstrap(initialized) VALUES (1)");
            }
            try (var insert = connection.prepareStatement("""
                    INSERT INTO platform.projects(project_id, ordinal, definition_json)
                    VALUES (?, ?, ?)
                    """)) {
                int ordinal = 0;
                for (var definition : definitions) {
                    insert.setString(1, definition.projectId());
                    insert.setInt(2, ordinal++);
                    insert.setString(3, serialize(definition));
                    insert.executeUpdate();
                }
            }
            return null;
        }));
    }

    private String serialize(ProjectDefinition definition) {
        return mapper.writeValueAsString(new StoredDefinition(
                definition.poolBindings(),
                definition.targetedBindings(),
                definition.exclusiveInputOwner()
        ));
    }

    private static <T> T run(String operation, SqlOperation<T> action) throws IOException {
        try {
            return action.execute();
        } catch (SQLException | RuntimeException failure) {
            throw new IOException("Failed to " + operation, failure);
        }
    }

    @FunctionalInterface
    private interface SqlOperation<T> {
        T execute() throws SQLException;
    }

    record StoredDefinition(
            List<ProjectDefinition.PoolBinding> poolBindings,
            List<ProjectDefinition.TargetedBinding> targetedBindings,
            @Nullable String exclusiveInputOwner
    ) {}
}
