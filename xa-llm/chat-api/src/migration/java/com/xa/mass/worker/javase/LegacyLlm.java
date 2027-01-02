package com.xa.mass.worker.javase;

import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.sql.*;
import java.util.*;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import static com.xa.mass.worker.javase.DefinitionRows.JSON;
import static com.xa.mass.worker.javase.ProviderConfig.*;

/** Offline only. The source files are immutable recovery points. */
public final class LegacyLlm {
    private final SupplyDefinitions.Directory directory;
    private final Consumption.State state;
    private final ManagedBuiltInChatHost.Snapshot hostState;
    private final String host;
    private final boolean readOnly;

    private static byte[] decrypt(Path dir, String name, String context, MessageDigest digest) throws Exception {
        var keyFile = dir.resolve(name+".key");
        var dataFile = dir.resolve(name+".enc");
        if (!dir.toRealPath().equals(dir) || Files.size(keyFile)!=32 || Files.size(dataFile)>16*1024*1024 ||
                !Files.isRegularFile(dataFile,LinkOption.NOFOLLOW_LINKS) || !Files.isRegularFile(keyFile,LinkOption.NOFOLLOW_LINKS))
            throw new IllegalArgumentException("Invalid source files");
        var material = Files.readAllBytes(keyFile);
        try {
            var bytes = Files.readAllBytes(dataFile);
            if (bytes.length<29 || bytes[0]!=1) throw new IllegalArgumentException("Invalid envelope");
            digest.update(MessageDigest.getInstance("SHA-256").digest(bytes));
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE,new SecretKeySpec(material,"AES"),new GCMParameterSpec(128,bytes,1,12));
            cipher.updateAAD(context.getBytes(StandardCharsets.UTF_8));
            return cipher.doFinal(bytes,13,bytes.length-13);
        } finally { Arrays.fill(material,(byte)0); }
    }

    private static Path file(JsonObject manifest,String key) {
        var path = Path.of(manifest.get(key).getAsString());
        if (!path.isAbsolute()) throw invalid("manifest path");
        return path.normalize();
    }

    public LegacyLlm(JsonObject m, MessageDigest digest, Set<String> suppliers) throws Exception {
        Consumption.State original;
        if (!Set.of("definitions","consumption","supply","hostKey","fileSupply","legacy").containsAll(m.keySet()))
            throw invalid("manifest");
        byte[] catalog = decrypt(file(m,"definitions"),"definitions","xa-llm:definitions:v1",digest);
        byte[] credentials = m.has("consumption") ?
                decrypt(file(m,"consumption"),"consumption","xa-llm:consumption:v1",digest) : null;
        if (m.has("legacy")) {
            var result = CatalogMigration.translate(catalog,credentials,m.getAsJsonObject("legacy"));
            directory = result.directory();
            original = result.state();
        } else {
            directory = CatalogMigration.directory(JSON.fromJson(new String(catalog,StandardCharsets.UTF_8),com.google.gson.JsonObject.class));
            original = credentials == null ? new Consumption.State(4,0,ModelGroups.EMPTY,Map.of(),
                    new Consumption.Approvals(0,List.of())) :
                    JSON.fromJson(new String(credentials,StandardCharsets.UTF_8),Consumption.State.class);
        }
        var approvals = original.remote().approvals().stream().map(a ->
                a.review() == null || suppliers.contains(a.providerUserId()) ? a :
                        new Consumption.Approval(a.providerUserId(), a.hostKey(), a.apiProvider(), a.definitionId(), null)
        ).toList();
        state = approvals.equals(original.remote().approvals()) ? original :
                new Consumption.State(original.schemaVersion(), original.revision() + 1, original.policy(), original.keys(),
                        new Consumption.Approvals(original.remote().revision() + 1, approvals));
        SupplyDefinitions.Catalog.build(directory, q -> {});
        state.policy().groups().values().forEach(g -> g.validate(directory));
        var hashes = new HashSet<String>();
        state.keys().forEach((id,k) -> {
            if (!k.key().keyId().equals(id) || !k.hash().matches("[0-9a-f]{64}") || !hashes.add(k.hash()))
                throw invalid("personal key identity");
            var group = state.policy().forUser(k.owner());
            k.key().assignments().forEach((maker,provider) -> {
                if (group == null || !directory.apiProviders().containsKey(provider) ||
                        directory.apiProviders().get(provider).modelIds().stream().noneMatch(model ->
                        group.covers(provider,model,directory) && directory.actualModels().get(model).modelProvider().equals(maker)))
                    throw invalid("personal key selection");
            });
        });
        readOnly = m.has("fileSupply");
        if (!readOnly && !m.has("supply")) { hostState = null; host = null; return; }
        if (readOnly && m.has("supply")) throw invalid("multiple supply owners");
        host = text(m.get("hostKey").getAsString());
        Path src = file(m,readOnly ? "fileSupply":"supply");
        byte[] plain = readOnly ? Files.readAllBytes(src) : decrypt(src,"supply","xa-llm:supply:v1:"+host,digest);
        if (readOnly) {
            digest.update(MessageDigest.getInstance("SHA-256").digest(plain));
            BuiltInHostConfig.read(src.toString());
        }
        var raw = object(new String(plain,StandardCharsets.UTF_8));
        if (!host.equals(raw.get("hostKey"))) throw invalid("hostKey");
        if (!readOnly && !Set.of(1L,2L,3L).contains(raw.get("schemaVersion"))) throw invalid("supply schema");
        var channels = ApiProviderConfig.read(raw,!readOnly);
        for (var channel : channels.values()) {
            var provider = directory.apiProviders().get(channel.definitionId);
            if (provider == null || channel.definitionRevision == null ||
                    provider.definitionRevision() < channel.definitionRevision ||
                    !provider.protocols().keySet().equals(channel.protocols.keySet()) ||
                    !provider.protocols().values().iterator().next().modelMapping().entrySet()
                            .containsAll(channel.single().modelMapping().entrySet()))
                throw invalid("unverified source channel");
        }
        var retired = new HashSet<String>();
        for (var id : (List<?>)raw.getOrDefault("retiredIds",List.of()))
            if (!ApiProviderConfig.validId(text(id)) || !retired.add(text(id))) throw invalid("retired id");
        var specs = new LinkedHashMap<String,Map<String,Object>>();
        int allocated = 0;
        for (var entry : ((Map<?,?>)raw.get("providers")).entrySet()) {
            String id = text(entry.getKey());
            if (retired.contains(id)) throw invalid("retired instance");
            var spec = new LinkedHashMap<String,Object>();
            ((Map<?,?>)entry.getValue()).forEach((k,v) -> spec.put(text(k),v));
            if (readOnly) {
                if (spec.containsKey("apiKeyFile")) {
                    var key = Files.readAllBytes(src.resolveSibling(text(spec.remove("apiKeyFile"))));
                    digest.update(MessageDigest.getInstance("SHA-256").digest(key));
                    spec.put("apiKey",new String(key,StandardCharsets.UTF_8).replaceFirst("\\r?\\n\\z",""));
                    Arrays.fill(key,(byte)0);
                }
                spec.put("enabled",true);
            }
            fields(spec,"apiProvider","models","maxParallel","apiKey","usageType","enabled","quota","quotaBinding");
            if (!(spec.get("enabled") instanceof Boolean) || !channels.containsKey(spec.get("apiProvider")))
                throw invalid("instance");
            // The old Worker and InstanceRows both validate and sort this set.
            // Keep the encrypted input and its review digest byte-exact.
            spec.put("modelsByProtocol",scope(channels.get(spec.get("apiProvider")), spec));
            spec.remove("models");
            var config = configured(host,id,spec,channels,allocated,(String)spec.get("apiKey"));
            allocated += config.count();
            specs.put(id,Map.copyOf(spec));
        }
        hostState = new ManagedBuiltInChatHost.Snapshot((Long)raw.getOrDefault("revision",0L),
                channels,specs,Map.of(),retired,"");
    }

    public Set<String> providerIds() {
        var ids = new HashSet<String>();
        state.remote().approvals().forEach(a -> ids.add(a.providerUserId()));
        return ids;
    }

    public Set<String> consumerIds() {
        var ids = new HashSet<>(state.policy().members().keySet());
        state.keys().values().forEach(k -> ids.add(k.owner()));
        return ids;
    }

    public Map<String,Long> report() {
        var a = state.remote().approvals();
        return Map.of("models",(long)directory.actualModels().size(),"channels",(long)directory.apiProviders().size(),
                "groups",(long)state.policy().groups().size(),"members",(long)state.policy().members().size(),
                "keys",(long)state.keys().size(),"approvals",(long)a.size(),"pendingApprovals",a.stream().filter(p->p.review()==null).count(),
                "instances",hostState==null ? 0L : hostState.specs().size(),
                "retired",hostState==null ? 0L : hostState.retired().size());
    }

    public void transfer(Connection c, String deployment, boolean verify) throws Exception {
        if (!verify) {
            DefinitionRows.save(c,DefinitionRows.load(c),directory);
            ConsumptionRows.save(c,ConsumptionRows.load(c),state);
            // Offline import initializes an empty deployment. Historical calls are outside the new limit window.
            try(var q=c.createStatement()){
                q.executeUpdate("UPDATE llm.key_spend SET tracking_since=(extract(epoch FROM statement_timestamp())*1000)::bigint");
            }
        }
        var after = ConsumptionRows.load(c);
        if (!DefinitionRows.load(c).equals(directory) || !after.keys().equals(state.keys())
                || !after.policy().equals(state.policy()) || after.revision()!=state.revision()
                || after.remote().revision()!=state.remote().revision()
                || !Set.copyOf(after.remote().approvals()).equals(Set.copyOf(state.remote().approvals())))
            throw invalid("authorization equivalence");
        if (hostState != null) {
            var instances = new InstanceRows(host,deployment,Path.of(System.getenv("XA_MASS_LLM_MASTER_KEY_FILE")));
            if (!verify) {
                instances.save(c,new ManagedBuiltInChatHost.Snapshot(0,Map.of(),Map.of(),Map.of(),Set.of(),""),hostState);
                if (readOnly) LlmRows.update(c,"UPDATE llm.settings SET readonly_supply=true");
            }
            var restored = instances.load(c);
            if (!restored.specs().equals(hostState.specs()) || !restored.retired().equals(hostState.retired()) ||
                    restored.readOnly()!=readOnly || restored.revision()!=hostState.revision() ||
                    !ManagedBuiltInChatHost.channels(restored.channels()).equals(
                            ManagedBuiltInChatHost.channels(hostState.channels()))) throw invalid("supply equivalence");
        }
    }

    public static String difference(Throwable failure) {
        return failure instanceof CatalogMigration.ScopeConflict ? failure.getMessage() : "source or target validation failed";
    }
}
