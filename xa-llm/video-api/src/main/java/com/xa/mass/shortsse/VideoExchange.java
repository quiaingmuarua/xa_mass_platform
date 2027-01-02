package com.xa.mass.shortsse;

import com.xa.mass.kernel.assignment.WorkerQuery;
import com.xa.mass.server.api.v1.contract.task.TaskItemRequest;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.task.call.TaskRpcStreamService;
import com.xa.mass.worker.javase.Consumption;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Each operation has its own short physical item and checked receipt. Only the empty payload enters Redis. */
final class VideoExchange {
    record Origin(String host, String instance, String channel, String model) {}
    record Reply(int status, int retryAfter, String body) {
        boolean success() { return status >= 200 && status < 300; }
        @Override public String toString() { return "VideoReply[status=" + status + "]"; }
    }

    private final ChatChannel channel;
    private final TaskRpcStreamService streams;
    private final ManagedBuiltInChatHost host;

    VideoExchange(ChatChannel channel, TaskRpcStreamService streams, ManagedBuiltInChatHost host) {
        this.channel = channel;
        this.streams = streams;
        this.host = host;
    }

    static WorkerQuery selector(String model, String definition, String host, Set<String> instances) {
        var target = new LinkedHashMap<String,Object>();
        target.put("model", List.of(model));
        target.put("apiProvider", List.of(definition));
        target.put("host", List.of(host));
        target.put("provider", List.copyOf(instances));
        target.put("$order", Map.of("random", true));
        return new WorkerQuery(ChatResources.QUERY_FUNCTION, target);
    }

    final class Submission {
        private volatile String instance;
        private final String model, definition, upstreamModel;
        private final Set<String> eligible;

        Submission(String model, String definition, String upstreamModel) {
            this.upstreamModel = upstreamModel;
            this.model = model;
            this.definition = definition;
            eligible = host.videoInstances(definition, model);
        }

        boolean matchesTariff() {
            var current=channel.consumption.catalog().directory().apiProviders().get(definition);
            return current!=null && current.hasVideo() && upstreamModel.equals(current.videoMapping().get(model));
        }

        void requireSupply() {
            if (!matchesTariff()) throw new Failure(409,"channel_changed");
            if (eligible.isEmpty()) throw new Failure(503, "video_supply_unavailable");
        }

        Origin origin() { return instance == null ? null : new Origin(host.hostKey(), instance, definition, model); }

        Reply create(String id, TaskCaller caller, String raw, Consumption.Selection selection,
                     MessageInputs.Admission admission) {
            var guard = Consumption.videoRoute(definition, model, host.hostKey(), eligible,
                    current -> matchesTariff() && host.videoEnabled(current, definition, model, true), selection, current -> instance = current);
            return run(caller, id, selector(model, definition, host.hostKey(), eligible),
                    () -> admission.transfer(Map.of("operation", "create", "model", model, "body", raw), guard));
        }
    }

    boolean singleLookup(String definition) {
        var provider = channel.consumption.catalog().directory().apiProviders().get(definition);
        if (provider == null || !provider.hasVideo()) throw new Failure(503, "video_supply_unavailable");
        return provider.doubaoVideo();
    }

    boolean cancelsQueued(Origin origin) {
        return host.hostKey().equals(origin.host) && host.cancelsQueuedVideo(origin.instance);
    }

    Reply query(Origin origin, String operation, List<String> ids) {
        if (!host.hostKey().equals(origin.host) || !host.videoEnabled(origin.instance, origin.channel, origin.model, false))
            throw new Failure(503, "video_supply_unavailable");
        var only = Set.of(origin.instance);
        var guard = Consumption.videoRoute(origin.channel, origin.model, origin.host, only,
                id -> host.videoEnabled(id, origin.channel, origin.model, false), null, ignored -> {});
        Map<String,Object> fields = Map.of("operation", operation, "model", origin.model,
                "batch".equals(operation) ? "ids" : "id", "batch".equals(operation) ? ids : ids.getFirst());
        return run(channel.service, UUID.randomUUID().toString(), selector(origin.model, origin.channel, origin.host, only),
                () -> new TaskRpcStreamService.PrivateInput(fields, () -> {}, guard));
    }

    private Reply run(TaskCaller consumer, String id, WorkerQuery selector,
                      java.util.function.Supplier<TaskRpcStreamService.PrivateInput> input) {
        var item = new TaskItemRequest(id, ChatChannel.EVENT, Map.of(), null, 5_000L, selector);
        try (var use = channel.acquire();
             var execution = streams.submit(channel.service, ChatChannel.PROJECT, consumer, UUID.randomUUID(),
                     use.taskId(), item, input, ignored -> {})) {
            var response = new StringBuilder();
            String[] header = new String[1];
            execution.consume((sequence, data) -> {
                if (header[0] == null) header[0] = data;
                else {
                    if (response.length() + data.length() > 1024 * 1024) throw new IOException("video_response");
                    response.append(data);
                }
            });
            if (header[0] == null || !header[0].matches("[1-5][0-9]{2}/[0-9]{1,9}"))
                throw new Failure(502, "video_receipt");
            return new Reply(Integer.parseInt(header[0].substring(0, 3)),
                    Integer.parseInt(header[0].substring(4)), response.toString());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new Failure(503, "video_interrupted");
        } catch (IOException | com.xa.mass.server.error.ServerException unavailable) {
            throw new Failure(503, "video_exchange_unavailable");
        }
    }
}
