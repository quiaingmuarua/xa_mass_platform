package com.xa.mass.shortsse;

import static com.xa.mass.shortsse.UsagePricing.*;
import com.xa.mass.shortsse.CallObserver.Finished;
import com.xa.mass.shortsse.CallObserver.Tokens;
import com.xa.mass.shortsse.ProviderAffinity.Provider;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.*;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Only XA LLM usage owns this file. No payload, credentials or live execution state. */
final class UsageDatabase implements AutoCloseable {
    private static final int APPLICATION = 0x58414C55;
    private final Path path;
    private FileChannel lockFile;
    private FileLock lock;
    private Connection db;

    UsageDatabase(Path path) { this.path = path; }

    private static void permissions(Path p, String mode) throws IOException {
        if (p.getFileSystem().supportedFileAttributeViews().contains("posix"))
            Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(mode));
    }

    void open() throws IOException, SQLException {
        Path directory = path.getParent();
        if (Files.notExists(directory)) {
            Files.createDirectories(directory);
            permissions(directory, "rwx------");
        }
        if (!directory.toRealPath().equals(directory)) throw new IOException("Unsafe usage location");
        if (directory.getFileSystem().supportedFileAttributeViews().contains("posix") &&
                !Files.getPosixFilePermissions(directory).equals(PosixFilePermissions.fromString("rwx------")))
            throw new IOException("Usage directory must be private");
        for (String suffix : List.of("", "-wal", "-shm", "-journal", ".lock")) {
            var file = Path.of(path + suffix);
            if (Files.isSymbolicLink(file)) throw new IOException("Unsafe usage file");
        }
        lockFile = FileChannel.open(Path.of(path + ".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS);
        lock = lockFile.tryLock();
        if (lock == null) throw new IOException("Usage file already open");
        boolean fresh = Files.notExists(path);
        if (fresh) Files.createFile(path);
        permissions(path, "rw-------");
        db = connect();
        try (var statement = db.createStatement()) {
            if (!fresh && (number(statement, "PRAGMA application_id") != APPLICATION ||
                    number(statement, "PRAGMA user_version") != 1)) throw new SQLException("Unknown usage database");
            try (var rows = statement.executeQuery("PRAGMA journal_mode=WAL")) {
                if (!rows.next() || !"wal".equalsIgnoreCase(rows.getString(1))) throw new SQLException("WAL unavailable");
            }
            statement.execute("PRAGMA synchronous=FULL");
            if (fresh) {
                transaction(() -> {
                    statement.execute("PRAGMA application_id=" + APPLICATION);
                    statement.execute("PRAGMA user_version=1");
                    statement.execute("""
                        CREATE TABLE model_prices(model TEXT PRIMARY KEY, revision INTEGER NOT NULL,
                            input TEXT, output TEXT, cache_read TEXT, cache_write TEXT) STRICT
                        """);
                    statement.execute("""
                        CREATE TABLE storage_state(id INTEGER PRIMARY KEY CHECK(id=1), created INTEGER NOT NULL,
                            running_since INTEGER, last_write INTEGER, gap_from INTEGER, gap_to INTEGER) STRICT
                        """);
                    statement.execute("INSERT INTO storage_state(id,created) VALUES(1," + System.currentTimeMillis() + ")");
                    statement.execute("""
                        CREATE TABLE usage_calls(
                            seq INTEGER PRIMARY KEY, call_id TEXT NOT NULL UNIQUE, user_id TEXT NOT NULL,
                            started INTEGER NOT NULL, finished INTEGER NOT NULL, duration INTEGER NOT NULL, first_text INTEGER,
                            requested_model TEXT, model TEXT, streaming INTEGER, input_bytes INTEGER, message_id TEXT,
                            task_id TEXT, submitted INTEGER, worker TEXT, selection TEXT, host TEXT, instance TEXT,
                            prior_host TEXT, prior_instance TEXT, upstream_status INTEGER, upstream_request TEXT,
                            upstream_model TEXT, local_channel TEXT, usage_type TEXT, stop TEXT, gateway_status INTEGER,
                            native_stop INTEGER, verified INTEGER, terminal INTEGER, write_failed INTEGER, outcome TEXT NOT NULL,
                            reason TEXT, key_id TEXT, key_name TEXT, maker TEXT, requested_channel TEXT, channel_name TEXT,
                            channel TEXT, applied_revision INTEGER, entrypoint TEXT, desktop_maker TEXT,
                            input INTEGER, output INTEGER, cache_read INTEGER, cache_write INTEGER,
                            price_revision INTEGER, input_price TEXT, output_price TEXT, read_price TEXT, write_price TEXT,
                            pricing TEXT NOT NULL, amount INTEGER, input_value INTEGER, output_value INTEGER,
                            read_value INTEGER, write_value INTEGER) STRICT
                        """);
                    statement.execute("CREATE INDEX usage_time ON usage_calls(finished,seq)");
                    statement.execute("CREATE INDEX usage_user_time ON usage_calls(user_id,finished,seq)");
                    statement.execute("CREATE INDEX usage_message ON usage_calls(message_id)");
                });
            }
        }
    }

    private Connection connect() throws SQLException {
        var conn = DriverManager.getConnection("jdbc:sqlite:" + path.toUri() + "?busy_timeout=250");
        return conn;
    }

    Connection reader() throws SQLException {
        return DriverManager.getConnection("jdbc:sqlite:" + path.toUri() + "?mode=ro&busy_timeout=250");
    }

    static long number(Statement sql, String query) throws SQLException {
        try (var rows = sql.executeQuery(query)) { return rows.getLong(1); }
    }

    record State(long created, Long since, Long last, Long from, Long to) {}
    State start(long now) throws SQLException {
        try (var s = db.createStatement()) {
            // A dirty interval is conservative even if the writer committed some batches.
            s.executeUpdate("""
                UPDATE storage_state SET
                gap_from=CASE WHEN running_since IS NULL THEN gap_from
                         ELSE min(coalesce(gap_from,running_since),running_since) END,
                gap_to=CASE WHEN running_since IS NULL THEN gap_to ELSE max(coalesce(gap_to,0),%d) END,
                running_since=%d WHERE id=1
                """.formatted(now,now));
            try (var r = s.executeQuery("SELECT * FROM storage_state WHERE id=1")) {
                if (!r.next()) throw new SQLException("Missing state");
                return new State(r.getLong("created"), lng(r,"running_since"), lng(r,"last_write"),
                        lng(r,"gap_from"), lng(r,"gap_to"));
            }
        }
    }

    void state(Long last, Long from, Long to, boolean clean) throws SQLException {
        try (var p = db.prepareStatement("UPDATE storage_state SET last_write=?,gap_from=?,gap_to=?"
                + (clean ? ",running_since=NULL" : "") + " WHERE id=1")) {
            bind(p, last, from, to);
            if (p.executeUpdate() != 1) throw new SQLException("Storage state missing");
        }
    }

    Map<String,Price> prices() throws SQLException {
        var result = new HashMap<String,Price>();
        try (var s = db.createStatement(); var row = s.executeQuery("SELECT * FROM model_prices")) {
            while (row.next()) result.put(row.getString(1), price(row,2));
        }
        return Map.copyOf(result);
    }

    void save(String model, Price price) throws SQLException {
        try (var p = db.prepareStatement("INSERT INTO model_prices VALUES(?,?,?,?,?,?) ON CONFLICT(model) DO UPDATE SET "
                + "revision=excluded.revision,input=excluded.input,output=excluded.output,"
                + "cache_read=excluded.cache_read,cache_write=excluded.cache_write")) {
            var r = price.rates();
            bind(p, model, price.revision(), r == null ? null : r.input(), r == null ? null : r.output(),
                    r == null ? null : r.cacheRead(), r == null ? null : r.cacheWrite());
            p.executeUpdate();
        }
    }

    private static Price price(ResultSet r, int i) throws SQLException {
        return new Price(r.getLong(i),r.getString(i+1) == null ? null : new Rates(
                r.getString(i+1),r.getString(i+2),r.getString(i+3),r.getString(i+4)));
    }

    static void bind(PreparedStatement p, Object... values) throws SQLException {
        for (int i=0; i<values.length; i++) p.setObject(i+1, values[i]);
    }

    void append(List<UsageStore.Item> batch, Long last, Long from, Long to) throws SQLException {
        transaction(() -> {
            try (var p = db.prepareStatement("INSERT INTO usage_calls VALUES(null," + "?,".repeat(55)
                    + "?) ON CONFLICT(call_id) DO NOTHING")) {
                for (var item : batch) {
                    var c = item.call();
                    var actual = c.provider();
                    var prior = c.preferred();
                    var t = c.tokens();
                    var r = item.price().rates();
                    var v = value(c.outcome(), t, item.price());
                    bind(p, item.id(), c.userId(), c.startedAt(), c.finishedAt(), c.durationNanos(), c.firstTextNanos(),
                            c.requestedModel(), c.model(), c.streaming(), c.inputBytes(), c.messageId(), c.taskId(),
                            c.submitted(), c.workerId(), c.selection(), actual == null ? null : actual.hostKey(),
                            actual == null ? null : actual.providerId(), prior == null ? null : prior.hostKey(),
                            prior == null ? null : prior.providerId(), c.upstreamStatus(), c.upstreamRequestModel(),
                            c.upstreamModel(), c.apiProvider(), c.usageType(), c.stopReason(), c.gatewayStatus(),
                            c.nativeStop(), c.receiptVerified(), c.terminalWritten(), c.writeFailed(), c.outcome().name(),
                            c.reason(), c.consumptionKeyId(), c.consumptionKeyName(), c.modelProvider(),
                            c.requestedApiProvider(), c.requestedApiProviderName(), c.actualApiProvider(),
                            c.appliedDefinitionRevision(), c.entrypoint(), c.desktopModelProvider(),
                            t.input(), t.output(), t.cacheRead(), t.cacheCreation(), item.price().revision(),
                            r == null ? null : r.input(), r == null ? null : r.output(), r == null ? null : r.cacheRead(),
                            r == null ? null : r.cacheWrite(), v.status().name(), v.amount(), v.input(), v.output(), v.read(), v.write());
                    p.addBatch();
                }
                p.executeBatch();
            }
            state(last, from, to, false);
        });
    }

    interface Write { void run() throws SQLException; }
    private void transaction(Write action) throws SQLException {
        db.setAutoCommit(false);
        try {
            action.run();
            db.commit();
        } catch (SQLException | RuntimeException e) {
            db.rollback();
            throw e;
        } finally {
            db.setAutoCommit(true);
        }
    }

    static Long lng(ResultSet r, String field) throws SQLException {
        long n = r.getLong(field);
        return r.wasNull() ? null : n;
    }

    private static Integer integer(ResultSet r, String field) throws SQLException {
        int n = r.getInt(field);
        return r.wasNull() ? null : n;
    }

    private static Provider provider(ResultSet r, String host, String instance) throws SQLException {
        return r.getString(host) == null ? null : new Provider(r.getString(host), r.getString(instance));
    }

    static UsageQueries.Line line(ResultSet r, boolean details, long ordinal) throws SQLException {
        var call = new Finished(r.getString("user_id"),r.getLong("started"),r.getLong("finished"),r.getLong("duration"),
                lng(r,"first_text"),r.getString("requested_model"),r.getString("model"),
                r.getObject("streaming") == null ? null : r.getBoolean("streaming"),integer(r,"input_bytes"),
                r.getString("message_id"),r.getString("task_id"),r.getBoolean("submitted"),
                details ? r.getString("worker") : null,r.getString("selection"),provider(r,"host","instance"),
                provider(r,"prior_host","prior_instance"), integer(r,"upstream_status"),r.getString("upstream_request"),
                r.getString("upstream_model"),r.getString("local_channel"),r.getString("usage_type"),r.getString("stop"),
                r.getInt("gateway_status"),r.getBoolean("native_stop"),r.getBoolean("verified"),r.getBoolean("terminal"),
                r.getBoolean("write_failed"),CallObserver.Outcome.valueOf(r.getString("outcome")),r.getString("reason"),
                new Tokens(lng(r,"input"),lng(r,"output"),lng(r,"cache_read"),lng(r,"cache_write")),
                r.getString("key_id"),r.getString("key_name"),r.getString("maker"),r.getString("requested_channel"),
                r.getString("channel_name"),r.getString("channel"),lng(r,"applied_revision"),r.getString("entrypoint"),
                r.getString("desktop_maker"));
        return new UsageQueries.Line(r.getString("call_id"),
                UsageController.project(new InMemoryCallObserver.Entry(ordinal,ordinal,call),false,details),
                price(r,r.findColumn("price_revision")),Status.valueOf(r.getString("pricing")),usd(lng(r,"amount")));
    }

    @Override public void close() {
        try { if (db != null) db.close(); } catch (SQLException ignored) {}
        try { if (lock != null) lock.close(); } catch (IOException ignored) {}
        try { if (lockFile != null) lockFile.close(); } catch (IOException ignored) {}
    }
}
