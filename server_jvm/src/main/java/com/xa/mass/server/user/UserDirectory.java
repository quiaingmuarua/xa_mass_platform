package com.xa.mass.server.user;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.xa.mass.server.assembly.controlplane.ControlPlaneDatabase;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.project.ProjectDirectory;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.task.directory.TaskUserId;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * One Server-process directory of roles, users, Project grants and access-key hashes.
 *
 * <p>All request authentication and directory reads are served from an immutable in-memory snapshot with
 * zero persistence I/O on the request hot path. Durable storage is delegated to a package-local
 * {@link UserDirectoryStore} ({@link SqliteUserDirectoryStore} when {@code xa.mass.control-plane.database-path}
 * is enabled, {@link FileUserDirectoryStore} for legacy writable {@code file:} seeds, or read-only
 * {@link UserDirectoryStore.ReadOnlyResourceStore} for built-in/classpath seeds).
 */
@Service
public final class UserDirectory implements AutoCloseable {
    public static final String DEFAULT_SEED = "classpath:users/development-directory.json";
    public static final String ACCESS_KEY_PREFIX = "xak_";
    private static final System.Logger LOG = System.getLogger(UserDirectory.class.getName());
    private static final Pattern ACCESS_KEY = Pattern.compile("xak_[A-Za-z0-9_-]{8,128}");
    private static final Pattern KEY_HASH = Pattern.compile("[0-9a-f]{64}");
    private static final SecureRandom RANDOM = new SecureRandom();

    private static final Set<String> PLATFORM = Set.of("admin", "operator");
    private static final String ROLE_ID = "[a-z][a-z0-9-]{2,47}";
    private static final String WORKERS = "/runtime/workers";

    /** The application owns its two protected presets, including when enrollment is disabled. */
    public record ApplicationRoles(Role member, Role manager, String project, String use, String delegate,
                                   boolean enabled, Set<String> reservedIds) {
        public ApplicationRoles {
            reservedIds = Set.copyOf(reservedIds);
            if (member.id().equals(manager.id()) || PLATFORM.contains(member.id()) || PLATFORM.contains(manager.id())
                    || !member.permissions().equals(List.of(use)) || !manager.permissions().equals(List.of(use, delegate))
                    || !member.home().equals(manager.home()))
                throw new IllegalArgumentException("Invalid application presets");
        }

        boolean reserved(String id) { return member.id().equals(id) || manager.id().equals(id); }
    }

    private final @Nullable ApplicationRoles members;
    private final Map<String, List<String>> deploymentGrants;
    private final ProjectDirectory projects;
    private final UserDirectoryStore store;
    private volatile Snapshot snapshot;
    private boolean closed;

    @Autowired
    public UserDirectory(ObjectMapper mapper, ResourceLoader resources,
            @Value("${xa.mass.users.seed:}") String seed,
            @Value("${xa.mass.users.require-configured-seed:false}") boolean requireConfiguredSeed,
            ProjectDirectory projects,
            @Autowired(required = false) @Nullable ControlPlaneDatabase controlPlane,
            @Value("${xa.mass.users.role-permission-grants-json:}") String deploymentGrants,
            @Autowired(required = false) @Nullable ApplicationRoles members) throws IOException {
        this(projects, selectStore(mapper, resources, seed, requireConfiguredSeed, controlPlane),
                deploymentGrants.isBlank() ? Map.of()
                        : mapper.readValue(deploymentGrants, new TypeReference<Map<String, List<String>>>() {}), members);
    }

    public UserDirectory(ObjectMapper mapper, ResourceLoader resources, String seed,
            boolean requireConfiguredSeed, ProjectDirectory projects, @Nullable ControlPlaneDatabase controlPlane)
            throws IOException {
        this(projects, selectStore(mapper, resources, seed, requireConfiguredSeed, controlPlane));
    }

    public UserDirectory(ObjectMapper mapper, ResourceLoader resources, String seed,
            boolean requireConfiguredSeed, ProjectDirectory projects) throws IOException {
        this(mapper, resources, seed, requireConfiguredSeed, projects, null);
    }

    /** Control-plane SQLite persisted directory, bootstrapping once from {@code bootstrapSeed} when empty. */
    public UserDirectory(ObjectMapper mapper, ControlPlaneDatabase controlPlane,
            @Nullable Resource bootstrapSeed, boolean requireConfiguredSeed,
            ProjectDirectory projects) throws IOException {
        this(projects, sqliteStore(controlPlane, mapper, () -> readResourceSeed(bootstrapSeed, requireConfiguredSeed)));
    }

    /** Read-only directory, used for built-in and test seeds. */
    public UserDirectory(ObjectMapper mapper, Resource seed, ProjectDirectory projects) throws IOException {
        this(projects, UserDirectoryStore.readOnly(mapper, seed));
    }

    /** Persisted file directory owned by this process. */
    public UserDirectory(ObjectMapper mapper, Path file, ProjectDirectory projects) throws IOException {
        this(projects, new FileUserDirectoryStore(mapper, file));
    }

    /** Package-local primary constructor used by public factories and persistence fault proofs. */
    UserDirectory(ProjectDirectory projects, UserDirectoryStore store) throws IOException {
        this(projects, store, Map.of());
    }

    UserDirectory(ProjectDirectory projects, UserDirectoryStore store, Map<String, List<String>> deploymentGrants)
            throws IOException {
        this(projects, store, deploymentGrants, null);
    }

    UserDirectory(ProjectDirectory projects, UserDirectoryStore store, Map<String, List<String>> deploymentGrants,
            @Nullable ApplicationRoles members) throws IOException {
        this.members = members;
        if (deploymentGrants == null) throw new IllegalArgumentException("Missing role grants");
        this.deploymentGrants = new LinkedHashMap<>();
        deploymentGrants.forEach((id, grants) -> {
            if (grants == null) throw new IllegalArgumentException("Missing role grants");
            this.deploymentGrants.put(id, List.copyOf(grants));
        });
        this.projects = Objects.requireNonNull(projects, "projects");
        this.store = Objects.requireNonNull(store, "store");
        try {
            var loaded = new Snapshot[1];
            store.load(candidate -> {
                if (memberCreationEnabled()) {
                    if (store instanceof UserDirectoryStore.ReadOnlyResourceStore)
                        throw new IllegalArgumentException("Member creation requires a writable user directory");
                    if (candidate.roles().stream().noneMatch(r -> members.reserved(r.id()))) {
                        var roles = new ArrayList<>(candidate.roles());
                        roles.add(members.manager());
                        roles.add(members.member());
                        candidate = new Seed(roles, candidate.users());
                    }
                }
                loaded[0] = validateSeed(candidate);
                return toSeed(loaded[0].roles().values(), loaded[0].users().values());
            });
            this.snapshot = Objects.requireNonNull(loaded[0], "Store did not validate directory");
        } catch (IOException | RuntimeException | Error failure) {
            try {
                store.close();
            } catch (IOException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    private Map<String, Role> applyDeploymentGrants(Map<String, Role> roles,
            Map<String, List<String>> grants) {

        var effective = new LinkedHashMap<>(roles);
        for (var entry : grants.entrySet()) {
            var role = roles.get(entry.getKey());
            var additions = entry.getValue();
            if (role == null || !PLATFORM.contains(role.id()) || additions.contains("platform.use")
                    || (members != null && additions.contains(members.delegate()))
                    || additions.stream()
                    .anyMatch(permission -> permission == null || !permission.matches("[a-z][a-z0-9.-]{0,79}"))) {
                throw new IllegalArgumentException("Invalid deployment role permission grant");
            }
            var permissions = new LinkedHashSet<>(role.permissions());
            permissions.addAll(additions);
            effective.put(role.id(), new Role(role.id(), role.label(), List.copyOf(permissions),
                    role.taskScope(), role.projectScope(), role.home()));
        }
        for (String id : PLATFORM) {
            Role role = effective.get(id);
            var permissions = new LinkedHashSet<>(role.permissions());
            permissions.add("platform.use");
            if ("admin".equals(id) && memberCreationEnabled() && permissions.contains("users.manage")
                    && permissions.contains(members.use())) permissions.add(members.delegate());
            effective.put(id, new Role(id, role.label(), List.copyOf(permissions),
                    role.taskScope(), role.projectScope(), role.home()));
        }
        return Collections.unmodifiableMap(effective);
    }

    public synchronized List<Role> roles() {
        return List.copyOf(snapshot.effectiveRoles().values());
    }

    public synchronized List<UserView> users() {
        return snapshot.users().values().stream().map(Entry::view).toList();
    }

    public boolean hasExplicitProjectGrant(String projectId) {
        return snapshot.users().values().stream().anyMatch(entry -> entry.user().projectIds().contains(projectId));
    }

    /** Point lookup only; account I/O must not hold the directory monitor. */
    public synchronized boolean containsUser(String userId) {
        return snapshot.users().containsKey(userId);
    }

    /** Resolves an existing directory user as an immutable TaskCaller from the in-memory snapshot. */
    public synchronized @Nullable TaskCaller findCaller(String userId) {
        var entry = snapshot.users().get(userId);
        if (entry == null) {
            return null;
        }
        return TaskCaller.fromDirectory(entry.user(), snapshot.effectiveRoles().get(entry.user().role()));
    }

    /** Resolve the current owner of an application credential. Clearing platform access suspends it. */
    public synchronized TaskCaller applicationCaller(String userId) {
        var entry = snapshot.users().get(userId);
        if (entry == null || entry.accessKeySha256() == null) throw unauthenticated();
        return TaskCaller.fromDirectory(entry.user(), snapshot.effectiveRoles().get(entry.user().role()));
    }

    /** A route checks this immutable projection without waiting behind directory persistence. */
    public boolean activeProvider(String userId) {
        var entry = snapshot.users().get(userId);
        return entry != null && entry.user().workerProvider() && entry.accessKeySha256() != null;
    }

    /** One request's immutable identity and grants, resolved from its access key under the same gate as writes. */
    public synchronized TaskCaller authenticate(@Nullable String accessKey) {
        if (accessKey == null || !ACCESS_KEY.matcher(accessKey).matches()) {
            throw unauthenticated();
        }
        String userId = snapshot.userByKeyHash().get(hash(accessKey));
        if (userId == null) {
            throw unauthenticated();
        }
        var entry = snapshot.users().get(userId);
        return TaskCaller.fromDirectory(entry.user(), snapshot.effectiveRoles().get(entry.user().role()));
    }

    /** The authenticated caller's current directory record and role grants. */
    public synchronized CurrentUser current(TaskCaller caller) {
        var entry = caller.userId() == null ? null : snapshot.users().get(caller.userId());
        if (entry == null) {
            throw unauthenticated();
        }
        var user = entry.user();
        return new CurrentUser(user.userId(), user.displayName(), snapshot.effectiveRoles().get(user.role()), user.projectIds(),
                user.workerProvider());
    }

    public synchronized UserView create(TaskCaller caller, User input) {
        caller.requirePermission("users.manage");
        var user = normalize(input);
        if (user.workerProvider() || !"operator".equals(user.role())) caller.requireAdmin();
        checkAssignment(user.role());
        if (snapshot.users().containsKey(user.userId())) {
            throw rejected("User already exists");
        }
        user.projectIds().forEach(projects::require);
        var next = new LinkedHashMap<>(snapshot.users());
        next.put(user.userId(), new Entry(user, null));
        return persist("create", next, nextSeed -> store.createUser(user, null, nextSeed))
                .users().get(user.userId()).view();
    }

    public synchronized UserView update(TaskCaller caller, String userId, UpdateUser input) {
        var existing = target(caller, userId);
        var user = normalize(new User(userId, input.displayName(), input.role(), input.projectIds(),
                input.workerProvider() == null ? existing.user().workerProvider() : input.workerProvider()));
        if (!PLATFORM.contains(existing.user().role()) || !PLATFORM.contains(user.role())) {
            caller.requireAdmin();
            if (!existing.user().role().equals(user.role())) {
                if (existing.accessKeySha256() != null) throw rejected("Clear the access key before changing role");
                checkAssignment(user.role());
            }
        }
        if (user.workerProvider() != existing.user().workerProvider() || "admin".equals(user.role())) caller.requireAdmin();
        user.projectIds().forEach(projects::require);
        var next = new LinkedHashMap<>(snapshot.users());
        next.put(userId, new Entry(user, existing.accessKeySha256()));
        return persist("update", next, nextSeed -> store.updateUser(user, nextSeed))
                .users().get(userId).view();
    }

    private void checkAssignment(String id) {
        if (members != null && !members.enabled() && (members.reserved(id)
                || snapshot.roles().get(id).permissions().contains(members.delegate())))
            throw rejected("Member creation is disabled");
    }

    public boolean memberCreationEnabled() { return members != null && members.enabled(); }

    public boolean canCreateMember(TaskCaller caller) {
        return memberCreationEnabled() && caller.hasPermission(members.use()) && caller.hasPermission(members.delegate());
    }

    /** A delegate can only enroll a new account with the application's fixed member grant. */
    public synchronized IssuedAccessKey createMember(TaskCaller caller, String userId, String displayName) {
        if (!canCreateMember(caller))
            throw new ServerException(ServerErrorCode.TASK_ACCESS_DENIED, "userDirectory.createMember", null, null);
        caller.requireProject(members.project());
        var user = normalize(new User(userId, displayName, members.member().id(), List.of(members.project()), false));
        if (members.reservedIds().contains(user.userId()) || snapshot.users().containsKey(user.userId()))
            throw new ServerException(ServerErrorCode.USER_ID_UNAVAILABLE, "userDirectory.createMember", null, null);
        projects.require(members.project());
        String key = uniqueKey();
        String keyHash = hash(key);
        var next = new LinkedHashMap<>(snapshot.users());
        next.put(user.userId(), new Entry(user, keyHash));
        persist("createMember", next, seed -> store.createUser(user, keyHash, seed));
        return new IssuedAccessKey(user.userId(), key);
    }

    /** Replaces the user's key; the returned plaintext is the only copy and is never logged or stored. */
    public synchronized IssuedAccessKey issueAccessKey(TaskCaller caller, String userId) {
        var existing = target(caller, userId);
        String accessKey = uniqueKey();
        String keyHash = hash(accessKey);
        var next = new LinkedHashMap<>(snapshot.users());
        next.put(userId, new Entry(existing.user(), keyHash));
        persist("issueAccessKey", next, nextSeed -> store.updateAccessKeyHash(userId, keyHash, nextSeed));
        return new IssuedAccessKey(userId, accessKey);
    }

    public synchronized UserView clearAccessKey(TaskCaller caller, String userId) {
        var existing = target(caller, userId);
        var next = new LinkedHashMap<>(snapshot.users());
        next.put(userId, new Entry(existing.user(), null));
        return persist("clearAccessKey", next, nextSeed -> store.updateAccessKeyHash(userId, null, nextSeed))
                .users().get(userId).view();
    }

    @Override
    public synchronized void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        store.close();
    }

    private Entry target(TaskCaller caller, String userId) {
        caller.requirePermission("users.manage");
        var existing = snapshot.users().get(userId);
        if (existing == null) {
            throw rejected("User does not exist");
        }
        if (Objects.equals(userId, caller.userId())) {
            throw rejected("Use another administrator to edit the current user");
        }
        if (!"operator".equals(existing.user().role())) caller.requireAdmin();
        return existing;
    }

    private String uniqueKey() {
        String key;
        do {
            key = newAccessKey();
        } while (snapshot.userByKeyHash().containsKey(hash(key)));
        return key;
    }

    private Snapshot persist(String operation, Map<String, Entry> users, StoreWrite write) {
        return persist(operation, toSeed(snapshot.roles().values(), users.values()), write);
    }

    private Snapshot persist(String operation, Seed nextSeed, StoreWrite write) {
        if (closed) {
            throw new ServerException(ServerErrorCode.USER_DIRECTORY_CONFLICT, "userDirectory." + operation,
                    "User directory is closed", null);
        }
        final Snapshot next;
        try {
            next = validateSeed(nextSeed);
        } catch (IllegalArgumentException invalid) {
            throw new ServerException(ServerErrorCode.INVALID_USER_REQUEST, "userDirectory." + operation, null, invalid);
        }
        try {
            write.execute(nextSeed);
        } catch (UserDirectoryStore.ConflictException conflict) {
            throw new ServerException(ServerErrorCode.USER_DIRECTORY_CONFLICT, "userDirectory." + operation,
                    conflict.getMessage(), null);
        } catch (IOException failure) {
            throw new ServerException(ServerErrorCode.USER_DIRECTORY_UNAVAILABLE, "userDirectory." + operation,
                    null, failure);
        }
        snapshot = next;
        return next;
    }

    private User normalize(User input) {
        try {
            return validate(input, snapshot.roles());
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw new ServerException(ServerErrorCode.INVALID_USER_REQUEST, "userDirectory.validate", null, invalid);
        }
    }

    private static UserDirectoryStore selectStore(ObjectMapper mapper, ResourceLoader resources, String seed,
            boolean requireConfiguredSeed, @Nullable ControlPlaneDatabase controlPlane) throws IOException {
        Objects.requireNonNull(mapper, "mapper");
        if (controlPlane != null && controlPlane.isEnabled()) {
            return new SqliteUserDirectoryStore(controlPlane, mapper,
                    () -> readSeedBytes(resources, seed, requireConfiguredSeed));
        }
        var location = resolveLocation(resources, seed, requireConfiguredSeed);
        if (location.file() != null) {
            return new FileUserDirectoryStore(mapper, location.file());
        }
        return UserDirectoryStore.readOnly(mapper, Objects.requireNonNull(location.resource()));
    }

    private static SqliteUserDirectoryStore sqliteStore(ControlPlaneDatabase controlPlane, ObjectMapper mapper,
            UserDirectoryStore.SeedSource bootstrapSeed) {
        Objects.requireNonNull(controlPlane, "controlPlane");
        if (!controlPlane.isEnabled()) {
            throw new IllegalArgumentException("Control-plane database must be enabled for SQLite UserDirectory");
        }
        return new SqliteUserDirectoryStore(controlPlane, mapper, bootstrapSeed);
    }

    private static byte[] readSeedBytes(ResourceLoader resources, String seed, boolean requireConfiguredSeed)
            throws IOException {
        var resolved = resolveLocation(resources, seed, requireConfiguredSeed);
        if (resolved.file() != null) {
            return Files.readAllBytes(resolved.file().toAbsolutePath().normalize());
        }
        try (var stream = Objects.requireNonNull(resolved.resource()).getInputStream()) {
            return stream.readAllBytes();
        }
    }

    static byte[] readResourceSeed(@Nullable Resource bootstrapSeed, boolean requireConfiguredSeed)
            throws IOException {
        if (bootstrapSeed == null) {
            if (requireConfiguredSeed) {
                throw new IllegalStateException("xa.mass.users.seed must be configured explicitly for this profile");
            }
            LOG.log(System.Logger.Level.WARNING, "Built-in development users with public access keys are active; use only for local runs");
            var defaultResource = new ClassPathResource("users/development-directory.json");
            try (var stream = defaultResource.getInputStream()) {
                return stream.readAllBytes();
            }
        }
        try (var stream = bootstrapSeed.getInputStream()) {
            return stream.readAllBytes();
        }
    }

    private static Location resolveLocation(ResourceLoader resources, String seed, boolean requireConfiguredSeed)
            throws IOException {
        String configured = seed == null ? "" : seed.strip();
        if (configured.isEmpty()) {
            if (requireConfiguredSeed) {
                throw new IllegalStateException("xa.mass.users.seed must be configured explicitly for this profile");
            }
            configured = DEFAULT_SEED;
        }
        if (configured.equals(DEFAULT_SEED)) {
            LOG.log(System.Logger.Level.WARNING, "Built-in development users with public access keys are active; use only for local runs");
        }
        if (configured.startsWith("file:")) {
            return new Location(resources.getResource(configured).getFile().toPath(), null);
        }
        return new Location(null, resources.getResource(configured));
    }

    public record NewRole(@NotBlank @jakarta.validation.constraints.Pattern(regexp = ROLE_ID) String id,
                          @NotBlank @Size(max = 80) String label,
                          @NotNull @Size(min = 1, max = 3) List<@NotBlank String> permissions, String home) {}

    public synchronized Role createRole(TaskCaller caller, NewRole input) {
        caller.requireAdmin();
        caller.requirePermission("users.manage");
        String id = input.id();
        if (id == null || !id.matches(ROLE_ID)) throw rejected("Invalid role ID");
        if (snapshot.roles().containsKey(id) || "service".equals(id) || (members != null && members.reserved(id)))
            throw new ServerException(ServerErrorCode.USER_DIRECTORY_CONFLICT, "userDirectory.createRole",
                    "Role ID is unavailable", null);
        final Role role;
        try {
            if (input.permissions() == null || input.permissions().contains("console.view"))
                throw new IllegalArgumentException("Choose observation to enable Console access");
            role = customRole(id, input.label(), input.permissions(), input.home());
        } catch (IllegalArgumentException e) {
            throw rejected(e.getMessage());
        }
        if (members != null && !members.enabled() && role.permissions().contains(members.delegate()))
            throw rejected("Member creation is disabled");
        var roles = new ArrayList<>(snapshot.roles().values());
        roles.add(role);
        persist("createRole", toSeed(roles, snapshot.users().values()), seed -> store.createRole(role, seed));
        return role;
    }

    private Role customRole(String id, String label, List<String> requested, @Nullable String home) {
        var grants = new LinkedHashSet<>(requested);
        boolean model = members != null && grants.contains(members.use());
        boolean observe = grants.contains("runtime.view");
        if (!id.matches(ROLE_ID) || "service".equals(id) || label == null || label.isBlank() || label.length() > 80
                || grants.size() != requested.size() || !model && !observe)
            throw new IllegalArgumentException("Invalid role definition");
        var allowed = new LinkedHashSet<String>();
        if (model) {
            allowed.add(members.use());
            allowed.add(members.delegate());
        }
        if (observe) {
            allowed.add("runtime.view");
            allowed.add("console.view");
            grants.add("console.view");
        }
        if (!allowed.containsAll(grants)) throw new IllegalArgumentException("Invalid permission combination");
        if (home == null) home = model ? members.member().home() : WORKERS;
        if (!(observe && WORKERS.equals(home) || model && members.member().home().equals(home)))
            throw new IllegalArgumentException("Invalid role home");
        return new Role(id, label.strip(), List.copyOf(grants), "own", "assigned", home);
    }

    private Snapshot validateSeed(Seed seed) {
        var roles = new LinkedHashMap<String, Role>();
        for (var role : seed.roles()) {
            if (role.id() == null || roles.putIfAbsent(role.id(), role) != null)
                throw new IllegalArgumentException("Invalid or duplicate role");
            if (PLATFORM.contains(role.id())) {
                if (role.permissions().contains("platform.use")
                        || members != null && role.permissions().contains(members.delegate()))
                    throw new IllegalArgumentException("Reserved permission");
            } else if (!role.equals(customRole(role.id(), role.label(), role.permissions(), role.home()))) {
                throw new IllegalArgumentException("Invalid restricted role");
            }
        }
        if (!roles.keySet().containsAll(PLATFORM)) throw new IllegalArgumentException("Missing platform roles");
        if (members != null && roles.keySet().stream().anyMatch(members::reserved)
                && !(members.member().equals(roles.get(members.member().id()))
                && members.manager().equals(roles.get(members.manager().id()))))
            throw new IllegalArgumentException("Expected both protected application roles");
        var users = new LinkedHashMap<String, Entry>();
        var keyIndex = new LinkedHashMap<String, String>();
        for (var input : Objects.requireNonNull(seed.users(), "users")) {
            var user = validate(new User(input.userId(), input.displayName(), input.role(), input.projectIds(),
                    input.workerProvider()), roles);
            if (users.putIfAbsent(user.userId(), new Entry(user, input.accessKeySha256())) != null) {
                throw new IllegalArgumentException("Duplicate user");
            }
            if (input.accessKeySha256() != null) {
                if (!KEY_HASH.matcher(input.accessKeySha256()).matches()) {
                    throw new IllegalArgumentException("Invalid access key hash");
                }
                if (keyIndex.putIfAbsent(input.accessKeySha256(), user.userId()) != null) {
                    throw new IllegalArgumentException("Duplicate access key hash");
                }
            }
        }
        if (users.values().stream().noneMatch(entry -> entry.user().role().equals("admin"))) {
            throw new IllegalArgumentException("An admin is required");
        }
        return new Snapshot(Collections.unmodifiableMap(roles), applyDeploymentGrants(roles, deploymentGrants),
                Collections.unmodifiableMap(users), Map.copyOf(keyIndex));
    }

    private static Seed toSeed(java.util.Collection<Role> roles, java.util.Collection<Entry> users) {
        var entries = new ArrayList<SeedUser>();
        for (var entry : users) {
            var user = entry.user();
            entries.add(new SeedUser(user.userId(), user.displayName(), user.role(), user.projectIds(),
                    entry.accessKeySha256(), user.workerProvider()));
        }
        return new Seed(List.copyOf(roles), entries);
    }

    private User validate(User input, Map<String, Role> roles) {
        String id = TaskUserId.normalize(input.userId());
        String name = Objects.requireNonNull(input.displayName()).strip();
        if (name.isEmpty() || name.length() > 80 || !roles.containsKey(input.role())) {
            throw new IllegalArgumentException("Invalid user");
        }
        var grants = List.copyOf(input.projectIds());
        if (!PLATFORM.contains(input.role())) {
            boolean model = members != null && roles.get(input.role()).permissions().contains(members.use());
            if (input.workerProvider() || !grants.equals(model ? List.of(members.project()) : List.of()))
                throw new IllegalArgumentException("Restricted role requires its exact Projects and no Worker supply");
        }
        if (grants.size() > 100 || grants.stream().anyMatch(String::isBlank) || grants.stream().distinct().count() != grants.size()) {
            throw new IllegalArgumentException("Invalid Project grants");
        }
        if (roles.get(input.role()).projectScope().equals("all") && !grants.isEmpty()) {
            throw new IllegalArgumentException("Role already grants all Projects");
        }
        return new User(id, name, input.role(), grants, input.workerProvider());
    }

    static String newAccessKey() {
        byte[] random = new byte[32];
        RANDOM.nextBytes(random);
        return ACCESS_KEY_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(random);
    }

    public static String hash(String accessKey) {
        return sha256Hex(accessKey.getBytes(StandardCharsets.UTF_8));
    }

    static String sha256Hex(byte[] value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required", impossible);
        }
    }

    private static ServerException unauthenticated() {
        return new ServerException(ServerErrorCode.UNAUTHENTICATED, "userDirectory.authenticate", null, null);
    }

    private static ServerException rejected(String reason) {
        return new ServerException(ServerErrorCode.INVALID_USER_REQUEST, "userDirectory.write", reason, null);
    }

    @FunctionalInterface
    private interface StoreWrite {
        void execute(Seed nextSeed) throws IOException;
    }

    private record Location(@Nullable Path file, @Nullable Resource resource) {}
    private record Snapshot(Map<String, Role> roles, Map<String, Role> effectiveRoles, Map<String, Entry> users, Map<String, String> userByKeyHash) {}
    private record Entry(User user, @Nullable String accessKeySha256) {
        UserView view() {
            return new UserView(user.userId(), user.displayName(), user.role(), user.projectIds(), accessKeySha256 != null,
                    user.workerProvider());
        }
    }

    /** The persisted document; access-key hashes are not secret but are never returned by the API. */
    public record Seed(List<Role> roles, List<SeedUser> users) {}
    public record SeedUser(String userId, String displayName, String role, List<String> projectIds,
            @Nullable @JsonInclude(JsonInclude.Include.NON_NULL) String accessKeySha256,
            @JsonSetter(nulls = Nulls.AS_EMPTY) boolean workerProvider) {
        public SeedUser(String userId, String displayName, String role, List<String> projectIds, @Nullable String accessKeySha256) {
            this(userId, displayName, role, projectIds, accessKeySha256, false);
        }
    }
    public record Role(String id, String label, List<String> permissions, String taskScope, String projectScope, String home) {
        public Role {
            permissions = List.copyOf(permissions);
            if (label == null || label.isBlank() || !Set.of("all", "own").contains(taskScope)
                    || !Set.of("all", "assigned").contains(projectScope) || home == null || !home.startsWith("/") || home.startsWith("//")) {
                throw new IllegalArgumentException("Invalid role definition");
            }
        }
    }
    public record User(@NotBlank @jakarta.validation.constraints.Pattern(regexp = "[1-9a-z][0-9a-z]{3,8}") String userId,
            @NotBlank @Size(max = 80) String displayName,
            @NotBlank @jakarta.validation.constraints.Pattern(regexp = ROLE_ID) String role,
            @NotNull @Size(max = 100) List<@NotBlank String> projectIds,
            @JsonSetter(nulls = Nulls.AS_EMPTY) boolean workerProvider) {
        public User(String userId, String displayName, String role, List<String> projectIds) {
            this(userId, displayName, role, projectIds, false);
        }
    }
    public record UpdateUser(@NotBlank @Size(max = 80) String displayName,
            @NotBlank @jakarta.validation.constraints.Pattern(regexp = ROLE_ID) String role,
            @NotNull @Size(max = 100) List<@NotBlank String> projectIds,
            @Nullable Boolean workerProvider) {
        public UpdateUser(String displayName, String role, List<String> projectIds) {
            this(displayName, role, projectIds, null);
        }
    }
    public record UserView(String userId, String displayName, String role, List<String> projectIds, boolean hasAccessKey,
            boolean workerProvider) {}
    public record CurrentUser(String userId, String displayName, Role role, List<String> projectIds, boolean workerProvider) {}
    public record IssuedAccessKey(String userId, String accessKey) {
        @Override public String toString() { return "IssuedAccessKey[" + userId + "]"; }
    }
}
