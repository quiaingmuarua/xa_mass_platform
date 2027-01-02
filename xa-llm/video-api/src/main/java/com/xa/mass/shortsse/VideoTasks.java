package com.xa.mass.shortsse;

import com.xa.mass.worker.javase.ApiProviderConfig;
import com.xa.mass.server.assembly.controlplane.RuntimeDatabase;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.task.call.TaskRpcStreamService;
import com.xa.mass.shortsse.VideoTaskStore.Task;
import com.xa.mass.worker.javase.Consumption;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;

/** Native video operations share the employee/customer account, Key and supply. No synthetic chat usage. */
final class VideoTasks implements AutoCloseable {
    private static final java.util.Set<String> REFUSED = java.util.Set.of("video_upstream_rejected",
            "video_model_unavailable", "video_supply_balance", "video_content_rejected", "video_parameter_rejected",
            "video_supply_auth", "video_supply_forbidden", "video_rate_limited");
    private final ChatChannel channel;
    private final VideoExchange exchange;
    private final Settlement settlement;
    private final MessageInputs inputs;
    final VideoTaskStore store;
    final VideoLookup lookup;

    VideoTasks(ChatChannel channel, TaskRpcStreamService streams, ManagedBuiltInChatHost host, RuntimeDatabase db,
               UsageStore usage) {
        this.channel = channel;
        this.settlement = usage.settlement;
        inputs = new MessageInputs(channel.video.maxRequestBytes(), 32 * 1024 * 1024);
        exchange = new VideoExchange(channel, streams, host);
        store = new VideoTaskStore(db, channel.video.maxPending(),usage.wallet(),usage.ledger(),channel.consumption);
        lookup = new VideoLookup(store, exchange, host);
    }

    Consumption.Scope scope(TaskCaller caller, HttpServletRequest request) {
        return ConsumptionController.resolve(channel.consumption, caller, request, false, null);
    }

    private record Resolved(String model,Consumption.Selection selection,Consumption.Terms terms,
                            VideoPricing.Quote quote,String raw) {}
    private Resolved resolve(TaskCaller caller,Consumption.Scope scope,SeedanceProtocol.Input input,
                             MessageInputs.Admission admission,boolean bearer) {
        var model=scope.catalog().names().get(input.model());
        if (model==null || !scope.directory().actualModels().get(model.modelId()).video())
            throw new Failure(400,"video_model_required");
        var selection=channel.consumption.new Selection(caller.userId(),scope,model.modelId(),bearer,
                ApiProviderConfig.VIDEO);
        var provider=scope.directory().apiProviders().get(selection.channel);
        String raw=input.resolve(model.modelId(),provider,admission);
        var terms=selection.requireActive();
        var quote=VideoPricing.quote(model.modelId(),provider.videoMapping().get(model.modelId()),input.fields(),terms);
        return new Resolved(model.modelId(),selection,terms,quote,raw);
    }

    VideoPricing.Catalogue prices() {
        return VideoPricing.catalogue(channel.consumption.catalog().directory());
    }

    VideoPricing.Quote quote(TaskCaller caller,HttpServletRequest request) throws IOException {
        var scope=ConsumptionController.resolve(channel.consumption,caller,request,true,null);
        try(var budget=inputs.new Admission()) {
            var input=SeedanceProtocol.read(budget.read(request));
            return resolve(caller,scope,input,budget,false).quote();
        }
    }

    private static java.security.MessageDigest sha256() {
        try { return java.security.MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException impossible) {throw new IllegalStateException(impossible);}
    }
    private static final tools.jackson.databind.ObjectWriter IDENTITY=SeedanceProtocol.JSON.writer()
            .with(tools.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    private static VideoTaskStore.Request identity(HttpServletRequest request,SeedanceProtocol.Input input) {
        var keys=java.util.Collections.list(request.getHeaders("Idempotency-Key"));
        if(keys.isEmpty()) return null;
        if(keys.size()!=1 || !keys.getFirst().matches("[A-Za-z0-9._:-]{1,128}"))
            throw new Failure(400,"invalid_video_request");
        // Canonicalize object order and SDK null options. Retain only the fingerprints.
        var fields=new java.util.TreeMap<String,Object>();
        input.fields().forEach((k,v)->{if(v!=null) fields.put((String)k,v);});
        var hex=java.util.HexFormat.of();
        var token=sha256().digest(keys.getFirst().getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        var fingerprint=sha256();
        // Stream the canonical JSON into the digest, especially for large inline frames.
        IDENTITY.writeValue(new java.security.DigestOutputStream(java.io.OutputStream.nullOutputStream(),fingerprint),fields);
        return new VideoTaskStore.Request(hex.formatHex(token),hex.formatHex(fingerprint.digest()));
    }

    String create(TaskCaller caller, HttpServletRequest request, HttpServletResponse response) throws IOException {
        var scope=scope(caller,request);
        try(var admission=inputs.new Admission()) {
            var input=SeedanceProtocol.read(admission.read(request));
            var idempotency=identity(request,input);
            // Authenticate the original Key on every attempt. A retained receipt does
            // not require fresh supply, today's tariff or another paid admission.
            var task=store.once(caller.userId(),scope.key().keyId(),idempotency,
                    () -> start(caller,response,scope,input,idempotency,admission));
            response.setHeader("X-XA-Video-Id",task.id());
            if ("rejected".equals(task.state())) throw new Failure(409,task.error());
            if (task.upstream()==null) throw new Failure(409,"video_submission_unknown");
            return task.id();
        }
    }

    private Task start(TaskCaller caller,HttpServletResponse response,Consumption.Scope scope,
                       SeedanceProtocol.Input input,VideoTaskStore.Request idempotency,
                       MessageInputs.Admission admission) {
        var resolved=resolve(caller,scope,input,admission,true);
        var selection=resolved.selection();
        var terms=resolved.terms();
        var quote=resolved.quote();
        var call=exchange.new Submission(resolved.model(),selection.channel,quote.upstreamModel());
        call.requireSupply();
        var release=settlement.reserveVideo(caller.userId(),terms);
        try {
            var task=store.begin(caller.userId(),scope.key().keyId(),resolved.model(),input.model(),
                    selection.channel,input.details(),quote,idempotency,terms.userConcurrency(),
                    ()->selection.admitVideo(terms,quote.reserveUnits()));
            response.setHeader("X-XA-Video-Id",task.id());
            return submit(task,call,caller,resolved.raw(),selection,admission);
        } finally {
            selection.release();
            release.run();
        }
    }

    private Task submit(Task task,VideoExchange.Submission call,TaskCaller caller,String raw,
                        Consumption.Selection selection,MessageInputs.Admission admission) {
        String upstream;
        try {
            var reply = call.create(task.id(), caller, raw, selection, admission);
            if (!reply.success()) {
                int status = reply.status();
                if (status >= 500 || status < 400 || status == 408) throw new Failure(502, "video_submission_unknown");
                var reason = REFUSED.contains(reply.body()) ? reply.body() : "video_upstream_rejected";
                throw new Failure(status == 400 || status == 422 || status == 429 ? status : 502, reason);
            }
            upstream = SeedanceProtocol.accepted(reply.body());
            if (call.origin() == null) throw new Failure(502, "video_submission_unknown");
        } catch (RuntimeException problem) {
            boolean rejected = problem instanceof Failure f && REFUSED.contains(f.reason);
            Failure failure = rejected ? (Failure)problem : call.origin() == null
                    ? new Failure(503, "video_not_dispatched") : new Failure(502, "video_submission_unknown");
            lookup.submitted(task, call.origin(), null, failure.reason);
            throw failure;
        }
        try {
            return lookup.submitted(task, call.origin(), upstream, null);
        } catch (Failure unconfirmed) {
            throw new Failure(503, "video_submission_unknown");
        }
    }

    @Override public void close() { lookup.close(); }
}
