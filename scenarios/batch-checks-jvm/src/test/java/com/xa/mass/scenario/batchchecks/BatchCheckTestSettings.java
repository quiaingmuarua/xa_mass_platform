package com.xa.mass.scenario.batchchecks;

import com.xa.mass.workerdelivery.json.Jsons;
import java.nio.charset.StandardCharsets;

final class BatchCheckTestSettings {
    static String seed() {
        try (var input = BatchCheckTestSettings.class.getResourceAsStream("/batch-checks/preview-configuration.json")) {
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        } catch (java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
    }
    static BatchCheckContracts contracts() {
        return new BatchCheckContracts(java.util.List.of(BatchCheckContracts.registration(), BatchCheckContracts.simulatedRegistration(), BatchCheckContracts.originalCarrier(), BatchCheckContracts.uint32Prime(), BatchCheckContracts.md5Prefix(), BatchCheckContracts.originalCarrierBatch(), BatchCheckContracts.md5PrefixBatch()));
    }
    static BatchCheckSettings.Check simulated(String label, String group) {
        return new BatchCheckSettings.Check(label, group, settings().requireCheck("app-a-registration").execution(),
                BatchCheckContracts.SIMULATED, null, 1L);
    }
    static BatchCheckSettings settings() { return BatchCheckSettings.parse(Jsons.parseObject(seed()), contracts()); }
}
