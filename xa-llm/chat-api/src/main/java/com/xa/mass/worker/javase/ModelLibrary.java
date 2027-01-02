package com.xa.mass.worker.javase;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import com.xa.mass.worker.javase.SupplyDefinitions.*;
import java.util.*;
import java.util.function.Consumer;

import static com.xa.mass.worker.javase.DefinitionRows.JSON;
import static com.xa.mass.worker.javase.ModelProfile.*;
import static com.xa.mass.worker.javase.ProviderConfig.*;

/** The portable document has no deployment revision, routing policy, prices or credentials. */
public final class ModelLibrary {
    private ModelLibrary() {}

    public record LibraryMaker(String id, String displayName) {}
    public record LibraryModel(String id, String modelProvider, String displayName, String kind,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            ModelProfile profile) {}
    public record ModelDocument(int schemaVersion, List<LibraryMaker> modelProviders, List<LibraryModel> models) {}
    public record LibrarySnapshot(long revision, long profileRevision, ModelDocument document) {}
    public record LibraryChange(String type, String id, String operation, List<String> fields) {}
    public record LibraryReview(long revision, long profileRevision, List<LibraryChange> changes, String confirmation) {}
    record Plan(Directory next, LibraryReview review) {}

    private static LibraryModel model(String id, ActualModel m) {
        return new LibraryModel(id, m.modelProvider(), Objects.requireNonNullElse(m.displayName(), id), m.kind(), m.profile());
    }

    public static LibrarySnapshot export(Directory d) {
        var makers = new TreeMap<>(d.modelProviders()).entrySet().stream()
                .map(e -> new LibraryMaker(e.getKey(), e.getValue().displayName())).toList();
        var models = new TreeMap<>(d.actualModels()).entrySet().stream().map(e -> model(e.getKey(), e.getValue())).toList();
        return new LibrarySnapshot(d.revision(), d.profileRevision(), new ModelDocument(1, makers, models));
    }

    /** Never echo submitted values, or user-controlled property names, in a validation failure. */
    public static final class InvalidRow extends RuntimeException {
        public final int status;
        public final String code;
        public final String path;

        InvalidRow(String key, int index, RuntimeException cause) {
            super("errorCode=" + reason(cause) + " operation=ModelLibrary.prepare field=" + key + "[" + index + "]", cause);
            status = cause instanceof Failure f ? f.status : 400;
            code = reason(cause);
            path = "document." + key + "[" + index + "]";
        }

        private static String reason(RuntimeException cause) {
            return cause instanceof Failure f ? f.reason : "invalid_model_library";
        }
    }

    private static void each(Map<?, ?> doc, String key, Consumer<Object> validate) {
        if (!doc.containsKey(key)) return;
        if (!(doc.get(key) instanceof List<?> list) || list.size() > 100) throw invalid(key);
        for (int i = 0; i < list.size(); i++) {
            try { validate.accept(list.get(i)); }
            catch (IllegalArgumentException | Failure e) { throw new InvalidRow(key, i, e); }
        }
    }

    private static String identity(Object value, boolean model) {
        var id = safe(value, model ? 128 : 64);
        if (!(model ? MessagesModelToken.validName(id) : ApiProviderConfig.validId(id))) throw invalid("id");
        return id;
    }

    private static void diff(String prefix, JsonObject before, JsonObject after, List<String> fields) {
        var keys = new TreeSet<>(before.keySet());
        keys.addAll(after.keySet());
        for (String key : keys) {
            JsonElement a = before.get(key), b = after.get(key);
            if (Objects.equals(a,b)) continue;
            if ((a != null && a.isJsonObject()) || (b != null && b.isJsonObject()))
                diff(prefix + key + ".", a == null ? new JsonObject() : a.getAsJsonObject(),
                        b == null ? new JsonObject() : b.getAsJsonObject(), fields);
            else fields.add(prefix + key);
        }
    }

    private static LibraryChange change(String type, String id, Object before, Object after) {
        var fields = new ArrayList<String>();
        diff("", before == null ? new JsonObject() : JSON.toJsonTree(before).getAsJsonObject(),
                JSON.toJsonTree(after).getAsJsonObject(), fields);
        return new LibraryChange(type,id,before == null ? "create" : fields.isEmpty() ? "unchanged" : "update", List.copyOf(fields));
    }

    static Plan prepare(Directory d, Map<String,Object> input, boolean apply) {
        if (apply) fields(input,"revision","profileRevision","document","confirmation");
        else fields(input,"revision","profileRevision","document");
        if (!Long.valueOf(d.revision()).equals(input.get("revision"))
                || !Long.valueOf(d.profileRevision()).equals(input.get("profileRevision")))
            throw new Failure(409,"revision_conflict");
        var document = objectFields(input.get("document"),"schemaVersion","modelProviders","models");
        if (!Long.valueOf(1).equals(document.get("schemaVersion")) || !document.containsKey("models"))
            throw invalid("schemaVersion");
        var makers = new HashMap<>(d.modelProviders());
        var models = new HashMap<>(d.actualModels());
        var changes = new ArrayList<LibraryChange>();
        var seen = new HashSet<String>();
        each(document, "modelProviders", item -> {
            var row = objectFields(item,"id","displayName");
            String id = identity(row.get("id"),false);
            if (!seen.add(id)) throw new Failure(409, "duplicate");
            var next = new Maker(safe(row.get("displayName"),128));
            changes.add(change("provider",id,makers.put(id,next),next));
        });
        seen.clear();
        each(document, "models", item -> {
            var row = objectFields(item,"id","modelProvider","displayName","kind","profile");
            var id = identity(row.get("id"),true);
            if (!seen.add(id)) throw new Failure(409, "duplicate");
            var prior = models.get(id);
            var maker = identity(row.get("modelProvider"),false);
            var kind = text(row.get("kind"));
            if (!makers.containsKey(maker)) throw new Failure(409,"unknown_model_provider");
            if (prior != null && !maker.equals(prior.modelProvider())) throw new Failure(409,"model_provider_locked");
            if (prior != null && !kind.equals(prior.kind())) throw new Failure(409,"model_kind_locked");
            if (!Set.of("chat","video").contains(kind)) throw invalid("kind");
            String name = row.containsKey("displayName") ? safe(row.get("displayName"),128)
                    : prior != null ? prior.displayName() : null;
            if (prior == null && name == null) throw invalid("displayName");
            ModelProfile profile = prior == null ? null : prior.profile();
            if (row.containsKey("profile")) profile = ModelProfile.patch(profile,row.get("profile"));
            var next = new ActualModel(name, maker,
                    prior == null ? List.of() : prior.aliases(), kind, profile);
            var delta = change("model",id,prior == null ? null : model(id,prior),model(id,next));
            if (!delta.fields().isEmpty()) models.put(id,next);
            changes.add(delta);
        });
        // Bind the review to the full normalized result, including explicit removals.
        var after = changes.stream().map(c -> c.type.equals("model") ? model(c.id,models.get(c.id))
                : new LibraryMaker(c.id,makers.get(c.id).displayName())).toList();
        var confirmation = UserDirectory.hash(JSON.toJson(List.of(d.revision(), d.profileRevision(), after)));
        if (apply && !confirmation.equals(input.get("confirmation"))) throw new Failure(409,"revision_conflict");
        boolean create = changes.stream().anyMatch(c -> c.operation.equals("create"));
        boolean update = changes.stream().anyMatch(c -> c.operation.equals("update"));
        var next = !create && !update ? d : new Directory(d.schemaVersion(), d.revision() + (create ? 1 : 0),
                makers, models, d.apiProviders(), d.makersLocked(), d.desktopMappings(), d.defaultModel(), d.profileRevision() + 1);
        return new Plan(next, new LibraryReview(d.revision(), d.profileRevision(), List.copyOf(changes), confirmation));
    }
}
