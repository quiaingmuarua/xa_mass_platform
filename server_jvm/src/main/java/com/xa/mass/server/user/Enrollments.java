package com.xa.mass.server.user;

import com.xa.mass.server.assembly.controlplane.RuntimeDatabase;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.task.access.TaskCaller;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/** Public codes are for approval only. The independent browser secret never leaves the applicant's response/body. */
@Service
public final class Enrollments {
    private final RuntimeDatabase database;
    private final UserDirectory users;
    private final Map<String, ProjectEnrollment> projects;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final long LIFETIME = Duration.ofMinutes(15).toMillis();
    private final Budget requests = new Budget(60);
    private final Budget approvals = new Budget(120);
    private final Budget reads = new Budget(600);

    public Enrollments(RuntimeDatabase database, UserDirectory users, List<ProjectEnrollment> projects) {
        this.database = database;
        this.users = users;
        this.projects = projects.stream().collect(Collectors.toUnmodifiableMap(ProjectEnrollment::projectId, Function.identity()));
    }

    public record Started(String code, String secret, long expiresAt) {
        @Override public String toString() { return "Started[redacted]"; }
    }
    public record Status(String state, String userId, String displayName, long expiresAt,
                         @Nullable String agentId, ProjectEnrollment.@Nullable Offer offer) {}
    private record Request(String user, String name, boolean existing, long expires,
                           String agent, String offer, String version, boolean completed) {}

    public boolean available(String id) {
        return projects.containsKey(id) && users.enrollmentEnabled(id);
    }

    public void invitationRequest(boolean activation) {
        if (activation) requests.take();
        else reads.take();
    }

    private ProjectEnrollment project(String id) {
        var project = projects.get(id);
        if (project == null || !users.enrollmentEnabled(id)) throw missing();
        return project;
    }

    private static String random(int bytes) {
        byte[] value = new byte[bytes];
        RANDOM.nextBytes(value);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    public Started request(String id, @Nullable TaskCaller caller, String user, String name) {
        var project = project(id);
        requests.take();
        if (caller != null) {
            if (!caller.userId().equals(user)) throw denied();
            users.checkJoin(id, user);
            name = users.findUser(user).displayName();
        } else if (name == null || name.isBlank() || name.length() > 80 || name.chars().anyMatch(Character::isISOControl)) {
            throw new ServerException(ServerErrorCode.INVALID_USER_REQUEST,"enrollments.request", null, null);
        }
        // Do not expose the platform directory to an unauthenticated client. Check availability at activation.
        var started = new Started(random(9), random(32), System.currentTimeMillis()+LIFETIME);
        String display = name.strip();
        return transact(c -> {
            if (caller != null) project.checkExisting(user).execute(c);
            try (var clear = c.prepareStatement("DELETE FROM platform.enrollments WHERE expires_at<=?");
                 var insert = c.prepareStatement("""
                    INSERT INTO platform.enrollments(request_id,project_id,user_id,display_name,existing,claim_hash,expires_at)
                    VALUES(?,?,?,?,?,?,?)
                    """)) {
                clear.setLong(1, System.currentTimeMillis());
                clear.executeUpdate();
                insert.setString(1, started.code());
                insert.setString(2, id);
                insert.setString(3, user);
                insert.setString(4, display);
                insert.setBoolean(5, caller != null);
                insert.setString(6, UserDirectory.hash(started.secret()));
                insert.setLong(7, started.expiresAt());
                insert.executeUpdate();
                return started;
            }
        });
    }

    public List<ProjectEnrollment.Offer> offers(String id, TaskCaller caller) {
        caller.require("customers.create", id);
        return project(id).offers(caller.userId());
    }

    public void confirm(String id, TaskCaller actor, String code, String choice, String revision) {
        approvals.take();
        actor.require("customers.create", id);
        var project = project(id);
        var offer = select(project.offers(actor.userId()), choice, revision);
        transact(c -> {
            try (var update=c.prepareStatement("""
                    UPDATE platform.enrollments SET agent_id=?,offer=?,grant_version=?
                     WHERE request_id=? AND project_id=? AND expires_at>? AND agent_id IS NULL AND user_id<>?
                     RETURNING user_id, existing
                    """)) {
                update.setString(1, actor.userId());
                update.setString(2, offer.id());
                update.setString(3, offer.revision());
                update.setString(4, code);
                update.setString(5, id);
                update.setLong(6, System.currentTimeMillis());
                update.setString(7, actor.userId());
                try (var row = update.executeQuery()) {
                    if (!row.next()) throw missing();
                    if (row.getBoolean(2)) {
                        var applicant = row.getString(1);
                        try {
                            users.checkJoin(id, applicant);
                            project.checkExisting(applicant).execute(c);
                        } catch (ServerException rejected) {
                            // Roll back this confirmation without disclosing the applicant's history to the sponsor.
                            switch (rejected.errorCode()) {
                                case UNAUTHENTICATED, INVALID_USER_REQUEST, ALREADY_IN_PROJECT, EXISTING_CUSTOMER,
                                        EXISTING_GRANT, EXISTING_USAGE -> throw conflict();
                                default -> throw rejected;
                            }
                        }
                    }
                }
            }
            return null;
        });
    }

    private Request find(String id, @Nullable TaskCaller caller, String code, String secret) {
        reads.take();
        return transact(c -> {
            try (var q=c.prepareStatement("""
                    SELECT user_id,display_name,existing,expires_at,agent_id,offer,grant_version,completed
                      FROM platform.enrollments WHERE request_id=? AND project_id=? AND claim_hash=? AND expires_at>?
                    """)) {
                q.setString(1, code);
                q.setString(2, id);
                q.setString(3, UserDirectory.hash(secret));
                q.setLong(4, System.currentTimeMillis());
                try (var r = q.executeQuery()) {
                    if (!r.next() || r.getBoolean(3) != (caller != null)
                            || caller != null && !r.getString(1).equals(caller.userId())) throw missing();
                    return new Request(r.getString(1), r.getString(2), r.getBoolean(3), r.getLong(4),
                            r.getString(5), r.getString(6), r.getString(7), r.getBoolean(8));
                }
            }
        });
    }

    public Status status(String id, @Nullable TaskCaller caller, String code, String secret) {
        var project = project(id);
        var r = find(id, caller, code, secret);
        var state = r.completed ? "activated" : r.agent == null ? "pending" : "approved";
        var offer = state.equals("approved") ? select(project.offers(r.agent), r.offer, r.version) : null;
        return new Status(state, r.user, r.name, r.expires, r.agent, offer);
    }

    public UserDirectory.IssuedAccessKey claim(String id, @Nullable TaskCaller caller, String code, String secret, String revision) {
        var project = project(id);
        var r = find(id, caller, code, secret);
        if (r.completed || r.agent == null || !r.version.equals(revision)) throw conflict();
        var offer = select(project.offers(r.agent), r.offer, r.version);
        return project.activate(r.agent, r.user, r.existing, offer, (write, publish) ->
            users.activate(id, r.agent, r.user, r.name, r.existing, c -> {
                consume(c, id, code, r);
                return write.execute(c);
            }, publish));
    }

    private static void consume(Connection c, String id, String code, Request r) throws SQLException {
        try (var update = c.prepareStatement("""
                UPDATE platform.enrollments SET completed=true WHERE request_id=? AND project_id=?
                  AND agent_id=? AND grant_version=? AND NOT completed AND expires_at>?
                """)) {
            update.setString(1, code);
            update.setString(2, id);
            update.setString(3, r.agent);
            update.setString(4, r.version);
            update.setLong(5, System.currentTimeMillis());
            if (update.executeUpdate() != 1) throw conflict();
        }
    }

    private static ProjectEnrollment.Offer select(List<ProjectEnrollment.Offer> offers, String choice, String revision) {
        return offers.stream().filter(v -> v.id().equals(choice) && v.revision().equals(revision))
                .findFirst().orElseThrow(Enrollments::conflict);
    }

    private <T> T transact(RuntimeDatabase.SqlTransaction<T> work) {
        try { return database.inTransaction(work); }
        catch (SQLException e) { throw new ServerException(ServerErrorCode.USER_DIRECTORY_UNAVAILABLE,"enrollments.transact", null, e); }
    }

    private static ServerException denied() { return new ServerException(ServerErrorCode.TASK_ACCESS_DENIED,"enrollments.denied", null, null); }
    private static ServerException missing() { return new ServerException(ServerErrorCode.ENROLLMENT_NOT_FOUND,"enrollments.missing", null, null); }
    private static ServerException conflict() { return new ServerException(ServerErrorCode.ENROLLMENT_CONFLICT,"enrollments.conflict", null, null); }

    // One bounded window per operation in this single-writer Runtime, without retaining IPs or caller identifiers.
    private static final class Budget {
        private final int limit;
        private long minute;
        private int used;
        Budget(int limit) { this.limit = limit; }
        synchronized void take() {
            long current = System.currentTimeMillis()/60_000;
            if (minute != current) { minute = current; used = 0; }
            if (++used>limit) throw new ServerException(ServerErrorCode.ENROLLMENT_LIMIT,"enrollments.budget", null, null);
        }
    }
}
