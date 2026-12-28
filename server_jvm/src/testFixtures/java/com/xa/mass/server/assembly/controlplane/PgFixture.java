package com.xa.mass.server.assembly.controlplane;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.HashMap;
import java.util.HashSet;
import java.util.UUID;

/** A fresh database per test, only inside test_postgres.py's ephemeral cluster. */
public final class PgFixture {
    private static final HashSet<String> INITIALIZED = new HashSet<>();
    private PgFixture() {}

    public static RuntimeDatabase open(Path identity) {
        return open(identity,null);
    }

    /** Inject database faults without widening grants on the Runtime under test. */
    public static java.sql.Connection maintenance(Path identity) throws Exception {
        return migrator(initialize(identity,null,null,c -> {})).exclusiveConnection();
    }

    public static RuntimeDatabase open(Path identity, Path suppliedSeed) {
        var settings = initialize(identity, suppliedSeed,null,c -> {});
        try { return new RuntimeDatabase(settings,settings.deploymentId(),() -> {}); }
        catch (Exception failure) { throw new IllegalStateException("Failed to acquire test database",failure); }
    }

    static DatabaseProperties migrator(DatabaseProperties settings) throws Exception {
        return new DatabaseProperties(settings.url(), "xa_mass_migrator",
                Path.of(environment().get("XA_TEST_PG_MIGRATOR_FILE")), settings.deploymentId(), 12, null);
    }

    private static HashMap<String,String> environment;

    private static HashMap<String,String> environment() throws Exception {
        if (environment != null) return new HashMap<>(environment);
        var config = new HashMap<>(System.getenv());
        if (!config.containsKey("XA_TEST_PG_MIGRATOR_FILE")) {
            var script = Files.createTempFile("xa-test-postgres-", ".py");
            try (var content = PgFixture.class.getResourceAsStream("/proof/test_postgres.py")) {
                Files.copy(content,script,java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            script.toFile().deleteOnExit();
            var child = new ProcessBuilder("python3","-u",script.toString(),"--serve")
                    .redirectError(ProcessBuilder.Redirect.INHERIT).start();
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    child.getOutputStream().close();
                    child.waitFor(30,java.util.concurrent.TimeUnit.SECONDS);
                } catch (IOException | InterruptedException ignored) { Thread.currentThread().interrupt(); }
            }));
            var input = child.inputReader();
            String line;
            while ((line=input.readLine())!=null && !line.isBlank()) {
                String[] pair = line.split("=",2);
                config.put(pair[0],pair[1]);
            }
            if (line==null) throw new IOException("PG 17 fixture did not start");
        }
        environment = config;
        return new HashMap<>(config);
    }

    static synchronized DatabaseProperties initialize(Path identity, Path suppliedSeed, String scope, DatabaseCommand.Seed extra) {
        try {
            var config = environment();
            var runtimePassword = Path.of(config.get("XA_MASS_DATABASE_PASSWORD_FILE"));
            var root = config.getOrDefault("XA_MASS_DATABASE_URL","");
            var migrator = config.get("XA_TEST_PG_MIGRATOR_FILE");
            if (!root.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/test_[a-f0-9]{16}") || migrator == null)
                throw new IOException("Run PostgreSQL contracts through distribution/server/test_postgres.py");
            String name = "test_" + UUID.nameUUIDFromBytes(identity.toAbsolutePath().normalize().toString()
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString().replace("-","");
            String url = root.substring(0,root.lastIndexOf('/')+1)+name;
            if (!INITIALIZED.contains(name)) {
                try (var c=DriverManager.getConnection(root,"xa_mass_migrator",Files.readString(Path.of(migrator)).strip());
                     var sql=c.createStatement()) {
                    sql.execute("CREATE DATABASE " + name + " OWNER xa_mass_owner");
                }
                config.put("XA_MASS_DATABASE_URL",url);
                config.put("XA_MASS_DATABASE_USERNAME","xa_mass_migrator");
                config.put("XA_MASS_DATABASE_PASSWORD_FILE",migrator);
                config.put("XA_MASS_DATABASE_DEPLOYMENT_ID",name);
                config.put("XA_MASS_REDIS_SCOPE",scope == null ? name : scope);
                var seed = suppliedSeed;
                if (seed == null) {
                    seed = Files.createTempFile("xa-pg-fixture",".json");
                    try (var in=PgFixture.class.getResourceAsStream("/users/development-directory.json")) {
                        Files.write(seed,in.readAllBytes());
                    }
                }
                try {
                    DatabaseCommand.run(new String[]{"db","init",seed.toString()},extra,config,null);
                } finally {
                    if (suppliedSeed == null) Files.deleteIfExists(seed);
                }
                INITIALIZED.add(name);
            }
            return new DatabaseProperties(url,"xa_mass_runtime",runtimePassword,name,12,null);
        } catch (Exception failure) {
            throw new IllegalStateException("Test PostgreSQL initialization failed",failure);
        }
    }
}
