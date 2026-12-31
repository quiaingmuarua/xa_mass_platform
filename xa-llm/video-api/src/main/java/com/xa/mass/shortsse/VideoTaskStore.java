package com.xa.mass.shortsse;

import io.swagger.v3.oas.annotations.media.Schema;
import com.xa.mass.server.assembly.controlplane.RuntimeDatabase;
import com.xa.mass.shortsse.VideoExchange.Origin;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Connection;
import java.math.BigDecimal;
import java.time.LocalDate;
import com.xa.mass.server.credits.PlatformWallet;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.worker.javase.Consumption;
import static com.xa.mass.server.credits.PlatformWallet.points;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;
import static com.xa.mass.shortsse.SeedanceProtocol.JSON;

/** A durable video belongs to a user and a stable personal key, not to an RPC item or rotating service task. */
final class VideoTaskStore {
    record Task(String id, String user, String key, String model, String requested, String channel,
                Origin origin, String upstream, String state, long submitted, long created, long updated,
                Map<String,Object> details, Long completion, Long total, String error,
                VideoPricing.Quote quote, String review, Long checked, Long finished, boolean late, boolean deleted, Receipt receipt) {
        Task withReceipt(Receipt posted) {
            return new Task(id,user,key,model,requested,channel,origin,upstream,state,submitted,created,updated,details,
                    completion,total,error,quote,review,checked,finished,late,deleted,posted);
        }
        boolean funded() { return quote!=null && quote.funded(); }
        boolean unresolved() { return funded() && receipt==null && review!=null; }
        PlatformWallet.Hold hold() { return new PlatformWallet.Hold("llm.video",id,user,quote.reserveUnits()); }
        String billing() {
            if (receipt!=null) return receipt.status();
            if (quote==null) return "legacy";
            if (review!=null) return "review";
            return funded() ? "reserved" : quote.mode();
        }
        boolean active() { return state.equals("queued") || state.equals("running"); }
        @Override public String toString() { return "VideoTask[id=" + id + ", state=" + state + "]"; }
    }

    @Schema(name="VideoReceipt")
    public record Receipt(String status,String valuePoints,String consumptionPoints,String debitedPoints,
                   LocalDate postingDay,long recordedAt,String actor,String reason,String requestId) {}
    record Request(String keyHash,String digest) {}
    private final PlatformWallet wallet;
    private final UsageDatabase usage;
    private final Consumption consumption;
    private final RuntimeDatabase db;
    private final int limit;
    VideoTaskStore(RuntimeDatabase db, int limit,PlatformWallet wallet, UsageDatabase usage,Consumption consumption) {
        this.wallet=wallet;
        this.usage=usage;
        this.consumption=consumption;
        this.db = db;
        this.limit = limit;
    }

    private <T> T transact(RuntimeDatabase.SqlTransaction<T> action) {
        try { return db.inTransaction(action); }
        catch (SQLException e) { throw new Failure(503, "video_storage_unavailable"); }
    }

    private static Task row(ResultSet r,boolean joined) throws SQLException {
        String snapshot=r.getString("quote");
        var quote=snapshot==null ? null : JSON.readValue(snapshot,VideoPricing.Quote.class);
        var receipt=joined && r.getString("receipt_status")!=null ?
                new Receipt(r.getString("receipt_status"),display(r,"standard"),display(r,"consumption"),
                        display(r,"debited"),r.getObject("posting_day",LocalDate.class),r.getLong("recorded_at"),
                        r.getString("resolved_by"),r.getString("waiver_reason"),r.getString("resolution_id")) : null;
        String host = r.getString("host"), channel = r.getString("channel"), model = r.getString("model");
        Origin origin = host == null ? null : new Origin(host, r.getString("instance"), channel, model);
        Map<String,Object> details = JSON.readValue(r.getString("details"), new tools.jackson.core.type.TypeReference<>() {});
        return new Task(r.getString("id"), r.getString("user_id"), r.getString("key_id"), model,
                r.getString("requested_model"), channel, origin, r.getString("upstream_id"), r.getString("state"),
                r.getLong("submitted_at"),r.getLong("created_at"),r.getLong("updated_at"),Map.copyOf(details),
                r.getObject("completion_tokens", Long.class), r.getObject("total_tokens", Long.class), r.getString("error_code"),
                quote,r.getString("review_code"),r.getObject("checked_at",Long.class),
                r.getObject("finished_at",Long.class),r.getBoolean("late_evidence"),r.getObject("deleted_at")!=null,receipt);
    }

    private static String display(ResultSet r,String name) throws SQLException {
        var value=r.getBigDecimal(name);
        return value==null?null:points(value);
    }

    private static List<Task> rows(PreparedStatement q) throws SQLException {
        try (var r = q.executeQuery()) {
            var result = new ArrayList<Task>();
            while (r.next()) result.add(row(r,true));
            return List.copyOf(result);
        }
    }

    private static Task get(Connection c,String id) throws SQLException {
        try (var q=c.prepareStatement("SELECT * FROM llm.video_statement WHERE id=?")) {
            q.setString(1,id);
            try (var r=q.executeQuery()) {
                if (!r.next()) throw missing();
                return row(r,true);
            }
        }
    }
    Task get(String id) { return transact(c->get(c,id)); }

    List<Task> restore() {
        List<Task> tasks = transact(c -> {
            try (var s=c.createStatement()) {
                s.executeUpdate("""
                    UPDATE llm.video_tasks SET state='uncertain',error_code='video_submission_unknown',
                       review_code=CASE WHEN quote->>'mode'='paid' THEN 'submission_unknown' END
                    WHERE state='submitting'
                    """);
            }
            try (var q=c.prepareStatement("""
                    SELECT * FROM llm.video_statement WHERE
                      state IN ('queued','running') OR state='uncertain' AND receipt_status IS NULL
                      OR review_code IS NOT NULL AND receipt_status IS NULL ORDER BY submitted_at
                    """)) { return rows(q); }
        });
        // Only this Runtime can write. Recovery completes before the service opens.
        for (var task:tasks) occupy(task.user,task.id,0);
        return tasks;
    }

    // Capacity belongs to live work, never to a PostgreSQL count over growing history.
    // The per-user map mutation ends before any wallet lock, JDBC call or HTTP operation.
    private final AtomicInteger active = new AtomicInteger();
    private final ConcurrentHashMap<String,Set<String>> pending = new ConcurrentHashMap<>();

    private void occupy(String user,String id,int userLimit) {
        pending.compute(user,(owner,ids)->{
            if (ids==null) ids=new HashSet<>();
            if (ids.contains(id)) return ids;
            if (userLimit>0 && ids.size()>=userLimit) throw new Failure(429,"user_concurrency_exceeded");
            if (active.incrementAndGet()>limit && userLimit>0) {
                active.decrementAndGet();
                throw new Failure(429,"video_capacity");
            }
            ids.add(id);
            return ids;
        });
    }

    private void free(String user,String id) {
        pending.computeIfPresent(user,(owner,ids)->{
            if (ids.remove(id)) active.decrementAndGet();
            return ids.isEmpty()?null:ids;
        });
    }

    private Task confirmed(Task task) {
        if (!task.active() && !task.unresolved() && (!task.state.equals("uncertain") || task.receipt!=null))
            free(task.user,task.id);
        return task;
    }

    // A duplicate joins only its own order. The future holds no account or database
    // lock, and no request body or credentials are placed in this index.
    private record Identity(String user,String key,String request) {}
    private record Intent(String digest,CompletableFuture<Task> result) {}
    private final ConcurrentHashMap<Identity,Intent> inFlight=new ConcurrentHashMap<>();

    Task replay(String user,String key,Request request) {
        if (request==null) return null;
        return transact(c->{
            try (var q=c.prepareStatement("""
                    SELECT * FROM llm.video_statement WHERE user_id=? AND key_id=? AND request_key=?
                    """)) {
                UsageDatabase.bind(q,user,key,request.keyHash());
                try(var r=q.executeQuery()) {
                    if (!r.next()) return null;
                    if (!request.digest().equals(r.getString("request_digest"))) throw new Failure(409,"video_request_conflict");
                    return row(r,true);
                }
            }
        });
    }

    Task once(String user,String key,Request request,java.util.function.Supplier<Task> submit) {
        if (request==null) return submit.get();
        var identity=new Identity(user,key,request.keyHash);
        var intent=new Intent(request.digest,new CompletableFuture<>());
        var writing=inFlight.putIfAbsent(identity,intent);
        if (writing!=null) {
            if (!writing.digest.equals(request.digest)) throw new Failure(409,"video_request_conflict");
            try { return writing.result.join(); }
            catch(CompletionException failure) {
                if (failure.getCause() instanceof RuntimeException cause) throw cause;
                throw failure;
            }
        }
        try {
            var prior=replay(user,key,request);
            var result=prior!=null ? prior : submit.get();
            intent.result.complete(result);
            return result;
        } catch(RuntimeException | Error failure) {
            intent.result.completeExceptionally(failure);
            throw failure;
        } finally { inFlight.remove(identity,intent); }
    }

    Task begin(String user,String key,String actual,String requested,String channel,Map<String,Object> details,
                           VideoPricing.Quote price,Request request,int userLimit,Runnable admit) {
        if (userLimit<1) throw new IllegalArgumentException("Invalid per-user video limit");
        String id="cgt-"+UUID.randomUUID().toString().replace("-","");
        occupy(user,id,userLimit);
        boolean keep=false;
        boolean metered=false;
        try {
            RuntimeDatabase.SqlTransaction<Task> insert=c->{
                long now=System.currentTimeMillis();
                try(var q=c.prepareStatement("""
                    INSERT INTO llm.video_tasks(id,user_id,key_id,model,requested_model,channel,state,
                        submitted_at,created_at,updated_at,details,quote,request_key,request_digest)
                    VALUES(?,?,?,?,?,?,'submitting',?,?,?,?::jsonb,?::jsonb,?,?)
                    RETURNING *
                    """)) {
                    UsageDatabase.bind(q,id,user,key,actual,requested,channel,now,now/1000,now/1000,
                            JSON.writeValueAsString(details),price==null?null:JSON.writeValueAsString(price),
                            request==null?null:request.keyHash(),request==null?null:request.digest());
                    try(var r=q.executeQuery()) {
                        if(!r.next()) throw new SQLException("Missing intent");
                        return row(r,false);
                    }
                }
            };
            admit.run();
            metered=price!=null && price.funded();
            var task=metered ? wallet.reserve(new PlatformWallet.Hold("llm.video",id,user,price.reserveUnits()),insert)
                    : db.inTransaction(insert);
            keep=true;
            return task;
        } catch (RuntimeDatabase.UnconfirmedCommit lost) {
            keep=true;
            throw new Failure(503,"video_submission_unknown");
        } catch (SQLException failure) {
            throw new Failure(503,"video_storage_unavailable");
        } catch (ServerException failure) {
            if (failure.errorCode()==ServerErrorCode.CREDIT_BALANCE_INSUFFICIENT)
                throw new Failure(402,"insufficient_credits");
            throw new Failure(503,"settlement_unavailable");
        } finally {
            if (!keep) {
                free(user,id);
                if (metered) consumption.resolveVideo(user,key,price.reserveUnits(),BigDecimal.ZERO,System.currentTimeMillis());
            }
        }
    }

    Task submitted(Task task,Origin origin,String upstream,String error) {
        // Retry only the idempotent local link, never the provider request.
        try { return link(task,origin,upstream,error); }
        catch (Failure unavailable) { return link(task,origin,upstream,error); }
    }

    private Task link(Task task,Origin origin,String upstream,String error) {
        String state=upstream!=null?"queued":"video_submission_unknown".equals(error)?"uncertain":"rejected";
        RuntimeDatabase.SqlTransaction<Task> link=c->{
            try(var q=c.prepareStatement("""
                    UPDATE llm.video_tasks SET state=?,host=?,instance=?,upstream_id=?,error_code=?,
                        updated_at=extract(epoch from clock_timestamp())::bigint, review_code=?,
                        finished_at=CASE WHEN ?='rejected' THEN ? END
                        WHERE id=? AND state='submitting' RETURNING *
                    """)) {
                UsageDatabase.bind(q,state,origin==null?null:origin.host(),origin==null?null:origin.instance(),upstream,error,
                        task.funded() && state.equals("uncertain")?"submission_unknown":null,state,System.currentTimeMillis(),task.id);
                try(var r=q.executeQuery()) { if(r.next()) return row(r,false); }
            }
            var prior=get(c,task.id);
            if (!prior.state.equals(state) || !java.util.Objects.equals(prior.upstream,upstream)
                    || !java.util.Objects.equals(prior.origin,origin)) throw new Failure(409,"video_state_changed");
            return prior;
        };
        return confirmed(state.equals("rejected") && task.quote!=null
                ? close(task,link,"released",null,null) : transact(link));
    }

    Task advance(Task task,SeedanceProtocol.Status next) {
        boolean retryMeter=task.unresolved() && task.state.equals("succeeded") && next.state().equals("succeeded");
        if (!task.active() && !retryMeter) {
            if (task.receipt==null || task.late) return task;
            boolean different=!task.state.equals(next.state())
                    || next.completion()!=null && !next.completion().equals(task.completion)
                    || next.total()!=null && !next.total().equals(task.total);
            return different ? late(task) : task;
        }
        if (task.state.equals("running") && next.state().equals("queued")) return task;
        if (!retryMeter && task.state.equals(next.state()) && java.util.Objects.equals(task.error,next.error())) return task;
        boolean terminal=!next.state().equals("running") && !next.state().equals("queued");
        boolean success="succeeded".equals(next.state());
        String issue=null;
        if(task.funded() && task.receipt==null) {
            if (success && !reliable(task,next)) issue="missing_usage";
            else if ("video_lookup_missing".equals(next.error())) issue="lookup_missing";
            else if ("video_lookup_unavailable".equals(next.error())) issue="lookup_unavailable";
        }
        String review=issue;
        if(retryMeter && review!=null) return task;
        long now=System.currentTimeMillis();
        long finished=next.updated()>0 && next.updated()<=now/1000+300 ? next.updated()*1000 : now;
        RuntimeDatabase.SqlTransaction<Task> update=c->{
            try(var q=c.prepareStatement("""
                    UPDATE llm.video_tasks SET state=?,created_at=?,updated_at=?,details=details || ?::jsonb,
                        completion_tokens=?,total_tokens=?,error_code=?,review_code=?,checked_at=NULL,
                        finished_at=CASE WHEN ? THEN coalesce(finished_at,?) ELSE NULL END,
                        late_evidence=late_evidence OR EXISTS(SELECT FROM llm.video_receipts r
                                             WHERE r.task_id=llm.video_tasks.id AND r.status='waived')
                    WHERE id=? AND (state IN ('queued','running') AND (state='queued' OR ?<>'queued')
                         OR ? AND state='succeeded' AND review_code IS NOT NULL) RETURNING *
                    """)) {
                UsageDatabase.bind(q,next.state(),next.created()>0?next.created():task.created,
                        next.updated()>0?next.updated():now/1000,JSON.writeValueAsString(next.details()),
                        next.completion(),next.total(),next.error(),review,terminal,finished,task.id,next.state(),retryMeter);
                try(var r=q.executeQuery()){if(r.next()) return row(r,false);}
            }
            return get(c,task.id);
        };
        if (!terminal || task.quote==null || review!=null || task.receipt!=null) return confirmed(transact(update));
        String status=!success?"released":task.funded()?"settled":task.quote.mode();
        return close(task,update,status,success?next.completion():null,null);
    }

    private static boolean reliable(Task task,SeedanceProtocol.Status status) {
        Object resolution=status.details().get("resolution");
        return status.completion()!=null && (status.total()==null || status.total()>=status.completion())
                && (resolution==null || task.quote.resolution().equalsIgnoreCase(resolution.toString()));
    }

    private static final String BILLING_INSERT="""
            INSERT INTO llm.video_receipts(task_id,status,finished,recorded_at,standard,consumption,
                          debited,posting_day,actor,reason,request_id)
            VALUES(?,?,?,?,?,?,?,?,?,?,?)
            """;

    record Waiver(UUID requestId,String actor,String reason) {}

    private Task close(Task task,RuntimeDatabase.SqlTransaction<Task> transition,String status,Long tokens,Waiver waiver) {
        var price=task.quote;
        var standard=price.standard(tokens);
        var cost="released".equals(status)||waiver!=null?null:price.consumption(tokens);
        var debit="settled".equals(status)?cost:BigDecimal.ZERO;
        long now=System.currentTimeMillis();
        boolean[] applied={false};
        PlatformWallet.Resolution<Task> write=(c,first,day)->{
            if (!first) return resolved(c,task,status,debit,waiver);
            var changed=transition.execute(c);
            if (changed.receipt!=null) {
                if (price.funded()) throw new SQLException("A resolved video retained an active hold");
                return resolved(c,task,status,debit,waiver);
            }
            if (waiver==null && (changed.finished==null || changed.active())) throw new Failure(409,"video_state_changed");
            var finished=changed.finished==null?now:changed.finished;
            try(var q=c.prepareStatement(BILLING_INSERT)) {
                UsageDatabase.bind(q,task.id,status,finished,now,standard,cost,debit,day,
                        waiver==null?null:waiver.actor,waiver==null?null:waiver.reason,waiver==null?null:waiver.requestId);
                q.executeUpdate();
            }
            if (debit.signum()>0) usage.videoSpend(c,task.user,task.key,finished,debit);
            // The transition returned the task. All receipt fields were bound here, so
            // a second join and a second JSON decode are only needed on an actual replay.
            applied[0]=true;
            return changed.withReceipt(new Receipt(status,standard==null?null:points(standard),cost==null?null:points(cost),
                    points(debit),day,now,waiver==null?null:waiver.actor,waiver==null?null:waiver.reason,
                    waiver==null?null:waiver.requestId.toString()));
        };
        try {
            Task result;
            if (!price.funded()) result=db.inTransaction(c->write.finish(c,true,null));
            else if (debit.signum()==0) result=wallet.release(task.hold(),write);
            else result=wallet.settle(task.hold(),debit,write);
            if(applied[0] && price.funded())
                consumption.resolveVideo(task.user,task.key,price.reserveUnits(),debit,result.finished==null?now:result.finished);
            return confirmed(result);
        } catch(SQLException e) {
            if ("23505".equals(e.getSQLState())) throw new Failure(409,"video_state_changed");
            throw new Failure(503,e instanceof RuntimeDatabase.UnconfirmedCommit?"settlement_unconfirmed":"video_storage_unavailable");
        }
    }

    private Task resolved(Connection c,Task task,String status,BigDecimal debit,Waiver waiver) throws SQLException {
        var stored=get(c,task.id);
        var r=stored.receipt;
        if (r==null) throw new SQLException("Missing video settlement");
        if (waiver!=null) {
            if (!waiver.actor.equals(r.actor) || !waiver.requestId.toString().equals(r.requestId)
                    || !waiver.reason.equals(r.reason)) throw new Failure(409,"video_state_changed");
        } else if ("waived".equals(r.status) || !status.equals(r.status) || !points(debit).equals(r.debitedPoints))
            return conflict(c,stored.id);
        return stored;
    }

    private Task conflict(Connection c,String id) throws SQLException {
        try(var q=c.prepareStatement("UPDATE llm.video_tasks SET late_evidence=true WHERE id=?")) {
            q.setString(1,id);q.executeUpdate();
        }
        return get(c,id);
    }
    Task late(Task task) { return transact(c->conflict(c,task.id)); }
    Task checked(Task task) {
        return transact(c->{
            try(var q=c.prepareStatement("UPDATE llm.video_tasks SET checked_at=? WHERE id=? AND review_code IS NOT NULL")) {
                UsageDatabase.bind(q,System.currentTimeMillis(),task.id);
                q.executeUpdate();
            }
            return get(c,task.id);
        });
    }
    Task waive(Task task,Waiver w) {
        if (!task.funded() || w.requestId==null || w.reason==null || w.reason.isBlank()
                || w.reason.length()>256 || w.reason.chars().anyMatch(Character::isISOControl))
            throw new Failure(400,"invalid_video_request");
        if (task.receipt!=null) return transact(c->resolved(c,task,"waived",BigDecimal.ZERO,w));
        if (!task.unresolved() || task.checked==null) throw new Failure(409,"video_recheck_required");
        return close(task,c->{
            try(var q=c.prepareStatement("""
                    UPDATE llm.video_tasks SET review_code=NULL
                    WHERE id=? AND review_code=? AND checked_at=? RETURNING *
                    """)) {
                UsageDatabase.bind(q,task.id,task.review,task.checked);
                try(var r=q.executeQuery()) {
                    if(!r.next()) throw new Failure(409,"video_state_changed");
                    return row(r,false);
                }
            }
        },"waived",null,w);
    }

    void hide(Task task) {
        if (task.unresolved()) throw new Failure(409,"video_state_changed");
        if (task.active() || task.upstream == null) throw new Failure(400, "video_not_terminal");
        transact(c -> {
            try (var q = c.prepareStatement("""
                UPDATE llm.video_tasks SET deleted_at=? WHERE id=? AND user_id=? AND key_id=? AND deleted_at IS NULL
                AND state IN ('succeeded','expired','failed','cancelled')
                """)) {
                q.setLong(1, System.currentTimeMillis());
                q.setString(2, task.id);
                q.setString(3, task.user);
                q.setString(4, task.key);
                if (q.executeUpdate() != 1) throw missing();
            }
            return null;
        });
    }

    static Failure missing() { return new Failure(404, "video_not_found"); }

    Task statement(String user,String id) {
        var task=get(id);
        if (!task.user.equals(user)) throw missing();
        return task;
    }

    Task owned(String user, String key, String id) {
        return transact(c -> {
            try (var q = c.prepareStatement("SELECT * FROM llm.video_statement WHERE user_id=? AND id=? AND deleted_at IS NULL"
                    + (key == null ? "" : " AND key_id=? AND upstream_id IS NOT NULL"))) {
                q.setString(1, user);
                q.setString(2, id);
                if (key != null) q.setString(3, key);
                try (var r = q.executeQuery()) {
                    if (!r.next()) throw missing();
                    return row(r,true);
                }
            }
        });
    }

    record Filter(String user, String key, String model, String state, String tier, List<String> ids,
                  String host, String instance, boolean nativeApi, int page, int size) {}
    record Page(long total, List<Task> items) {}

    Page list(Filter filter) { return list(filter,null); }
    Page list(Filter filter,String billing) {
        StringBuilder where = new StringBuilder(" FROM llm.video_statement WHERE true");
        var values = new ArrayList<Object>();
        if ("review".equals(billing)) {
            where.append(" AND review_code IS NOT NULL AND receipt_status IS NULL");
        } else if (billing!=null) {
            if (!Set.of("legacy","reserved","settled","free","observation_only","released","waived").contains(billing))
                throw new Failure(400,"invalid_video_query");
            where.append(" AND billing=?");
            values.add(billing);
        }
        if (filter.nativeApi) {
            where.append(" AND deleted_at IS NULL AND upstream_id IS NOT NULL AND submitted_at>=?");
            values.add(System.currentTimeMillis() - java.time.Duration.ofDays(7).toMillis());
        }
        String[] fields = {"user_id", "key_id", "model", "state", "details->>'service_tier'", "host", "instance"};
        String[] criteria = {filter.user, filter.key, filter.model, filter.state, filter.tier, filter.host, filter.instance};
        for (int i=0; i<fields.length; i++) if (criteria[i] != null) {
            where.append(" AND ").append(fields[i]).append("=?");
            values.add(criteria[i]);
        }
        if (!filter.ids.isEmpty()) {
            where.append(" AND id IN (").append(String.join(",", java.util.Collections.nCopies(filter.ids.size(), "?"))).append(')');
            values.addAll(filter.ids);
        }
        return transact(c -> {
            long total;
            try (var count = c.prepareStatement("SELECT COUNT(*)" + where)) {
                for (int i=0; i<values.size(); i++) count.setObject(i+1,values.get(i));
                try (var r = count.executeQuery()) { r.next(); total = r.getLong(1); }
            }
            try (var q = c.prepareStatement("SELECT *" + where + " ORDER BY submitted_at DESC,id DESC LIMIT ? OFFSET ?")) {
                for (int i=0; i<values.size(); i++) q.setObject(i+1, values.get(i));
                q.setInt(values.size()+1, filter.size);
                q.setLong(values.size()+2, (long) (filter.page - 1) * filter.size);
                return new Page(total, rows(q));
            }
        });
    }
}
