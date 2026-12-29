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
import com.xa.mass.server.assembly.controlplane.RuntimeDatabase;
import java.sql.Connection;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.*;

class PlatformWalletTest {
    @TempDir Path directory;
    private static PlatformWallet.Adjustment grant(String value) {
        return new PlatformWallet.Adjustment(UUID.randomUUID().toString(),"grant",value,"trial",null);
    }

    private static final BigDecimal ONE_USD = new BigDecimal("10000000000000000");

    // Use real PG transactions. Inject only the connection or the missing JDBC reply.
    private static RuntimeDatabase withConnection(RuntimeDatabase db, Connection next) throws Exception {
        var wrapper = mock(RuntimeDatabase.class, delegatesTo(db));
        doCallRealMethod().when(wrapper).inTransaction(any());
        doReturn(next).when(wrapper).connection();
        return wrapper;
    }

    @Test void transferSharesTheReceiptTransactionAndSerializesTheLastAvailableDollar() throws Exception {
        try (var db = PgFixture.open(directory); var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var wallets = new PlatformWallet(db);
            wallets.adjust("1001","1000",grant("2"));
            wallets.pending("1001", ONE_USD);
            assertThatThrownBy(() -> wallets.transfer("1001","1002",ONE_USD,false,c -> {
                c.createStatement().execute("INSERT INTO llm.customers(user_id) VALUES ('1002')");
                throw new SQLException("receipt rejected");
            })).hasMessage("receipt rejected");
            assertThat(wallets.balance("1001").availableUsd()).isEqualTo("1");
            assertThat(wallets.balance("1002").availableUsd()).isEqualTo("0");
            var barrier=new java.util.concurrent.CyclicBarrier(2);
            java.util.concurrent.Callable<Boolean> transfer=() -> {
                barrier.await(5, java.util.concurrent.TimeUnit.SECONDS);
                return wallets.transfer("1001","1002",ONE_USD,false,c -> {
                    try(var q=c.createStatement()){q.execute("INSERT INTO llm.customers(user_id) VALUES ('1002')");}
                    return null;
                });
            };
            var a=pool.submit(transfer);
            var b=pool.submit(transfer);
            assertThat(java.util.List.of(a.get(),b.get())).containsExactlyInAnyOrder(true,false);
            assertThat(wallets.balance("1001").availableUsd()).isEqualTo("0");
            assertThat(wallets.balance("1002").availableUsd()).isEqualTo("1");
            assertThatThrownBy(() -> wallets.transfer("1001","1001",ONE_USD,false,c -> null))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        try (var db=PgFixture.open(directory)) {
            var wallets=new PlatformWallet(db);
            assertThat(wallets.balance("1001").settledUsd()).isEqualTo("1");
            assertThat(wallets.balance("1002").settledUsd()).isEqualTo("1");
        }
    }

    @Test void recipientFailureRollsBackTheBusinessReceiptAndLostCommitFencesBothBalances() throws Exception {
        try (var db=PgFixture.open(directory)) {
            var owner=spy(db);
            var wallets=new PlatformWallet(owner);
            wallets.adjust("1001","1000",grant("2"));
            RuntimeDatabase.SqlTransaction<Void> receipt=c -> {
                try(var q=c.createStatement()) {
                    q.execute("INSERT INTO llm.customers(user_id) VALUES ('1002')");
                }
                return null;
            };
            // The recipient FK fails after the application's insert. A second insert must succeed.
            assertThatThrownBy(() -> wallets.transfer("1001","missing",ONE_USD,false,receipt)).isInstanceOf(SQLException.class);
            assertThat(wallets.balance("1001").availableUsd()).isEqualTo("2");
            var real=db.connection();
            var lost=mock(Connection.class,delegatesTo(real));
            doAnswer(call -> {
                real.commit();
                throw new SQLException("reply lost","40003");
            }).when(lost).commit();
            doReturn(lost).when(owner).connection();
            assertThatThrownBy(() -> wallets.transfer("1001","1002",ONE_USD,false,receipt))
                    .isInstanceOf(RuntimeDatabase.UnconfirmedCommit.class);
            assertThat(owner.admitting()).isFalse();
            assertThat(wallets.balance("1001").reconciling()).isTrue();
            assertThat(wallets.balance("1002").reconciling()).isTrue();
        }
        try (var db=PgFixture.open(directory); var c=db.connection(); var q=c.createStatement()) {
            var wallets=new PlatformWallet(db);
            assertThat(wallets.balance("1001").settledUsd()).isEqualTo("1");
            assertThat(wallets.balance("1002").settledUsd()).isEqualTo("1");
            try (var rows=q.executeQuery("SELECT COUNT(*) FROM llm.customers WHERE user_id='1002'")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isOne();
            }
        }
    }

    @Test void failedAcquisitionAndRolledBackDebitReleaseTheReservationAndKeepPaidAdmission() throws Exception {
        try (var db = PgFixture.open(directory)) {
            var wallet = new PlatformWallet(db);
            wallet.adjust("1001", "1000", grant("2"));
            var busy = withConnection(db, null);
            doThrow(new java.sql.SQLTransientConnectionException("No connection", "08001"))
                    .when(busy).connection();
            assertThatThrownBy(() -> wallet.prepay("1001", ONE_USD, funded -> busy.inTransaction(c -> {
                throw new AssertionError("Connection acquisition failed");
            }))).isInstanceOf(java.sql.SQLTransientConnectionException.class);
            assertThat(wallet.admission("1001")).isEqualTo(PlatformWallet.Admission.READY);
            assertThat(wallet.balance("1001").reservedUsd()).isEqualTo("0");

            // A statement error with no SQLState used to freeze the entire shared wallet.
            assertThatThrownBy(() -> wallet.prepay("1001", ONE_USD, funded -> db.inTransaction(c -> {
                assertThat(funded).isTrue();
                wallet.debit(c, Map.of("1001", ONE_USD));
                throw new SQLException("before commit");
            }))).hasMessage("before commit");
            assertThat(wallet.balance("1001").availableUsd()).isEqualTo("2");
            assertThat(wallet.adjust("1001", "1000", grant("1")).afterUsd()).isEqualTo("3");
            boolean paid = wallet.prepay("1001", ONE_USD, funded -> db.inTransaction(c -> {
                wallet.debit(c, Map.of("1001", ONE_USD));
                return new PlatformWallet.Purchase<>(funded, true);
            }));
            assertThat(paid).isTrue();
            assertThat(wallet.balance("1001").settledUsd()).isEqualTo("2");
        }
        try (var db = PgFixture.open(directory)) {
            assertThat(new PlatformWallet(db).balance("1001").settledUsd()).isEqualTo("2");
        }
    }

    @Test void unconfirmedCommitRequiresReconciliationButCleanupAfterCommitDoesNot() throws Exception {
        try (var db = PgFixture.open(directory)) {
            var wallet = new PlatformWallet(db);
            wallet.adjust("1001", "1000", grant("3"));
            wallet.adjust("1002", "1000", grant("1"));
            var actual = db.connection();
            var after = mock(Connection.class, delegatesTo(actual));
            doAnswer(call -> {
                actual.close();
                throw new SQLException("failed to return to pool", "08006");
            }).when(after).close();
            var cleanup = withConnection(db, after);
            wallet.prepay("1001", ONE_USD, funded -> cleanup.inTransaction(c -> {
                wallet.debit(c, Map.of("1001", ONE_USD));
                return new PlatformWallet.Purchase<>(true, true);
            }));
            assertThat(wallet.balance("1001").availableUsd()).isEqualTo("2");

            var underlying = db.connection();
            var lost = mock(Connection.class, delegatesTo(underlying));
            doAnswer(call -> {
                underlying.commit();
                throw new SQLException("no commit confirmation", "40003");
            }).when(lost).commit();
            var uncertain = withConnection(db, lost);
            assertThatThrownBy(() -> wallet.prepay("1001", ONE_USD, funded -> uncertain.inTransaction(c -> {
                wallet.debit(c, Map.of("1001", ONE_USD));
                return new PlatformWallet.Purchase<>(true, true);
            }))).isInstanceOf(RuntimeDatabase.UnconfirmedCommit.class);
            assertThat(wallet.balance("1001").reconciling()).isTrue();
            assertThat(wallet.balance("1001").availableUsd()).isNull();
            assertThat(wallet.admission("1001")).isEqualTo(PlatformWallet.Admission.RECONCILING);
            assertThatThrownBy(() -> wallet.adjust("1001","1000",grant("5"))).isInstanceOf(ServerException.class);
            assertThat(wallet.admission("1002")).isEqualTo(PlatformWallet.Admission.READY);
        }
        try (var db = PgFixture.open(directory)) {
            assertThat(new PlatformWallet(db).balance("1001").availableUsd()).isEqualTo("1");
        }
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
