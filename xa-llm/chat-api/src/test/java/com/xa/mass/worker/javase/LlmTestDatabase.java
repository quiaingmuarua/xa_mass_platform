package com.xa.mass.worker.javase;

import com.xa.mass.server.assembly.controlplane.PgFixture;
import com.xa.mass.server.assembly.controlplane.RuntimeDatabase;
import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.shortsse.ChatResources;
import java.nio.file.*;
import java.util.*;
import static com.xa.mass.worker.javase.LlmRows.*;
import static com.xa.mass.worker.javase.ProviderConfig.*;

/** Database owner for a single test. Credentials are generated exclusively inside the test directory. */
public final class LlmTestDatabase implements AutoCloseable {
    final RuntimeDatabase database;
    final Path master;
    public LlmTestDatabase(Path root, String... owners) {
        database = PgFixture.open(root);
        master = root.resolve("master.key").toAbsolutePath();
        try {
            if (!Files.exists(master)) {
                Files.createDirectories(master.getParent());
                Files.write(master,new java.security.SecureRandom().generateSeed(32));
                if (Files.getFileStore(master).supportsFileAttributeView("posix"))
                    Files.setPosixFilePermissions(master,java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            }
            var ids = new HashSet<>(List.of("alice","bob","bob1","bobby","carol","user","supplier","owner","admin","reader"));
            ids.addAll(List.of(owners));
            database.inTransaction(c -> {
                for (var id : ids)
                    update(c,"""
                            INSERT INTO platform.users(user_id,ordinal,display_name,role_id)
                            SELECT ?,max(ordinal)+1,?,'member' FROM platform.users ON CONFLICT DO NOTHING
                            """,id,id);
                return null;
            });
        } catch (Exception failure) { close(); throw new AssertionError(failure); }
    }

    public SupplyDefinitions definitions() {
        try { return new SupplyDefinitions(database); }
        catch (Exception failure) { throw new AssertionError(failure); }
    }

    public Consumption consumption(SupplyDefinitions d, UserDirectory users) {
        try { return new Consumption(database,d,()->users); }
        catch (Exception failure) { throw new AssertionError(failure); }
    }

    void seed(String document) throws Exception {
        var raw = object(document);
        var channels = ApiProviderConfig.read(raw);
        database.inTransaction(c -> {
            update(c,"INSERT INTO llm.model_providers VALUES('fixture','Maker')");
            for (var p : channels.values()) {
                update(c,"INSERT INTO llm.api_providers VALUES(?,?,1)",p.id,p.id);
                update(c,"INSERT INTO llm.builtin_channels VALUES(?,?,1)",p.id,p.id);
                for (var entry : p.protocols.entrySet()) {
                    var r = entry.getValue();
                    update(c,"INSERT INTO llm.api_provider_protocols VALUES(?,?,'fixed',?,?)",p.id,entry.getKey(),
                            r.endpoint().toASCIIString(),r.authentication());
                    for (var e : r.modelMapping().entrySet()) {
                        update(c,"INSERT INTO llm.actual_models(id,provider) VALUES(?,'fixture') ON CONFLICT DO NOTHING",e.getKey());
                        update(c,"INSERT INTO llm.api_provider_models VALUES(?,?) ON CONFLICT DO NOTHING",p.id,e.getKey());
                        update(c,"INSERT INTO llm.protocol_model_mappings VALUES(?,?,?,?)",p.id,entry.getKey(),e.getKey(),e.getValue());
                    }
                    update(c,"INSERT INTO llm.builtin_channel_protocols VALUES(?,?,'fixed',?,?,?)",p.id,entry.getKey(),
                            r.endpoint().toASCIIString(),r.authentication(),DefinitionRows.JSON.toJson(r.modelMapping()));
                }
            }
            update(c,"UPDATE llm.settings SET supply_revision=?",raw.get("revision"));
            return null;
        });
    }

    public ManagedBuiltInChatHost host(ChatResources resources,String host,Consumption access,OfficialQuotas quotas,
                                       ManagedOrigin origin) {
        try {
            return new ManagedBuiltInChatHost(resources,host,database,master,"test",access,quotas,origin);
        } catch (Exception failure) { throw new IllegalStateException(failure); }
    }

    public ManagedBuiltInChatHost local(ChatResources resources,SupplyDefinitions defs) {
        return host(resources,"local",consumption(defs,null),new OfficialQuotas(null),ManagedSupplyTest.network());
    }

    long count(String table) {
        try (var c = database.connection(); var s = c.createStatement();
             var r = s.executeQuery("SELECT count(*) FROM llm."+table)) {
            r.next();
            return r.getLong(1);
        } catch (Exception failure) { throw new AssertionError(failure); }
    }

    @Override public void close() {
        try { database.close(); }
        catch (Exception failure) { throw new AssertionError(failure); }
    }
}
