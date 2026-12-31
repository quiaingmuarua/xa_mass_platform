package com.xa.mass.shortsse;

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

/** Native pilot operations share the employee/customer account, Key and supply. No synthetic chat usage. */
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
               Settlement settlement) {
        this.channel = channel;
        this.settlement = settlement;
        inputs = new MessageInputs(channel.video.maxRequestBytes(), 32 * 1024 * 1024);
        exchange = new VideoExchange(channel, streams, host);
        store = new VideoTaskStore(db, channel.video.maxPending());
        lookup = new VideoLookup(store, exchange, host);
    }

    void requirePilot(TaskCaller caller) {
        if (!channel.video.users().contains(caller.userId())) throw new Failure(403, "video_pilot_required");
    }

    Consumption.Scope scope(TaskCaller caller, HttpServletRequest request) {
        requirePilot(caller);
        return ConsumptionController.resolve(channel.consumption, caller, request, false, null);
    }

    String create(TaskCaller caller, HttpServletRequest request, HttpServletResponse response) throws IOException {
        var scope = scope(caller, request);
        try (var admission = inputs.new Admission()) {
            var input = SeedanceProtocol.read(admission.read(request));
            var model = scope.catalog().names().get(input.model());
            if (model == null || !scope.directory().actualModels().get(model.modelId()).video())
                throw new Failure(400, "video_model_required");
            var selection = channel.consumption.new Selection(caller.userId(), scope, model.modelId(), true);
            var target = scope.directory().apiProviders().get(selection.channel);
            String raw = target.newApiVideo()
                    ? NewApiVideo.create(input, model.modelId(), target.modelMapping().get(model.modelId()), admission)
                    : input.resolve(model.modelId(), admission);
            var terms = selection.requireActive();
            var call = exchange.new Submission(model.modelId(), selection.channel);
            selection.admit(terms, false, () -> {});
            try {
                var release = settlement.reserveVideo(caller.userId(), terms);
                try {
                    var task = store.begin(caller.userId(), scope.key().keyId(), model.modelId(),
                            input.model(), selection.channel, target.newApiVideo() ? java.util.Map.of() : input.details());
                    response.setHeader("X-XA-Video-Id", task.id());
                    return submit(task, call, caller, raw, selection, admission);
                } finally { release.run(); }
            } finally { selection.release(); }
        }
    }

    private String submit(Task task, VideoExchange.Submission call, TaskCaller caller, String raw,
                          Consumption.Selection selection, MessageInputs.Admission admission) {
        String upstream;
        try {
            var reply = call.create(task.id(), caller, raw, selection, admission);
            if (!reply.success()) {
                int status = reply.status();
                if (status >= 500 || status < 400 || status == 408) throw new Failure(502, "video_submission_unknown");
                var reason = REFUSED.contains(reply.body()) ? reply.body() : "video_upstream_rejected";
                throw new Failure(status == 400 || status == 422 || status == 429 ? status : 502, reason);
            }
            upstream = call.newApi ? NewApiVideo.accepted(reply.body()) : SeedanceProtocol.accepted(reply.body());
            if (call.origin() == null) throw new Failure(502, "video_submission_unknown");
        } catch (RuntimeException problem) {
            boolean rejected = problem instanceof Failure f && REFUSED.contains(f.reason);
            Failure failure = rejected ? (Failure)problem : call.origin() == null
                    ? new Failure(503, "video_not_dispatched") : new Failure(502, "video_submission_unknown");
            lookup.watch(store.submitted(task, call.origin(), null, failure.reason));
            throw failure;
        }
        try {
            lookup.watch(store.submitted(task, call.origin(), upstream, null));
            return task.id();
        } catch (Failure unconfirmed) {
            throw new Failure(503, "video_submission_unknown");
        }
    }

    @Override public void close() { lookup.close(); }
}
