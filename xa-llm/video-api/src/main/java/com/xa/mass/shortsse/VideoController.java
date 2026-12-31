package com.xa.mass.shortsse;

import com.xa.mass.server.api.ApiTags;
import com.xa.mass.server.api.TaskCallerHttpConfiguration.Capability;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.shortsse.VideoTaskStore.Filter;
import com.xa.mass.shortsse.VideoTaskStore.Task;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import static com.xa.mass.worker.javase.Consumption.VIDEO_TASKS;

@Tag(name=ApiTags.TASKS)
@RestController
public final class VideoController implements AutoCloseable {
    private static final String USAGE = "/api/v1/llm/usage/videos";
    private static final String NATIVE = "Seedance Native. Requires an enabled xllm_ personal Bearer, chat.use and an active video grant. "
            + "Paid requests reserve points until confirmed. Only the originating Key can access the native task. "
            + "An optional Idempotency-Key identifies retries of the same request. Media links are temporary.";
    private final VideoTasks video;
    VideoController(VideoTasks video) { this.video = video; }

    private void authorize(TaskCaller caller, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        caller.require("chat.use", ChatChannel.PROJECT);
        if (video == null) throw new Failure(404, "video_disabled");
    }

    public record Creation(String model, List<Map<String,Object>> content, String resolution, String ratio, Integer duration,
                           Boolean generate_audio, Boolean watermark, Long seed, Boolean return_last_frame, Boolean draft) {}
    public record Created(String id) {}
    public record Page(long total, List<Map<String,Object>> items) {}
    public record Error(String code, String message) {}
    public record Problem(Error error) {}

    @Capability("chat.use")
    @PostMapping(value=VIDEO_TASKS, consumes="application/json")
    @Operation(summary="Create an Ark video generation task",
            parameters=@Parameter(name="Idempotency-Key",in=io.swagger.v3.oas.annotations.enums.ParameterIn.HEADER),
            description=NATIVE +
            " Native text, image_url, audio_url and video_url input where supported. Use draft=true with resolution=480p only on models in the channel's videoDraftModels. Callbacks, asset IDs and draft_task references are unavailable. "
            + "X-XA-Video-Id identifies the submission even on uncertain delivery. Do not resubmit unknown outcomes.",
            requestBody=@io.swagger.v3.oas.annotations.parameters.RequestBody(required=true,
                    content=@Content(schema=@Schema(implementation=Creation.class))))
    public Created createVideo(@Parameter(hidden=true) TaskCaller caller, HttpServletRequest req,
                               HttpServletResponse res) throws IOException {
        res.setHeader("x-should-retry", "false");
        authorize(caller, res);
        return new Created(video.create(caller, req, res));
    }

    @Capability("chat.use")
    @GetMapping(VIDEO_TASKS + "/{id}")
    @Operation(summary="Get one Ark video task", description=NATIVE)
    public Map<String,Object> getVideo(@Parameter(hidden=true) TaskCaller caller, @PathVariable String id,
                                       HttpServletRequest req, HttpServletResponse res) {
        authorize(caller, res);
        var key = video.scope(caller, req).key().keyId();
        return nativeView(video.store.owned(caller.userId(), key, id), true);
    }

    @Capability("chat.use")
    @DeleteMapping(VIDEO_TASKS + "/{id}")
    @Operation(summary="Cancel an Ark queued task or delete a terminal video", description=NATIVE +
            " Only Beijing Ark supports queued cancellation. Krill requires a terminal task. CheAPI cannot cancel or delete. Usage facts remain after deletion.")
    public Map<String,Object> deleteVideo(@Parameter(hidden=true) TaskCaller caller, @PathVariable String id,
                                          HttpServletRequest req, HttpServletResponse res) {
        res.setHeader("x-should-retry", "false");
        authorize(caller, res);
        var key = video.scope(caller, req).key().keyId();
        video.lookup.delete(video.store.owned(caller.userId(), key, id));
        return Map.of();
    }

    private static String field(HttpServletRequest req, String name) {
        String[] values = req.getParameterValues(name);
        if (values == null) return null;
        if (values.length != 1 || values[0].isBlank() || values[0].length() > 160) throw invalid();
        return values[0];
    }

    private static int page(HttpServletRequest req, String name, int fallback, int max) {
        String raw = field(req, name);
        if (raw == null) return fallback;
        if (!raw.matches("[1-9][0-9]{0,6}")) throw invalid();
        int result = Integer.parseInt(raw);
        if (result > max) throw invalid();
        return result;
    }

    private static Failure invalid() { return new Failure(400, "invalid_video_query"); }

    @Capability("chat.use")
    @GetMapping(VIDEO_TASKS)
    @Operation(summary="List Ark video tasks for this personal Key", description=NATIVE +
            " Last 7 days, newest first. Repeat filter.task_ids. Read task detail to renew a media link.",
            parameters={@Parameter(name="page_num"), @Parameter(name="page_size"),
                    @Parameter(name="filter.task_ids", array=@io.swagger.v3.oas.annotations.media.ArraySchema(schema=@Schema(type="string"))),
                    @Parameter(name="filter.status"), @Parameter(name="filter.model"), @Parameter(name="filter.service_tier")})
    public Page listVideos(@Parameter(hidden=true) TaskCaller caller, HttpServletRequest req, HttpServletResponse res) {
        authorize(caller, res);
        var scope = video.scope(caller, req);
        if (!Set.of("page_num","page_size","filter.task_ids","filter.status","filter.model","filter.service_tier")
                .containsAll(req.getParameterMap().keySet())) throw invalid();
        String state = field(req,"filter.status");
        if (state != null && !SeedanceProtocol.STATES.contains(state)) throw invalid();
        var ids = req.getParameterValues("filter.task_ids");
        if (ids != null && (ids.length > 500 || java.util.Arrays.stream(ids).anyMatch(id -> id.isBlank() || id.length() > 160)))
            throw invalid();
        String model = field(req,"filter.model");
        if (model != null && scope.catalog().names().containsKey(model)) model = scope.catalog().names().get(model).modelId();
        var result = video.store.list(new Filter(caller.userId(), scope.key().keyId(), model, state,
                field(req,"filter.service_tier"), ids == null ? List.of() : List.of(ids), null, null, true,
                page(req,"page_num",1,1000000), page(req,"page_size",10,500)));
        return new Page(result.total(), result.items().stream().map(t -> nativeView(t, false)).toList());
    }

    private Map<String,Object> nativeView(Task task, boolean refresh) {
        var row = new LinkedHashMap<>(task.details());
        row.put("id", task.id());
        row.put("model", task.requested());
        row.put("status", task.state());
        row.put("created_at", task.created());
        row.put("updated_at", task.updated());
        var usage = new LinkedHashMap<String,Long>();
        if (task.completion() != null) usage.put("completion_tokens",task.completion());
        if (task.total() != null) usage.put("total_tokens",task.total());
        if (!usage.isEmpty()) row.put("usage", usage);
        if (task.state().equals("failed")) row.put("error", new Error(task.error(), "Video generation failed."));
        var media = video.lookup.media(task, refresh);
        if (!media.isEmpty()) row.put("content", media);
        return row;
    }

    public record VideoRow(String id, String keyId, String model, String channel, String status, long submittedAt, long createdAt,
                           long updatedAt, Map<String,Object> details, Long completionTokens, Long totalTokens,
                           String error, String userId, String host, String instance,String billing,
                           VideoPricing.Quote quote,VideoTaskStore.Receipt receipt,String review,Long checkedAt,
                           Long finishedAt,boolean lateEvidence,boolean deleted) {}
    public record VideoPage(long total, List<VideoRow> items,boolean canWaive) {}

    @Capability("chat.use")
    @GetMapping(USAGE)
    @Operation(summary="Observe video usage across personal Keys, including the receipts of deleted videos", description="scope=me or global (chat projects.manage). "
            + "No media links. Optional key, model, status, billing, host, instance, page and size. Host and instance require management.")
    public VideoPage videoHistory(@Parameter(hidden=true) TaskCaller caller, HttpServletRequest req, HttpServletResponse res) {
        authorize(caller, res);
        if (!Set.of("scope","key","model","status","host","instance","page","size","billing").containsAll(req.getParameterMap().keySet()))
            throw invalid();
        var scope = field(req,"scope");
        boolean global = "global".equals(scope);
        if (global) caller.require("projects.manage", ChatChannel.PROJECT);
        else {
            if (scope != null && !"me".equals(scope) || req.getParameter("host") != null || req.getParameter("instance") != null)
                throw invalid();
        }
        var result = video.store.list(new Filter(global ? null : caller.userId(), field(req,"key"), field(req,"model"),
                field(req,"status"), null, List.of(), field(req,"host"), field(req,"instance"), false,
                page(req,"page",1,1000000), page(req,"size",25,100)),field(req,"billing"));
        boolean audit=global && mayWaive(caller);
        return new VideoPage(result.total(),result.items().stream().map(t->view(t,global,audit)).toList(),audit);
    }

    private static boolean mayWaive(TaskCaller caller) {
        return caller.managesPlatform() && caller.hasPermission("credits.manage");
    }

    private static VideoRow view(Task t,boolean global,boolean audit) {
        var receipt=t.receipt();
        if (!audit && receipt!=null)
            receipt=new VideoTaskStore.Receipt(receipt.status(),receipt.valuePoints(),receipt.consumptionPoints(),
                    receipt.debitedPoints(),receipt.postingDay(),receipt.recordedAt(),null,null,null);
        return new VideoRow(t.id(),t.key(),t.model(),t.channel(),t.state(),t.submitted(),t.created(),t.updated(),t.details(),
                t.completion(),t.total(),t.error(),global?t.user():null,
                global && t.origin()!=null?t.origin().host():null,global && t.origin()!=null?t.origin().instance():null,
                t.billing(),global || t.quote()==null?t.quote():t.quote().personal(),receipt,t.review(),t.checked(),t.finished(),t.late(),t.deleted());
    }

    @Capability("chat.use")
    @GetMapping(USAGE+"/prices")
    @Operation(summary="Review available Seedance model mappings and standard point rates per million completion tokens")
    public VideoPricing.Catalogue prices(@Parameter(hidden=true) TaskCaller caller,HttpServletResponse res) {
        authorize(caller,res);
        caller.require("projects.manage",ChatChannel.PROJECT);
        return video.prices();
    }

    @Capability("chat.use")
    @PostMapping(value=USAGE+"/quote",consumes="application/json")
    @Operation(summary="Quote a native video using X-XA-Consumption-Key-Id, without creating or reserving",
            parameters=@Parameter(name=ConsumptionController.SELECTOR,required=true,
                    in=io.swagger.v3.oas.annotations.enums.ParameterIn.HEADER),
            requestBody=@io.swagger.v3.oas.annotations.parameters.RequestBody(required=true,
                    content=@Content(schema=@Schema(implementation=Creation.class))))
    public VideoPricing.Quote quote(@Parameter(hidden=true) TaskCaller caller,HttpServletRequest req,HttpServletResponse res)
            throws IOException {
        authorize(caller,res);
        return video.quote(caller,req).personal();
    }

    @Capability("chat.use")
    @GetMapping(USAGE+"/{id}")
    @Operation(summary="Inspect the original video quote and point receipt")
    public VideoRow detail(@Parameter(hidden=true) TaskCaller caller,@PathVariable String id,
                           @RequestParam(defaultValue="me") String scope,HttpServletResponse response) {
        authorize(caller,response);
        if ("me".equals(scope)) return view(video.store.statement(caller.userId(),id),false,false);
        if (!"global".equals(scope)) throw invalid();
        caller.require("projects.manage",ChatChannel.PROJECT);
        return view(video.store.get(id),true,mayWaive(caller));
    }

    @Capability("chat.use")
    @PostMapping(USAGE+"/{id}/recheck")
    @Operation(summary="Recheck unresolved usage using the original provider account")
    public VideoRow recheck(@Parameter(hidden=true) TaskCaller caller,@PathVariable String id,HttpServletResponse response) {
        authorize(caller,response);
        caller.require("projects.manage",ChatChannel.PROJECT);
        return view(video.lookup.recheck(video.store.get(id)),true,mayWaive(caller));
    }

    public record WaiveInput(java.util.UUID requestId,String reason) {
        @com.fasterxml.jackson.annotation.JsonAnySetter
        public void rejectAdditionalField(String key,Object value) { throw invalid(); }
    }
    @Capability("chat.use")
    @PostMapping(USAGE+"/{id}/waive")
    @Operation(summary="Waive an unresolved charge after review. Never enter an amount or tokens.")
    public VideoRow waive(@Parameter(hidden=true) TaskCaller caller,@PathVariable String id,
                          @RequestBody WaiveInput input,HttpServletResponse response) {
        authorize(caller,response);
        caller.require("projects.manage",ChatChannel.PROJECT);
        caller.requirePlatformManagement();
        caller.requirePermission("credits.manage");
        var waiver=new VideoTaskStore.Waiver(input.requestId(),caller.userId(),input.reason());
        return view(video.lookup.waive(video.store.get(id),waiver),true,true);
    }

    @Capability("chat.use")
    @GetMapping(USAGE + "/{id}/media")
    @Operation(summary="Get temporary media links for one of the caller's successful videos")
    public Map<String,String> videoMedia(@Parameter(hidden=true) TaskCaller caller, @PathVariable String id,
                                           HttpServletResponse res) {
        authorize(caller, res);
        var task = video.store.owned(caller.userId(), null, id);
        var links = video.lookup.media(task, true);
        if (task.state().equals("succeeded") && links.isEmpty()) throw new Failure(503, "video_media_unavailable");
        return links;
    }

    @ExceptionHandler(Failure.class)
    ResponseEntity<Problem> rejected(Failure failure) {
        String message = switch (failure.reason) {
            case "video_submission_unknown" -> "Submission uncertain. Check your task history before attempting another creation.";
            case "video_not_found" -> "Video task not found.";
            case "video_delete_unsupported" -> "This channel does not support cancellation or deletion.";
            case "video_media_unavailable" -> "The video is complete but its temporary link is unavailable. Check the same task later.";
            case "video_not_terminal" -> "This task cannot be cancelled in its current state.";
            case "video_state_changed" -> "Task status changed. Read it again before deciding whether to delete it.";
            case "video_cancel_unconfirmed", "video_delete_unconfirmed" -> "Outcome unconfirmed. Check the task before taking another action.";
            case "video_capacity" -> "Wait for active video tasks to finish.";
            case "video_request_conflict" -> "The Idempotency-Key already identifies a different request.";
            case "video_recheck_required" -> "Recheck the original provider before waiving.";
            case "video_price_unavailable" -> "No approved price for this model and resolution.";
            case "insufficient_credits" -> "Insufficient available points for the reservation.";
            case "key_daily_limit_reached","key_total_limit_reached" -> "Key spending including reservations reached its limit.";
            case "video_model_unavailable" -> "This provider does not expose the selected model to this account.";
            case "video_supply_forbidden", "video_supply_auth", "video_supply_balance" -> "The upstream account cannot accept this request. Contact the operator.";
            case "video_parameter_rejected" -> "The provider rejected a generation parameter.";
            case "video_content_rejected" -> "The provider rejected this content.";
            case "video_disabled" -> "Video generation is disabled.";
            case "video_model_required" -> "Choose an authorized video model.";
            case "video_draft_unsupported" -> "Drafts require an eligible Seedance 2.5 channel and explicit 480p resolution.";
            case "unsupported_video_option", "invalid_video_request" -> "Use native text and HTTPS or Base64 media. No callbacks, assets or draft references.";
            default -> "Video operation unavailable.";
        };
        return ResponseEntity.status(failure.status).header("Cache-Control","no-store")
                .header("X-XA-Access-Reason", failure.reason).body(new Problem(new Error(failure.reason, message)));
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Problem> input(ResponseStatusException error) {
        int status = error.getStatusCode().value();
        return rejected(new Failure(status, status == 413 ? "input_limit" : status == 429 ? "input_budget" : "invalid_video_request"));
    }

    @Override public void close() {
        if (video != null) video.close();
    }
}
