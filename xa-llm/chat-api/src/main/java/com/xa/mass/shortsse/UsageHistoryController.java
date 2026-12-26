package com.xa.mass.shortsse;

import com.xa.mass.server.api.TaskCallerHttpConfiguration.Capability;
import com.xa.mass.server.api.ApiTags;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.worker.javase.Consumption;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.HashMap;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@Tag(name = ApiTags.TASKS)
@RestController
@RequestMapping("/api/v1/llm")
public final class UsageHistoryController {
    private final UsageStore store;
    private final ModelReference reference;
    private final UsageQueries queries;
    private final CustomerUsage customers;

    UsageHistoryController(UsageStore store, ModelReference reference, UserDirectory users, Consumption consumption) {
        this.store = store;
        this.reference = reference;
        queries = store == null ? null : new UsageQueries(store,users);
        customers = queries == null || consumption == null ? null :
                new CustomerUsage(store,queries,users,consumption::groupedUsers);
    }

    private static final String DESCRIPTION = "Requires chat.use and chat Project. scope=me or global (admin). "
            + "period=today,yesterday,7d (default),30d,month,previous or from/to ISO dates [from,to) within today and the previous 61 report days. "
            + "Exact messageId or callId without a period searches all history. Filter by user (global only), key, "
            + "model, maker, channel (delivered), requestedChannel, entrypoint, outcome, pricing (standard), "
            + "consumptionPricing, group (global only, historical UUID or legacy/unassigned). All amounts are USD. "
            + "Global only: agentId or customerKind (direct, managed or other). "
            + "host, instance, worker and execution details require runtime.view. Reuse snapshot with identical filters.";

    private static Map<String,String> params(TaskCaller caller,HttpServletRequest request,HttpServletResponse response) {
        response.setHeader("Cache-Control","no-store");
        caller.requirePermission("chat.use");
        caller.requireProject(ChatChannel.PROJECT);
        var args = arguments(request);
        if ("global".equals(args.get("scope"))) caller.requireAdmin();
        return args;
    }

    private static Map<String,String> arguments(HttpServletRequest request) {
        var args = new HashMap<String,String>();
        request.getParameterMap().forEach((key, values) -> {
            if (values.length != 1 || values[0].isBlank() || values[0].length() > 256 ||
                    values[0].chars().anyMatch(Character::isISOControl))
                throw new Failure(400,"invalid_usage_query");
            args.put(key,values[0]);
        });
        return args;
    }

    @GetMapping("/usage/history")
    @Capability("chat.use")
    @Operation(summary="Read persisted XA LLM calls", description=DESCRIPTION+
            " Sparse filters can inspect 50000 candidates per page. Narrow the range on HTTP 422 or use an exact ID.", parameters={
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
    @Operation(summary="Read user-day totals or request a bounded exact analysis",description=DESCRIPTION+
            " Basic uses user-day results. Only user, agentId and customerKind filters and user/agent rankings apply. "+
            "Analysis supports period=15m, all dimensions and percentiles. At most 50000 indexed candidates. "+
            "A superseded basic snapshot requires refresh. History accepts the previous boundary for reconciliation.",parameters={
            @Parameter(in=ParameterIn.QUERY,name="view",schema=@Schema(allowableValues={"basic","analysis"},defaultValue="basic")),
            @Parameter(in=ParameterIn.QUERY,name="group",description="Global only. Historical group UUID, legacy or unassigned"),
            @Parameter(in=ParameterIn.QUERY,name="consumptionPricing",schema=@Schema(implementation=UsagePricing.ConsumptionStatus.class)),
            @Parameter(in=ParameterIn.QUERY,name="groupBy",schema=@Schema(allowableValues={"user","group","model","maker","key","channel","agent"})),
            @Parameter(in=ParameterIn.QUERY,name="sort",schema=@Schema(allowableValues={"value","consumption","tokens","requests"}))})
    public UsageQueries.Report statistics(@Parameter(hidden=true) TaskCaller caller,HttpServletRequest req,HttpServletResponse res) {
        var args = params(caller,req,res);
        if (queries == null) throw new Failure(404,"usage_disabled");
        return queries.statistics(caller,args);
    }

    private static final String CUSTOMERS = "HTTPS. Agent login or platform administrator with chat access and users.manage. "
            + "The server restricts agents to their own customers. Optional period or from/to within 62 report days, user "
            + "and snapshot. Only admins can specify agentId or customerKind.";

    private Map<String,String> customerParams(TaskCaller caller, HttpServletRequest req, HttpServletResponse res) {
        res.setHeader("Cache-Control","no-store");
        SupplyController.secureOrigin(req);
        if ("llm-agent".equals(caller.role())) caller.requirePermission("chat.customers.view");
        else {
            caller.requireAdmin();
            caller.requirePermission("chat.use");
            caller.requirePermission("users.manage");
            caller.requireProject(ChatChannel.PROJECT);
        }
        if (customers == null) throw new Failure(404,"usage_disabled");
        return arguments(req);
    }

    @GetMapping("/customers")
    @Capability("chat.customers.view")
    @Operation(summary="Current customer roster with period usage",description=CUSTOMERS+
            " Includes zero-use customers. search, activity (active/unused/unassigned), sort (consumption/tokens/completed/recent), page and limit (1-100)."+
            " Use view=directory for a customer picker limited to names and IDs, search, ownership and paging.",
            parameters=@Parameter(in=ParameterIn.QUERY,name="view",description="directory for selection without statistics"))
    @ApiResponse(responseCode="200",description="Customer totals or directory",content=@Content(mediaType="application/json",
            schema=@Schema(oneOf={CustomerUsage.Customers.class,CustomerUsage.CustomerDirectory.class})))
    public CustomerUsage.CustomerList customers(@Parameter(hidden=true) TaskCaller caller,HttpServletRequest req,HttpServletResponse res) {
        var args = customerParams(caller,req,res);
        if ("directory".equals(args.get("view"))) return customers.directory(caller,args);
        return customers.list(caller,args);
    }

    @GetMapping("/customers/statistics")
    @Capability("chat.customers.view")
    @Operation(summary="Customer totals, trend and rankings in USD",description=CUSTOMERS+
            " Basic reports use user days. Analysis requires a single user and supports model, outcome, consumptionPricing, "+
            "period=15m and model ranking within 50000 indexed candidates.",parameters={
            @Parameter(in=ParameterIn.QUERY,name="view",schema=@Schema(allowableValues={"basic","analysis"},defaultValue="basic"))})
    public CustomerUsage.Overview customerStatistics(@Parameter(hidden=true) TaskCaller caller,HttpServletRequest req,HttpServletResponse res) {
        var args = customerParams(caller,req,res);
        return customers.statistics(caller,args);
    }

    @GetMapping("/customers/history")
    @Capability("chat.customers.view")
    @Operation(summary="Redacted consumption for one authorized customer",description=CUSTOMERS+
            " Requires user. Optional model, outcome (completed/failed/interrupted), consumptionPricing or period=15m. "+
            "Use cursor for later pages and limit (1-100). Narrow the range on HTTP 422 for sparse filters over 50000 candidates.",
            parameters={@Parameter(in=ParameterIn.QUERY,name="user",required=true)})
    public CustomerUsage.Details customerHistory(@Parameter(hidden=true) TaskCaller caller,HttpServletRequest req,HttpServletResponse res) {
        var args = customerParams(caller,req,res);
        return customers.history(caller,args);
    }

    @GetMapping(value="/customers/export",produces="text/csv")
    @Capability("chat.customers.view")
    @Operation(summary="Export all matching customer summaries in USD",description=CUSTOMERS+
            " Requires an identical basic list or overview snapshot and filters. Exclude page and limit. "+
            "UTF-8 BOM CSV, maximum 5000 rows and 4 MiB. Oversized exports are refused in full.")
    @ApiResponse(responseCode="200",description="Customer summary CSV. X-XA-Export-Rows excludes header.",
            content=@Content(mediaType="text/csv",schema=@Schema(type="string",format="binary")))
    public void customerExport(@Parameter(hidden=true) TaskCaller caller,HttpServletRequest req,HttpServletResponse res) {
        var args = customerParams(caller,req,res);
        customers.export(caller,args,new CustomerCsv(res));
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
