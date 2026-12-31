package com.xa.mass.server.credits;

import com.xa.mass.server.assembly.controlplane.PgFixture;
import com.xa.mass.server.error.ServerException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.*;
import java.util.*;

import static org.assertj.core.api.Assertions.*;

class WalletReconciliationTest {
    @TempDir Path root;
    static PlatformWallet.Adjustment change(String value) {
        return new PlatformWallet.Adjustment(UUID.randomUUID().toString(),
                value.startsWith("-") ? "correction" : "topup",value,"fixture",null);
    }

    @Test void actualBalancesGrossReceiptsAndIndependentCoverage() throws Exception {
        try (var db=PgFixture.open(root); var owner=PgFixture.maintenance(root); var s=owner.createStatement()) {
            var wallet=new PlatformWallet(db,Optional.of(new PlatformWallet.InitialZone(ZoneId.of("America/New_York"))));
            var reports=new WalletReconciliation(db,wallet);
            var day=wallet.calendar().firstDay();
            var top=change("10");
            wallet.adjust("1001","1000",top);
            wallet.adjust("1001","1000",top);
            wallet.adjust("1001","1000",change("-10"));
            var rejected=change("-1");
            assertThat(wallet.adjust("1001","1000",rejected).applied()).isFalse();
            wallet.adjust("1002","1000",change("5"));
            var page=reports.overview("admin",day,day,"all",null,null,1);
            assertThat(page.period().partialHistory()).isTrue();
            assertThat(page.discrepancies()).isZero();
            assertThat(page.totals().incomingPoints()).isEqualTo("15");
            assertThat(page.totals().outgoingPoints()).isEqualTo("10");
            assertThat(page.totals().closingPoints()).isEqualTo("5");
            assertThat(page.nextCursor()).isNotNull();
            assertThat(reports.overview("admin",day,day,"all",null,page.nextCursor(),1).rows().getFirst().userId())
                    .isNotEqualTo(page.rows().getFirst().userId());
            assertThatThrownBy(()->reports.overview("other",day,day,"all",null,page.nextCursor(),1))
                    .isInstanceOf(ServerException.class);
            assertThatThrownBy(()->reports.overview("admin",day.minusDays(62),day,"all",null,null,1))
                    .isInstanceOf(ServerException.class);
            assertThat(reports.statement("1001",day.minusDays(5),day.minusDays(1)).account().amounts()).isNull();
            var first=reports.receipts("admin","1001",day,"all",null,1);
            var second=reports.receipts("admin","1001",day,"all",first.nextCursor(),1);
            assertThat(second.rows()).hasSize(1).doesNotContainAnyElementsOf(first.rows());
            assertThat(second.nextCursor()).isNull();
            assertThatThrownBy(()->reports.receipts("admin","1002",day,"all",first.nextCursor(),1))
                    .isInstanceOf(ServerException.class);

            // Net movement still matches. A balance-only implementation misses both omissions.
            s.executeUpdate("DELETE FROM platform.credit_adjustments WHERE user_id='1001' AND applied");
            var result=reports.overview("admin",day,day,"difference",null,null,20);
            assertThat(result.discrepancies()).isOne();
            assertThat(result.rows()).hasSize(1);
            var problem=result.rows().getFirst().amounts();
            assertThat(problem.incomingDifferencePoints()).isEqualTo("10");
            assertThat(problem.outgoingDifferencePoints()).isEqualTo("10");
            assertThat(problem.balanceDifferencePoints()).isEqualTo("0");

            s.executeUpdate("UPDATE platform.credit_accounts SET balance=balance+"+
                    "CASE WHEN user_id='1001' THEN 1 ELSE -1 END");
            var opposite=reports.overview("admin",day,day,"difference",null,null,20);
            assertThat(opposite.discrepancies()).isEqualTo(2);
            assertThat(opposite.totals().discrepancyDays()).isOne();
            assertThat(opposite.totals().balanceDifferencePoints()).isEqualTo("0");
            assertThat(opposite.rows().getFirst().amounts().balanceDifferencePoints()).isEqualTo("0.0000000000000001");
            try(var r=s.executeQuery("SELECT count(*) FROM platform.credit_days")) {
                assertThat(r.next() && r.getLong(1)==0).isTrue();
            }
        }
        try (var db=PgFixture.open(root)) {
            assertThat(new PlatformWallet(db).calendar().zone()).isEqualTo(ZoneId.of("America/New_York"));
        }
    }

    @Test void receiptsSummarizeTheirOwnCutAcrossFiltersAndPageTurns() throws Exception {
        try (var db=PgFixture.open(root)) {
            var wallet=new PlatformWallet(db,Optional.of(new PlatformWallet.InitialZone(ZoneId.of("UTC+08:00"))));
            var day=wallet.calendar().firstDay();
            var reports=new WalletReconciliation(db,wallet);
            var before=reports.statement("1001",day,day);
            assertThat(before.period().zone()).isEqualTo("UTC+08:00");
            assertThat(before.period().fixedSeconds()).isEqualTo(28800L);
            assertThat(before.days().getFirst().amounts().sourcesPoints()).isEmpty();
            wallet.adjust("1001","1000",change("5"));
            wallet.adjust("1001","1000",change("2"));
            var first=reports.receipts("admin","1001",day,"topup",null,1);
            assertThat(first.rows()).hasSize(1);
            assertThat(first.dayAmounts().sourcesPoints()).containsEntry("topup","7");
            wallet.adjust("1001","1000",change("-1"));
            var next=reports.receipts("admin","1001",day,"topup",first.nextCursor(),1);
            assertThat(next.rows()).hasSize(1).doesNotContainAnyElementsOf(first.rows());
            assertThat(next.dayAmounts().sourcesPoints()).containsEntry("topup","7").containsEntry("correction_out","-1");
            assertThat(next.dayAmounts().closingPoints()).isEqualTo("6");
            assertThat(first.dayAmounts().closingPoints()).isEqualTo("7");
            assertThat(reports.receipts("admin","1001",day,"finished",null,1).dayAmounts()).isNull();
        }
    }

    @Test void fixedOffsetsAreNotInterpretedAsPosixOffsetsAndCannotChangeOnRestart() throws Exception {
        var zone=ZoneOffset.of("-10:30");
        try (var db=PgFixture.open(root)) {
            var wallet=new PlatformWallet(db,Optional.of(new PlatformWallet.InitialZone(zone)));
            var first=wallet.calendar();
            assertThat(first.firstDay()).isEqualTo(first.started().atZone(zone).toLocalDate());
            wallet.adjust("1001","1000",change("5"));
            var result=new WalletReconciliation(db,wallet).statement("1001",first.firstDay(),first.firstDay());
            assertThat(result.account().amounts().closingPoints()).isEqualTo("5");
            assertThat(result.account().amounts().discrepancyDays()).isZero();
        }
        try (var db=PgFixture.open(root)) {
            var wallet=new PlatformWallet(db);
            assertThat(wallet.calendar().zone()).isEqualTo(zone);
            assertThat(wallet.calendar().offset()).isEqualTo(-37800L);
        }
    }

    @Test void aMissingCalendarCannotTurnAUsedDatabaseIntoANewCutover() throws Exception {
        try (var db=PgFixture.open(root);var owner=PgFixture.maintenance(root);var sql=owner.createStatement()) {
            var wallet=new PlatformWallet(db);
            wallet.adjust("1001","1000",change("12"));
            sql.execute("DELETE FROM platform.credit_calendar");
        }
        try (var db=PgFixture.open(root)) {
            assertThatThrownBy(() -> new PlatformWallet(db)).isInstanceOf(SQLException.class)
                    .hasMessageContaining("Missing wallet calendar");
        }
    }

    @Test void sameDirectionSubstitutionNeedsOriginalEvidenceAndMissingSourcesMustNotDisappear() throws Exception {
        try (var db=PgFixture.open(root);var owner=PgFixture.maintenance(root);var sql=owner.createStatement()) {
            var wallet=new PlatformWallet(db);
            var reports=new WalletReconciliation(db,wallet);
            var day=wallet.calendar().firstDay();
            wallet.adjust("1001","1000",change("10"));
            sql.execute("""
                    INSERT INTO platform.credit_adjustments(request_id,user_id,actor,kind,delta,reason,reference,
                        balance_before,balance_after,applied,created_at,posting_day)
                    SELECT gen_random_uuid(),'1002','1000','topup',3,'isolated fault','',0,3,true,1,first_day
                    FROM platform.credit_calendar
                    """);
            var receiptOnly=reports.overview("admin",day,day,"difference",null,null,20);
            assertThat(receiptOnly.rows()).singleElement().extracting(WalletReconciliation.Account::userId).isEqualTo("1002");
            assertThat(receiptOnly.totals().incomingDifferencePoints()).isEqualTo("-0.0000000000000003");
            db.inTransaction(c -> {
                db.requireOwner(c);
                wallet.debit(c,Map.of("1001",new BigDecimal("50000000000000000")));
                return null;
            });
            assertThat(reports.statement("1001",day,day).account().amounts().outgoingDifferencePoints()).isEqualTo("5");
            // A synthetic purchase can explain the same total debit. The wallet must not
            // claim that application attribution was independently verified.
            sql.execute("""
                    INSERT INTO batch_checks.task_charges(ledger_id,task_id,request_id,user_id,actor,check_id,
                        unit_usd,quantity,amount,charged_task,created_at,balance_before,balance_after,posting_day)
                    SELECT gen_random_uuid(),'task-a',gen_random_uuid(),'1001','1001','test',1,5,50000000000000000,
                        'task-a',1,100000000000000000,50000000000000000,first_day FROM platform.credit_calendar
                    """);
            var explained=reports.statement("1001",day,day).account().amounts();
            assertThat(explained.discrepancyDays()).isZero();
            assertThat(explained.sourcesPoints()).containsEntry("batch","-5").doesNotContainKey("llm");
            assertThat(reports.receipts("manager","1001",day,"batch",null,20).rows().getFirst().related()).isEqualTo("task-a");
        }
    }

    @Test void damagedNextOpeningCannotReplaceEitherDaysRecordedBalances() throws Exception {
        try (var db=PgFixture.open(root); var owner=PgFixture.maintenance(root); var s=owner.createStatement()) {
            new PlatformWallet(db);
            s.execute("UPDATE platform.credit_calendar SET started=started-interval '5 days',first_day=first_day-5");
            var wallet=new PlatformWallet(db);
            var reports=new WalletReconciliation(db,wallet);
            var today=wallet.calendar().firstDay().plusDays(5);
            var first=today.minusDays(2);
            wallet.adjust("1001","1000",change("100"));
            s.execute("UPDATE platform.credit_accounts SET posting_day=posting_day-2;"+
                    "UPDATE platform.credit_adjustments SET posting_day=posting_day-2");
            wallet.adjust("1001","1000",change("20"));
            // Damage just the second opening. The archived close and active balance are untouched.
            s.execute("UPDATE platform.credit_accounts SET opening=900000000000000000 WHERE user_id='1001'");
            var left=reports.statement("1001",first,first);
            var right=reports.statement("1001",today,today);
            var both=reports.statement("1001",first,today);
            assertThat(left.account().amounts().closingPoints()).isEqualTo("100");
            assertThat(left.account().amounts().balanceDifferencePoints()).isEqualTo("0");
            assertThat(left.days().getFirst().amounts()).isEqualTo(both.days().getFirst().amounts());
            assertThat(right.account().amounts().openingPoints()).isEqualTo("90");
            assertThat(right.account().amounts().closingPoints()).isEqualTo("120");
            assertThat(right.days().getFirst().amounts()).isEqualTo(both.days().getLast().amounts());
            assertThat(both.account().amounts().brokenContinuity()).isTrue();
            assertThat(both.account().amounts().closingPoints()).isEqualTo("120");
            assertThat(reports.overview("admin",first,first,"all",null,null,10).totals().closingPoints()).isEqualTo("100");
            var gap=reports.statement("1001",first.plusDays(1),first.plusDays(1));
            assertThat(gap.account().amounts().openingPoints()).isNull();
            assertThat(gap.account().amounts().closingPoints()).isNull();
            assertThat(gap.account().amounts().balanceDifferencePoints()).isNull();
            assertThat(gap.account().amounts().brokenContinuity()).isTrue();
            assertThat(reports.overview("admin",first,today,"incomplete",null,null,10).rows())
                    .extracting(WalletReconciliation.Account::userId).containsExactly("1001");
            assertThat(gap.days().getFirst().amounts()).isEqualTo(both.days().get(1).amounts());
            assertThat(reports.overview("admin",first,first.plusDays(1),"all",null,null,10)
                    .totals().closingPoints()).isNull();
        }
    }

    @Test void sparseDaysIdleCarryIndependentSequenceAndRollback() throws Exception {
        try (var db=PgFixture.open(root); var owner=PgFixture.maintenance(root); var s=owner.createStatement()) {
            new PlatformWallet(db);
            s.execute("UPDATE platform.credit_calendar SET started=started-interval '31 days',first_day=first_day-31");
            var wallet=new PlatformWallet(db);
            var reports=new WalletReconciliation(db,wallet);
            var today=wallet.calendar().firstDay().plusDays(31);
            wallet.adjust("1001","1000",change("8"));
            wallet.adjust("1002","1000",change("4"));
            s.execute("UPDATE platform.credit_accounts SET posting_day=posting_day-20 WHERE user_id='1001';"+
                    "UPDATE platform.credit_adjustments SET posting_day=posting_day-20 WHERE user_id='1001'");
            assertThatThrownBy(()->db.inTransaction(c -> {
                wallet.debit(c,Map.of("1001",BigDecimal.ONE,"1002",BigDecimal.ONE));
                throw new SQLException("rollback");
            })).hasMessage("rollback");
            try (var r=s.executeQuery("SELECT count(*) FROM platform.credit_days")) {
                assertThat(r.next() && r.getLong(1)==0).isTrue();
            }
            wallet.adjust("1001","1000",change("-3"));
            var statement=reports.statement("1001",today.minusDays(21),today);
            assertThat(statement.days()).hasSize(22);
            assertThat(statement.account().amounts().discrepancyDays()).isZero();
            assertThat(statement.account().amounts().closingPoints()).isEqualTo("5");
            var idle=reports.statement("1001",today.minusDays(18),today.minusDays(3));
            assertThat(idle.days()).hasSize(16).allSatisfy(d -> {
                assertThat(d.amounts().openingPoints()).isEqualTo("8");
                assertThat(d.amounts().closingPoints()).isEqualTo("8");
            });
            assertThat(s.executeUpdate("DELETE FROM platform.credit_days")).isOne();
            assertThat(reports.statement("1001",today.minusDays(2),today).account().amounts().brokenContinuity()).isTrue();
            s.execute("UPDATE platform.credit_accounts SET posting_day=posting_day+1 WHERE user_id='1002'");
            assertThatThrownBy(()->wallet.adjust("1002","1000",change("1"))).isInstanceOf(ServerException.class);
            assertThat(wallet.balance("1002").settledPoints()).isEqualTo("4");
        }
    }
}
