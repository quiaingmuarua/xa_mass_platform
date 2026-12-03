package com.xa.mass.scenario.batchchecks;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class BatchCheckSeedFileTest {
    ByteArrayInputStream input(String text) { return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)); }

    @Test void primeValidationCompletesBeforeAnyBatchAndPreservesTextIdentity() throws Exception {
        try (var file = BatchCheckSeedFile.read(input("\uFEFF 17 \n017\n\t17\t\n\n4294967295"), BatchCheckContracts.uint32Prime(), null)) {
            assertThat(Files.readAllLines(file.file())).containsExactly("17", "017", "4294967295");
            assertThat(file.duplicateCount()).isEqualTo(1);
            assertThat(file.emptyCount()).isEqualTo(1);
        }
        String validBatch = String.join("\n", IntStream.range(0, 201).mapToObj(Integer::toString).toList());
        assertThatThrownBy(() -> BatchCheckSeedFile.read(input(validBatch + "\n4294967296"), BatchCheckContracts.uint32Prime(), null))
                .hasMessageContaining("第 202 行").hasMessageContaining("未写入");
    }

    @Test void textOnlyTrimsSpacesAndTabsAndDeduplicatesWithoutChangingUnicodeOrCase() throws Exception {
        java.nio.file.Path path;
        try (var file = BatchCheckSeedFile.read(input("\uFEFF a \r\n\tabc\t\n\nA\n中文\n a \na b\n{\"x\":1}\n"), BatchCheckContracts.md5Prefix(), null)) {
            path = file.file();
            assertThat(Files.readAllLines(path)).containsExactly("a", "abc", "A", "中文", "a b", "{\"x\":1}");
            assertThat(file.inputCount()).isEqualTo(8);
            assertThat(file.emptyCount()).isEqualTo(1);
            assertThat(file.duplicateCount()).isEqualTo(1);
        }
        assertThat(Files.exists(path)).isFalse();
        assertThat(BatchCheckContract.SeedType.TEXT.messageId("a")).isNotEqualTo(BatchCheckContract.SeedType.TEXT.messageId("A"));
        assertThat(BatchCheckContract.SeedType.TEXT.messageId("+86123")).isNotEqualTo(BatchCheckContract.SeedType.PHONENUMBER.messageId("+86123"));
    }

    @Test void keepsPhoneCanonicalizationAndRejectsInvalidFinalLineBeforeReturningAnyInput() throws Exception {
        try (var file = BatchCheckSeedFile.read(input("86123\n+86123\n86124"), BatchCheckContracts.registration(), "CN")) {
            assertThat(Files.readAllLines(file.file())).containsExactly("+86123", "+86124");
            assertThat(file.duplicateCount()).isEqualTo(1);
        }
        assertThatThrownBy(() -> BatchCheckSeedFile.read(input("86123\n86124\n12025550123"), BatchCheckContracts.registration(), "CN"))
                .hasMessageContaining("第 3 行").hasMessageContaining("未写入");
        assertThatThrownBy(() -> BatchCheckSeedFile.read(input("a"), BatchCheckContracts.md5Prefix(), "CN"))
                .hasMessageContaining("不接受 country");
    }

    @Test void bothFormatsRejectMalformedUtf8AndKeepTheirRequestCapacity() throws Exception {
        for (var type : BatchCheckContract.SeedType.values()) {
            String country = type == BatchCheckContract.SeedType.PHONENUMBER ? "CN" : null;
            assertThatThrownBy(() -> BatchCheckSeedFile.read(new ByteArrayInputStream(new byte[]{(byte)0xc3, 0x28}), type == BatchCheckContract.SeedType.TEXT ? BatchCheckContracts.md5Prefix() : BatchCheckContracts.registration(), country))
                    .hasMessageContaining("UTF-8");
            assertThatThrownBy(() -> BatchCheckSeedFile.read(new ByteArrayInputStream(new byte[BatchCheckSeedFile.MAX_BYTES + 1]), type == BatchCheckContract.SeedType.TEXT ? BatchCheckContracts.md5Prefix() : BatchCheckContracts.registration(), country))
                    .hasMessageContaining("10 MiB");
        }
        String seeds = String.join("\n", IntStream.range(0,100_000).mapToObj(i -> "seed-" + i).toList());
        try (var file = BatchCheckSeedFile.read(input(seeds), BatchCheckContracts.md5Prefix(), null)) {
            assertThat(file.uniqueCount()).isEqualTo(100_000);
        }
        assertThatThrownBy(() -> BatchCheckSeedFile.read(input(seeds + "\nextra"), BatchCheckContracts.md5Prefix(), null))
                .hasMessageContaining("100,000");
    }
}
