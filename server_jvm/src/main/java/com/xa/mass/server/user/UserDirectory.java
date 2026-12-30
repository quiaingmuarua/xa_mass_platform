package com.xa.mass.server.user;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.xa.mass.server.assembly.controlplane.DatabaseCommand;
import com.xa.mass.server.assembly.controlplane.RuntimeDatabase;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.project.ProjectDirectory;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.worker.preparation.WorkerProviderAdmission;
import com.xa.mass.server.task.directory.TaskUserId;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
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
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * One Server-process directory of roles, users, Project grants and access-key hashes.
 *
 * <p>All request authentication and directory reads are served from an immutable in-memory snapshot with
 * zero persistence I/O. Runtime writes use PostgreSQL. Seed imports are explicit offline operations.
 */
@Service
public final class UserDirectory implements AutoCloseable {
    public static final String DEFAULT_SEED = "classpath:users/development-directory.json";
    public static final String ACCESS_KEY_PREFIX = "xak_";
    private static final System.Logger LOG = System.getLogger(UserDirectory.class.getName());
    private static final Pattern ACCESS_KEY = Pattern.compile("xak_[A-Za-z0-9_-]{8,128}");
    private static final Pattern KEY_HASH = Pattern.compile("[0-9a-f]{64}");
    private static final SecureRandom RANDOM = new SecureRandom();

    private static final Set<String> PLATFORM = Set.of("admin", MemberAccess.ID);
    private static final String ROLE_ID = "[a-z][a-z0-9-]{2,47}";
    private static final String WORKERS = "/runtime/workers";

    /** The application owns customer and consumption bindings. Checked inside the account role change. */
    @FunctionalInterface
    public interface MemberBinding {
        boolean fixed(java.sql.Connection connection, String memberId, boolean toSupply) throws java.sql.SQLException;
    }

    /** An application declares the minimal permission set for enrollment. */
    public record EnrollmentPolicy(String project, String use, String delegate, String home,
                                   boolean enabled, boolean agentEnrollment, Set<String> reservedIds, MemberBinding binding) {
        public EnrollmentPolicy {
            reservedIds = Set.copyOf(reservedIds);
            Objects.requireNonNull(binding);
        }
    }

    private static final Role SUPPLIER = new Role("supplier", "供应商", List.of("workers.provide"), "own", "assigned", "/?view=supply");
    private static final Role AGENT = new Role("agent", "代理商", List.of("chat.customers.view","customers.create"),
            "own", "assigned", "/llm/customers");

    private final @Nullable EnrollmentPolicy members;
    private final Map<String, List<String>> deploymentGrants;
    private final Map<String, List<String>> memberGrants;
    private final ProjectDirectory projects;
    private final UserDirectoryStore store;
    private final WorkerProviderAdmission providers;
    // Serialize directory writes through commit and publication without pinning a
    // virtual thread in the enrollment transaction. Credential reads use snapshot.
    private final ReentrantLock edits = new ReentrantLock();
    private volatile Snapshot snapshot;
    private boolean closed;
    final BrowserSessions sessions = new BrowserSessions();
    private Set<String> loginProviders = Set.of();

    @Autowired(required = false)
    void loginProviders(LoginProviders configured) {
        loginProviders = configured.names();
    }

    private <T> T write(Supplier<T> operation) {
        edits.lock();
        try {
            return operation.get();
        } finally {
            edits.unlock();
        }
    }

    @Autowired
    public UserDirectory(ObjectMapper mapper, ProjectDirectory projects, RuntimeDatabase database,
            @Value("${xa.mass.users.role-permission-grants-json:}") String deploymentGrants,
            @Value("${xa.mass.users.member-permission-grants-json:}") String memberGrants,
            @Autowired(required = false) @Nullable EnrollmentPolicy members, WorkerProviderAdmission providers) throws IOException {
        this(projects, new PostgresUserDirectoryStore(database, mapper),
                grants(mapper, deploymentGrants), members, providers, grants(mapper, memberGrants));
    }

    static Map<String, List<String>> grants(ObjectMapper mapper, String json) {
        return json.isBlank() ? Map.of() : mapper.readerFor(new TypeReference<Map<String, List<String>>>() {})
                .with(tools.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION).readValue(json);
    }

    /** Validate the initial snapshot before Flyway creates anything. Persist only the original seed. */
    public static DatabaseCommand.Seed prepareInitialization(ObjectMapper mapper, byte[] input,
                                                               @Nullable EnrollmentPolicy policy, String namedGrants) {
        var seed = UserDirectoryStore.parseSeed(mapper, input);
        if (seed.users().isEmpty() || seed.roles().isEmpty()) throw new IllegalArgumentException("Empty user directory");
        var initial = withPresets(seed);
        var grants = MemberAccess.checkedGrants(grants(mapper, namedGrants));
        requireMemberTargets(validateSeed(initial, policy, Map.of(), grants), grants.keySet());
        return connection -> PostgresUserDirectoryStore.bootstrap(connection, mapper, initial);
    }

    private static void requireMemberTargets(Snapshot snapshot, Set<String> ids) {
        for (String id : ids) {
            var member = snapshot.users().get(id);
            if (member == null || !member.user().role().equals(MemberAccess.ID))
                throw new IllegalArgumentException("Member grants require an existing member account");
        }
    }

    private static Seed withPresets(Seed seed) {
        var definitions = new ArrayList<>(seed.roles());
        for (var preset : List.of(SUPPLIER, AGENT)) {
            if (definitions.stream().noneMatch(r -> r.id().equals(preset.id()))) definitions.add(preset);
        }
        return new Seed(definitions, seed.users());
    }

    /** Compare persisted fields, without publishing a directory or adding deployment grants. */
    public static int transferSeed(java.sql.@Nullable Connection target, ObjectMapper mapper, byte[] input,
                                   EnrollmentPolicy roles, boolean verify) throws java.sql.SQLException {
        var seed = UserDirectoryStore.parseSeed(mapper, input);
        var validated = validateSeed(withPresets(seed), roles, Map.of(), Map.of());
        var expected = toSeed(validated.roles().values(), validated.users().values());
        if (target != null) {
            if (!verify) PostgresUserDirectoryStore.bootstrap(target, mapper, expected);
            if (!expected.equals(PostgresUserDirectoryStore.readSeed(target, mapper)))
                throw new java.sql.SQLException("Platform user directory differs");
        }
        return expected.users().size();
    }

    /** Read-only directory, used for built-in and test seeds. */
    public UserDirectory(ObjectMapper mapper, Resource seed, ProjectDirectory projects) throws IOException {
        this(projects, UserDirectoryStore.readOnly(mapper, seed));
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
            @Nullable EnrollmentPolicy members) throws IOException {
        this(projects, store, deploymentGrants, members, new WorkerProviderAdmission(""));
    }

    UserDirectory(ProjectDirectory projects, UserDirectoryStore store, Map<String, List<String>> deploymentGrants,
            @Nullable EnrollmentPolicy members, WorkerProviderAdmission providers) throws IOException {
        this(projects, store, deploymentGrants, members, providers, Map.of());
    }

    UserDirectory(ProjectDirectory projects, UserDirectoryStore store, Map<String, List<String>> deploymentGrants,
                  @Nullable EnrollmentPolicy members, WorkerProviderAdmission providers,
                  Map<String, List<String>> memberGrants) throws IOException {
        this.providers = Objects.requireNonNull(providers);
        this.memberGrants = MemberAccess.checkedGrants(memberGrants);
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
                if (memberCreationEnabled() && store instanceof UserDirectoryStore.ReadOnlyResourceStore)
                    throw new IllegalArgumentException("Member creation requires a writable user directory");
                loaded[0] = validateSeed(candidate);
                return toSeed(loaded[0].roles().values(), loaded[0].users().values());
            });
            this.snapshot = Objects.requireNonNull(loaded[0], "Store did not validate directory");
            requireMemberTargets(snapshot, this.memberGrants.keySet());
        } catch (IOException | RuntimeException | Error failure) {
            try {
                store.close();
            } catch (IOException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    private static Map<String, Role> applyDeploymentGrants(@Nullable EnrollmentPolicy members, Map<String, Role> roles,
            Map<String, List<String>> grants) {

        var effective = new LinkedHashMap<>(roles);
        for (var entry : grants.entrySet()) {
            var role = roles.get(entry.getKey());
            var additions = entry.getValue();
            if (role == null || !"admin".equals(role.id()) || !role.permissions().contains("platform.use")
                    || additions.stream().anyMatch(p -> !Set.of("chat.use", "runtime.view", "console.view",
                        "messages.use", "batch-checks.tasks", "batch-checks.diagnostics", "batch-checks.configuration").contains(p)))
                throw new IllegalArgumentException("Invalid deployment role permission grant");
            var permissions = new LinkedHashSet<>(role.permissions());
            permissions.addAll(additions);
            effective.put(role.id(), role.withPermissions(permissions));
        }
        if (members != null && members.enabled()) {
            effective.replaceAll((id, role) -> {
                if (!role.permissions().containsAll(List.of("projects.manage", members.use()))) return role;
                var permissions = new LinkedHashSet<>(role.permissions());
                permissions.add(members.delegate());
                return role.withPermissions(permissions);
            });
        }
        return Collections.unmodifiableMap(effective);
    }

    public List<Role> roles() {
        return List.copyOf(snapshot.effectiveRoles().values());
    }

    public List<UserView> users() {
        return snapshot.users().values().stream().map(Entry::view).toList();
    }

    public boolean hasExplicitProjectGrant(String projectId) {
        return snapshot.users().values().stream().anyMatch(entry -> entry.user().projectIds().contains(projectId));
    }

    /** Point lookup only; account I/O must not hold the directory monitor. */
    public boolean containsUser(String userId) {
        return snapshot.users().containsKey(userId);
    }

    public @Nullable UserView findUser(String userId) {
        var entry = snapshot.users().get(userId);
        return entry == null ? null : entry.view();
    }

    /** Resolves an existing directory user as an immutable TaskCaller from the in-memory snapshot. */
    public @Nullable TaskCaller findCaller(String userId) {
        var snapshot = this.snapshot;
        var entry = snapshot.users().get(userId);
        if (entry == null) {
            return null;
        }
        return entry.caller();
    }

    public boolean canSupply(String userId) {
        var entry = snapshot.users().get(userId);
        return entry != null && entry.access().permissions().contains("workers.provide");
    }

    public boolean allowed(String userId, String permission, String project) {
        var actor = findCaller(userId);
        return actor != null && actor.allowed(permission, project);
    }

    /** Resolve the current owner of an application credential. Only account suspension disables independent application keys. */
    public TaskCaller applicationCaller(String userId) {
        var snapshot = this.snapshot;
        var entry = snapshot.users().get(userId);
        if (entry == null || !entry.enabled()) throw unauthenticated();
        return entry.caller();
    }

    /** One request's immutable identity and grants, resolved from its access key from one snapshot. */
    public TaskCaller authenticate(@Nullable String accessKey) {
        var snapshot = this.snapshot;
        if (accessKey == null || !ACCESS_KEY.matcher(accessKey).matches()) {
            throw unauthenticated();
        }
        String userId = snapshot.userByKeyHash().get(hash(accessKey));
        if (userId == null) {
            throw unauthenticated();
        }
        var entry = snapshot.users().get(userId);
        return entry.caller();
    }

    /** The authenticated caller's current directory record and role grants. */
    public CurrentUser current(TaskCaller caller) {
        var snapshot = this.snapshot;
        var entry = caller.userId() == null ? null : snapshot.users().get(caller.userId());
        if (entry == null) {
            throw unauthenticated();
        }
        var user = entry.user();
        return new CurrentUser(user.userId(), user.displayName(), entry.access(), user.projectIds(),
                user.workerGroupIds(), user.workerProvider());
    }

    public UserView create(TaskCaller caller, User input) {
        return write(() -> {
            caller.requirePermission("users.manage");
            caller.requirePlatformManagement();
            var user = normalize(input);
            if (user.workerProvider()) throw rejected("Grant Worker groups separately");
            checkAssignment(user.role());
            if (snapshot.users().containsKey(user.userId())) {
                throw rejected("User already exists");
            }
            checkProjects(user, List.of());
            var next = new LinkedHashMap<>(snapshot.users());
            next.put(user.userId(), new Entry(user, null));
            return persist("create", next, nextSeed -> store.createUser(user, null, nextSeed))
                    .view(user.userId());
        });
    }

    public UserView update(TaskCaller caller, String userId, UpdateUser input) {
        return write(() -> {
            var existing = target(caller, userId);
            if (input.workerProvider() != null && input.workerProvider() != existing.user().workerProvider()) {
                caller.requirePlatformManagement();
                throw new ServerException(ServerErrorCode.WORKER_GROUP_GRANTS_REQUIRED, "userDirectory.update", null, null);
            }
            var user = normalize(new User(userId, input.displayName(), input.role(), input.projectIds(),
                    existing.user().workerGroupIds(), input.allProjects()));
            boolean roleChanged = !existing.user().role().equals(user.role());
            // A dormant grant still names this member on the next boot.
            if (roleChanged && memberGrants.containsKey(userId))
                throw new ServerException(ServerErrorCode.MEMBER_GRANTS_CONFLICT, "userDirectory.update", null, null);
            boolean invalidate = roleChanged || user.allProjects() != existing.user().allProjects();
            if (invalidate) {
                var before = snapshot.roles().get(existing.user().role());
                var after = snapshot.roles().get(user.role());
                if (before.customerManagement() != after.customerManagement())
                    throw rejected("Use a separate account for customer management");
                checkAssignment(user.role());
            }
            checkProjects(user, existing.user().projectIds());
            var next = new LinkedHashMap<>(snapshot.users());
            var changed = invalidate ? new Entry(user, null, existing.enabled() && hasLogin(existing.identities()),
                    existing.identities()) : existing.withUser(user);
            next.put(userId, changed);
            return persist("update", next, nextSeed -> {
                if (invalidate && store instanceof PostgresUserDirectoryStore db) {
                    db.updateUser(user, c -> {
                        boolean supply = SUPPLIER.id().equals(user.role());
                        if (members != null && roleChanged
                                && members.binding().fixed(c, userId, supply)) throw rejected("Account retains customer or consumption grants");
                        PostgresUserDirectoryStore.invalidateKey(c, userId, changed.enabled());
                        return null;
                    });
                } else store.updateUser(user, nextSeed);
                if (invalidate) sessions.revoke(userId, null);
            })
                    .view(userId);
        });
    }

    public List<String> providerGroups(TaskCaller caller) {
        caller.requirePermission("users.manage");
        caller.requirePlatformManagement();
        return providers.groups();
    }

    public UserView replaceWorkerGroups(TaskCaller caller, String userId, List<String> ids) {
        return replaceWorkerGroups(caller, userId, ids, null);
    }

    public UserView replaceWorkerGroups(TaskCaller caller, String userId, List<String> ids,
                                                      @Nullable List<String> expected) {
        return write(() -> {
            caller.requirePlatformManagement();
            var existing = target(caller, userId);
            var user = existing.user();
            if (expected != null && (expected.size() != user.workerGroupIds().size()
                    || !new java.util.HashSet<>(expected).containsAll(user.workerGroupIds())))
                throw new ServerException(ServerErrorCode.USER_DIRECTORY_CONFLICT, "userDirectory.workerGroups",
                        "Worker grants changed. Refresh before saving.", null);
            if (!existing.access().permissions().contains("workers.provide")) throw rejected("Supply permission required");
            if (ids == null || ids.size() > 100 || ids.stream().anyMatch(id -> id == null ||
                    !providers.accepts(id) && !user.workerGroupIds().contains(id)))
                throw rejected("Only enabled Provider groups may be added");
            var updated = normalize(new User(userId, user.displayName(), user.role(), user.projectIds(), ids, false));
            if (updated.equals(user)) return snapshot.view(userId);
            var next = new LinkedHashMap<>(snapshot.users());
            next.put(userId, existing.withUser(updated));
            return persist("workerGroups", next, seed -> store.replaceWorkerGroups(userId, updated.workerGroupIds()))
                    .view(userId);
        });
    }

    private void checkProjects(User user, List<String> previous) {
        boolean agent = snapshot.roles().get(user.role()).customerManagement();
        for (String id : user.projectIds()) {
            if (agent && previous.contains(id)) continue;
            projects.require(id);
            if (agent && !enrollmentEnabled(id)) throw rejected("Project does not support customer enrollment");
        }
    }

    private void checkAssignment(String id) {
        if (members != null && !members.enabled() && (snapshot.roles().get(id).permissions().contains(members.delegate())))
            throw rejected("Member creation is disabled");
    }

    public boolean memberCreationEnabled() { return members != null && members.enabled(); }

    public boolean enrollmentEnabled(String id) {
        return memberCreationEnabled() && members.agentEnrollment() && members.project().equals(id);
    }

    void checkJoin(String id, String userId) {
        var user = applicationCaller(userId);
        if (user.canAccessProject(id))
            throw new ServerException(ServerErrorCode.ALREADY_IN_PROJECT, "userDirectory.checkJoin", null, null);
        // Eligibility precedes the grant. The application rechecks customer and usage history at commit.
        if (!enrollmentEnabled(id) || !MemberAccess.ID.equals(user.role()))
            throw rejected("Only an existing ordinary member outside this project can join");
    }

    /** A withdrawn sponsor invalidates an offer. It does not invalidate the applicant's login. */
    public void requireActiveSponsor(String id, String project) {
        var current = snapshot;
        var entry = current.users().get(id);
        if (entry == null || !entry.enabled() ||
                !entry.caller().allowed("customers.create", project))
            throw new ServerException(ServerErrorCode.ENROLLMENT_CONFLICT, "userDirectory.checkSponsor", null, null);
    }

    /** Called with the Project's offer locked. No role or key change on an existing login. */
    IssuedAccessKey activate(String project, String sponsor, String userId, String name,
            boolean existing, RuntimeDatabase.SqlTransaction<Void> membership, Runnable publish) {
        return write(() -> {
            if (!enrollmentEnabled(project)) throw rejected("Enrollment disabled");
            requireActiveSponsor(sponsor, project);
            projects.require(project);
            if (!existing) {
                return enroll(normalize(new User(userId, name, MemberAccess.ID, List.of(project))), membership, publish);
            }
            checkJoin(project, userId);
            var old = snapshot.users().get(userId);
            var user = old.user();
            var grants = new ArrayList<>(user.projectIds());
            grants.add(project);
            var joined = normalize(new User(userId, user.displayName(), user.role(), grants));
            var next = new LinkedHashMap<>(snapshot.users());
            next.put(userId, old.withUser(joined));
            if (!(store instanceof PostgresUserDirectoryStore db))
                throw new ServerException(ServerErrorCode.USER_DIRECTORY_UNAVAILABLE,"userDirectory.activate", null, null);
            persist("activate", next, seed -> {
                db.updateUser(joined, membership);
                publish.run();
            });
            return new IssuedAccessKey(userId, null);
        });
    }

    /** The application supplies its membership write, the Server supplies verified identity markers.
     * Raw provider subjects never leave the directory. */
    @FunctionalInterface
    public interface InvitationWrite {
        void insert(java.sql.Connection connection, Map<String,String> claims, java.time.@Nullable LocalDate postingDay) throws java.sql.SQLException;
    }

    String availableMemberId() {
        String id;
        do {
            id = Long.toString(RANDOM.nextLong(2821109907456L,101559956668416L),36);
        } while (snapshot.users().containsKey(id) || members.reservedIds().contains(id));
        return id;
    }

    void invite(String project, String id, String name, @Nullable Identity identity, Runnable revalidate,
                @Nullable String sponsor, java.math.BigDecimal gift, com.xa.mass.server.credits.PlatformWallet wallets,
                InvitationWrite membership, Runnable publish) {
        write(() -> {
            revalidate.run();
            if (!enrollmentEnabled(project)) throw rejected("Enrollment disabled");
            projects.require(project);
            if (sponsor != null) requireActiveSponsor(sponsor,project);
            else if (gift.signum()!=0) throw rejected("Direct invitation cannot transfer funds");
            if (!(store instanceof PostgresUserDirectoryStore db))
                throw new ServerException(ServerErrorCode.USER_DIRECTORY_UNAVAILABLE,"userDirectory.invite",null,null);
            Entry joined;
            if (identity != null) {
                if (!loginProviders.contains(identity.provider()) || snapshot.external().containsKey(identity.key())
                        || snapshot.users().containsKey(id) || members.reservedIds().contains(id))
                    throw conflict("Invitation identity changed");
                var user = normalize(new User(id,name,MemberAccess.ID,List.of(project)));
                joined = new Entry(user,null,true,List.of(identity));
            } else {
                checkJoin(project,id);
                var old = snapshot.users().get(id);
                var user = old.user();
                var grants = new ArrayList<>(user.projectIds());
                grants.add(project);
                joined = old.withUser(normalize(new User(id,user.displayName(),user.role(),grants,
                        user.workerGroupIds(),user.allProjects())));
            }
            var claims = new LinkedHashMap<String,String>();
            if (gift.signum()>0) for (var link : joined.identities())
                claims.put(link.provider(),hash("invitation:"+project+":"+link.provider()+":"+link.subject()));
            var next = new LinkedHashMap<>(snapshot.users());
            next.put(id, joined);
            persist("invite",next, seed -> {
                db.invite(joined.user(),identity,sponsor,gift,wallets,
                        (c,day) -> membership.insert(c,Map.copyOf(claims),day));
                publish.run();
            });
            return null;
        });
    }

    public boolean canCreateMember(TaskCaller caller) {
        return memberCreationEnabled() && caller.allowed(members.use(), members.project())
                && caller.hasPermission(members.delegate());
    }

    /** A delegate can only enroll a new account with the application's fixed member grant. */
    public IssuedAccessKey createMember(TaskCaller caller, String userId, String displayName,
            RuntimeDatabase.SqlTransaction<Void> membership, Runnable publishMembership) {
        return write(() -> {
            if (!canCreateMember(caller))
                throw new ServerException(ServerErrorCode.TASK_ACCESS_DENIED, "userDirectory.createMember", null, null);
            caller.requireProject(members.project());
            var user = normalize(new User(userId, displayName, MemberAccess.ID, List.of(members.project())));
            projects.require(members.project());
            return enroll(user, membership, publishMembership);
        });
    }

    private IssuedAccessKey enroll(User user, RuntimeDatabase.SqlTransaction<Void> membership, Runnable publishMembership) {
        if (members.reservedIds().contains(user.userId()) || snapshot.users().containsKey(user.userId()))
            throw new ServerException(ServerErrorCode.USER_ID_UNAVAILABLE, "userDirectory.createMember", null, null);
        String key = uniqueKey();
        String keyHash = hash(key);
        var next = new LinkedHashMap<>(snapshot.users());
        next.put(user.userId(), new Entry(user, keyHash));
        if (!(store instanceof PostgresUserDirectoryStore accounts))
            throw new ServerException(ServerErrorCode.USER_DIRECTORY_UNAVAILABLE, "userDirectory.createMember", null, null);
        persist("createMember", next, seed -> {
            accounts.createMember(user, keyHash, membership);
            // A new identity cannot authenticate until both the group and the directory are published.
            publishMembership.run();
        });
        return new IssuedAccessKey(user.userId(), key);
    }

    /** Replaces the user's key; the returned plaintext is the only copy and is never logged or stored. */
    public IssuedAccessKey issueAccessKey(TaskCaller caller, String userId) {
        return write(() -> {
            var existing = target(caller, userId);
            String accessKey = uniqueKey();
            String keyHash = hash(accessKey);
            var next = new LinkedHashMap<>(snapshot.users());
            next.put(userId, new Entry(existing.user(), keyHash, true, existing.identities()));
            persist("issueAccessKey", next, nextSeed -> store.updateAccessKeyHash(userId, keyHash, nextSeed));
            return new IssuedAccessKey(userId, accessKey);
        });
    }

    public UserView clearAccessKey(TaskCaller caller, String userId) {
        return write(() -> {
            var existing = target(caller, userId);
            var next = new LinkedHashMap<>(snapshot.users());
            if (existing.accessKeySha256() == null) return snapshot.view(userId);
            if (!hasLogin(existing.identities())) throw conflict("Last login method. Disable the account explicitly.");
            next.put(userId, new Entry(existing.user(), null, true, existing.identities()));
            return persist("clearAccessKey", next, nextSeed -> store.updateAccessKeyHash(userId, null, nextSeed))
                    .view(userId);
        });
    }

    public UserView setEnabled(TaskCaller caller, String userId, boolean enabled) {
        return write(() -> {
            var existing = target(caller, userId);
            if (existing.enabled() == enabled) return snapshot.view(userId);
            if (enabled && !hasLogin(existing.identities())) throw conflict("Enable by issuing a new platform key");
            var next = new LinkedHashMap<>(snapshot.users());
            next.put(userId, new Entry(existing.user(), null, enabled, existing.identities()));
            return persist("enabled", next, seed -> {
                store.updateAccessKeyHash(userId, null, seed);
                if (!enabled) sessions.revoke(userId, null);
            }).view(userId);
        });
    }

    private boolean hasLogin(List<Identity> identities) {
        return identities.stream().anyMatch(i -> loginProviders.contains(i.provider()));
    }

    private static ServerException conflict(String message) {
        return new ServerException(ServerErrorCode.USER_DIRECTORY_CONFLICT, "userDirectory.login", message, null);
    }

    List<Identity> identities(String userId) { return snapshot.users().get(userId).identities(); }

    // Rare login writes share the account publication lock. No network calls while holding it.
    BrowserSessions.Issued login(Identity identity, String previous) {
        return loginInvited(null,identity,previous);
    }

    BrowserSessions.Issued loginInvited(@Nullable String expected, Identity identity, String previous) {
        return write(() -> {
            var id = snapshot.external().get(identity.key());
            if (id == null || expected != null && !expected.equals(id) || !loginProviders.contains(identity.provider())) return null;
            applicationCaller(id);
            return sessions.issue(id, identity.provider(), previous);
        });
    }

    void identity(String userId, String provider, @Nullable Identity binding, Runnable recheck) {
        write(() -> {
            recheck.run();
            applicationCaller(userId);
            var old = snapshot.users().get(userId);
            var links = new ArrayList<>(old.identities());
            var current = links.stream().filter(i -> i.provider().equals(provider)).findFirst().orElse(null);
            if (binding != null) {
                if (!provider.equals(binding.provider()) || !loginProviders.contains(provider)) throw unauthenticated();
                if (current != null && binding.key().equals(current.key())) return null;
                if (current != null || snapshot.external().containsKey(binding.key())) throw conflict("Identity already linked");
                links.add(binding);
            } else {
                if (current == null) return null;
                links.remove(current);
                if (old.accessKeySha256() == null && !hasLogin(links)) throw conflict("Keep another login method");
            }
            if (!(store instanceof PostgresUserDirectoryStore db)) throw conflict("Directory is read-only");
            var next = new LinkedHashMap<>(snapshot.users());
            next.put(userId, new Entry(old.user(), old.accessKeySha256(), true, List.copyOf(links)));
            persist("identity", next, seed -> {
                db.changeIdentity(userId, binding == null ? current : binding, binding != null);
                if (binding == null) sessions.revoke(userId, provider);
            });
            return null;
        });
    }

    @Override
    public void close() throws IOException {
        edits.lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            store.close();
        } finally {
            edits.unlock();
        }
    }

    private Entry target(TaskCaller caller, String userId) {
        caller.requirePermission("users.manage");
        caller.requirePlatformManagement();
        var existing = snapshot.users().get(userId);
        if (existing == null) {
            throw rejected("User does not exist");
        }
        if (Objects.equals(userId, caller.userId())) {
            throw rejected("Use another administrator to edit the current user");
        }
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
            return validate(members, input, snapshot.roles());
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw new ServerException(ServerErrorCode.INVALID_USER_REQUEST, "userDirectory.validate", null, invalid);
        }
    }

    public record NewRole(@NotBlank @jakarta.validation.constraints.Pattern(regexp = ROLE_ID) String id,
                          @NotBlank @Size(max = 80) String label,
                          @NotNull @Size(min = 1, max = 3) List<@NotBlank String> permissions, String home) {}

    public Role createRole(TaskCaller caller, NewRole input) {
        return write(() -> {
            caller.requirePlatformManagement();
            caller.requirePermission("users.manage");
            String id = input.id();
            if (id == null || !id.matches(ROLE_ID)) throw rejected("Invalid role ID");
            if (snapshot.roles().containsKey(id) || "service".equals(id) || Set.of("llm-admin","llm-member","llm-agent","operator","member","supplier","agent","agent-reader").contains(id))
                throw new ServerException(ServerErrorCode.USER_DIRECTORY_CONFLICT, "userDirectory.createRole",
                        "Role ID is unavailable", null);
            final Role role;
            try {
                if (input.permissions() == null || input.permissions().contains("console.view"))
                    throw new IllegalArgumentException("Choose observation to enable Console access");
                role = customRole(members, id, input.label(), input.permissions(), input.home());
            } catch (IllegalArgumentException e) {
                throw rejected(e.getMessage());
            }
            if (members != null && !members.enabled() && role.permissions().contains(members.delegate()))
                throw rejected("Member creation is disabled");
            var roles = new ArrayList<>(snapshot.roles().values());
            roles.add(role);
            persist("createRole", toSeed(roles, snapshot.users().values()), seed -> store.createRole(role, seed));
            return role;
        });
    }

    private static Role customRole(@Nullable EnrollmentPolicy members, String id, String label, List<String> requested, @Nullable String home) {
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
        if (home == null) home = model ? members.home() : WORKERS;
        if (!(observe && WORKERS.equals(home) || model && members.home().equals(home)))
            throw new IllegalArgumentException("Invalid role home");
        return new Role(id, label.strip(), List.copyOf(grants), "own", "assigned", home);
    }

    static void validateRole(Role role, @Nullable EnrollmentPolicy members) {
        if (PLATFORM.contains(role.id())) {
            if (!Collections.disjoint(role.permissions(), Set.of("workers.provide", "customers.create", "chat.customers.view",
                    "chat.members.create")) || role.permissions().contains("platform.manage")
                    && (!role.projectScope().equals("all") || !role.permissions().contains("users.manage")))
                throw new IllegalArgumentException("Invalid platform permission combination");
        } else if (Set.of(SUPPLIER.id(), AGENT.id()).contains(role.id())) {
            if (!List.of(SUPPLIER, AGENT).contains(role)) throw new IllegalArgumentException("Invalid protected preset");
        } else if (role.customerObserver()) {
            // Persisted restricted roles never acquire enrollment by name.
            if (!role.id().matches(ROLE_ID) || role.id().equals("service"))
                throw new IllegalArgumentException("Invalid customer observer scope");
        } else if (!role.equals(customRole(members, role.id(), role.label(), role.permissions(), role.home()))) {
            throw new IllegalArgumentException("Invalid restricted role");
        }
    }

    private Snapshot validateSeed(Seed seed) {
        return validateSeed(seed, members, deploymentGrants, memberGrants);
    }

    private static Snapshot validateSeed(Seed seed, @Nullable EnrollmentPolicy members,
                                         Map<String, List<String>> deploymentGrants,
                                         Map<String, List<String>> memberGrants) {
        var roles = new LinkedHashMap<String, Role>();
        for (var role : seed.roles()) {
            if (role.id() == null || role.id().equals("operator") || roles.putIfAbsent(role.id(), role) != null)
                throw new IllegalArgumentException("Invalid or duplicate role");
            validateRole(role, members);
        }
        if (!roles.keySet().containsAll(PLATFORM)) throw new IllegalArgumentException("Missing platform roles");
        var effective = applyDeploymentGrants(members, roles, deploymentGrants);
        var ordinary = new MemberAccess(effective.get(MemberAccess.ID), members, memberGrants);
        var users = LinkedHashMap.<String, Entry>newLinkedHashMap(seed.users().size());
        var keyIndex = new LinkedHashMap<String, String>();
        var external = new LinkedHashMap<Subject, String>();
        for (var input : Objects.requireNonNull(seed.users(), "users")) {
            var user = validate(members, new User(input.userId(), input.displayName(), input.role(), input.projectIds(),
                    input.workerGroupIds(), input.allProjects()), roles);
            var access = MemberAccess.ID.equals(user.role()) ? ordinary.forUser(user) : effective.get(user.role()).forUser(user);
            if (users.putIfAbsent(user.userId(), new Entry(user, input.accessKeySha256(), input.enabled(),
                    input.identities(), access)) != null) {
                throw new IllegalArgumentException("Duplicate user");
            }
            for (var identity : input.identities()) {
                if (external.put(identity.key(), user.userId()) != null) throw new IllegalArgumentException("Duplicate identity");
            }
            if (input.accessKeySha256() != null) {
                if (!input.enabled()) throw new IllegalArgumentException("Disabled user holds a platform credential");
                if (!KEY_HASH.matcher(input.accessKeySha256()).matches()) {
                    throw new IllegalArgumentException("Invalid access key hash");
                }
                if (keyIndex.putIfAbsent(input.accessKeySha256(), user.userId()) != null) {
                    throw new IllegalArgumentException("Duplicate access key hash");
                }
            }
        }
        if (keyIndex.values().stream().noneMatch(id -> users.get(id).access().permissions().contains("platform.manage")
                && users.get(id).access().projectScope().equals("all"))) {
            throw new IllegalArgumentException("An enabled platform administrator with an access key is required");
        }
        return new Snapshot(Collections.unmodifiableMap(roles), effective,
                Collections.unmodifiableMap(users), Map.copyOf(keyIndex), Map.copyOf(external));
    }

    private static Seed toSeed(java.util.Collection<Role> roles, java.util.Collection<Entry> users) {
        var entries = new ArrayList<SeedUser>(users.size());
        for (var entry : users) {
            var user = entry.user();
            entries.add(new SeedUser(user.userId(), user.displayName(), user.role(), user.projectIds(),
                    entry.accessKeySha256(), user.workerGroupIds(), user.allProjects(), entry.enabled(), entry.identities()));
        }
        return new Seed(List.copyOf(roles), entries);
    }

    private static User validate(@Nullable EnrollmentPolicy members, User input, Map<String, Role> roles) {
        String id = TaskUserId.normalize(input.userId());
        String name = Objects.requireNonNull(input.displayName()).strip();
        if (name.isEmpty() || name.length() > 80 || !roles.containsKey(input.role())) {
            throw new IllegalArgumentException("Invalid user");
        }
        var grants = List.copyOf(input.projectIds());
        var role = roles.get(input.role());
        var permissions = role.permissions();
        if (input.workerProvider() && !permissions.contains("workers.provide"))
            throw new IllegalArgumentException("Worker grants require supply permission");
        if (permissions.contains("workers.provide") && !grants.isEmpty())
            throw new IllegalArgumentException("Supplier cannot use Projects");
        if (!PLATFORM.contains(role.id()) && !role.customerManagement() && !SUPPLIER.id().equals(role.id())) {
            boolean model = members != null && permissions.contains(members.use());
            if (!grants.equals(model ? List.of(members.project()) : List.of()))
                throw new IllegalArgumentException("Restricted permissions require their exact Projects");
        }
        if (grants.size() > 100 || (grants.size() > 1 && Set.copyOf(grants).size() != grants.size()))
            throw new IllegalArgumentException("Invalid Project grants");
        for (String project : grants)
            if (project.isBlank()) throw new IllegalArgumentException("Invalid Project grants");
        if (input.allProjects() && (!role.projectScope().equals("all") || !permissions.contains("platform.manage") || !grants.isEmpty())) {
            throw new IllegalArgumentException("Role already grants all Projects");
        }
        return new User(id, name, input.role(), grants, checkedGroups(input.workerGroupIds()), input.allProjects());
    }

    /** Explicit offline bootstrap. Never overwrite a previous one-time credential. */
    public static void prepareAdministrator(java.nio.file.Path destination, ObjectMapper mapper) throws IOException {
        var files = java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        var directory = java.nio.file.Files.createDirectory(destination,
                java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                        java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")));
        try (var input = UserDirectory.class.getResourceAsStream("/users/development-directory.json")) {
            var roles = UserDirectoryStore.parseSeed(mapper, input.readAllBytes()).roles();
            var key = newAccessKey();
            var admin = new SeedUser("1000", "Administrator", "admin", List.of(), hash(key), List.of(), true);
            java.nio.file.Files.writeString(java.nio.file.Files.createFile(directory.resolve("administrator.key"), files), key);
            java.nio.file.Files.write(java.nio.file.Files.createFile(directory.resolve("users.json"), files),
                    UserDirectoryStore.renderSeed(mapper, new Seed(roles, List.of(admin))));
        }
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

    private record Snapshot(Map<String, Role> roles, Map<String, Role> effectiveRoles, Map<String, Entry> users, Map<String, String> userByKeyHash, Map<Subject, String> external) {
        UserView view(String id) { return users.get(id).view(); }
    }
    record Subject(String provider, String subject) {}
    record Identity(String provider, String subject, long linkedAt, String displayLabel) {
        Subject key() { return new Subject(provider, subject); }
    }

    // Draft entries exist only inside a locked edit. Validation binds each published entry
    // to its immutable permissions, so reads never join two userId indexes or mix snapshots.
    private record Entry(User user, @Nullable String accessKeySha256, boolean enabled, List<Identity> identities,
                         @Nullable Role admitted) {
        Entry(User user, @Nullable String hash, boolean enabled, List<Identity> links) {
            this(user, hash, enabled, links, null);
        }
        Entry(User user, @Nullable String hash) { this(user, hash, hash != null, List.of()); }
        Entry withUser(User value) { return new Entry(value, accessKeySha256, enabled, identities); }
        Role access() { return Objects.requireNonNull(admitted); }
        TaskCaller caller() { return TaskCaller.fromDirectory(user, access()); }
        UserView view() {
            return new UserView(user.userId(), user.displayName(), user.role(), user.projectIds(), accessKeySha256 != null,
                    user.workerGroupIds(), user.workerProvider(), user.allProjects(), enabled,
                    identities.isEmpty() ? List.of() : identities.stream().map(Identity::provider).toList(), access().permissions());
        }
    }

    /** The persisted document; access-key hashes are not secret but are never returned by the API. */
    public record Seed(List<Role> roles, List<SeedUser> users) {}
    public record SeedUser(String userId, String displayName, String role, List<String> projectIds,
            @Nullable @JsonInclude(JsonInclude.Include.NON_NULL) String accessKeySha256,
            @JsonSetter(nulls = Nulls.AS_EMPTY) List<String> workerGroupIds, @JsonSetter(nulls = Nulls.AS_EMPTY) boolean allProjects,
            @com.fasterxml.jackson.annotation.JsonIgnore Boolean enabled,
            @com.fasterxml.jackson.annotation.JsonIgnore List<Identity> identities) {
        public SeedUser(String id, String name, String role, List<String> projects, String hash, List<String> groups, boolean all) {
            this(id, name, role, projects, hash, groups, all, hash != null, List.of());
        }
        public SeedUser {
            enabled = enabled == null ? accessKeySha256 != null : enabled;
            identities = identities == null ? List.of() : List.copyOf(identities);
            workerGroupIds = checkedGroups(workerGroupIds);
        }
        public SeedUser(String userId, String displayName, String role, List<String> projectIds, @Nullable String accessKeySha256) {
            this(userId, displayName, role, projectIds, accessKeySha256, List.of(), false);
        }
        public SeedUser(String userId, String displayName, String role, List<String> projectIds, String hash, List<String> groups) {
            this(userId, displayName, role, projectIds, hash, groups, false);
        }
    }
    public record Role(String id, String label, List<String> permissions, String taskScope, String projectScope, String home) {
        // A protected account category and its persisted read-only form share the identity boundary.
        // Operations still require capabilities, Project scope and the application's customer binding.
        boolean customerManagement() {
            return AGENT.id().equals(id) || customerObserver();
        }

        boolean customerObserver() {
            return permissions.equals(List.of("chat.customers.view")) && taskScope.equals("own")
                    && projectScope.equals("assigned") && home.equals("/llm/customers");
        }

        Role withPermissions(Set<String> grants) {
            return new Role(id, label, List.copyOf(grants), taskScope, projectScope, home);
        }

        // Role templates are shared. Project-only management never inherits platform admission or global observation.
        Role forUser(User user) {
            if (user.allProjects() || !projectScope.equals("all")) return this;
            var local = permissions.stream().filter(Set.of("console.view", "projects.manage", "projects.observe",
                    "chat.use", "chat.members.create", "messages.use", "batch-checks.tasks", "batch-checks.configuration",
                    "batch-checks.diagnostics")::contains).toList();
            return new Role(id, label, local,"own","assigned","/?view=projects");
        }
        public Role {
            permissions = List.copyOf(permissions);
            if (label == null || label.isBlank() || !Set.of("all", "own").contains(taskScope)
                    || !Set.of("all", "assigned").contains(projectScope) || home == null || !home.startsWith("/") || home.startsWith("//")) {
                throw new IllegalArgumentException("Invalid role definition");
            }
        }
    }
    private static final Pattern GROUP_ID = Pattern.compile("[A-Za-z0-9_.:-]+");

    private static List<String> checkedGroups(List<String> ids) {
        if (ids == null || ids.isEmpty()) return List.of();
        if (ids.size() > 100) throw new IllegalArgumentException("Too many Worker grants");
        var sorted = new ArrayList<>(ids);
        if (sorted.stream().anyMatch(id -> id == null || !GROUP_ID.matcher(id).matches()))
            throw new IllegalArgumentException("Invalid Worker group");
        sorted.sort(String::compareTo);
        for (int i = 1; i < sorted.size(); i++)
            if (sorted.get(i).equals(sorted.get(i - 1))) throw new IllegalArgumentException("Duplicate Worker group");
        return List.copyOf(sorted);
    }

    public record User(String userId, String displayName, String role, List<String> projectIds, List<String> workerGroupIds, boolean allProjects) {
        public User {
            workerGroupIds = List.copyOf(workerGroupIds);
        }
        public User(String userId, String displayName, String role, List<String> projectIds) {
            this(userId, displayName, role, projectIds, List.of(), false);
        }
        public User(String userId, String displayName, String role, List<String> projectIds, List<String> workerGroupIds) {
            this(userId, displayName, role, projectIds, workerGroupIds, false);
        }
        public boolean workerProvider() { return !workerGroupIds.isEmpty(); }
    }
    public record UpdateUser(@NotBlank @Size(max = 80) String displayName,
            @NotBlank @jakarta.validation.constraints.Pattern(regexp = ROLE_ID) String role,
            @NotNull @Size(max = 100) List<@NotBlank String> projectIds,
            @Nullable Boolean workerProvider, @JsonSetter(nulls = Nulls.AS_EMPTY) boolean allProjects) {
        @com.fasterxml.jackson.annotation.JsonAnySetter
        public void unexpected(String key, Object value) { throw new IllegalArgumentException("Unknown account field"); }
        public UpdateUser(String displayName, String role, List<String> projectIds, Boolean workerProvider) {
            this(displayName, role, projectIds, workerProvider, false);
        }
        public UpdateUser(String displayName, String role, List<String> projectIds) {
            this(displayName, role, projectIds, null);
        }
    }
    public record UserView(String userId, String displayName, String role, List<String> projectIds, boolean hasAccessKey,
            List<String> workerGroupIds, boolean workerProvider, @JsonSetter(nulls = Nulls.AS_EMPTY) boolean allProjects,
            boolean enabled, List<String> loginProviders, List<String> effectivePermissions) {}
    public record CurrentUser(String userId, String displayName, Role role, List<String> projectIds, List<String> workerGroupIds, boolean workerProvider) {}
    public record IssuedAccessKey(String userId, @Nullable String accessKey) {
        @Override public String toString() { return "IssuedAccessKey[" + userId + "]"; }
    }
}
