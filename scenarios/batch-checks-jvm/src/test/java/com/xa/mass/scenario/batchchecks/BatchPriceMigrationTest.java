package com.xa.mass.scenario.batchchecks;

import com.xa.mass.server.assembly.controlplane.PgFixture;
import com.xa.mass.workerdelivery.json.Jsons;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.*;

class BatchPriceMigrationTest {
    @Test void previewBeforeStopArchivesOriginalWithoutReusingPointPrices(@TempDir Path dir) throws Exception {
        String json;
        try(var stream=getClass().getResourceAsStream("/batch-checks/preview-configuration.json")) {
            json=new String(stream.readAllBytes(),StandardCharsets.UTF_8);
        }
        var original=Jsons.parseObject(json);
        var checks=(java.util.Map<?,?>)original.get("checks");
        for(var check:checks.values()) {
            var row=(java.util.Map<String,Object>)check;
            row.remove("unitPricePoints");
            row.put("unitPrice",23L);
        }
        String document=Jsons.toJson(original);
        String digest=BatchCheckConfigurationStore.fingerprintOfMap(original);
        try(var c=PgFixture.maintenance(dir); var q=c.createStatement()){
            try(var seed=c.prepareStatement("INSERT INTO batch_checks.configuration(document,fingerprint,revision) VALUES(?,?,3)")){
                seed.setString(1,document);
                seed.setString(2,digest);
                seed.executeUpdate();
            }
            c.setReadOnly(true);
            BatchCheckScenarioConfiguration.migratePrices(c);
            c.setReadOnly(false);
            try(var rows=q.executeQuery("SELECT count(*) FROM batch_checks.legacy_configuration")){
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isZero();
            }
            c.setAutoCommit(false);
            BatchCheckScenarioConfiguration.migratePrices(c);
            c.commit();
            BatchCheckScenarioConfiguration.migratePrices(c);
            try(var rows=q.executeQuery("""
                    SELECT old.document, old.fingerprint, current.document, current.revision
                    FROM batch_checks.legacy_configuration old CROSS JOIN batch_checks.configuration current
                    """)){
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo(document);
                assertThat(rows.getString(2)).isEqualTo(digest);
                assertThat(Jsons.parseObject(rows.getString(3))).isEqualTo(
                        Jsons.parseObject(BatchCheckConfigurationStore.migratePrices(document)));
                assertThat(rows.getString(3)).doesNotContain("\"unitPrice\"").contains("\"unitPricePoints\":\"\"");
                assertThat(rows.getLong(4)).isEqualTo(4);
            }
            c.rollback();
        }
    }
}
