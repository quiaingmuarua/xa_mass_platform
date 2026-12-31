package com.xa.mass.worker.javase;

import com.xa.mass.server.assembly.controlplane.RuntimeDatabase;
import com.xa.mass.server.credits.PlatformWallet;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.user.BrowserLogin;
import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import java.math.BigDecimal;
import java.security.SecureRandom;
import java.sql.*;
import java.util.*;
import java.util.function.BiPredicate;

import static com.xa.mass.server.credits.PlatformWallet.points;

/** Public links are mutable. A customer's original attribution and the amount actually sent are not. */
public final class Invitations {
    public record InvitationOption(String id,String name,String authorization,List<String> models,
                         boolean playground,boolean chargeCredits,boolean freePlayground) {}
    public record InvitationSettings(long revision,String group,String authorization,String giftPoints,
                           String budgetPoints,Long maxEnrollments) {}
    public record InvitationLink(long revision,String token,boolean enabled,String group,String giftPoints,String budgetPoints,
                       Long maxEnrollments,long enrolled,String grantedPoints,String status) {
        @Override public String toString() { return "InvitationLink"; }
    }
    public record InvitationManagement(boolean direct,String availablePoints,boolean reconciling,
                             boolean configured,List<InvitationOption> options,InvitationLink invitation) {}
    public record InvitationPreview(String sponsor,boolean direct,String group,List<String> models,boolean playground,
                          boolean chargeCredits,String giftPoints,long revision,String status) {}
    public record InvitationActivation(String token,long revision,UUID requestId,String userId,String displayName) {
        @Override public String toString() { return "InvitationActivation"; }
    }
    /** Restricted to the existing offer editor. No link token or wallet data. */
    public record InvitationSummary(boolean enabled,long enrolled,String giftPoints,String grantedPoints) {}
    static InvitationSummary summary(Connection c,String agent) throws SQLException {
        try (var q=c.prepareStatement("SELECT enabled,enrolled,gift,granted FROM llm.invitations WHERE agent_id=?")) {
            q.setString(1,agent);
            try (var r=q.executeQuery()) {
                return r.next() ? new InvitationSummary(r.getBoolean(1),r.getLong(2),
                        points(r.getBigDecimal(3)),points(r.getBigDecimal(4))) : null;
            }
        }
    }

    public record InvitationReceipt(UUID requestId,String userId,String giftPoints) {}
    private record Row(UUID id,String agent,String token,long revision,boolean enabled,UUID group,
                       String offer,BigDecimal gift,BigDecimal budget,Long max,long enrolled,BigDecimal granted) {
        @Override public String toString() { return "InvitationRow"; }
    }

    private static final SecureRandom RANDOM = new SecureRandom();
    private final Consumption consumption;
    private final UserDirectory directory;
    private final PlatformWallet wallets;
    private final BiPredicate<String,String> free;
    private final boolean configured;

    public Invitations(Consumption consumption,UserDirectory directory,PlatformWallet wallets,
                       BiPredicate<String,String> free,boolean providers) {
        this.consumption=consumption;
        this.directory=directory;
        this.wallets=wallets;
        this.free=free;
        configured=providers && consumption!=null && directory.enrollmentEnabled("chat");
    }

    private <T> T transaction(RuntimeDatabase.SqlTransaction<T> action) {
        try { return consumption.database().inTransaction(action); }
        catch (SQLException error) { throw new Failure(503,"invitation_unavailable"); }
    }

    private static String randomToken() {
        var bytes=new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static BigDecimal amount(String text) {
        if (text==null || !text.matches("(0|[1-9][0-9]{0,17})([.][0-9]{1,6})?"))
            throw new Failure(400,"invalid_amount");
        return new BigDecimal(text).movePointRight(16).setScale(0);
    }

    private static Row read(Connection c,String agent,String token) throws SQLException {
        try (var q=c.prepareStatement("SELECT * FROM llm.invitations WHERE "+
                (token==null ? "agent_id IS NOT DISTINCT FROM ?" : "token=?"))) {
            q.setString(1,token==null ? agent : token);
            try (var r=q.executeQuery()) {
                if (!r.next()) return null;
                return new Row(r.getObject("invitation_id",UUID.class),r.getString("agent_id"),
                        r.getString("token"),r.getLong("revision"),r.getBoolean("enabled"),
                        r.getObject("group_identity",UUID.class),r.getString("offer_revision"),
                        r.getBigDecimal("gift"),r.getBigDecimal("budget"),r.getObject("max_enrollments",Long.class),
                        r.getLong("enrolled"),r.getBigDecimal("granted"));
            }
        }
    }

    private String source(TaskCaller actor) {
        var active=directory.applicationCaller(actor.userId());
        if (actor.allowed("projects.manage","chat") && active.allowed("projects.manage","chat")) {
            active.require("chat.use","chat");
            return null;
        }
        actor.require("customers.create","chat");
        active.require("customers.create","chat");
        active.require("chat.customers.view","chat");
        return actor.userId();
    }

    private boolean qualified(String agent) {
        if (agent==null) return true;
        var user=directory.findUser(agent);
        return user!=null && user.enabled() && directory.allowed(agent,"customers.create","chat")
                && directory.allowed(agent,"chat.customers.view","chat");
    }

    private List<InvitationOption> options(Connection c,String agent,UUID only) throws SQLException {
        var grants=agent==null ? Map.<UUID,UUID>of() : ConsumptionRows.agentOffers(c,agent);
        var definitions=consumption.invitationDirectory();
        var list=new ArrayList<InvitationOption>();
        for (var group:consumption.invitationGroups().groups().values()) {
            var id=group.groupIdentity();
            if (!group.enabled() || only!=null && !only.equals(id) || agent!=null && !grants.containsKey(id)) continue;
            var models=new TreeSet<String>();
            boolean playground=false, freeChat=false;
            for (var channel:group.choices(definitions).entrySet()) {
                for (var model:channel.getValue().models().entrySet()) {
                    var actual=definitions.actualModels().get(model.getKey());
                    if (actual==null) continue;
                    models.add(model.getKey());
                    if (!actual.codingOnly()) {
                        playground=true;
                        if (!group.chargeCredits() || group.channels().get(channel.getKey()).units()==0
                                || free.test(model.getValue(),model.getKey())) freeChat=true;
                    }
                }
            }
            if (models.isEmpty() || agent==null && !freeChat) continue;
            var version=UserDirectory.hash(agent+"|"+grants.get(id)+"|"+Consumption.offerRevision(group,definitions)
                    +"|"+group.chargeCredits()+"|"+playground+"|"+freeChat);
            list.add(new InvitationOption(group.id(),group.name(),version,List.copyOf(models),playground,group.chargeCredits(),freeChat));
        }
        list.sort(Comparator.comparing(InvitationOption::name));
        return List.copyOf(list);
    }

    private static String status(Row row,InvitationOption option,PlatformWallet.Balance wallet) {
        if (!row.enabled) return "paused";
        if (option==null) return "offer_changed";
        if (row.max!=null && row.enrolled>=row.max) return "full";
        if (row.gift.signum()>0) {
            if (row.budget!=null && row.granted.add(row.gift).compareTo(row.budget)>0) return "budget";
            if (wallet.reconciling() || new BigDecimal(wallet.availablePoints()).movePointRight(16).compareTo(row.gift)<0)
                return "funds";
        }
        return "ready";
    }

    private static InvitationOption selected(List<InvitationOption> options,Row row) {
        return options.stream().filter(o -> o.authorization.equals(row.offer)).findFirst().orElse(null);
    }

    public InvitationManagement get(TaskCaller actor) {
        var agent=source(actor);
        var wallet=agent==null ? null : wallets.balance(agent);
        if (consumption==null) return new InvitationManagement(agent==null,null,false,false,List.of(),null);
        return consumption.withPolicy(() -> transaction(c -> {
            var row=read(c,agent,null);
            var options=options(c,agent,null);
            InvitationLink link=null;
            if (row!=null) {
                var selected=selected(options,row);
                link=new InvitationLink(row.revision,row.token,row.enabled,selected==null ? null : selected.id,
                        points(row.gift),row.budget==null ? null : points(row.budget),row.max,row.enrolled,
                        points(row.granted),status(row,selected,wallet));
            }
            return new InvitationManagement(agent==null,wallet==null ? null : wallet.availablePoints(),
                    wallet!=null && wallet.reconciling(),configured,options,link);
        }));
    }

    public InvitationManagement save(TaskCaller actor,InvitationSettings input) {
        if (!configured) throw new Failure(409,"invitation_disabled");
        var gift=amount(input.giftPoints);
        var budget=input.budgetPoints==null ? null : amount(input.budgetPoints);
        if (input.maxEnrollments!=null && input.maxEnrollments<=0) throw new Failure(400,"invalid_limit");
        return consumption.withPolicy(() -> {
            var agent=source(actor);
            if (agent==null && (gift.signum()!=0 || budget!=null)) throw new Failure(403,"direct_gift");
            transaction(c -> {
                consumption.database().requireOwner(c);
                var option=options(c,agent,null).stream().filter(o -> o.id.equals(input.group)
                        && o.authorization.equals(input.authorization)).findFirst().orElseThrow(Invitations::changed);
                var group=consumption.invitationGroups().groups().get(option.id);
                var row=read(c,agent,null);
                if (row==null ? input.revision!=0 : input.revision!=row.revision) throw changed();
                long now=System.currentTimeMillis();
                try (var q=c.prepareStatement(row==null ? """
                        INSERT INTO llm.invitations(group_identity,offer_revision,gift,budget,max_enrollments,
                          updated_at,invitation_id,created_at,agent_id,token,revision,enabled)
                        VALUES (?,?,?,?,?,?,?,?,?,?,1,true)
                        """ : """
                        UPDATE llm.invitations SET group_identity=?,offer_revision=?,gift=?,budget=?,max_enrollments=?,
                          updated_at=?,revision=revision+1 WHERE invitation_id=? AND revision=?
                        """)) {
                    q.setObject(1,group.groupIdentity());
                    q.setString(2,option.authorization);
                    q.setBigDecimal(3,gift);
                    q.setBigDecimal(4,budget);
                    q.setObject(5,input.maxEnrollments);
                    q.setLong(6,now);
                    q.setObject(7,row==null ? UUID.randomUUID() : row.id);
                    if (row==null) {
                        q.setLong(8,now);
                        q.setString(9,agent);
                        q.setString(10,randomToken());
                    } else q.setLong(8,row.revision);
                    if (q.executeUpdate()!=1) throw changed();
                }
                return null;
            });
            return get(actor);
        });
    }

    public InvitationManagement update(TaskCaller actor,long revision,Boolean enabled) {
        if (consumption==null || !configured && Boolean.TRUE.equals(enabled)) throw new Failure(409,"invitation_disabled");
        return consumption.withPolicy(() -> {
            var agent=source(actor);
            transaction(c -> {
                consumption.database().requireOwner(c);
                var row=read(c,agent,null);
                if (row==null || row.revision!=revision) throw changed();
                if (Boolean.TRUE.equals(enabled) && selected(options(c,agent,row.group),row)==null) throw changed();
                try (var q=c.prepareStatement("UPDATE llm.invitations SET "+(enabled==null ? "token" : "enabled")
                        +"=?,updated_at=?,revision=revision+1 WHERE invitation_id=? AND revision=?")) {
                    q.setObject(1,enabled==null ? randomToken() : enabled);
                    q.setLong(2,System.currentTimeMillis());
                    q.setObject(3,row.id);
                    q.setLong(4,revision);
                    if (q.executeUpdate()!=1) throw changed();
                }
                return null;
            });
            return get(actor);
        });
    }

    private record InvitationReview(Row row,InvitationOption option,String status) {}

    private InvitationReview review(String token) {
        if (!configured || token==null || !token.matches("[A-Za-z0-9_-]{43}"))
            throw new Failure(404,"invalid_invitation");
        return transaction(c -> {
            var row=read(c,null,token);
            if (row==null || !qualified(row.agent)) throw new Failure(404,"invalid_invitation");
            var option=selected(options(c,row.agent,row.group),row);
            if (option==null) throw changed();
            var state=status(row,option,row.agent==null ? null : wallets.balance(row.agent));
            return new InvitationReview(row,option,switch (state) {
                case "funds","budget" -> "gift_unavailable";
                default -> state;
            });
        });
    }

    private static Failure changed() { return new Failure(409,"invitation_changed"); }

    public InvitationPreview preview(String token) {
        if (!configured) throw new Failure(404,"invitation_disabled");
        return consumption.withPolicy(() -> {
            var review=review(token);
            var row=review.row;
            var plan=review.option;
            return new InvitationPreview(row.agent==null ? "XA LLM" : directory.findUser(row.agent).displayName(),
                    row.agent==null,plan.name,plan.models,plan.playground,plan.chargeCredits,
                    points(row.gift),row.revision,review.status);
        });
    }

    private InvitationReceipt receipt(String id,UUID request,String digest) {
        if (consumption==null || request==null) throw new Failure(400,"invalid_request");
        return transaction(c -> {
            try (var q=c.prepareStatement("SELECT user_id,gift,request_digest FROM llm.invitation_enrollments WHERE request_id=?")) {
                q.setObject(1,request);
                try (var r=q.executeQuery()) {
                    if (!r.next()) return null;
                    if (!id.equals(r.getString(1)) || digest!=null && !digest.equals(r.getString(3))) throw changed();
                    return new InvitationReceipt(request,id,points(r.getBigDecimal(2)));
                }
            }
        });
    }

    public InvitationReceipt status(TaskCaller caller,UUID request) {
        var receipt=receipt(caller.userId(),request,null);
        if (receipt==null) throw new Failure(404,"not_enrolled");
        return receipt;
    }

    public InvitationReceipt activate(BrowserLogin.Applicant applicant,InvitationActivation input) {
        if (!configured || input.requestId==null || input.token==null || !applicant.userId().equals(input.userId))
            throw changed();
        String name=input.displayName==null ? "" : input.displayName.strip();
        if (name.isBlank() || name.length()>80 || name.chars().anyMatch(Character::isISOControl))
            throw new Failure(400,"invalid_name");
        return consumption.withPolicy(() -> {
            String digest=UserDirectory.hash(input.token+"|"+input.revision+"|"+input.userId+"|"+name);
            var prior=receipt(input.userId,input.requestId,digest);
            if (prior!=null) return prior;
            var review=review(input.token);
            var row=review.row;
            if (row.revision!=input.revision) throw changed();
            if (!review.status.equals("ready")) throw new Failure(409,review.status);
            consumption.enrollInvited(applicant,name,row.agent,row.gift,wallets,review.option.id,
                    (c,claims,day) -> record(c,row,input,digest,claims,day));
            return new InvitationReceipt(input.requestId,input.userId,points(row.gift));
        });
    }

    private static void record(Connection c,Row row,InvitationActivation input,String digest,Map<String,String> claims,java.time.LocalDate day)
            throws SQLException {
        // These predicates also protect the last available place or grant in the transaction.
        try (var q=c.prepareStatement("""
                UPDATE llm.invitations SET enrolled=enrolled+1,granted=granted+gift
                WHERE invitation_id=? AND revision=? AND enabled AND token=?
                  AND (max_enrollments IS NULL OR enrolled<max_enrollments)
                  AND (budget IS NULL OR gift=0 OR granted+gift<=budget)
                """)) {
            q.setObject(1,row.id);
            q.setLong(2,row.revision);
            q.setString(3,input.token);
            if (q.executeUpdate()!=1) throw changed();
        }
        try (var q=c.prepareStatement("""
                INSERT INTO llm.invitation_enrollments(request_id,request_digest,invitation_id,revision,user_id,
                   agent_id,group_identity,gift,github_claim,google_claim,created_at,posting_day)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING
                """)) {
            q.setObject(1,input.requestId);
            q.setString(2,digest);
            q.setObject(3,row.id);
            q.setLong(4,row.revision);
            q.setString(5,input.userId);
            q.setString(6,row.agent);
            q.setObject(7,row.group);
            q.setBigDecimal(8,row.gift);
            q.setString(9,claims.get("github"));
            q.setString(10,claims.get("google"));
            q.setLong(11,System.currentTimeMillis());
            q.setObject(12,day);
            if (q.executeUpdate()!=1) throw new Failure(409,"already_enrolled");
        }
    }
}
