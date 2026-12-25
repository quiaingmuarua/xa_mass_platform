package com.xa.mass.shortsse;

import com.xa.mass.server.api.TaskCallerHttpConfiguration.Capability;
import com.xa.mass.server.api.ApiTags;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@Tag(name = ApiTags.TASKS)
@RestController
@RequestMapping("/api/v1/llm")
public final class UsageHistoryController {
    private final UsageStore store;
    private final ModelReference reference;
    private final UsageQueries queries;

    UsageHistoryController(UsageStore store, ModelReference reference) {
        this.store = store;
        this.reference = reference;
        queries = store == null ? null : new UsageQueries(store);
    }

    private static final String DESCRIPTION = "Requires chat.use and chat Project. scope=me or global (admin). "
            + "period=today,yesterday,7d (default),30d,month,previous or from/to ISO dates [from,to) up to 93 days. "
            + "Exact messageId or callId without a period searches all history. Filter by user (global only), key, "
            + "model, maker, channel (delivered), requestedChannel, entrypoint, outcome, pricing (standard), "
            + "consumptionPricing, group (global only, historical UUID or legacy/unassigned). All amounts are USD. "
            + "host, instance, worker and execution details require runtime.view. Reuse snapshot with identical filters.";

    private static Map<String,String> params(TaskCaller caller,HttpServletRequest request,HttpServletResponse response) {
        response.setHeader("Cache-Control","no-store");
        caller.requirePermission("chat.use");
        caller.requireProject(ChatChannel.PROJECT);
        var args = new HashMap<String,String>();
        request.getParameterMap().forEach((key, values) -> {
            if (values.length != 1 || values[0].isBlank() || values[0].length() > 256 ||
                    values[0].chars().anyMatch(Character::isISOControl))
                throw new Failure(400,"invalid_usage_query");
            args.put(key,values[0]);
        });
        if ("global".equals(args.get("scope"))) caller.requireAdmin();
        return args;
    }

    @GetMapping("/usage/history")
    @Capability("chat.use")
    @Operation(summary="Read persisted XA LLM calls", description=DESCRIPTION, parameters={
            @Parameter(in=ParameterIn.QUERY,name="group",description="Global only. Historical group UUID, legacy or unassigned"),
            @Parameter(in=ParameterIn.QUERY,name="consumptionPricing",schema=@Schema(implementation=UsagePricing.ConsumptionStatus.class)),
            @Parameter(in=ParameterIn.QUERY,name="cursor",description="Use nextCursor instead of snapshot for later pages"),
            @Parameter(in=ParameterIn.QUERY,name="limit",schema=@Schema(type="integer",minimum="1",maximum="100",defaultValue="50"))})
    public UsageQueries.History history(@Parameter(hidden=true) TaskCaller caller,HttpServletRequest req,HttpServletResponse res) {
        var args = params(caller,req,res);
        if (queries == null) throw new Failure(404,"usage_disabled");
        return queries.history(caller,args);
    }

    @GetMapping("/usage/statistics")
    @Capability("chat.use")
    @Operation(summary="Aggregate persisted calls by completion time",description=DESCRIPTION,parameters={
            @Parameter(in=ParameterIn.QUERY,name="group",description="Global only. Historical group UUID, legacy or unassigned"),
            @Parameter(in=ParameterIn.QUERY,name="consumptionPricing",schema=@Schema(implementation=UsagePricing.ConsumptionStatus.class)),
            @Parameter(in=ParameterIn.QUERY,name="groupBy",schema=@Schema(allowableValues={"user","group","model","maker","key","channel"})),
            @Parameter(in=ParameterIn.QUERY,name="sort",schema=@Schema(allowableValues={"value","consumption","tokens","requests"}))})
    public UsageQueries.Report statistics(@Parameter(hidden=true) TaskCaller caller,HttpServletRequest req,HttpServletResponse res) {
        var args = params(caller,req,res);
        if (queries == null) throw new Failure(404,"usage_disabled");
        return queries.statistics(caller,args);
    }

    @GetMapping("/usage/storage")
    @Capability("runtime.view")
    @Operation(summary="Inspect administrator-only Usage write health over HTTPS")
    public UsageStore.Health storage(@Parameter(hidden=true) TaskCaller caller,HttpServletRequest req,HttpServletResponse res) {
        SupplyController.authorize(caller,req,res);
        if (store == null) throw new Failure(404,"usage_disabled");
        return store.health();
    }

    @GetMapping(value="/supply/model-reference", produces="application/json")
    @Capability("runtime.view")
    @Operation(summary="Read the installed models.dev reference and dated base price offers")
    public Map<String,Object> modelReference(@Parameter(hidden=true) TaskCaller caller,
            HttpServletRequest req, HttpServletResponse res) {
        SupplyController.authorize(caller,req,res);
        return reference.document();
    }

    @ExceptionHandler(Failure.class)
    ResponseEntity<SupplyController.SupplyError> failure(Failure e) {
        return ResponseEntity.status(e.status).header("Cache-Control","no-store").body(new SupplyController.SupplyError(e.reason));
    }
}
