package com.xa.mass.server.assembly.controlplane;

import com.google.gson.*;
import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.worker.javase.LegacyLlm;
import com.xa.mass.scenario.batchchecks.BatchCheckScenarioConfiguration;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.sql.*;
import java.util.*;
import tools.jackson.databind.ObjectMapper;

/** Offline import of stopped, checkpointed sources. Never linked from the Runtime. */
public final class LegacyImport {
    private static final Set<String> DOMAINS = Set.of("deployment","scope","controlPlane","users","history","batch","usage","llm");
    private static final Set<String> FLAGS = Set.of("streaming","submitted","native_stop","verified","terminal","write_failed");
    private static final Gson JSON = new Gson();
    private final Path file;
    private final JsonObject manifest;
    private final MessageDigest digest;
    private final Map<String,Long> counts = new TreeMap<>();
    private final String deployment;
    private final String scope;
    private final LegacyLlm llm;
    private final UserDirectory.Seed directory;
    private final Set<String> customers = new TreeSet<>();
    private final Set<String> suppliers = new TreeSet<>();

    private LegacyImport(Path path) throws Exception {
        file = path;
        digest = MessageDigest.getInstance("SHA-256");
        digest.update("xa-mass/offline/v3".getBytes(StandardCharsets.UTF_8));
        var bytes = Files.readAllBytes(path);
        digest.update(bytes);
        manifest = JsonParser.parseString(new String(bytes,StandardCharsets.UTF_8)).getAsJsonObject();
        var required = new HashSet<>(manifest.keySet());
        required.remove("previousProviderGroups");
        if (!DOMAINS.equals(required)) throw new IllegalArgumentException("Explicit source inventory required");
        deployment = manifest.get("deployment").getAsString();
        scope = manifest.get("scope").getAsString();
        new com.xa.mass.kernel.redis.RedisKeyspace(scope);
        if (!has("users") && !has("controlPlane")) throw new IllegalArgumentException("Missing directory");
        for (String name : List.of("controlPlane","users","history","usage","batch")) if (has(name)) {
            var input = source(name);
            if (!Files.isRegularFile(input,LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("Missing source");
            if (Set.of("controlPlane","history","usage").contains(name))
                for (String suffix : List.of("-wal","-journal"))
                    if (Files.exists(Path.of(input+suffix)) && Files.size(Path.of(input+suffix))!=0)
                        throw new IllegalStateException("Checkpoint SQLite first");
            var hash = MessageDigest.getInstance("SHA-256");
            try (var in = new java.security.DigestInputStream(Files.newInputStream(input),hash)) {
                in.transferTo(java.io.OutputStream.nullOutputStream());
            }
            digest.update(hash.digest());
        }
        var source = users();
        var active = new HashSet<String>();
        for (var user : source.users()) if (!user.workerGroupIds().isEmpty()) active.add(user.userId());
        llm = has("llm") ? new LegacyLlm(manifest.getAsJsonObject("llm"), digest, active) : null;
        if (llm != null) {
            counts.putAll(llm.report());
            suppliers.addAll(llm.providerIds());
        }
        var owners = com.xa.mass.server.worker.identity.WorkerIdentityService.registeredProviders(
                new com.xa.mass.kernel.redis.RedisKeyspace(scope), System.getenv("XA_MASS_REDIS_URL"));
        digest.update(JSON.toJson(new TreeSet<>(owners)).getBytes(StandardCharsets.UTF_8));
        suppliers.addAll(owners);
        directory = upgrade(source);
    }

    private List<String> previousGroups() throws SQLException {
        return DatabaseCommand.parsePreviousGroups(manifest.has("previousProviderGroups")
                ? manifest.get("previousProviderGroups").toString() : null);
    }

    // Both retired sources pass through the same authorization and verification path.
    private UserDirectory.Seed users() throws Exception {
        var mapper = new ObjectMapper();
        if (has("users")) {
            var seed = JsonParser.parseString(Files.readString(source("users"))).getAsJsonObject();
            for (var item : seed.getAsJsonArray("users")) {
                var user = item.getAsJsonObject();
                var old = user.remove("workerProvider");
                if (old == null) continue;
                if (!old.isJsonPrimitive() || !old.getAsJsonPrimitive().isBoolean() || user.has("workerGroupIds"))
                    throw new IllegalArgumentException("Ambiguous Worker grant");
                if (old.getAsBoolean()) {
                    suppliers.add(user.get("userId").getAsString());
                    user.add("workerGroupIds", JSON.toJsonTree(previousGroups()));
                }
            }
            return mapper.readerFor(UserDirectory.Seed.class)
                    .with(tools.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                    .readValue(JSON.toJson(seed));
        }
        var roles = new ArrayList<UserDirectory.Role>();
        var accounts = new ArrayList<UserDirectory.SeedUser>();
        try (var src = open("controlPlane", Set.of(5, 6)); var q = src.createStatement()) {
            try (var r = q.executeQuery("SELECT role_id,label,permissions_json,task_scope,project_scope,home FROM cp_roles ORDER BY ordinal")) {
                while (r.next()) roles.add(new UserDirectory.Role(r.getString(1), r.getString(2),
                        List.of(mapper.readValue(r.getString(3), String[].class)), r.getString(4), r.getString(5), r.getString(6)));
            }
            var projects = new HashMap<String, List<String>>();
            try (var r = q.executeQuery("SELECT user_id,project_id FROM cp_user_projects ORDER BY user_id,ordinal")) {
                while (r.next()) projects.computeIfAbsent(r.getString(1), k -> new ArrayList<>()).add(r.getString(2));
            }
            try (var r = q.executeQuery("SELECT user_id,display_name,role_id,access_key_sha256,worker_provider FROM cp_users ORDER BY ordinal")) {
                while (r.next()) {
                    var id = r.getString(1);
                    if (!Set.of("0","1").contains(r.getString(5))) throw new SQLException("Ambiguous Worker grant");
                    if (r.getBoolean(5)) suppliers.add(id);
                    accounts.add(new UserDirectory.SeedUser(id, r.getString(2), r.getString(3),
                            projects.getOrDefault(id, List.of()), r.getString(4), r.getBoolean(5) ? previousGroups() : List.of()));
                    projects.remove(id);
                }
            }
            if (!projects.isEmpty()) throw new SQLException("Unknown Project grantee");
        }
        return new UserDirectory.Seed(roles, accounts);
    }

    private UserDirectory.Seed upgrade(UserDirectory.Seed source) throws SQLException {
        var roles = new ArrayList<UserDirectory.Role>();
        var accounts = new ArrayList<UserDirectory.SeedUser>();
        var legacy = Map.of("llm-agent","agent-reader","llm-admin","member-issuer","llm-member","member");
        boolean old = source.roles().stream().noneMatch(r -> r.permissions().contains("platform.use"));
        var declared = new HashSet<String>();
        for (var role : source.roles())
            if (!declared.add(role.id())) throw new SQLException("Duplicate source role");
        if (declared.contains("llm-member") && declared.contains("member"))
            throw new SQLException("Conflicting legacy member presets");
        boolean hasOperator = declared.contains("operator");
        boolean hasModelPreset = declared.contains("member") || declared.contains("llm-member");
        for (var role : source.roles()) {
            var id = role.id();
            if (hasOperator && Set.of("llm-member", "member").contains(id)) {
                if (!role.permissions().equals(List.of("chat.use")) || !role.taskScope().equals("own")
                        || !role.projectScope().equals("assigned"))
                    throw new SQLException("Reconcile incompatible legacy membership");
                continue;
            }
            var permissions = new LinkedHashSet<>(role.permissions());
            if (old && Set.of("admin","operator").contains(id)) permissions.add("platform.use");
            if (old && id.equals("admin")) permissions.addAll(List.of("platform.manage","projects.manage","projects.observe"));
            if (id.equals("operator")) {
                if (hasModelPreset && !permissions.contains("chat.use")) {
                    if (source.users().stream().anyMatch(u -> u.role().equals("operator") && u.projectIds().contains("chat")))
                        throw new SQLException("Cannot expand a legacy operator's chat access");
                    permissions.add("chat.use");
                }
                roles.add(new UserDirectory.Role("member", "普通成员", List.copyOf(permissions),
                        role.taskScope(), role.projectScope(), "/?view=home"));
                continue;
            }
            var label = switch (id) {
                case "llm-agent" -> "客户只读";
                case "llm-member" -> "项目成员";
                case "llm-admin" -> "委托开户";
                default -> role.label();
            };
            roles.add(new UserDirectory.Role(legacy.getOrDefault(id, id), label, List.copyOf(permissions), role.taskScope(),
                    role.projectScope(), id.equals("llm-agent") ? "/llm/customers" : role.home()));
        }
        var remaining = new TreeSet<>(suppliers);
        var consumers = llm == null ? Set.<String>of() : llm.consumerIds();
        for (var user : source.users()) {
            var id = user.userId();
            if (!declared.contains(user.role())) throw new SQLException("Undeclared source role");
            var role = legacy.getOrDefault(user.role(), user.role());
            var grants = user.projectIds();
            if (hasOperator && role.equals("member") && grants.stream().anyMatch(project -> !project.equals("chat")))
                throw new SQLException("Reconcile incompatible legacy member Projects");
            if (remaining.remove(id) || !user.workerGroupIds().isEmpty()) {
                if (!Set.of("operator","supplier").contains(role) || !grants.isEmpty() || consumers.contains(id)
                        || user.allProjects()) throw new SQLException("Split mixed supplier and business account");
                role = "supplier";
            }
            if (role.equals("operator")) role = "member";
            if (user.role().equals("llm-member")) customers.add(id);
            if (user.role().equals("llm-agent") && grants.isEmpty()) grants = List.of("chat");
            accounts.add(new UserDirectory.SeedUser(id, user.displayName(), role, grants, user.accessKeySha256(),
                    user.workerGroupIds(), user.allProjects() || old && role.equals("admin")));
        }
        if (!remaining.isEmpty()) throw new SQLException("Missing Worker owner");
        return new UserDirectory.Seed(roles, accounts);
    }

    private boolean has(String key) { return !manifest.get(key).isJsonNull(); }
    private Path source(String key) {
        var path = Path.of(manifest.get(key).getAsString());
        if (!path.isAbsolute()) throw new IllegalArgumentException("Absolute source path required");
        return path.normalize();
    }

    private Connection open(String key, Set<Integer> versions) throws SQLException {
        var connection = DriverManager.getConnection("jdbc:sqlite:"+source(key).toUri()+"?mode=ro&immutable=1");
        try (var statement = connection.createStatement()) {
            try (var r = statement.executeQuery("PRAGMA quick_check")) {
                if (!r.next() || !"ok".equals(r.getString(1))) throw new SQLException("Source integrity");
            }
            try (var r = statement.executeQuery("PRAGMA user_version")) {
                if (!r.next() || !versions.contains(r.getInt(1))) throw new SQLException("Unsupported source schema");
                counts.put(key+"Schema",r.getLong(1));
            }
            return connection;
        } catch (Throwable failure) {
            connection.close();
            throw failure;
        }
    }

    private String confirmation() { return HexFormat.of().formatHex(digest.digest()); }

    public static void main(String[] args) {
        try {
            if (args.length < 2 || !Set.of("inspect-source","plan-import","import","verify").contains(args[0]))
                throw new IllegalArgumentException("Expected inspect-source, plan-import, import or verify");
            var source = new LegacyImport(Path.of(args[1]));
            source.transfer(null,false);
            var stamp = source.confirmation();
            if (args[0].equals("import") || args[0].equals("verify")) {
                if (args.length != 3 || !stamp.equals(args[2])) throw new IllegalArgumentException("Reviewed digest mismatch");
                source.target(stamp,args[0].equals("verify"));
            }
            System.out.println(JSON.toJson(Map.of("confirmation",stamp,"inventory",source.counts,"action",args[0])));
        } catch (Exception failure) {
            System.err.println("Migration blocked. "+LegacyLlm.difference(failure));
            if (failure instanceof SQLException sql) System.err.println("SQL state "+sql.getSQLState());
            System.exit(1);
        }
    }

    private void target(String stamp, boolean verify) throws Exception {
        var env = System.getenv();
        if (!deployment.equals(env.get("XA_MASS_DATABASE_DEPLOYMENT_ID")) || !scope.equals(env.get("XA_MASS_REDIS_SCOPE")))
            throw new IllegalArgumentException("Target deployment mismatch");
        var config = new DatabaseProperties(env.get("XA_MASS_DATABASE_URL"),env.get("XA_MASS_DATABASE_USERNAME"),
                Path.of(env.get("XA_MASS_DATABASE_PASSWORD_FILE")),deployment,12,
                env.get("XA_MASS_DATABASE_ROOT_CERTIFICATE"));
        try (var pool = config.pool(true); var c = pool.getConnection()) {
            RuntimeDatabase.lock(c);
            var migrations = RuntimeDatabase.migrations(pool);
            if (!verify) {
                if (number(c,"SELECT count(*) FROM pg_class c JOIN pg_namespace n ON c.relnamespace=n.oid " +
                        "WHERE n.nspname NOT LIKE 'pg_%' AND n.nspname<>'information_schema'") != 0)
                    throw new SQLException("Require fresh database");
                migrations.migrate();
                try (var insert=c.prepareStatement("INSERT INTO platform.deployment(deployment_id,redis_scope,minimum_runtime_contract) VALUES(?,?,?)")) {
                    insert.setString(1,deployment);
                    insert.setString(2,scope);
                    insert.setInt(3,RuntimeDatabase.CONTRACT);
                    insert.executeUpdate();
                }
            }
            migrations.validate();
            c.setAutoCommit(false);
            try (var q=c.prepareStatement("SELECT ready FROM platform.deployment WHERE deployment_id=? AND redis_scope=? AND run_id IS NULL FOR UPDATE")) {
                q.setString(1,deployment);
                q.setString(2,scope);
                try (var r=q.executeQuery()) {
                    if (!r.next() || r.getBoolean(1)!=verify) throw new SQLException("Wrong deployment");
                }
            }
            transfer(c,verify);
            if (!stamp.equals(new LegacyImport(file).confirmation())) throw new IllegalArgumentException("Source changed");
            if (!verify) {
                try (var s = c.createStatement()) {
                    s.execute("SELECT setval(pg_get_serial_sequence('llm.usage_calls','seq'),coalesce(max(seq),1),count(*)>0) FROM llm.usage_calls");
                    s.execute("UPDATE platform.deployment SET ready=true");
                }
                DatabaseCommand.grant(c);
                c.commit();
            } else c.rollback();
        }
    }

    private void transfer(Connection c, boolean verify) throws Exception {
        if (has("controlPlane")) try (var src=open("controlPlane",Set.of(5,6))) {
            if (has("users") && (number(src,"SELECT count(*) FROM cp_users")!=0 ||
                    number(src,"SELECT count(*) FROM cp_roles")!=0)) throw new SQLException("Multiple user directories");
            for (String name : List.of("project_bootstrap","projects","pools","pool_refill_policies")) {
                if (name.equals("pool_refill_policies") && counts.get("controlPlaneSchema")==5) continue;
                copy(src,c,"cp_"+name,"platform."+name,verify);
            }
        }
        var mapper = new ObjectMapper();
        var policy = com.xa.mass.shortsse.ChatScenarioConfiguration.enrollment(false);
        counts.put("platform.users", (long) UserDirectory.transferSeed(c, mapper, mapper.writeValueAsBytes(directory), policy, verify));
        counts.put("platform.user_worker_groups", directory.users().stream().mapToLong(u -> u.workerGroupIds().size()).sum());
        counts.put("llm.customers", (long)customers.size());
        if (c != null) {
            if (!verify) try (var add = c.prepareStatement("INSERT INTO llm.customers(user_id) VALUES(?)")) {
                for (var customer : customers) { add.setString(1, customer); add.addBatch(); }
                add.executeBatch();
            }
            try (var q = c.createStatement(); var r = q.executeQuery("SELECT user_id FROM llm.customers")) {
                while (r.next()) if (!customers.contains(r.getString(1))) throw new SQLException("Customer differs");
            }
        }
        if (counts.getOrDefault("platform.users",0L)==0) throw new SQLException("Empty source directory");
        if (has("batch")) {
            BatchCheckScenarioConfiguration.transfer(c, Files.readString(source("batch")), verify);
            counts.put("batch_checks.configuration",1L);
        }
        if (c!=null && llm!=null) llm.transfer(c,deployment,verify);
        if (has("history")) try (var src=open("history",Set.of(1))) {
            counts.put("pending",number(src,"SELECT count(*) FROM task_history WHERE published_at IS NULL"));
            copy(src,c,"task_history","history.task_history",verify);
            copy(src,c,"task_history_rows","history.task_history_rows",verify);
        }
        if (has("usage")) try (var src=open("usage",Set.of(1))) {
            if (number(src,"PRAGMA application_id")!=0x58414C55) throw new SQLException("Not a Usage archive");
            for (String name : List.of("model_prices","storage_state","usage_calls")) copy(src,c,name,"llm."+name,verify);
        }
        if (c!=null) for (var e:counts.entrySet()) {
            if (!e.getKey().contains(".")) continue;
            if (number(c,"SELECT count(*) FROM "+e.getKey()) != e.getValue()) throw new SQLException("Count mismatch");
        }
    }

    private static long number(Connection db,String sql) throws SQLException {
        try (var s=db.createStatement(); var r=s.executeQuery(sql)) {
            if (!r.next()) throw new SQLException("Expected a number");
            return r.getLong(1);
        }
    }

    private void copy(Connection src, Connection target, String source, String table, boolean verify) throws Exception {
        counts.put(table,number(src,"SELECT count(*) FROM "+source));
        if (target==null) return;
        List<String> names = new ArrayList<>();
        // SQLite predates group pricing. Never infer historical prices or memberships from the live policy.
        if (source.equals("usage_calls")) {
            names.addAll(List.of(("seq,call_id,user_id,started,finished,duration,first_text,requested_model,model,"+
                    "streaming,input_bytes,message_id,task_id,submitted,worker,selection,host,instance,prior_host,"+
                    "prior_instance,upstream_status,upstream_request,upstream_model,local_channel,usage_type,stop,"+
                    "gateway_status,native_stop,verified,terminal,write_failed,outcome,reason,key_id,key_name,maker,"+
                    "requested_channel,channel_name,channel,applied_revision,entrypoint,desktop_maker,input,output,"+
                    "cache_read,cache_write,price_revision,input_price,output_price,read_price,write_price,pricing,"+
                    "amount,input_value,output_value,read_value,write_value").split(",")));
        } else try (var q=target.createStatement();var r=q.executeQuery("SELECT * FROM "+table+" LIMIT 0")) {
            var fields=r.getMetaData();
            for (int i=1;i<=fields.getColumnCount();i++) names.add(fields.getColumnName(i));
        }
        String cols = String.join(",",names);
        String order = switch (source) {
            case "cp_projects","cp_pools" -> "ordinal";
            case "cp_pool_refill_policies" -> "service,worker_group,pool";
            case "cp_project_bootstrap" -> "initialized";
            case "task_history" -> "history_id";
            case "task_history_rows" -> "history_id,ordinal";
            case "model_prices" -> "model";
            case "storage_state" -> "id";
            case "usage_calls" -> "seq";
            default -> throw new SQLException("Unknown input");
        };
        String sql = "SELECT "+cols+" FROM "+source+" ORDER BY "+order;
        if (!verify) {
            try (var q=src.createStatement();var rows=q.executeQuery(sql);
                 var write=target.prepareStatement("INSERT INTO "+table+"("+cols+") VALUES("+
                         "?,".repeat(names.size()-1)+"?)")) {
                int batch=0;
                while (rows.next()) {
                    for (int i=0;i<names.size();i++) write.setObject(i+1,canonical(rows,i+1,names.get(i)));
                    write.addBatch();
                    if (++batch==100) { write.executeBatch(); batch=0; }
                }
                if (batch>0) write.executeBatch();
            }
        }
        try (var q=src.createStatement();var expected=q.executeQuery(sql);var compare=target.createStatement()) {
            compare.setFetchSize(100);
            var projection = source.equals("usage_calls") ? cols + ",(group_identity IS NULL AND group_id IS NULL AND "
                    + "group_name IS NULL AND multiplier_units IS NULL AND consumption_pricing IS NULL AND "
                    + "consumption_amount IS NULL) AS legacy_usage" : cols;
            try (var actual=compare.executeQuery("SELECT "+projection+" FROM "+table+" ORDER BY "+order)) {
                while (expected.next()) {
                    if (!actual.next()) throw new SQLException("Missing record");
                    if (source.equals("usage_calls") && !actual.getBoolean("legacy_usage"))
                        throw new SQLException("Unexpected pricing for imported usage");
                    for (int i=0;i<names.size();i++) {
                        var value = canonical(expected,i+1,names.get(i));
                        if (!Objects.equals(Objects.toString(value,null),Objects.toString(actual.getObject(i+1),null)))
                            throw new SQLException("Source record differs");
                    }
                }
                if (actual.next()) throw new SQLException("Extra record");
            }
        }
    }

    private Object canonical(ResultSet rows, int i, String field) throws SQLException {
        Object value = rows.getObject(i);
        if (value==null) return null;
        if (field.equals("call_id")) return UUID.fromString(value.toString());
        if (FLAGS.contains(field)) {
            if (!Set.of("0","1").contains(value.toString())) throw new SQLException("Invalid boolean");
            return rows.getBoolean(i);
        }
        return value;
    }
}
