package com.xa.mass.scenario.batchchecks;

import com.xa.mass.server.assembly.controlplane.RuntimeDatabase;
import com.xa.mass.server.credits.PlatformWallet;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import java.math.BigDecimal;
import java.sql.*;
import java.util.Map;
import java.util.UUID;

/** One durable decision per approval intent. The scope of a successful purchase is the entire Task. */
public final class BatchChargeStore {
    public record Start(String requestId, String ledgerRequestId, String userId, String actorUserId,
                        long itemCount, BatchCharge business) {
        public Start {
            requestId = PlatformWallet.requestId(requestId);
            ledgerRequestId = PlatformWallet.requestId(ledgerRequestId);
            userId = PlatformWallet.userId(userId);
            actorUserId = PlatformWallet.userId(actorUserId);
            if (itemCount < 1 || itemCount > 9_007_199_254_740_991L || business == null)
                throw new IllegalArgumentException("Invalid Batch Checks approval");
        }
    }
    public record Charge(String requestId, String taskId, String checkId, String userId, String actorUserId,
                         long quantity, String unitPricePoints, String amountPoints, long createdAtMillis, long sequence,
                         String balanceBeforePoints, String balanceAfterPoints) {}
    public record Payment(String status, Charge transaction, String rejectionCode) {}

    private final RuntimeDatabase database;
    private final PlatformWallet accounts;

    public BatchChargeStore(RuntimeDatabase database, PlatformWallet accounts) {
        this.database=database;
        this.accounts=accounts;
    }

    public Payment receipt(Start start) {
        try (var c=database.connection()) {
            return find(c,start);
        } catch (SQLException failed) { throw unavailable(failed); }
    }
    private static Payment find(Connection c, Start start) throws SQLException {
        try (var query=c.prepareStatement("SELECT * FROM batch_checks.task_charges WHERE ledger_id=?")) {
            query.setObject(1,UUID.fromString(start.ledgerRequestId()));
            try (var r=query.executeQuery()) {
                if (!r.next()) return new Payment("not_observed", null, null);
                var b=start.business();
                if (!start.userId().equals(r.getString("user_id")) || !b.taskId().equals(r.getString("task_id"))
                        || !start.actorUserId().equals(r.getString("actor")) || !start.requestId().equals(r.getString("request_id"))
                        || !b.checkId().equals(r.getString("check_id")) || b.quantity()!=r.getLong("quantity")
                        || b.unitPrice()!=r.getBigDecimal("unit_usd").movePointRight(6).longValueExact()
                        || units(start).compareTo(r.getBigDecimal("amount"))!=0) throw new SQLException("Conflicting purchase");
                if(r.getString("charged_task")==null) return new Payment("rejected",null,"insufficient_balance");
                return new Payment("applied",new Charge(start.ledgerRequestId(),b.taskId(),
                        b.checkId(), start.userId(),start.actorUserId(),b.quantity(),b.unitPricePoints(),
                        PlatformWallet.points(units(start)),r.getLong("created_at"),r.getLong("sequence"),
                        PlatformWallet.points(r.getBigDecimal("balance_before")),PlatformWallet.points(r.getBigDecimal("balance_after"))),null);
            }
        }
    }
    private static BigDecimal units(Start start) {
        return BigDecimal.valueOf(start.business().amount()).movePointRight(10);
    }
    public Payment debit(Start start) {
        var amount=units(start);
        var b=start.business();
        try {
            return accounts.prepay(start.userId(),amount,funded->database.inTransaction(c->{
                database.requireOwner(c);
                var prior=find(c,start);
                if (!prior.status().equals("not_observed")) return new PlatformWallet.Purchase<>(prior,false);
                var posted=funded ? accounts.debit(c,Map.of(start.userId(),amount)) : null;
                BigDecimal after=funded ? posted.balance() : accounts.postedIn(c,start.userId());
                try (var insert=c.prepareStatement("""
                        INSERT INTO batch_checks.task_charges
                        (ledger_id,task_id,request_id,user_id,actor,check_id,unit_usd,quantity,amount,charged_task,created_at,balance_before,balance_after,posting_day)
                        VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                        """)) {
                    insert.setObject(1,UUID.fromString(start.ledgerRequestId()));
                    insert.setString(2,b.taskId());
                    insert.setObject(3,UUID.fromString(start.requestId()));
                    insert.setString(4,start.userId()); insert.setString(5,start.actorUserId());
                    insert.setString(6,b.checkId()); insert.setBigDecimal(7,BigDecimal.valueOf(b.unitPrice(),6));
                    insert.setLong(8,b.quantity()); insert.setBigDecimal(9,amount);
                    insert.setString(10,funded ? b.taskId() : null); insert.setLong(11,System.currentTimeMillis());
                    insert.setBigDecimal(12,funded ? after.add(amount) : after);
                    insert.setBigDecimal(13,after);
                    insert.setObject(14,funded ? posted.day() : null);
                    insert.executeUpdate();
                }
                return new PlatformWallet.Purchase<>(find(c,start),funded);
            }));
        } catch(SQLException failed) {
            if ("23505".equals(failed.getSQLState())) throw new ServerException(ServerErrorCode.CREDIT_ADJUSTMENT_CONFLICT,
                    "batchCharges.debit","Task has an existing charge",failed);
            throw unavailable(failed);
        }
    }
    private static ServerException unavailable(SQLException failure) {
        return new ServerException(ServerErrorCode.CREDIT_UNAVAILABLE,"batchCharges.receipt",null,failure);
    }
}
