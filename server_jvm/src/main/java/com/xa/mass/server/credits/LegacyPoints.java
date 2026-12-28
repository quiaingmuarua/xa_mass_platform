package com.xa.mass.server.credits;

import com.xa.mass.kernel.redis.RedisKeyspace;
import com.xa.mass.kernel.task.redis.RedisTaskResourceCatalog;
import com.xa.mass.kernel.score.redis.RedisTaskScoreBandCore;
import com.xa.mass.kernel.score.TaskScoreBandCore.TaskScoreBand;
import io.lettuce.core.RedisClient;
import io.lettuce.core.ScanArgs;
import io.lettuce.core.ScanCursor;
import io.lettuce.core.api.sync.RedisCommands;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;

/** Only the database command reads the former point ledger. No Runtime bean or point mutations. */
public final class LegacyPoints {
    private LegacyPoints() {}
    public record Start(String requestId, String ledgerRequestId, String userId, String actorUserId,
                        long itemCount, LegacyPointModels.BusinessCharge business) {
        public Start {
            requestId = LegacyPointModels.requestId(requestId); ledgerRequestId = LegacyPointModels.requestId(ledgerRequestId);
            userId = LegacyPointModels.userId(userId); actorUserId = LegacyPointModels.userId(actorUserId);
            if (itemCount < 1 || itemCount > LegacyPointModels.MAX_POINTS || business == null)
                throw new IllegalArgumentException("Invalid Task credit intent");
        }
    }

    @FunctionalInterface public interface Archive {
        void save(String id, Map<String,String> fields) throws Exception;
    }

    public static void inspect(RedisKeyspace scope, String url, Archive archive) throws Exception {
        if (url==null || url.isBlank()) throw new IllegalArgumentException("Bound Redis is required for point migration");
        var client=RedisClient.create(url);
        String base=scope.base();
        String accounts=base+":server:credits:account:";
        String intents=base+":server:task-credit-start:";
        int[] totals=new int[3];
        try (var connection=client.connect(); var tasks=new RedisTaskResourceCatalog(client,scope);
             var scores=new RedisTaskScoreBandCore(client,scope)) {
            var redis=connection.sync();
            walk(redis,accounts+"*",key->{
                String user=LegacyPointModels.userId(key.substring(accounts.length()));
                var fields=redis.hgetall(key);
                verify(user,fields);
                if (archive!=null) archive.save(user,fields);
                totals[0]++;
            });
            walk(redis,base+":task:*:descriptor",key->{
                String task=key.substring((base+":task:").length(),key.length()-":descriptor".length());
                var ids=List.of(task);
                var descriptor=tasks.loadTaskAllocationDescriptors(ids).get(task);
                if (descriptor==null || !"batch-checks".equals(descriptor.metadata().get("scenario"))) return;
                var score=scores.getScoreStates(ids).get(task);
                if (score==null || score.band()==TaskScoreBand.PRE_REVIEW)
                    throw new IllegalStateException("Resolve pending Batch Checks task before cutover: "+task);
                totals[1]++;
            });
            var json=JsonMapper.builder().build();
            walk(redis,intents+"*",key->{
                var active=redis.hget(key,"active");
                var start=json.readValue(redis.hget(key,"request:"+CreditAccountValidator.requireUuid(active)),Start.class);
                String user=LegacyPointModels.userId(start.userId());
                var receipt=redis.hget(accounts+user,"request:"+start.ledgerRequestId());
                if (receipt==null) throw new IllegalStateException("Reconcile unknown Batch Checks charge: "+start.business().taskId());
                var decision=CreditAccountValidator.decodeReceipt(receipt,
                        CreditAccountValidator.parseNonNegativeSafeInt(redis.hget(accounts+user,"sequence")));
                if (!decision.fingerprint().equals(LegacyPointModels.fingerprint(start.actorUserId(),
                        new LegacyPointModels.Debit(start.ledgerRequestId(),start.business()))))
                    throw CreditAccountValidator.corrupt();
                if (decision.isApplied()) {
                    var tx=CreditAccountValidator.decodeTransaction(redis.hget(accounts+user,"transaction:"+decision.sequence()),
                            user,decision.sequence());
                    if (!start.business().equals(tx.business()) || !start.actorUserId().equals(tx.actorUserId()))
                        throw CreditAccountValidator.corrupt();
                }
                totals[2]++;
            });
        } finally { client.shutdown(); }
        System.out.printf("{\"pointAccounts\":%d,\"priorTasks\":%d,\"verifiedStarts\":%d}%n",totals[0],totals[1],totals[2]);
    }

    @FunctionalInterface private interface Scan { void accept(String key) throws Exception; }
    private static void walk(RedisCommands<String,String> redis,String pattern,Scan scan) throws Exception {
        var cursor=ScanCursor.INITIAL;
        var args=new ScanArgs().match(pattern).limit(500);
        do {
            var page=redis.scan(cursor,args);
            for (var key : page.getKeys()) scan.accept(key);
            cursor=page;
        } while(!cursor.isFinished());
    }

    static void verify(String user,Map<String,String> fields) {
        long end=CreditAccountValidator.parseNonNegativeSafeInt(fields.get("sequence"));
        long balance=CreditAccountValidator.parseNonNegativeSafeInt(fields.get("balance"));
        long updated=CreditAccountValidator.parseNonNegativeSafeInt(fields.get("updatedAtMillis"));
        if(end>fields.size()) throw CreditAccountValidator.corrupt();
        long last=0;
        var expected=new HashSet<>(List.of("balance","sequence","updatedAtMillis"));
        for(long i=1;i<=end;i++){
            String field="transaction:"+i;
            expected.add(field);
            var tx=CreditAccountValidator.decodeTransaction(fields.get(field),user,i);
            var receipt=CreditAccountValidator.decodeReceipt(fields.get("request:"+tx.requestId()),end);
            String fingerprint=tx.business()==null
                    ? LegacyPointModels.fingerprint(tx.actorUserId(),new LegacyPointModels.Adjustment(tx.requestId(),tx.delta(),tx.reason()))
                    : LegacyPointModels.fingerprint(tx.actorUserId(),new LegacyPointModels.Debit(tx.requestId(),tx.business()));
            if(!receipt.fingerprint().equals(fingerprint) || !receipt.isApplied() || receipt.sequence()!=i || tx.balanceBefore()!=last
                    || i==end && tx.createdAtMillis()!=updated) throw CreditAccountValidator.corrupt();
            last=tx.balanceAfter();
            if(tx.business()!=null) {
                String link=CreditAccountValidator.businessField(tx.business());
                if(!tx.requestId().equals(fields.get(link))) throw CreditAccountValidator.corrupt();
                expected.add(link);
            }
        }
        for(var field:fields.keySet()) if(field.startsWith("request:")){
            String id=CreditAccountValidator.requireUuid(field.substring(8));
            var r=CreditAccountValidator.decodeReceipt(fields.get(field),end);
            if(r.isApplied() && !id.equals(CreditAccountValidator.decodeTransaction(
                    fields.get("transaction:"+r.sequence()),user,r.sequence()).requestId()))
                throw CreditAccountValidator.corrupt();
            expected.add(field);
        }
        if(balance!=last || !fields.keySet().equals(expected)) throw CreditAccountValidator.corrupt();
    }
}
