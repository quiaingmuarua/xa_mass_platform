package com.xa.mass.server.user;

import com.xa.mass.server.assembly.controlplane.RuntimeDatabase;
import java.io.IOException;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.function.UnaryOperator;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * Package-local PostgreSQL persistence adapter for {@link UserDirectory}.
 *
 * <p>Used only during startup load/bootstrap and infrequent admin user mutations. Request authentication
 * and directory reads are served from {@link UserDirectory}'s immutable in-memory snapshot without PostgreSQL I/O.
 */
class PostgresUserDirectoryStore implements UserDirectoryStore {
    private static final System.Logger LOG = System.getLogger(PostgresUserDirectoryStore.class.getName());
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};

    private final RuntimeDatabase database;
    private final ObjectMapper mapper;

    PostgresUserDirectoryStore(RuntimeDatabase database, ObjectMapper mapper) {
        this.database = Objects.requireNonNull(database, "database");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
    }

    @Override
    public UserDirectory.Seed load(UnaryOperator<UserDirectory.Seed> validateSeed) throws IOException {
        if (!isEmpty()) {
            var original = loadAll();
            UserDirectory.Seed loaded = validateSeed.apply(original);
            if (!original.roles().equals(loaded.roles())) {
                run("add application roles", () -> database.inTransaction(connection -> {
                    int start = original.roles().size();
                    insertRoles(connection, mapper, loaded.roles().subList(start, loaded.roles().size()), start);
                    return null;
                }));
            }
            LOG.log(System.Logger.Level.INFO, "Loaded user directory from control-plane PostgreSQL ({0} users)",
                    loaded.users().size());
            return loaded;
        }
        throw new IOException("User directory is empty. Initialize it using xa-mass-db.");
    }

    @Override
    public void createRole(UserDirectory.Role role, UserDirectory.Seed nextSeed) throws IOException {
        run("create control-plane role", () -> database.inTransaction(connection -> {
            insertRoles(connection, mapper, List.of(role), nextSeed.roles().size() - 1);
            return null;
        }));
    }

    @Override
    public void createUser(UserDirectory.User user, @Nullable String accessKeySha256, UserDirectory.Seed nextSeed)
            throws IOException {
        createUser(user, accessKeySha256);
    }

    @Override
    public void updateUser(UserDirectory.User user, UserDirectory.Seed nextSeed) throws IOException {
        updateUser(user);
    }

    @Override
    public void updateAccessKeyHash(String userId, @Nullable String accessKeySha256, UserDirectory.Seed nextSeed)
            throws IOException {
        boolean enabled = nextSeed.users().stream().filter(u -> u.userId().equals(userId)).findFirst().orElseThrow().enabled();
        updateAccessKeyHash(userId, accessKeySha256, enabled);
    }

    boolean isEmpty() throws IOException {
        return run("check control-plane user directory state", () -> database.inTransaction(connection -> {
            try (var statement = connection.createStatement();
                 var rows = statement.executeQuery(
                         "SELECT EXISTS(SELECT 1 FROM platform.roles) OR EXISTS(SELECT 1 FROM platform.users)")) {
                rows.next();
                return !rows.getBoolean(1);
            }
        }));
    }

    UserDirectory.Seed loadAll() throws IOException {
        return run("load control-plane user directory",
                () -> database.inTransaction(connection -> readSeed(connection, mapper)));
    }

    static UserDirectory.Seed readSeed(java.sql.Connection connection, ObjectMapper mapper) throws SQLException {
        var roles = new ArrayList<UserDirectory.Role>();
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery(
                     "SELECT role_id, label, permissions_json, task_scope, project_scope, home FROM platform.roles ORDER BY ordinal ASC")) {
            while (rows.next()) {
                List<String> permissions = mapper.readValue(rows.getString(3), STRING_LIST);
                roles.add(new UserDirectory.Role(
                        rows.getString(1),
                        rows.getString(2),
                        permissions,
                        rows.getString(4),
                        rows.getString(5),
                        rows.getString(6)
                ));
            }
        }
        var projectsByUser = new LinkedHashMap<String, List<String>>();
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery(
                     "SELECT user_id, project_id FROM platform.user_projects ORDER BY user_id ASC, ordinal ASC")) {
            while (rows.next()) {
                projectsByUser.computeIfAbsent(rows.getString(1), ignored -> new ArrayList<>())
                        .add(rows.getString(2));
            }
        }
        var groups = new LinkedHashMap<String, List<String>>();
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT user_id, worker_group_id FROM platform.user_worker_groups")) {
            while (rows.next()) groups.computeIfAbsent(rows.getString(1), ignored -> new ArrayList<>()).add(rows.getString(2));
        }
        var identities = new LinkedHashMap<String, List<UserDirectory.Identity>>();
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT user_id,provider,subject,linked_at,display_label FROM platform.external_identities ORDER BY provider")) {
            while (rows.next()) identities.computeIfAbsent(rows.getString(1), ignored -> new ArrayList<>())
                    .add(new UserDirectory.Identity(rows.getString(2), rows.getString(3), rows.getLong(4), rows.getString(5)));
        }
        var users = new ArrayList<UserDirectory.SeedUser>();
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery(
                     "SELECT user_id, display_name, role_id, access_key_sha256, worker_provider, all_projects, enabled FROM platform.users ORDER BY ordinal ASC")) {
            while (rows.next()) {
                String userId = rows.getString(1);
                if (rows.getBoolean(5)) throw new SQLException("Legacy Worker grants require offline migration");
                users.add(new UserDirectory.SeedUser(
                        userId,
                        rows.getString(2),
                        rows.getString(3),
                        List.copyOf(projectsByUser.getOrDefault(userId, List.of())),
                        rows.getString(4), groups.getOrDefault(userId, List.of()), rows.getBoolean(6),
                        rows.getBoolean(7), identities.getOrDefault(userId, List.of())
                ));
            }
        }
        return new UserDirectory.Seed(List.copyOf(roles), List.copyOf(users));
    }

    private static void insertRoles(java.sql.Connection connection, ObjectMapper mapper, List<UserDirectory.Role> roles, int ordinal)
            throws SQLException {
        try (var insertRole = connection.prepareStatement("""
                INSERT INTO platform.roles(role_id, ordinal, label, permissions_json, task_scope, project_scope, home)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """)) {
            for (var role : roles) {
                insertRole.setString(1, role.id());
                insertRole.setInt(2, ordinal++);
                insertRole.setString(3, role.label());
                insertRole.setString(4, mapper.writeValueAsString(role.permissions()));
                insertRole.setString(5, role.taskScope());
                insertRole.setString(6, role.projectScope());
                insertRole.setString(7, role.home());
                insertRole.executeUpdate();
            }
        }
    }

    static void bootstrap(java.sql.Connection connection, ObjectMapper mapper, UserDirectory.Seed seed) throws SQLException {
        try (var check = connection.createStatement();
             var existing = check.executeQuery(
                     "SELECT EXISTS(SELECT 1 FROM platform.roles) OR EXISTS(SELECT 1 FROM platform.users)")) {
            existing.next();
            if (existing.getBoolean(1)) {
                throw new SQLException("Control-plane user directory is already populated");
            }
        }
        insertRoles(connection, mapper, seed.roles(), 0);
        try (var insertUser = connection.prepareStatement("""
                INSERT INTO platform.users(user_id, ordinal, display_name, role_id, access_key_sha256, all_projects, enabled)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """);
             var insertProject = connection.prepareStatement("""
                INSERT INTO platform.user_projects(user_id, ordinal, project_id)
                VALUES (?, ?, ?)
                """)) {
            int userOrdinal = 0;
            for (var user : seed.users()) {
                insertUser.setString(1, user.userId());
                insertUser.setInt(2, userOrdinal++);
                insertUser.setString(3, user.displayName());
                insertUser.setString(4, user.role());
                insertUser.setString(5, user.accessKeySha256());
                insertUser.setBoolean(6, user.allProjects());
                insertUser.setBoolean(7, user.enabled());
                insertUser.executeUpdate();
                insertUserProjects(insertProject, user.userId(), user.projectIds());
                insertWorkerGroups(connection, user.userId(), user.workerGroupIds());
            }
        }
    }

    private static void insertWorkerGroups(java.sql.Connection connection, String userId, List<String> groups)
            throws SQLException {
        if (groups.isEmpty()) return;
        try (var insert = connection.prepareStatement(
                "INSERT INTO platform.user_worker_groups(user_id, worker_group_id) VALUES (?, ?)")) {
            for (var id : groups) {
                insert.setString(1, userId);
                insert.setString(2, id);
                insert.addBatch();
            }
            insert.executeBatch();
        }
    }

    @Override public void replaceWorkerGroups(String userId, List<String> groups) throws IOException {
        run("replace Worker grants", () -> database.inTransaction(connection -> {
            try (var clear = connection.prepareStatement("DELETE FROM platform.user_worker_groups WHERE user_id=?")) {
                clear.setString(1, userId);
                clear.executeUpdate();
            }
            insertWorkerGroups(connection, userId, groups);
            return null;
        }));
    }

    void createUser(UserDirectory.User user, @Nullable String accessKeySha256) throws IOException {
        createMember(user,accessKeySha256,connection -> null);
    }

    void createMember(UserDirectory.User user, String accessKeySha256, RuntimeDatabase.SqlTransaction<Void> membership)
            throws IOException {
        run("create control-plane user", () -> database.inTransaction(connection -> {
            insertMember(connection, user, accessKeySha256, accessKeySha256 != null);
            return membership.execute(connection);
        }));
    }

    void updateUser(UserDirectory.User user) throws IOException {
        updateUser(user, c -> null);
    }

    void updateUser(UserDirectory.User user, RuntimeDatabase.SqlTransaction<Void> check) throws IOException {
        run("update control-plane user", () -> database.inTransaction(connection -> {
            check.execute(connection);
            try (var update = connection.prepareStatement(
                    "UPDATE platform.users SET display_name = ?, role_id = ?, all_projects = ? WHERE user_id = ?")) {
                update.setString(1, user.displayName());
                update.setString(2, user.role());
                update.setBoolean(3, user.allProjects());
                update.setString(4, user.userId());
                if (update.executeUpdate() != 1) {
                    throw new SQLException("User row was not found for update: " + user.userId());
                }
            }
            try (var clearProjects = connection.prepareStatement(
                    "DELETE FROM platform.user_projects WHERE user_id = ?")) {
                clearProjects.setString(1, user.userId());
                clearProjects.executeUpdate();
            }
            if (!user.projectIds().isEmpty()) {
                try (var insertProject = connection.prepareStatement("""
                        INSERT INTO platform.user_projects(user_id, ordinal, project_id)
                        VALUES (?, ?, ?)
                        """)) {
                    insertUserProjects(insertProject, user.userId(), user.projectIds());
                }
            }
            return null;
        }));
    }

    private static void insertMember(java.sql.Connection connection, UserDirectory.User user,
                                     @Nullable String accessKeySha256, boolean enabled) throws SQLException {
        int nextOrdinal;
        try (var query = connection.createStatement();
             var rows = query.executeQuery("SELECT COALESCE(MAX(ordinal), -1) + 1 FROM platform.users")) {
            rows.next();
            nextOrdinal = rows.getInt(1);
        }
        try (var insertUser = connection.prepareStatement("""
                INSERT INTO platform.users(user_id, ordinal, display_name, role_id, access_key_sha256, all_projects, enabled)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """)) {
            insertUser.setString(1, user.userId());
            insertUser.setInt(2, nextOrdinal);
            insertUser.setString(3, user.displayName());
            insertUser.setString(4, user.role());
            insertUser.setString(5, accessKeySha256);
            insertUser.setBoolean(6, user.allProjects());
            insertUser.setBoolean(7, enabled);
            insertUser.executeUpdate();
        }
        if (!user.projectIds().isEmpty()) {
            try (var insertProject = connection.prepareStatement("""
                    INSERT INTO platform.user_projects(user_id, ordinal, project_id)
                    VALUES (?, ?, ?)
                    """)) {
                insertUserProjects(insertProject, user.userId(), user.projectIds());
            }
        }
    }

    private static void changeIdentity(java.sql.Connection connection,String userId,
                                       UserDirectory.Identity identity, boolean link) throws SQLException {
        try (var op = connection.prepareStatement(link
                ? "INSERT INTO platform.external_identities(provider,subject,user_id,linked_at,display_label) VALUES (?,?,?,?,?)"
                : "DELETE FROM platform.external_identities WHERE provider=? AND subject=? AND user_id=?")) {
            op.setString(1, identity.provider());
            op.setString(2, identity.subject());
            op.setString(3, userId);
            if (link) {
                op.setLong(4, identity.linkedAt());
                op.setString(5, identity.displayLabel());
            }
            if (op.executeUpdate() != 1) throw new SQLException("Identity changed");
        }
    }

    void invite(UserDirectory.User user, UserDirectory.@Nullable Identity login, @Nullable String sponsor,
                java.math.BigDecimal gift, com.xa.mass.server.credits.PlatformWallet wallets,
                RuntimeDatabase.SqlTransaction<Void> membership) throws IOException {
        RuntimeDatabase.SqlTransaction<Void> work = connection -> {
            if (login == null) {
                // Append one grant. Never rewrite the existing profile, credentials or other grants.
                try (var q=connection.prepareStatement(
                        "INSERT INTO platform.user_projects(user_id,ordinal,project_id) VALUES (?,?,?)")) {
                    q.setString(1,user.userId());
                    q.setInt(2,user.projectIds().size()-1);
                    q.setString(3,user.projectIds().getLast());
                    q.executeUpdate();
                }
            } else {
                insertMember(connection,user,null,true);
                changeIdentity(connection,user.userId(),login,true);
            }
            return membership.execute(connection);
        };
        run("accept invitation", () -> {
            if (gift.signum()==0) database.publishTransaction(work);
            else if (!wallets.transfer(Objects.requireNonNull(sponsor),user.userId(),gift,login!=null,work))
                throw new com.xa.mass.server.error.ServerException(
                        com.xa.mass.server.error.ServerErrorCode.CREDIT_BALANCE_INSUFFICIENT,"invitation.fund",null,null);
            return null;
        });
    }

    void changeIdentity(String userId, UserDirectory.Identity identity, boolean link) throws IOException {
        run("change login identity", () -> database.inTransaction(connection -> {
            changeIdentity(connection,userId,identity,link);
            return null;
        }));
    }

    static void invalidateKey(java.sql.Connection connection, String userId, boolean enabled) throws SQLException {
        try (var update = connection.prepareStatement("UPDATE platform.users SET access_key_sha256=NULL,enabled=? WHERE user_id=?")) {
            update.setBoolean(1, enabled);
            update.setString(2, userId);
            if (update.executeUpdate() != 1) throw new SQLException("Account changed");
        }
    }

    private void updateAccessKeyHash(String userId, @Nullable String accessKeySha256, boolean enabled) throws IOException {
        run("update control-plane user access key", () -> database.inTransaction(connection -> {
            try (var update = connection.prepareStatement(
                    "UPDATE platform.users SET access_key_sha256 = ?, enabled = ? WHERE user_id = ?")) {
                update.setString(1, accessKeySha256);
                update.setBoolean(2, enabled);
                update.setString(3, userId);
                if (update.executeUpdate() != 1) {
                    throw new SQLException("User row was not found for access key update: " + userId);
                }
            }
            return null;
        }));
    }

    private static <T> T run(String action, SqlCall<T> call) throws IOException {
        try {
            return call.execute();
        } catch (SQLException failure) {
            throw new IOException("Failed to " + action, failure);
        }
    }

    @FunctionalInterface
    private interface SqlCall<T> {
        T execute() throws SQLException;
    }

    private static void insertUserProjects(PreparedStatement statement, String userId, List<String> projectIds)
            throws SQLException {
        int ordinal = 0;
        for (String projectId : projectIds) {
            statement.setString(1, userId);
            statement.setInt(2, ordinal++);
            statement.setString(3, projectId);
            statement.executeUpdate();
        }
    }
}
