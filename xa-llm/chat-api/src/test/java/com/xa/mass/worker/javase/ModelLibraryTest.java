package com.xa.mass.worker.javase;

import com.xa.mass.server.assembly.controlplane.PgFixture;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.*;

class ModelLibraryTest {
    @TempDir Path root;
    private static final String SAMPLE = """
            {"schemaVersion":1, "modelProviders":[{"id":"lab","displayName":"Lab"}],
             "models":[{"id":"a","modelProvider":"lab","displayName":"Model A","kind":"chat","profile":{
               "releasedAt":"2026-11-22","inputModalities":["text","image"],"outputModalities":["text"],
               "specifications":{"contextWindow":32768,"maxOutputTokens":4096},
               "capabilities":{"toolCalling":true,"reasoning":false},
               "source":{"url":"https://example.org/spec","asOf":"2026-12-01"}}},
              {"id":"b","modelProvider":"lab","displayName":"Motion","kind":"video",
               "profile":{"specifications":{"resolutions":["720p"],"minDurationSeconds":4,"maxDurationSeconds":10}}}]}
            """;

    private static Map<String,Object> request(SupplyDefinitions d, String doc) {
        var body = new HashMap<String,Object>();
        body.put("revision", d.read().revision());
        body.put("profileRevision", d.read().profileRevision());
        body.put("document", ProviderConfig.object(doc));
        return body;
    }

    private static Map<String,Object> reviewed(SupplyDefinitions d, String doc) {
        var request = request(d,doc);
        request.put("confirmation",d.reviewLibrary(request).confirmation());
        return request;
    }

    @Test void roundTripConflictPartialUpdateAndClear() {
        try (var pg = new LlmTestDatabase(root); var d = pg.definitions()) {
            var patch = reviewed(d,SAMPLE);
            assertThat(pg.count("actual_models")).isZero();
            var first = d.applyLibrary(patch);
            assertThat(first.revision()).isOne();
            assertThat(first.profileRevision()).isOne();
            assertThat(first.actualModels().get("a").profile().capabilities().reasoning()).isFalse();
            assertThat(d.applyLibrary(reviewed(d,DefinitionRows.JSON.toJson(ModelLibrary.export(first).document())))).isSameAs(first);
            assertThatThrownBy(() -> d.applyLibrary(patch)).hasMessageContaining("revision_conflict");
            String changes = """
                {"schemaVersion":1,"models":[{"id":"a","kind":"chat","modelProvider":"lab","displayName":"Renamed",
                 "profile":{"specifications":{"maxOutputTokens":null},"capabilities":{"toolCalling":false}}}]}
                """;
            var input = request(d,changes);
            var review = d.reviewLibrary(input);
            assertThat(review.changes().getFirst().fields()).containsExactly("displayName",
                    "profile.capabilities.toolCalling","profile.specifications.maxOutputTokens");
            var tampered = request(d,changes.replace("Renamed","Unexpected"));
            tampered.put("confirmation",review.confirmation());
            assertThatThrownBy(() -> d.applyLibrary(tampered)).hasMessageContaining("revision_conflict");
            var result = d.applyLibrary(reviewed(d,changes));
            assertThat(result.revision()).isEqualTo(first.revision());
            assertThat(result.profileRevision()).isEqualTo(first.profileRevision()+1);
            var a = result.actualModels().get("a").profile();
            assertThat(a.specifications().contextWindow()).isEqualTo(32768);
            assertThat(a.specifications().maxOutputTokens()).isNull();
            assertThat(a.capabilities().toolCalling()).isFalse();
            assertThat(result.actualModels().get("b")).isEqualTo(first.actualModels().get("b"));
            try (var reopened = pg.definitions()) { assertThat(reopened.read()).isEqualTo(result); }
            assertThatThrownBy(() -> d.reviewLibrary(request(d,SAMPLE.replace("\"kind\":\"chat\"","\"kind\":\"video\""))))
                    .hasMessageContaining("model_kind_locked");
            d.change(SupplyDefinitions.Kind.MODEL,Map.of("operation","delete","revision",result.revision(),"id","a"));
            assertThat(pg.count("actual_models")).isOne();
        }
    }

    @Test void organizerAndJsonEditsShareVersionsWithoutReplacingAccessRules() {
        try (var pg = new LlmTestDatabase(root); var d = pg.definitions()) {
            var added = d.applyLibrary(reviewed(d, SAMPLE));
            var previous = new HashMap<String, Object>(Map.of("operation","update","id","a",
                    "revision",added.revision(), "profileRevision",added.profileRevision(),
                    "displayName","Title", "modelProvider","lab","aliases",List.of("alias"),
                    "defaultModel",true));
            var configured = d.change(SupplyDefinitions.Kind.MODEL,previous);
            assertThat(configured.actualModels().get("a").profile()).isEqualTo(added.actualModels().get("a").profile());
            previous.put("revision",configured.revision());
            previous.put("profileRevision",configured.profileRevision());
            var form = request(d, """
                {"schemaVersion":1,"models":[{"id":"a","kind":"chat","modelProvider":"lab",
                "profile":{"family":"Lab"}}]}
                """);
            form.put("confirmation", d.reviewLibrary(form).confirmation());
            var edited = d.applyLibrary(form);
            assertThat(edited.revision()).isEqualTo(configured.revision());
            var model = edited.actualModels().get("a");
            assertThat(model.displayName()).isEqualTo("Title");
            assertThat(model.aliases()).containsExactly("alias");
            assertThat(edited.defaultModel()).isEqualTo("a");
            assertThatThrownBy(() -> d.change(SupplyDefinitions.Kind.MODEL,previous)).hasMessageContaining("revision_conflict");
            previous.put("profileRevision",edited.profileRevision());
            previous.put("displayName","Edited title");
            var renamed = d.change(SupplyDefinitions.Kind.MODEL,previous);
            assertThat(renamed.revision()).isEqualTo(edited.revision());
            assertThat(renamed.profileRevision()).isEqualTo(edited.profileRevision()+1);
            assertThat(renamed.actualModels().get("a").profile()).isEqualTo(model.profile());
            assertThatThrownBy(() -> d.applyLibrary(form)).hasMessageContaining("revision_conflict");
            var clear = reviewed(d, """
                {"schemaVersion":1,"models":[{"id":"a","kind":"chat","modelProvider":"lab","profile":null}]}
                """);
            var cleared = d.applyLibrary(clear);
            assertThat(cleared.actualModels().get("a").profile()).isNull();
            assertThat(cleared.actualModels().get("a").aliases()).containsExactly("alias");
            try (var reopened = pg.definitions()) { assertThat(reopened.read()).isEqualTo(cleared); }
        }
    }

    @Test void invalidOrSensitiveInputAndFailedTransactionPublishNothing() throws Exception {
        try (var pg = new LlmTestDatabase(root); var d = pg.definitions()) {
            for (var bad : List.of(SAMPLE.replace("32768","\"32768\""), SAMPLE.replace("32768","2147483648"),
                    SAMPLE.replace("2026-11-22","2026-02-30"), SAMPLE.replace("true","\"false\""),
                    SAMPLE.replace("4096","0"), SAMPLE.replace("720p","banana"), SAMPLE.replace("https://example.org/spec","https://127.0.0.1/key"),
                    SAMPLE.replace("example.org/spec","example.org/spec?key=private"), SAMPLE.replace("\"reasoning\":false","\"apiKey\":null"),
                    SAMPLE.replace("\"id\":\"b\"","\"id\":\"a\""), SAMPLE.replace("\"kind\":\"chat\"","\"kind\":\"video\""),
                    SAMPLE.replace("\"releasedAt\"","\"price\":0,\"releasedAt\""),
                    SAMPLE.replace("\"profile\":","\"defaultModel\":true,\"profile\":"),
                    SAMPLE.replace("\"specifications\":","\"specifications\":null,\"specifications\":")))
                assertThatThrownBy(() -> d.reviewLibrary(request(d,bad))).isInstanceOfAny(IllegalArgumentException.class, ModelLibrary.InvalidRow.class);
            assertThatThrownBy(() -> d.reviewLibrary(request(d, SAMPLE.replace("720p", "not-a-resolution"))))
                    .isInstanceOfSatisfying(ModelLibrary.InvalidRow.class, e -> {
                        assertThat(e.path).isEqualTo("document.models[1]");
                        assertThat(e.getMessage()).doesNotContain("not-a-resolution");
                    });
            try (var c = PgFixture.maintenance(root); var s = c.createStatement()) {
                s.execute("ALTER TABLE llm.actual_models ADD CONSTRAINT fail_one CHECK (id <> 'b')");
            }
            var original = d.read();
            var body = reviewed(d,SAMPLE);
            assertThatThrownBy(() -> d.applyLibrary(body)).hasMessageContaining("save_failed");
            assertThat(d.read()).isSameAs(original);
            assertThat(pg.count("model_providers")).isZero();
            assertThat(pg.count("actual_models")).isZero();
            try (var reopened = pg.definitions()) { assertThat(reopened.read()).isEqualTo(original); }
        }
    }
}
