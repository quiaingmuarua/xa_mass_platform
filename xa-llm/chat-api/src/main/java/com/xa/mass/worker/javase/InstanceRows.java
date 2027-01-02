package com.xa.mass.worker.javase;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.sql.*;
import java.util.*;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import static com.xa.mass.worker.javase.DefinitionRows.JSON;
import static com.xa.mass.worker.javase.LlmRows.*;
import static com.xa.mass.worker.javase.ProviderConfig.*;

/** Only local platform credentials enter this table. A different deployment or instance fails authentication. */
final class InstanceRows {
    private final String host;
    private final String deployment;
    private final SecretKeySpec secret;
    private final SecureRandom random = new SecureRandom();

    InstanceRows(String host, String deployment, Path file) throws java.io.IOException {
        if (file == null || !file.isAbsolute() || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file)!=32)
            throw new java.io.IOException("A private 32-byte XA LLM master key is required");
        if (Files.getFileStore(file).supportsFileAttributeView("posix") &&
                Files.getPosixFilePermissions(file).stream().anyMatch(p -> !p.name().startsWith("OWNER_")))
            throw new java.io.IOException("XA LLM master key permissions must be private");
        this.deployment = deployment;
        this.host = host;
        var material = Files.readAllBytes(file);
        try { secret = new SecretKeySpec(material,"AES"); }
        finally { Arrays.fill(material,(byte)0); }
    }

    private byte[] crypt(int mode, String id, UUID identity, byte[] nonce, byte[] value) throws SQLException {
        try {
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode,secret,new GCMParameterSpec(128,nonce));
            cipher.updateAAD(JSON.toJson(List.of(deployment,"llm.builtin.apiKey",host,id,identity.toString(),1))
                    .getBytes(StandardCharsets.UTF_8));
            return cipher.doFinal(value);
        } catch (GeneralSecurityException invalid) {
            throw new SQLException("XA LLM credential authentication failed",invalid);
        }
    }

    record Stored(long revision, Map<String,ApiProviderConfig> channels, Map<String,Map<String,Object>> specs,
                  Set<String> retired, boolean readOnly) {
        @Override public String toString() { return "Stored[redacted]"; }
    }

    Stored load(Connection c) throws SQLException {
        var channels = new TreeMap<String,ApiProviderConfig>();
        var specs = new LinkedHashMap<String,Map<String,Object>>();
        var retired = new TreeSet<String>();
        var models = new HashMap<String,Map<String,List<String>>>();
        var protocols = new HashMap<String,Map<String,ApiProviderConfig.Route>>();
        long version;
        boolean readOnly;
        try (var query = c.createStatement();
             var r = query.executeQuery("SELECT supply_revision,builtin_host,readonly_supply FROM llm.settings")) {
            if (!r.next() || (r.getString(2)!=null && !host.equals(r.getString(2))))
                throw new SQLException("Built-in Host identity mismatch");
            version = r.getLong(1);
            readOnly = r.getBoolean(3);
        }
        read(c,"SELECT channel,protocol,address_mode,endpoint,authentication,mapping FROM llm.builtin_channel_protocols",r ->
                protocols.computeIfAbsent(r.getString(1),k -> new TreeMap<>()).put(r.getString(2),
                        new ApiProviderConfig.Route(r.getString(3),java.net.URI.create(r.getString(4)),
                                r.getString(5),DefinitionRows.mapping(r.getString(6)))));
        read(c,"SELECT id,definition,revision FROM llm.builtin_channels",r ->
                channels.put(r.getString(1),new ApiProviderConfig(r.getString(1),protocols.get(r.getString(1)),
                        r.getString(2),r.getLong(3))));
        read(c,"SELECT instance,protocol,model FROM llm.instance_models ORDER BY ordinal",r ->
                models.computeIfAbsent(r.getString(1),k -> new TreeMap<>())
                        .computeIfAbsent(r.getString(2),k -> new ArrayList<>()).add(r.getString(3)));
        read(c,"SELECT host,id FROM llm.retired_instances",r -> {
            if (!host.equals(r.getString(1))) throw new SQLException("Retired Host mismatch");
            retired.add(r.getString(2));
        });
        read(c,"""
                SELECT p.*,s.credential_id,s.key_version,s.nonce,s.ciphertext FROM llm.provider_instances p
                LEFT JOIN llm.instance_credentials s ON p.host=s.host AND p.id=s.instance ORDER BY p.id
                """,r -> {
            if (!host.equals(r.getString("host"))) throw new SQLException("Provider Host mismatch");
            var id = r.getString("id");
            var spec = new LinkedHashMap<String,Object>();
            spec.put("apiProvider",r.getString("channel"));
            // A missing saved scope is corruption, never an invitation to adopt all routes.
            spec.put("modelsByProtocol", ProviderConfig.scope(channels.get(r.getString("channel")),
                    Map.of("modelsByProtocol", models.getOrDefault(id, Map.of()))));
            spec.put("maxParallel",r.getLong("capacity"));
            spec.put("enabled",r.getBoolean("enabled"));
            if (r.getBoolean("stop_video")) spec.put("stopVideo",true);
            if (r.getString("usage_type")!=null) spec.put("usageType",r.getString("usage_type"));
            if (r.getString("quota")!=null) spec.put("quota",object(r.getString("quota")));
            if (r.getString("quota_binding")!=null) spec.put("quotaBinding",r.getString("quota_binding"));
            var identity = r.getObject("credential_id",UUID.class);
            if (identity != null) {
                if (r.getInt("key_version")!=1) throw new SQLException("Unknown credential key version");
                var raw = crypt(Cipher.DECRYPT_MODE,id,identity,r.getBytes("nonce"),r.getBytes("ciphertext"));
                try { spec.put("apiKey",new String(raw,StandardCharsets.UTF_8)); }
                finally { Arrays.fill(raw,(byte)0); }
            }
            specs.put(id,Map.copyOf(spec));
        });
        return new Stored(version,channels,specs,retired,readOnly);
    }

    void save(Connection c, ManagedBuiltInChatHost.Snapshot prior, ManagedBuiltInChatHost.Snapshot next)
            throws SQLException {
        revision(update(c,"""
                UPDATE llm.settings SET builtin_host=?,supply_revision=? WHERE supply_revision=?
                AND (builtin_host IS NULL OR builtin_host=?) AND NOT readonly_supply
                """,host,next.revision(),prior.revision(),host));
        for (var id : prior.channels().keySet())
            if (!next.channels().containsKey(id))
                revision(update(c,"DELETE FROM llm.builtin_channels WHERE id=?",id));
        changed(prior.channels(),next.channels(),(id,p) -> {
            update(c,"""
                    INSERT INTO llm.builtin_channels(id,definition,revision) VALUES(?,?,?) ON CONFLICT(id) DO UPDATE SET
                    definition=excluded.definition,revision=excluded.revision
                    """,id,p.definitionId,p.definitionRevision);
            for (var entry : p.protocols.entrySet()) {
                var route = entry.getValue();
                update(c,"""
                        INSERT INTO llm.builtin_channel_protocols VALUES(?,?,?,?,?,?) ON CONFLICT(channel,protocol)
                        DO UPDATE SET mapping=excluded.mapping
                        """,id,entry.getKey(),route.addressMode(),route.endpoint().toASCIIString(),
                        route.authentication(),JSON.toJson(route.modelMapping()));
            }
        });
        for (var id : prior.specs().keySet())
            if (!next.specs().containsKey(id))
                revision(update(c,"DELETE FROM llm.provider_instances WHERE host=? AND id=?",host,id));
        for (var id : next.retired()) if (!prior.retired().contains(id))
            update(c,"INSERT INTO llm.retired_instances VALUES(?,?)",host,id);
        changed(prior.specs(),next.specs(),(id,spec) -> {
            var old = prior.specs().getOrDefault(id,Map.of());
            update(c,"""
                    INSERT INTO llm.provider_instances VALUES(?,?,?,?,?,?,?,?,?) ON CONFLICT(host,id) DO UPDATE SET
                    channel=excluded.channel,capacity=excluded.capacity,enabled=excluded.enabled,usage_type=excluded.usage_type,
                    quota=excluded.quota,quota_binding=excluded.quota_binding,stop_video=excluded.stop_video
                    """,host,id,spec.get("apiProvider"),spec.get("maxParallel"),spec.get("enabled"),spec.get("usageType"),
                    spec.containsKey("quota") ? JSON.toJson(spec.get("quota")) : null,spec.get("quotaBinding"),Boolean.TRUE.equals(spec.get("stopVideo")));
            if (!Objects.equals(spec.get("modelsByProtocol"),old.get("modelsByProtocol"))) {
                update(c,"DELETE FROM llm.instance_models WHERE host=? AND instance=?",host,id);
                int ordinal=0;
                var scope = ProviderConfig.scope(next.channels().get(spec.get("apiProvider")), spec);
                for (var entry : new TreeMap<>(scope).entrySet()) for (var model : entry.getValue())
                    update(c,"INSERT INTO llm.instance_models(host,instance,model,ordinal,protocol) VALUES(?,?,?,?,?)",
                            host,id,model,ordinal++,entry.getKey());
            }
            if (!Objects.equals(spec.get("apiKey"),old.get("apiKey"))) {
                update(c,"DELETE FROM llm.instance_credentials WHERE host=? AND instance=?",host,id);
                if (spec.containsKey("apiKey")) {
                    var identity = UUID.randomUUID();
                    byte[] nonce = new byte[12];
                    random.nextBytes(nonce);
                    var raw = text(spec.get("apiKey")).getBytes(StandardCharsets.UTF_8);
                    try {
                        update(c,"INSERT INTO llm.instance_credentials VALUES(?,?,?,1,?,?)",host,id,identity,nonce,
                                crypt(Cipher.ENCRYPT_MODE,id,identity,nonce,raw));
                    } finally { Arrays.fill(raw,(byte)0); }
                }
            }
        });
    }
}
