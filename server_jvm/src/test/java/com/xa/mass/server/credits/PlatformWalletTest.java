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

    private static final BigDecimal ONE_POINT = new BigDecimal("10000000000000000");

    // Use real PG transactions. Inject only the connection or the missing JDBC reply.
    private static RuntimeDatabase withConnection(RuntimeDatabase db, Connection next) throws Exception {
        var wrapper = mock(RuntimeDatabase.class, delegatesTo(db));
        doCallRealMethod().when(wrapper).inTransaction(any());
        doReturn(next).when(wrapper).connection();
        return wrapper;
    }

    @Test void durableHoldsCoexistWithTransientPurchasesAndResolveExactlyOnce() throws Exception {
        var h=new PlatformWallet.Hold("test","job-1","1001",ONE_POINT.multiply(BigDecimal.TWO));
        var h2=new PlatformWallet.Hold("test","job-2","1001",ONE_POINT);
        try(var db=PgFixture.open(directory)) {
            var wallet=new PlatformWallet(db);
            wallet.adjust("1001","1000",grant("3"));
            assertThatThrownBy(()->wallet.reserve(h,c->{throw new SQLException("intent");})).isInstanceOf(SQLException.class);
            assertThat(wallet.balance("1001").availablePoints()).isEqualTo("3");
            wallet.reserve(h,c->true);
            assertThat(wallet.balance("1001").heldPoints()).isEqualTo("2");
            assertThat(wallet.balance("1001").settledPoints()).isEqualTo("3");
            var purchase=wallet.prepay("1001",ONE_POINT,funded->new PlatformWallet.Purchase<>(funded,false));
            assertThat(purchase).isTrue();
            assertThat(wallet.balance("1001").availablePoints()).isEqualTo("1");
            try (var pool=Executors.newFixedThreadPool(2)) {
                var results=pool.invokeAll(java.util.stream.Stream.of(h2,new PlatformWallet.Hold("test","job-3","1001",ONE_POINT))
                        .<java.util.concurrent.Callable<PlatformWallet.Hold>>map(hold->()->{
                            try { return wallet.reserve(hold,c->hold); }
                            catch (ServerException denied) { return null; }
                        }).toList());
                var accepted=java.util.stream.Stream.of(results.get(0).get(),results.get(1).get()).filter(java.util.Objects::nonNull).toList();
                assertThat(accepted).hasSize(1);
                assertThat(wallet.admission("1001")).isEqualTo(PlatformWallet.Admission.INSUFFICIENT);
                boolean released=wallet.release(accepted.getFirst(),(c,fresh,day)->fresh&&day==null);
                assertThat(released).isTrue();
            }
        }
        try(var db=PgFixture.open(directory)) {
            var wallet=new PlatformWallet(db);
            assertThat(wallet.balance("1001").availablePoints()).isEqualTo("1");
            var actual=new BigDecimal("32000000000000000");
            assertThatThrownBy(()->wallet.settle(h,actual,(c,fresh,day)->{throw new SQLException("receipt");}))
                    .isInstanceOf(SQLException.class);
            assertThat(wallet.balance("1001").heldPoints()).isEqualTo("2");
            boolean fresh=wallet.settle(h,actual,(c,first,day)->first&&day!=null);
            assertThat(fresh).isTrue();
            boolean duplicate=wallet.settle(h,actual,(c,first,day)->first);
            assertThat(duplicate).isFalse();
            assertThat(wallet.balance("1001").settledPoints()).isEqualTo("-0.2");
            assertThat(wallet.admission("1001")).isEqualTo(PlatformWallet.Admission.INSUFFICIENT);
            wallet.adjust("1001","1000",grant("1"));
            assertThat(new PlatformWallet(db).balance("1001").availablePoints()).isEqualTo("0.8");
        }
    }

    @Test void transferSharesTheReceiptTransactionAndSerializesTheLastAvailableDollar() throws Exception {
        try (var db = PgFixture.open(directory); var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var wallets = new PlatformWallet(db);
            wallets.adjust("1001","1000",grant("2"));
            wallets.pending("1001", ONE_POINT);
            assertThatThrownBy(() -> wallets.transfer("1001","1002",ONE_POINT,false,c -> null,(c,day) -> {
                c.createStatement().execute("INSERT INTO llm.customers(user_id) VALUES ('1002')");
                throw new SQLException("receipt rejected");
            })).hasMessage("receipt rejected");
            assertThat(wallets.balance("1001").availablePoints()).isEqualTo("1");
            assertThat(wallets.balance("1002").availablePoints()).isEqualTo("0");
            var barrier=new java.util.concurrent.CyclicBarrier(2);
            java.util.concurrent.Callable<Boolean> transfer=() -> {
                barrier.await(5, java.util.concurrent.TimeUnit.SECONDS);
                return wallets.transfer("1001","1002",ONE_POINT,false,c -> null,(c,day) -> {
                    try(var q=c.createStatement()){q.execute("INSERT INTO llm.customers(user_id) VALUES ('1002')");}
                    assertThat(day).isNotNull();
                });
            };
            var a=pool.submit(transfer);
            var b=pool.submit(transfer);
            assertThat(java.util.List.of(a.get(),b.get())).containsExactlyInAnyOrder(true,false);
            assertThat(wallets.balance("1001").availablePoints()).isEqualTo("0");
            assertThat(wallets.balance("1002").availablePoints()).isEqualTo("1");
            assertThatThrownBy(() -> wallets.transfer("1001","1001",ONE_POINT,false,c -> null,(c,day) -> {}))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        try (var db=PgFixture.open(directory)) {
            var wallets=new PlatformWallet(db);
            assertThat(wallets.balance("1001").settledPoints()).isEqualTo("1");
            assertThat(wallets.balance("1002").settledPoints()).isEqualTo("1");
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
            assertThatThrownBy(() -> wallets.transfer("1001","missing",ONE_POINT,false,receipt,(c,day) -> {})).isInstanceOf(SQLException.class);
            assertThat(wallets.balance("1001").availablePoints()).isEqualTo("2");
            var real=db.connection();
            var lost=mock(Connection.class,delegatesTo(real));
            doAnswer(call -> {
                real.commit();
                throw new SQLException("reply lost","40003");
            }).when(lost).commit();
            doReturn(lost).when(owner).connection();
            assertThatThrownBy(() -> wallets.transfer("1001","1002",ONE_POINT,false,receipt,(c,day) -> {}))
                    .isInstanceOf(RuntimeDatabase.UnconfirmedCommit.class);
            assertThat(owner.admitting()).isFalse();
            assertThat(wallets.balance("1001").reconciling()).isTrue();
            assertThat(wallets.balance("1002").reconciling()).isTrue();
        }
        try (var db=PgFixture.open(directory); var c=db.connection(); var q=c.createStatement()) {
            var wallets=new PlatformWallet(db);
            assertThat(wallets.balance("1001").settledPoints()).isEqualTo("1");
            assertThat(wallets.balance("1002").settledPoints()).isEqualTo("1");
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
            assertThatThrownBy(() -> wallet.prepay("1001", ONE_POINT, funded -> busy.inTransaction(c -> {
                throw new AssertionError("Connection acquisition failed");
            }))).isInstanceOf(java.sql.SQLTransientConnectionException.class);
            assertThat(wallet.admission("1001")).isEqualTo(PlatformWallet.Admission.READY);
            assertThat(wallet.balance("1001").reservedPoints()).isEqualTo("0");

            // A statement error with no SQLState used to freeze the entire shared wallet.
            assertThatThrownBy(() -> wallet.prepay("1001", ONE_POINT, funded -> db.inTransaction(c -> {
                assertThat(funded).isTrue();
                wallet.debit(c, Map.of("1001", ONE_POINT));
                throw new SQLException("before commit");
            }))).hasMessage("before commit");
            assertThat(wallet.balance("1001").availablePoints()).isEqualTo("2");
            assertThat(wallet.adjust("1001", "1000", grant("1")).afterPoints()).isEqualTo("3");
            boolean paid = wallet.prepay("1001", ONE_POINT, funded -> db.inTransaction(c -> {
                wallet.debit(c, Map.of("1001", ONE_POINT));
                return new PlatformWallet.Purchase<>(funded, true);
            }));
            assertThat(paid).isTrue();
            assertThat(wallet.balance("1001").settledPoints()).isEqualTo("2");
        }
        try (var db = PgFixture.open(directory)) {
            assertThat(new PlatformWallet(db).balance("1001").settledPoints()).isEqualTo("2");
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
            wallet.prepay("1001", ONE_POINT, funded -> cleanup.inTransaction(c -> {
                wallet.debit(c, Map.of("1001", ONE_POINT));
                return new PlatformWallet.Purchase<>(true, true);
            }));
            assertThat(wallet.balance("1001").availablePoints()).isEqualTo("2");

            var underlying = db.connection();
            var lost = mock(Connection.class, delegatesTo(underlying));
            doAnswer(call -> {
                underlying.commit();
                throw new SQLException("no commit confirmation", "40003");
            }).when(lost).commit();
            var uncertain = withConnection(db, lost);
            assertThatThrownBy(() -> wallet.prepay("1001", ONE_POINT, funded -> uncertain.inTransaction(c -> {
                wallet.debit(c, Map.of("1001", ONE_POINT));
                return new PlatformWallet.Purchase<>(true, true);
            }))).isInstanceOf(RuntimeDatabase.UnconfirmedCommit.class);
            assertThat(wallet.balance("1001").reconciling()).isTrue();
            assertThat(wallet.balance("1001").availablePoints()).isNull();
            assertThat(wallet.admission("1001")).isEqualTo(PlatformWallet.Admission.RECONCILING);
            assertThatThrownBy(() -> wallet.adjust("1001","1000",grant("5"))).isInstanceOf(ServerException.class);
            assertThat(wallet.admission("1002")).isEqualTo(PlatformWallet.Admission.READY);
        }
        try (var db = PgFixture.open(directory)) {
            assertThat(new PlatformWallet(db).balance("1001").availablePoints()).isEqualTo("1");
        }
    }

    @Test void oneStatementPerBatchEvenWhenOnlySomeUsersCrossTheDay() throws Exception {
        try (var db=PgFixture.open(directory);var owner=PgFixture.maintenance(directory);var sql=owner.createStatement()) {
            var wallet=new PlatformWallet(db);
            sql.execute("""
                    INSERT INTO platform.users(user_id,ordinal,display_name,role_id,enabled,all_projects)
                    SELECT 'load'||i,100+i,'User'||i,'member',true,false FROM generate_series(1,100)i;
                    """);
            for (int size : new int[]{1,10,100,100}) {
                var batch=new java.util.LinkedHashMap<String,BigDecimal>();
                for (int i=size;i>=1;i--) batch.put("load"+i,BigDecimal.ONE);
                db.inTransaction(c -> {
                    db.requireOwner(c);
                    var calls=mock(Connection.class,delegatesTo(c));
                    wallet.debit(calls,batch);
                    verify(calls,times(1)).prepareStatement(anyString());
                    verify(calls,never()).createStatement();
                    return null;
                });
            }
            try (var r=sql.executeQuery("SELECT count(*) FROM platform.credit_days")) {
                assertThat(r.next() && r.getInt(1)==0).isTrue();
            }
            sql.execute("UPDATE platform.credit_accounts SET posting_day=posting_day-1 WHERE user_id='load7'");
            db.inTransaction(c -> {
                db.requireOwner(c);
                var charges=new java.util.HashMap<String,BigDecimal>();
                for (int i=1;i<=100;i++) charges.put("load"+i,BigDecimal.ONE);
                wallet.debit(c,charges);
                return null;
            });
            try (var r=sql.executeQuery("SELECT user_id,outgoing,closing FROM platform.credit_days")) {
                assertThat(r.next() && r.getString(1).equals("load7") && r.getInt(2)==3 && r.getInt(3)==-3).isTrue();
                assertThat(r.next()).isFalse();
            }
        }
    }

    @Test void clockIsReadOnlyAfterTheLastContendedAccountIsLocked() throws Exception {
        try (var db=PgFixture.open(directory);var owner=PgFixture.maintenance(directory);
             var sql=owner.createStatement();var exec=Executors.newVirtualThreadPerTaskExecutor()) {
            var wallet=new PlatformWallet(db);
            wallet.adjust("1001","1000",grant("3"));
            wallet.adjust("1002","1000",grant("4"));
            owner.setAutoCommit(false);
            sql.execute("SELECT FROM platform.credit_accounts WHERE user_id='1002' FOR UPDATE");
            var writer=exec.submit(() -> db.inTransaction(c -> {
                db.requireOwner(c);
                return wallet.debit(c,Map.of("1001",ONE_POINT,"1002",ONE_POINT));
            }));
            long end=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
            long release;
            try {
                while (true) {
                    try (var r=sql.executeQuery("""
                            SELECT EXISTS (SELECT FROM pg_locks WHERE NOT granted AND locktype='transactionid'
                              AND transactionid IN (SELECT transactionid FROM pg_locks WHERE pid=pg_backend_pid() AND granted))
                            """)) {
                        if (r.next() && r.getBoolean(1)) break;
                    }
                    if (System.nanoTime()>end) fail("Expected a blocked transfer");
                    Thread.sleep(5);
                }
                try(var r=sql.executeQuery("SELECT floor(extract(epoch FROM clock_timestamp())*1000)::bigint")) {
                    r.next(); release=r.getLong(1);
                }
            } finally { owner.rollback(); }
            var posting=writer.get(10,java.util.concurrent.TimeUnit.SECONDS);
            try(var r=sql.executeQuery("SELECT count(DISTINCT updated_at),min(updated_at),min(posting_day) FROM platform.credit_accounts")) {
                assertThat(r.next() && r.getInt(1)==1 && r.getLong(2)>=release).isTrue();
                assertThat(r.getObject(3,java.time.LocalDate.class)).isEqualTo(posting.day());
            }
        }
    }

    @Test void oneClockSampleSeparatesLateCommitFromAnActualPostMidnightPosting() throws Exception {
        try (var db=PgFixture.open(directory);var admin=PgFixture.maintenance(directory);var q=admin.createStatement();
             var earlier=db.connection();var later=db.connection()) {
            // Put a real site midnight three seconds ahead, without changing the system
            // clock, replacing the posting function or installing a production test hook.
            java.time.Instant midnight;
            try(var row=q.executeQuery("SELECT clock_timestamp()")) {
                row.next();
                midnight=row.getTimestamp(1).toInstant().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).plusSeconds(3);
            }
            int displacement=43200-(int)Math.floorMod(midnight.getEpochSecond()+43200,86400L);
            var offset=java.time.ZoneOffset.ofTotalSeconds(displacement);
            var day=midnight.atOffset(offset).toLocalDate();
            var wallet=new PlatformWallet(db,java.util.Optional.of(new PlatformWallet.InitialZone(offset)));
            wallet.adjust("1001","1000",grant("5"));
            earlier.setAutoCommit(false); later.setAutoCommit(false);
            db.requireOwner(earlier);
            db.requireOwner(later);
            var before=wallet.debit(earlier,Map.of("1001",ONE_POINT));
            assertThat(before.day()).isEqualTo(day.minusDays(1));
            try(var r=q.executeQuery("SELECT balance FROM platform.credit_accounts WHERE user_id='1001'")){
                assertThat(r.next()).isTrue();
                assertThat(r.getBigDecimal(1)).isEqualByComparingTo(ONE_POINT.multiply(BigDecimal.valueOf(5)));
            }
            long wait=java.time.Duration.between(java.time.Instant.now(),midnight).toMillis();
            if(wait>0) Thread.sleep(wait+30);
            earlier.commit();
            // The transaction was opened before midnight but its wallet write is later.
            var after=wallet.debit(later,Map.of("1001",ONE_POINT));
            assertThat(after.day()).isEqualTo(day);
            later.commit();
            try(var r=q.executeQuery("SELECT posting_day,closing,version FROM platform.credit_days")) {
                assertThat(r.next() && r.getObject(1,java.time.LocalDate.class).equals(before.day())).isTrue();
                assertThat(r.getBigDecimal(2)).isEqualByComparingTo(ONE_POINT.multiply(BigDecimal.valueOf(4)));
                assertThat(r.getInt(3)).isEqualTo(2);
            }
        }
    }

    @Test void hotAccountSettlesWhileTheSameUserAdjustsAndTransfers() throws Exception {
        try (var db=PgFixture.open(directory); var workers=Executors.newVirtualThreadPerTaskExecutor();
             var admin=PgFixture.maintenance(directory);var sql=admin.createStatement()) {
            var wallet=new PlatformWallet(db);
            wallet.adjust("1001","1000",grant("500"));
            int n=100;
            var barrier=new java.util.concurrent.CyclicBarrier(3);
            var debits=workers.submit(()->{
                barrier.await(5,java.util.concurrent.TimeUnit.SECONDS);
                for (int i=0;i<n;i++) {
                    wallet.pending("1001",ONE_POINT);
                    db.inTransaction(c -> {
                        db.requireOwner(c);
                        wallet.debit(c,Map.of("1001",ONE_POINT));
                        return null;
                    });
                    wallet.confirmed("1001",ONE_POINT);
                }
                return true;
            });
            var transfers=workers.submit(()->{
                barrier.await(5,java.util.concurrent.TimeUnit.SECONDS);
                for (int i=0;i<n;i++) assertThat(wallet.transfer("1001","1002",ONE_POINT,false,
                        c -> null,(c,day) -> assertThat(day).isNotNull())).isTrue();
                return true;
            });
            var adjustments=workers.submit(()->{
                barrier.await(5,java.util.concurrent.TimeUnit.SECONDS);
                for (int i=0;i<n;i++)
                    assertThat(wallet.adjust("1001","1000",grant("1")).applied()).isTrue();
                return true;
            });
            int waits=0;
            long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
            while (!(adjustments.isDone() && transfers.isDone() && debits.isDone())) {
                if (System.nanoTime()>deadline) fail("Contended wallet failed to drain");
                try(var r=sql.executeQuery("""
                        SELECT count(*) FROM pg_locks l JOIN pg_stat_activity a USING(pid)
                        WHERE NOT l.granted AND a.datname=current_database()
                        """)) {
                    r.next(); waits+=r.getInt(1);
                }
                Thread.sleep(5);
            }
            assertThat(adjustments.get() && transfers.get() && debits.get()).isTrue();
            assertThat(wallet.balance("1001").availablePoints()).isEqualTo("400");
            assertThat(wallet.balance("1002").settledPoints()).isEqualTo("100");
            assertThat(wallet.balance("1001").pendingPoints()).isEqualTo("0");
            try (var r=sql.executeQuery("SELECT balance,incoming,outgoing,version FROM platform.credit_accounts WHERE user_id='1001'")) {
                assertThat(r.next()).isTrue();
                assertThat(PlatformWallet.points(r.getBigDecimal(1))).isEqualTo("400");
                assertThat(PlatformWallet.points(r.getBigDecimal(2))).isEqualTo("600");
                assertThat(PlatformWallet.points(r.getBigDecimal(3))).isEqualTo("200");
                assertThat(r.getLong(4)).isEqualTo(301);
            }
            System.out.println("HOT_WALLET transactions=300 sampleIntervalMs=5 waitingLocksObserved="+waits);
        }
    }

    @Test void concurrentReplayPendingConsumptionAndRestart() throws Exception {
        var first=grant("10");
        try (var db=PgFixture.open(directory); var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var accounts=new PlatformWallet(db);
            assertThat(accounts.balance("1001").availablePoints()).isEqualTo("0");
            var requests=java.util.stream.IntStream.range(0,12).mapToObj(i ->
                    pool.submit(() -> accounts.adjust("1001","1000",first))).toList();
            for (var result : requests) assertThat(result.get().afterPoints()).isEqualTo("10");
            assertThatThrownBy(() -> accounts.adjust("1001","1002",first)).isInstanceOf(ServerException.class);
            var debit=new BigDecimal("20000000000000001");
            accounts.pending("1001",debit);
            var correction=new PlatformWallet.Adjustment(UUID.randomUUID().toString(),"correction","-8","correction",null);
            assertThat(accounts.adjust("1001","1000",correction).applied()).isFalse();
            accounts.adjust("1001","1000",grant("20"));
            assertThat(accounts.adjust("1001","1000",correction).applied()).isFalse();
            assertThat(accounts.balance("1001").availablePoints()).isEqualTo("27.9999999999999999");
            assertThatThrownBy(() -> db.inTransaction(c -> {
                accounts.debit(c,Map.of("1001",debit));
                throw new SQLException("rollback");
            })).isInstanceOf(SQLException.class);
            db.inTransaction(c -> { accounts.debit(c,Map.of("1001",debit)); return null; });
            accounts.confirmed("1001",debit);
            assertThat(accounts.balance("1001").pendingPoints()).isEqualTo("0");
            var page=accounts.history("1001",null,2);
            assertThat(page.rows()).hasSize(2);
            assertThat(accounts.history("1001",page.nextCursor(),2).rows()).hasSize(1);
        }
        try (var db=PgFixture.open(directory)) {
            var accounts=new PlatformWallet(db);
            assertThat(accounts.adjust("1001","1000",first).afterPoints()).isEqualTo("10");
            assertThat(accounts.balance("1001").availablePoints()).isEqualTo("27.9999999999999999");
        }
    }
}
