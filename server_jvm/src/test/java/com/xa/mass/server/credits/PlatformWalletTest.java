package com.xa.mass.server.credits;

import com.xa.mass.server.assembly.controlplane.PgFixture;
import com.xa.mass.server.error.ServerException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import static org.assertj.core.api.Assertions.*;

class PlatformWalletTest {
    @TempDir Path directory;
    private static PlatformWallet.Adjustment grant(String value) {
        return new PlatformWallet.Adjustment(UUID.randomUUID().toString(),"grant",value,"trial",null);
    }

    @Test void concurrentReplayPendingConsumptionAndRestart() throws Exception {
        var first=grant("10");
        try (var db=PgFixture.open(directory); var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var accounts=new PlatformWallet(db);
            assertThat(accounts.balance("1001").availableUsd()).isEqualTo("0");
            var requests=java.util.stream.IntStream.range(0,12).mapToObj(i ->
                    pool.submit(() -> accounts.adjust("1001","1000",first))).toList();
            for (var result : requests) assertThat(result.get().afterUsd()).isEqualTo("10");
            assertThatThrownBy(() -> accounts.adjust("1001","1002",first)).isInstanceOf(ServerException.class);
            var debit=new BigDecimal("20000000000000001");
            accounts.pending("1001",debit);
            var correction=new PlatformWallet.Adjustment(UUID.randomUUID().toString(),"correction","-8","correction",null);
            assertThat(accounts.adjust("1001","1000",correction).applied()).isFalse();
            accounts.adjust("1001","1000",grant("20"));
            assertThat(accounts.adjust("1001","1000",correction).applied()).isFalse();
            assertThat(accounts.balance("1001").availableUsd()).isEqualTo("27.9999999999999999");
            assertThatThrownBy(() -> db.inTransaction(c -> {
                accounts.debit(c,Map.of("1001",debit));
                throw new SQLException("rollback");
            })).isInstanceOf(SQLException.class);
            db.inTransaction(c -> { accounts.debit(c,Map.of("1001",debit)); return null; });
            accounts.confirmed("1001",debit);
            assertThat(accounts.balance("1001").pendingUsd()).isEqualTo("0");
            var page=accounts.history("1001",null,2);
            assertThat(page.rows()).hasSize(2);
            assertThat(accounts.history("1001",page.nextCursor(),2).rows()).hasSize(1);
        }
        try (var db=PgFixture.open(directory)) {
            var accounts=new PlatformWallet(db);
            assertThat(accounts.adjust("1001","1000",first).afterUsd()).isEqualTo("10");
            assertThat(accounts.balance("1001").availableUsd()).isEqualTo("27.9999999999999999");
        }
    }
}
