package com.xa.mass.server.assembly.controlplane;

import com.xa.mass.server.assembly.redis.XaMassRedisProperties;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

/** Single deployment. A lost control session never elects a successor. */
@Service
public final class RuntimeDatabase implements AutoCloseable {
    static final int CONTRACT = 16;
    static final int LOCK = 1480674643;
    private static final long VALID = Duration.ofSeconds(6).toNanos();
    private final HikariDataSource pool;
    private final Connection exclusive;
    private final UUID run = UUID.randomUUID();
    private final ScheduledExecutorService monitor = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("xa-postgres-ownership").daemon().factory());
    private volatile long verified;
    private volatile boolean lost;
    private volatile boolean closed;
    private final Runnable stop;

    @Autowired
    public RuntimeDatabase(DatabaseProperties properties, XaMassRedisProperties redis,
                           ConfigurableApplicationContext context, Environment environment) throws SQLException, IOException {
        this(checked(properties, environment), redis.scope(), context::close);
    }

    private static DatabaseProperties checked(DatabaseProperties properties, Environment env) {
        for (var key : new String[]{"control-plane.database-path", "task-retention.database-path", "users.seed"}) {
            if (env.containsProperty("xa.mass." + key))
                throw new IllegalArgumentException("Retired storage property xa.mass." + key + ". Use xa-mass-db import.");
        }
        return properties;
    }

    public RuntimeDatabase(DatabaseProperties properties, String scope, Runnable stop) throws SQLException, IOException {
        this.stop = stop;
        exclusive = properties.exclusiveConnection();
        try {
            lock(exclusive);
            pool = properties.pool(false);
            try {
                // Only the Runtime may read a newer schema, after the upgrading binary
                // has strictly validated its own scripts and recorded the installed rank.
                migrations(pool, "versioned:future").validate();
                try (var claim = exclusive.prepareStatement("""
                        UPDATE platform.deployment SET run_id=?
                        WHERE singleton AND ready AND deployment_id=? AND redis_scope=? AND run_id IS NULL
                          AND minimum_runtime_contract <= ?
                          AND validated_rank = (SELECT max(installed_rank) FROM platform.flyway_schema_history)
                          AND NOT EXISTS (SELECT FROM platform.flyway_schema_history WHERE NOT success)
                          AND NOT has_schema_privilege('platform','CREATE')
                          AND NOT has_database_privilege(current_database(),'CREATE')
                        """)) {
                    claim.setObject(1, run);
                    claim.setString(2, properties.deploymentId());
                    claim.setString(3, scope);
                    claim.setInt(4, CONTRACT);
                    if (claim.executeUpdate() != 1)
                        throw new SQLException("Check schema compatibility, deployment, Redis scope, runtime privileges and previous process shutdown");
                }
                verified = System.nanoTime();
                monitor.scheduleWithFixedDelay(this::probe, 1, 1, TimeUnit.SECONDS);
            } catch (Throwable failure) {
                pool.close();
                throw failure;
            }
        } catch (Throwable failure) {
            exclusive.close();
            throw failure;
        }
    }

    static Flyway migrations(DataSource pool, String... ignored) {
        return Flyway.configure().dataSource(pool).defaultSchema("platform").locations("classpath:db/migration")
                .cleanDisabled(true).validateMigrationNaming(true).ignoreMigrationPatterns(ignored).load();
    }

    static void lock(Connection connection) throws SQLException {
        if (connection.getMetaData().getDatabaseMajorVersion() != 17)
            throw new SQLException("XA Mass requires PostgreSQL 17");
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT pg_try_advisory_lock(" + LOCK + ")")) {
            if (!rows.next() || !rows.getBoolean(1)) throw new SQLException("Another XA Mass process owns the database");
        }
    }

    // A JDBC close can return before PostgreSQL processes the disconnect. On a
    // clean handoff, wait for the server to release this session's lock.
    static void unlock(Connection connection) throws SQLException {
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT pg_advisory_unlock(" + LOCK + ")")) {
            if (!rows.next() || !rows.getBoolean(1)) throw new SQLException("Deployment lock was not held");
        }
    }

    private void probe() {
        if (!admitting()) { fence(); return; }
        long start = System.nanoTime();
        try (var query = exclusive.prepareStatement("""
                SELECT EXISTS (SELECT FROM platform.deployment WHERE singleton AND ready AND run_id=?)
                    AND EXISTS (SELECT FROM pg_locks WHERE locktype='advisory' AND pid=pg_backend_pid()
                                AND classid=0 AND objid=? AND objsubid=1 AND granted)
                """)) {
            query.setObject(1, run);
            query.setInt(2, LOCK);
            try (var row = query.executeQuery()) {
                if (row.next() && row.getBoolean(1) && admitting()) { verified = start; return; }
            }
        } catch (SQLException failure) {
            // An unknown session state requires operator reconciliation before a new admission.
        }
        fence();
    }

    private void fence() {
        if (lost || closed) return;
        lost = true;
        System.getLogger(getClass().getName()).log(System.Logger.Level.ERROR,
                "PostgreSQL ownership uncertain. Closing Runtime. Reconcile the run marker before restart.");
        Thread.ofPlatform().name("xa-stop-admission").start(stop);
    }

    public boolean admitting() {
        return !closed && !lost && System.nanoTime() - verified < VALID;
    }

    public Connection connection() throws SQLException {
        if (!admitting()) throw new SQLException("Runtime ownership expired");
        return pool.getConnection();
    }

    /** Commit or roll back before the next Runtime can claim this deployment and load balances. */
    public void requireOwner(Connection c) throws SQLException {
        if (!admitting() || c.getAutoCommit()) throw new SQLException("No active Runtime transaction");
        try (var q=c.prepareStatement("SELECT run_id FROM platform.deployment WHERE singleton AND run_id=? FOR SHARE")) {
            q.setObject(1,run);
            try (var r=q.executeQuery()) { if (!r.next()) throw new SQLException("Stale Runtime transaction"); }
        }
    }

    /** Only a failure of COMMIT itself can leave the transaction's effects unknown.
     * Connection acquisition and failures in the transaction body never carry this marker. */
    public static final class UnconfirmedCommit extends SQLException {
        private UnconfirmedCommit(SQLException cause) {
            super("PostgreSQL commit was not confirmed", cause.getSQLState(), cause.getErrorCode(), cause);
        }
    }

    /** A directory write can publish several interdependent snapshots. On an ambiguous
     * COMMIT none can be treated as current until the owner restarts from the database. */
    public void publishTransaction(SqlTransaction<Void> work) throws SQLException {
        try {
            inTransaction(c -> {
                requireOwner(c);
                return work.execute(c);
            });
        } catch (UnconfirmedCommit unknown) {
            fence();
            throw unknown;
        }
    }

    public <T> T inTransaction(SqlTransaction<T> work) throws SQLException {
        T value = null;
        boolean committed = false;
        try (var connection = connection()) {
            connection.setAutoCommit(false);
            try {
                value = work.execute(connection);
                if (!admitting()) throw new SQLException("Runtime ownership expired");
                try {
                    connection.commit();
                    committed = true;
                } catch (SQLException failure) {
                    String state = failure.getSQLState();
                    if (state == null || state.startsWith("08")) {
                        fence();
                        throw new UnconfirmedCommit(failure);
                    }
                    if ("40003".equals(state)) throw new UnconfirmedCommit(failure);
                    throw failure;
                }
            } catch (SQLException | RuntimeException | Error failure) {
                try { connection.rollback(); } catch (SQLException rollback) { failure.addSuppressed(rollback); }
                throw failure;
            }
        } catch (SQLException failure) {
            if (!committed) throw failure;
            // COMMIT was acknowledged. A pool return error cannot undo it or prevent publication.
            System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,
                    "PostgreSQL connection cleanup failed after a confirmed commit");
        }
        return value;
    }

    @Override public synchronized void close() throws SQLException {
        if (closed) return;
        closed = true;
        monitor.shutdownNow();
        try (exclusive) {
            try (pool) {
                if (!monitor.awaitTermination(5, TimeUnit.SECONDS) || lost) return;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
            try (var release = exclusive.prepareStatement("UPDATE platform.deployment SET run_id=NULL WHERE run_id=?")) {
                release.setObject(1, run);
                if (release.executeUpdate() != 1) throw new SQLException("Runtime ownership changed during shutdown");
            }
            unlock(exclusive);
        }
    }

    @FunctionalInterface
    public interface SqlTransaction<T> {
        T execute(Connection connection) throws SQLException;
    }
}
