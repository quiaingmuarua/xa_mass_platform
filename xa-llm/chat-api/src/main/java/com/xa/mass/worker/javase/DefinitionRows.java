package com.xa.mass.worker.javase;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import java.net.URI;
import java.sql.*;
import com.xa.mass.worker.javase.ApiProviderConfig.Route;
import java.util.*;
import static com.xa.mass.worker.javase.SupplyDefinitions.*;
import static com.xa.mass.worker.javase.LlmRows.*;

final class DefinitionRows {
    static final Gson JSON = new Gson();
    private DefinitionRows() {}

    static Map<String,String> mapping(String value) {
        return JSON.fromJson(value, new TypeToken<LinkedHashMap<String,String>>() {}.getType());
    }

    static Directory load(Connection c) throws SQLException {
        var makers = new HashMap<String,Maker>();
        var models = new HashMap<String,ActualModel>();
        var channels = new HashMap<String,ApiProvider>();
        var desktops = new HashMap<String,DesktopMapping>();
        var aliases = new HashMap<String,List<String>>();
        record Key(String id, String protocol) {}
        var mappings = new HashMap<Key,Map<String,String>>();
        var routes = new HashMap<String,Map<String,Route>>();
        read(c,"SELECT id,label FROM llm.model_providers",r -> makers.put(r.getString(1),new Maker(r.getString(2))));
        read(c,"SELECT model,alias FROM llm.model_aliases ORDER BY ordinal",r ->
                aliases.computeIfAbsent(r.getString(1), ignored -> new ArrayList<>()).add(r.getString(2)));
        read(c,"SELECT id,label,provider,kind,profile FROM llm.actual_models",r ->
                models.put(r.getString(1),new ActualModel(r.getString(2),r.getString(3),
                        aliases.getOrDefault(r.getString(1),List.of()),r.getString(4),JSON.fromJson(r.getString(5),ModelProfile.class))));
        read(c,"SELECT provider,protocol,model,upstream FROM llm.protocol_model_mappings",r ->
                mappings.computeIfAbsent(new Key(r.getString(1),r.getString(2)), ignored -> new HashMap<>())
                        .put(r.getString(3),r.getString(4)));
        read(c,"SELECT provider,protocol,address_mode,endpoint,authentication FROM llm.api_provider_protocols",r -> {
            var id = r.getString(1);
            var protocol = r.getString(2);
            var endpoint = r.getString(4);
            routes.computeIfAbsent(id, ignored -> new HashMap<>()).put(protocol,new Route(r.getString(3),
                    endpoint == null ? null : URI.create(endpoint),r.getString(5),mappings.get(new Key(id,protocol))));
        });
        read(c,"SELECT id,label,revision FROM llm.api_providers",r ->
                channels.put(r.getString(1),new ApiProvider(r.getString(2),routes.get(r.getString(1)),r.getLong(3))));
        read(c,"SELECT maker,enabled,ordered_aliases FROM llm.desktop_mappings",r ->
                desktops.put(r.getString(1),new DesktopMapping(r.getBoolean(2),mapping(r.getString(3)))));
        try (var q = c.createStatement();
             var r = q.executeQuery("SELECT definitions_revision,makers_locked,default_model,profile_revision FROM llm.settings")) {
            if (!r.next()) throw new SQLException("Missing definition settings");
            return new Directory(3,r.getLong(1),makers,models,channels,r.getBoolean(2),desktops,r.getString(3),r.getLong(4));
        }
    }

    static void save(Connection c, Directory old, Directory next) throws SQLException {
        revision(update(c,"""
                UPDATE llm.settings SET definitions_revision=?, makers_locked=?, default_model=?, profile_revision=?
                WHERE definitions_revision=? AND profile_revision=?
                """,next.revision(),next.makersLocked(),next.defaultModel(),next.profileRevision(),old.revision(),old.profileRevision()));
        changed(old.modelProviders(),next.modelProviders(),(id,m) ->
                update(c,"INSERT INTO llm.model_providers VALUES(?,?) ON CONFLICT(id) DO UPDATE SET label=excluded.label",
                        id,m.displayName()));
        for (var id : old.actualModels().keySet()) {
            if (next.actualModels().containsKey(id)) continue;
            update(c,"DELETE FROM llm.model_aliases WHERE model=?",id);
            revision(update(c,"DELETE FROM llm.actual_models WHERE id=?",id));
        }
        changed(old.actualModels(),next.actualModels(),(id,m) -> {
            var prior = old.actualModels().get(id);
            revision(update(c,"""
                    INSERT INTO llm.actual_models(id,provider,label,kind,profile) VALUES(?,?,?,?,?::jsonb)
                    ON CONFLICT(id) DO UPDATE SET provider=excluded.provider,label=excluded.label,
                        profile=excluded.profile
                    """,id,m.modelProvider(),m.displayName(),m.kind(),m.profile()==null ? null : JSON.toJson(m.profile())));
            if (prior != null && m.aliases().equals(prior.aliases())) return;
            if (prior != null) update(c,"DELETE FROM llm.model_aliases WHERE model=?",id);
            for (int i=0; i<m.aliases().size(); i++)
                update(c,"INSERT INTO llm.model_aliases VALUES(?,?,?)",m.aliases().get(i),id,i);
        });
        changed(old.apiProviders(),next.apiProviders(),(id,p) -> {
            update(c,"""
                    INSERT INTO llm.api_providers(id,label,revision) VALUES(?,?,?) ON CONFLICT(id) DO UPDATE SET
                    label=excluded.label,revision=excluded.revision
                    """,id,p.displayName(),p.definitionRevision());
            var prior = old.apiProviders().get(id);
            var existing = prior == null ? Set.of() : prior.modelIds();
            for (var model : p.modelIds()) if (!existing.contains(model))
                update(c, "INSERT INTO llm.api_provider_models(provider,model) VALUES(?,?)", id, model);
            changed(prior == null ? Map.of() : prior.protocols(), p.protocols(), (name,route) -> {
                var oldRoute = prior == null ? null : prior.protocols().get(name);
                if (oldRoute == null) update(c, "INSERT INTO llm.api_provider_protocols VALUES(?,?,?,?,?)",
                        id,name,route.addressMode(),route.hostAddress() ? null : route.endpoint().toASCIIString(),route.authentication());
                changed(oldRoute == null ? Map.of() : oldRoute.modelMapping(), route.modelMapping(), (model,upstream) ->
                        update(c,"INSERT INTO llm.protocol_model_mappings VALUES(?,?,?,?)",id,name,model,upstream));
            });
        });
        for (var id : old.desktopMappings().keySet())
            if (!next.desktopMappings().containsKey(id)) update(c,"DELETE FROM llm.desktop_mappings WHERE maker=?",id);
        // Alias order is significant, unlike Map.equals().
        for (var entry : next.desktopMappings().entrySet()) {
            var d = entry.getValue();
            if (old.desktopMappings().get(entry.getKey()) == d) continue;
            update(c,"""
                    INSERT INTO llm.desktop_mappings VALUES(?,?,?) ON CONFLICT(maker) DO UPDATE SET
                    enabled=excluded.enabled,ordered_aliases=excluded.ordered_aliases
                    """,entry.getKey(),d.enabled(),JSON.toJson(d.models()));
        }
    }
}
