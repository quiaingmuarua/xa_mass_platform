package com.xa.mass.worker.javase;

import static org.assertj.core.api.Assertions.*;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.gson.JsonParser;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CatalogMigrationTest {
    @TempDir Path root;

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void intersectsBeforeRetirementAndPublishesOnlyReviewedCandidates(int schema) throws Exception {
        var defs = root.resolve("definitions");
        var old = root.resolve("consumption");
        var plan = root.resolve("plan.json");
        var output = root.resolve("candidate");
        String library = """
                {"schemaVersion":1,"revision":12,"makersLocked":true,"modelProviders":{"lab":{"displayName":"Lab"}},
                 "actualModels":{"pro":{"modelProvider":"lab"},"flash":{"modelProvider":"lab"}},
                 "apiProviders":{"direct":{"displayName":"Direct","addressMode":"host","authentication":"none",
                    "definitionRevision":1,"modelMapping":{"pro":"pro","flash":"flash"}}}}
                """;
        String legacy = """
                {"schemaVersion":%d,"revision":7,"policy":{"members":{"alice":"team","bobby":"team"},
                 "groups":{"team":{"name":"Team","enabled":true,"routes":{"lab":{"channel":"direct",
                 "models":["flash","pro"]}}}},"recommended":""},"keys":{"old":{"owner":"bobby","hash":"private-hash"}},
                 "remote":{"revision":2,"approvals":[{"providerUserId":"supply","hostKey":"host1","apiProvider":"direct",
                 "definitionId":"direct"}]}}
                """.formatted(schema);
        try (var d = ManagedSupplyStore.definitions(defs, library.getBytes(UTF_8));
             var c = ManagedSupplyStore.consumption(old, legacy.getBytes(UTF_8))) {
            d.load();
            c.load();
        }
        var before = Files.readAllBytes(old.resolve("consumption.enc"));
        Files.writeString(plan, """
                {"default-model":"flash","supply":[{"hostKey":"edge","providerId":"local","definitionId":"direct",
                 "definitionRevision":1,"models":["flash"],"workerIds":["fixture-worker"]}],"models":[{"id":"flash","aliases":["fast"]},
                 {"id":"pro","allowed-user-ids":["alice"],"coding-only":true}]}
                """);
        var report = CatalogMigration.run(defs, old, plan, null, null);
        assertThat(report).doesNotContain("private-hash").contains("host1/direct", "fixture-worker", "previousUserLimits");
        var reviewed = JsonParser.parseString(report).getAsJsonObject();
        assertThat(reviewed.get("retiredKeys").getAsInt()).isOne();
        var stamp = reviewed.get("confirmation").getAsString();
        var original = Files.readString(plan);
        Files.writeString(plan, original.replace("\"definitionRevision\":1", "\"definitionRevision\":2"));
        assertThatThrownBy(() -> CatalogMigration.run(defs, old, plan, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        Files.writeString(plan, original);
        assertThatThrownBy(() -> CatalogMigration.run(defs, old, plan, output, "wrong")).isInstanceOf(IllegalArgumentException.class);
        assertThat(output).doesNotExist();
        CatalogMigration.run(defs, old, plan, output, stamp);
        assertThatThrownBy(() -> CatalogMigration.run(defs, old, plan, output, stamp)).isInstanceOf(IllegalArgumentException.class);
        try (var d = new SupplyDefinitions(output.resolve("definitions"));
             var c = new Consumption(output.resolve("consumption"), d, () -> null)) {
            assertThat(d.catalog().names().get("fast").modelId()).isEqualTo("flash");
            assertThat(d.catalog().names().get("pro").codingOnly()).isTrue();
            assertThat(c.keys("bobby")).isEmpty();
            assertThat(c.access("bobby").channels().get("direct").models()).containsOnlyKeys("flash");
            assertThat(c.access("alice").channels().get("direct").models()).containsOnlyKeys("flash","pro");
        }
        assertThat(Files.readAllBytes(old.resolve("consumption.enc"))).isEqualTo(before);
        Files.write(old.resolve("consumption.enc"), new byte[]{1,2,3});
        assertThatThrownBy(() -> CatalogMigration.run(defs, old, plan, null, null)).isInstanceOf(Exception.class);
    }
}
