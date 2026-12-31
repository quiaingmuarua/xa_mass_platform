package com.xa.mass.scenario.batchchecks;

import com.xa.mass.workerdelivery.json.Jsons;
import java.io.IOException;
import java.math.BigDecimal;
import com.xa.mass.server.assembly.controlplane.RuntimeDatabase;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.util.*;
import java.util.function.Consumer;

/** Saved configuration is durable. Activation remains a separate application decision. */
final class BatchCheckConfigurationStore {
    record Snapshot(String fingerprint, BatchCheckSettings configuration) {
        Snapshot(BatchCheckSettings configuration) { this(fingerprintOf(configuration), configuration); }
        Map<String, Object> toMap() { return Map.of("fingerprint", fingerprint, "configuration", configuration.toMap()); }
    }
    private final RuntimeDatabase database;
    private volatile Snapshot effective;
    private final BatchCheckContracts contracts;

    BatchCheckConfigurationStore(RuntimeDatabase database, BatchCheckContracts contracts) throws SQLException {
        this.database = database;
        this.contracts = contracts;
        effective = read();
    }

    // V12 deliberately leaves all imported prices unset until the operator saves a points price.
    static String migratePrices(String document) {
        var original=Jsons.parseObject(document);
        var settings=new LinkedHashMap<String,Object>(original);
        var checks=new TreeMap<String,Object>();
        if (!(settings.get("checks") instanceof Map<?,?> source)) throw new IllegalArgumentException("Missing checks");
        for (var entry:source.entrySet()) {
            var fields=new TreeMap<String,Object>();
            ((Map<?,?>)entry.getValue()).forEach((key,value)->fields.put((String)key,value));
            if (fields.containsKey("unitPrice")) {
                if (fields.containsKey("unitPricePoints") || BatchCheckSpecification.integer(fields.remove("unitPrice"))<1)
                    throw new IllegalArgumentException("Ambiguous legacy pricing");
                fields.put("unitPricePoints","");
            }
            checks.put((String)entry.getKey(),fields);
        }
        settings.put("checks",checks);
        return Jsons.toJson(settings);
    }

    static void migratePrices(java.sql.Connection c, BatchCheckContracts contracts) throws SQLException {
        String sql = "SELECT document,fingerprint FROM batch_checks.configuration WHERE singleton";
        try (var q=c.createStatement(); var r=q.executeQuery(c.isReadOnly() ? sql : sql+" FOR UPDATE")) {
            if (!r.next()) return;
            String raw=r.getString(1);
            String fingerprint=r.getString(2);
            if (!fingerprintOfMap(Jsons.parseObject(raw)).equals(fingerprint))
                throw new SQLException("Batch Checks source fingerprint mismatch");
            var replacement=new Snapshot(BatchCheckSettings.parse(Jsons.parseObject(migratePrices(raw)),contracts));
            if (c.isReadOnly() || replacement.fingerprint().equals(fingerprint)) return;
            try(var archive=c.prepareStatement("INSERT INTO batch_checks.legacy_configuration(document,fingerprint) VALUES (?,?)")){
                archive.setString(1,raw);archive.setString(2,fingerprint);archive.executeUpdate();
            }
            try (var update=c.prepareStatement("UPDATE batch_checks.configuration SET document=?,fingerprint=?,revision=revision+1 WHERE singleton AND fingerprint=?")){
                update.setString(1,Jsons.toJson(replacement.configuration().toMap()));
                update.setString(2,replacement.fingerprint());update.setString(3,fingerprint);
                if(update.executeUpdate()!=1) throw new SQLException("Concurrent Batch Checks configuration");
            }
        }
    }

    static void initialize(java.sql.Connection connection, String document, BatchCheckContracts contracts)
            throws SQLException {
        var initial = new Snapshot(BatchCheckSettings.parse(Jsons.parseObject(document), contracts));
        try (var insert = connection.prepareStatement(
                "INSERT INTO batch_checks.configuration(document, fingerprint, revision) VALUES (?, ?, 1)")) {
            insert.setString(1, Jsons.toJson(initial.configuration().toMap()));
            insert.setString(2, initial.fingerprint());
            insert.executeUpdate();
        }
    }

    static void transfer(java.sql.Connection connection, String document, BatchCheckContracts contracts,
                         boolean verify) throws SQLException {
        String original=document;
        document=migratePrices(original);
        var expected = new Snapshot(BatchCheckSettings.parse(Jsons.parseObject(document), contracts));
        if (connection == null) return;
        if (!verify) {
            if (!Jsons.parseObject(original).equals(Jsons.parseObject(document))) {
                try(var q=connection.prepareStatement("INSERT INTO batch_checks.legacy_configuration(document,fingerprint) VALUES (?,?)")){
                    q.setString(1,original);q.setString(2,fingerprintOfMap(Jsons.parseObject(original)));q.executeUpdate();
                }
            }
            initialize(connection, document, contracts);
        }
        if (!Jsons.parseObject(original).equals(Jsons.parseObject(document))) {
            try(var q=connection.createStatement();var r=q.executeQuery(
                    "SELECT document,fingerprint FROM batch_checks.legacy_configuration WHERE singleton")) {
                if(!r.next() || !original.equals(r.getString(1))
                        || !fingerprintOfMap(Jsons.parseObject(original)).equals(r.getString(2)))
                    throw new SQLException("Legacy Batch Checks configuration differs");
            }
        }
        var saved = load(connection, contracts);
        if (saved == null || !saved.fingerprint().equals(expected.fingerprint())
                || !saved.configuration().toMap().equals(expected.configuration().toMap()))
            throw new SQLException("Batch Checks configuration differs");
    }

    Snapshot effective() { return effective; }

    synchronized Map<String, Object> view() {
        try { return view(read()); }
        catch (SQLException | RuntimeException failure) { throw BatchCheckConfigurationException.unavailable("load", failure); }
    }

    synchronized Map<String, Object> save(String expectedFingerprint, Object document) {
        final BatchCheckSettings settings;
        try {
            if (expectedFingerprint == null || !expectedFingerprint.matches("[0-9a-f]{64}"))
                throw new IllegalArgumentException("expectedFingerprint 必须是读取到的 SHA-256 指纹");
            settings = BatchCheckSettings.parse(document, contracts);
        }
        catch (IllegalArgumentException invalid) {
            throw new BatchCheckConfigurationException(400, BatchCheckConfigurationException.Code.INVALID_CONFIGURATION,
                    "save", invalid.getMessage(), invalid);
        }
        try {
            var previous = read();
            if (!previous.fingerprint().equals(expectedFingerprint)) throw conflict();
            var next = new Snapshot(settings);
            if (previous.fingerprint().equals(next.fingerprint())) return view(previous);
            database.inTransaction(connection -> {
                try (var update = connection.prepareStatement("""
                        UPDATE batch_checks.configuration SET document=?,fingerprint=?,revision=revision+1,
                        modified_at=transaction_timestamp() WHERE singleton AND fingerprint=?
                        """)) {
                    update.setString(1, Jsons.toJson(next.configuration().toMap()));
                    update.setString(2, next.fingerprint());
                    update.setString(3, expectedFingerprint);
                    if (update.executeUpdate() != 1) throw conflict();
                }
                return null;
            });
            return view(next);
        } catch (BatchCheckConfigurationException known) { throw known;
        } catch (SQLException | RuntimeException failure) {
            throw BatchCheckConfigurationException.unavailable("save", failure);
        }
    }

    synchronized Map<String, Object> activate(
            String expectedFingerprint,
            Consumer<BatchCheckSettings> hostValidator,
            Consumer<BatchCheckSettings> projectBindingsUpdater) {
        if (expectedFingerprint == null || !expectedFingerprint.matches("[0-9a-f]{64}")) {
            throw new BatchCheckConfigurationException(400, BatchCheckConfigurationException.Code.INVALID_CONFIGURATION,
                    "activate", "expectedFingerprint 必须是读取到的 SHA-256 指纹", null);
        }
        final Snapshot saved;
        try {
            saved = read();
        } catch (SQLException | RuntimeException failure) {
            throw BatchCheckConfigurationException.unavailable("activate", failure);
        }
        if (!saved.fingerprint().equals(expectedFingerprint)) {
            throw conflict();
        }
        if (saved.fingerprint().equals(effective.fingerprint())) {
            return view(saved);
        }
        try {
            hostValidator.accept(saved.configuration());
        } catch (BatchCheckConfigurationException known) {
            throw known;
        } catch (IllegalArgumentException unsatisfied) {
            throw new BatchCheckConfigurationException(400,
                    BatchCheckConfigurationException.Code.ACTIVATION_DEPENDENCY_UNSATISFIED,
                    "activate", unsatisfied.getMessage(), unsatisfied);
        } catch (RuntimeException unavailable) {
            throw BatchCheckConfigurationException.unavailable("activate", unavailable);
        }
        try {
            projectBindingsUpdater.accept(saved.configuration());
        } catch (RuntimeException failure) {
            throw BatchCheckConfigurationException.unavailable("activate", failure);
        }
        effective = saved;
        return view(saved);
    }

    private Snapshot read() throws SQLException {
        var current = database.inTransaction(c -> load(c, contracts));
        if (current == null) throw new SQLException("Missing Batch Checks configuration");
        return current;
    }

    private static Snapshot load(java.sql.Connection connection, BatchCheckContracts contracts) throws SQLException {
        try (var query = connection.createStatement();
             var rows = query.executeQuery("SELECT document,fingerprint FROM batch_checks.configuration WHERE singleton")) {
            if (!rows.next()) return null;
            // Keep the original CAS identity until the first explicit edit. V12–V19 prices
            // are already in the correct numerical units, only the public field name changed.
            var document=Jsons.parseObject(rows.getString(1));
            var fingerprint=rows.getString(2);
            if (!fingerprintOfMap(document).equals(fingerprint)) throw new SQLException("Batch Checks fingerprint mismatch");
            if (document.get("checks") instanceof Map<?,?> checks) {
                for (var item : checks.values()) if (item instanceof Map<?,?> check && check.containsKey("unitPriceUsd")) {
                    if (check.containsKey("unitPricePoints")) throw new SQLException("Ambiguous Batch Checks price");
                    @SuppressWarnings("unchecked") var fields=(Map<String,Object>)check;
                    fields.put("unitPricePoints",fields.remove("unitPriceUsd"));
                }
            }
            return new Snapshot(fingerprint, BatchCheckSettings.parse(document, contracts));
        }
    }

    private static String fingerprintOf(BatchCheckSettings settings) {
        return fingerprintOfMap(settings.toMap());
    }
    static String fingerprintOfMap(Map<String,Object> settings) {
        try {
            byte[] canonical = Jsons.toJson(canonical(settings)).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical));
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException("SHA-256 is required", impossible); }
    }

    private static Object canonical(Object value) {
        if (value instanceof Map<?, ?> map) {
            var sorted = new TreeMap<String, Object>();
            map.forEach((key, item) -> sorted.put((String) key, canonical(item)));
            return sorted;
        }
        if (value instanceof List<?> list) return list.stream().map(BatchCheckConfigurationStore::canonical).toList();
        if (value instanceof Number number) return new BigDecimal(number.toString()).stripTrailingZeros();
        return value;
    }

    private Map<String, Object> view(Snapshot saved) {
        return Map.of("saved", saved.toMap(), "effective", effective.toMap(),
                "restartRequired", !saved.fingerprint().equals(effective.fingerprint()),
                "checkTypes", contracts.descriptions());
    }

    private static BatchCheckConfigurationException conflict() {
        return new BatchCheckConfigurationException(409, BatchCheckConfigurationException.Code.CONFIGURATION_CONFLICT,
                "save", "配置内容已变化，请重新读取后核对；本次未覆盖配置", null);
    }
}
