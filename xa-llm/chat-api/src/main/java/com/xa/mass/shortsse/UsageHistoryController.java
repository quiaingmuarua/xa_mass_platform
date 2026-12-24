package com.xa.mass.shortsse;

import static com.xa.mass.shortsse.UsagePricing.*;
import com.xa.mass.server.api.TaskCallerHttpConfiguration.Capability;
import com.xa.mass.server.api.ApiTags;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import com.xa.mass.worker.javase.SupplyDefinitions;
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
    private final SupplyDefinitions definitions;
    private final UsageQueries queries;

    UsageHistoryController(UsageStore store, SupplyDefinitions definitions) {
        this.store = store;
        this.definitions = definitions;
        queries = store == null ? null : new UsageQueries(store);
    }

    private static final String DESCRIPTION = "Requires chat.use and chat Project. scope=me or global (admin). "
            + "period=today,yesterday,7d (default),30d,month,previous or from/to ISO dates [from,to) up to 93 days. "
            + "Exact messageId or callId without a period searches all history. Filter by user (global only), key, "
            + "model, maker, channel (delivered), requestedChannel, entrypoint, outcome, pricing. "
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
            @Parameter(in=ParameterIn.QUERY,name="groupBy",schema=@Schema(allowableValues={"user","model","maker","key","channel"})),
            @Parameter(in=ParameterIn.QUERY,name="sort",schema=@Schema(allowableValues={"value","tokens","requests"}))})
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

    private void requirePrices(TaskCaller caller,HttpServletRequest req,HttpServletResponse res) {
        SupplyController.authorize(caller,req,res);
        if (store == null) throw new Failure(404,"usage_disabled");
        if (definitions == null) throw new Failure(404,"definitions_disabled");
    }

    public record ModelPrices(Map<String,Price> prices) {}
    public record SetPrice(String modelId, long revision, Rates rates, boolean clear) {}

    @GetMapping("/supply/model-prices")
    @Capability("runtime.view")
    @Operation(summary="Read confirmed standard prices per million Tokens (USD)")
    public ModelPrices prices(@Parameter(hidden=true) TaskCaller caller,HttpServletRequest req,HttpServletResponse res) {
        requirePrices(caller,req,res);
        return new ModelPrices(store.prices());
    }

    @PostMapping(value="/supply/model-prices", consumes="application/json")
    @Capability("runtime.view")
    @Operation(summary="Set or clear a standard price for future requests",description="Same HTTPS admin admission as supply definitions. Decimal strings (up to six decimals), revision zero for a new price. Send rates or clear=true.",
            requestBody=@RequestBody(required=true,content=@Content(mediaType="application/json",schema=@Schema(implementation=SetPrice.class))))
    public Price change(@Parameter(hidden=true) TaskCaller caller,HttpServletRequest req,HttpServletResponse res) {
        requirePrices(caller,req,res);
        try {
            var data = SupplyController.input(req);
            if (!(data.get("modelId") instanceof String id) || !(data.get("revision") instanceof Long revision)
                    || revision < 0 || !definitions.read().actualModels().containsKey(id)) throw new IllegalArgumentException();
            if (data.keySet().equals(Set.of("modelId","revision","clear")) && Boolean.TRUE.equals(data.get("clear")))
                return store.change(id,revision,null);
            if (!data.keySet().equals(Set.of("modelId","revision","rates")) || !(data.get("rates") instanceof Map<?,?> r)
                    || !Set.of("input","output","cacheRead","cacheWrite").containsAll(r.keySet()))
                throw new IllegalArgumentException();
            return store.change(id,revision,new Rates((String)r.get("input"),(String)r.get("output"),
                    (String)r.get("cacheRead"),(String)r.get("cacheWrite")));
        } catch (IOException | IllegalArgumentException | ClassCastException invalid) {
            throw new Failure(400,"invalid_price");
        }
    }

    @ExceptionHandler(Failure.class)
    ResponseEntity<SupplyController.SupplyError> failure(Failure e) {
        return ResponseEntity.status(e.status).header("Cache-Control","no-store").body(new SupplyController.SupplyError(e.reason));
    }
}
