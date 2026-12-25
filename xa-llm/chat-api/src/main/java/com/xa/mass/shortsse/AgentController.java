package com.xa.mass.shortsse;

import com.xa.mass.server.api.ApiTags;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.worker.javase.Consumption;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

/** Administrators operate the existing login, never a second set of Agent credentials. */
@RestController
@Tag(name = ApiTags.TASKS)
@RequestMapping("/api/v1/llm/agents")
public final class AgentController {
    public record Agent(String userId, String displayName, boolean enabled, int customers, AgentMonth month) {}
    public record AgentMonth(long activeCustomers, long completed, long valued, String consumptionUsd, boolean gap) {}
    public record NewAgent(String userId, String displayName) {}
    public record AgentName(String displayName) {}
    public record AgentStatus(String userId, String displayName, boolean enabled) {}
    private final UserDirectory directory;
    private final ObjectReader reader;
    private final Consumption consumption;
    private final UsageStore usage;

    AgentController(UserDirectory directory, ObjectMapper mapper, Consumption consumption, UsageStore usage) {
        this.directory = directory;
        this.consumption = consumption;
        this.usage = usage;
        reader = mapper.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    @ExceptionHandler(Failure.class)
    ResponseEntity<SupplyController.SupplyError> failure(Failure e) {
        return ResponseEntity.status(e.status).header("Cache-Control","no-store").body(new SupplyController.SupplyError(e.reason));
    }

    private void admin(TaskCaller caller, HttpServletRequest req, HttpServletResponse res) {
        res.setHeader("Cache-Control","no-store");
        SupplyController.secureOrigin(req);
        caller.requirePermission("chat.use");
        caller.requireProject(ChatChannel.PROJECT);
        caller.requireAdmin();
        caller.requirePermission("users.manage");
        if (req.getQueryString() != null && !("GET".equals(req.getMethod()) && "period=month".equals(req.getQueryString())))
            throw new Failure(400,"invalid_request");
        if (consumption == null) throw new Failure(404,"consumption_disabled");
    }

    private void agent(TaskCaller caller, String id, HttpServletRequest req, HttpServletResponse res) {
        admin(caller,req,res);
        var user = directory.findUser(id);
        if (user == null || !"llm-agent".equals(user.role())) throw new Failure(404, "agent_unavailable");
    }

    private NewAgent input(HttpServletRequest request, boolean create) throws IOException {
        try {
            var node = reader.readTree(request.getInputStream());
            if (node == null || !node.isObject() || node.size() != (create ? 2 : 1)
                    || !node.path("displayName").isString() || create && !node.path("userId").isString())
                throw new Failure(400,"invalid_request");
            String name = node.get("displayName").asString().strip();
            String id = create ? node.get("userId").asString() : "";
            if (name.isEmpty() || name.length()>80 || create && !id.matches("[1-9a-z][0-9a-z]{3,8}"))
                throw new Failure(400,"invalid_request");
            return new NewAgent(id,name);
        } catch (tools.jackson.core.JacksonException e) { throw new Failure(400,"invalid_request"); }
    }

    @GetMapping
    @Operation(summary="List Agent accounts and assigned customer counts (administrator only)",
            parameters=@Parameter(in=io.swagger.v3.oas.annotations.enums.ParameterIn.QUERY,name="period",
                    description="Set to month for active customers and actual USD consumption this month"))
    public List<Agent> list(@Parameter(hidden=true) TaskCaller caller, HttpServletRequest req,HttpServletResponse res) {
        admin(caller,req,res);
        var counts = new HashMap<String,Integer>();
        consumption.affiliations().values().forEach(a -> counts.merge(a,1,Integer::sum));
        var months = new HashMap<String,AgentMonth>();
        if (req.getQueryString() != null && usage != null) {
            var gap = CustomerUsage.monthly(usage,months);
            directory.users().stream().filter(u -> "llm-agent".equals(u.role())).forEach(u ->
                    months.putIfAbsent(u.userId(),new AgentMonth(0,0,0,null,gap)));
        }
        return directory.users().stream().filter(u -> "llm-agent".equals(u.role()))
                .map(u -> new Agent(u.userId(),u.displayName(),u.hasAccessKey(),counts.getOrDefault(u.userId(),0),months.get(u.userId())))
                .sorted(Comparator.comparing(Agent::userId)).toList();
    }

    @PostMapping(consumes="application/json")
    @Operation(summary="Create a read-only Agent with a one-time login key",
            requestBody=@RequestBody(required=true,content=@Content(schema=@Schema(implementation=NewAgent.class))))
    @org.springframework.web.bind.annotation.ResponseStatus(org.springframework.http.HttpStatus.CREATED)
    public UserDirectory.IssuedAccessKey create(@Parameter(hidden=true) TaskCaller caller,
            HttpServletRequest req,HttpServletResponse res) throws IOException {
        admin(caller,req,res);
        var data=input(req,true);
        return directory.createAgent(caller,data.userId,data.displayName);
    }

    @PostMapping(value="/{id}/name",consumes="application/json")
    @Operation(summary="Rename an Agent",requestBody=@RequestBody(required=true,content=@Content(schema=@Schema(implementation=AgentName.class))))
    public AgentStatus rename(@Parameter(hidden=true) TaskCaller caller,@PathVariable String id,
            HttpServletRequest req,HttpServletResponse res) throws IOException {
        agent(caller,id,req,res);
        var user=directory.update(caller,id,new UserDirectory.UpdateUser(input(req,false).displayName,"llm-agent",List.of()));
        return new AgentStatus(id,user.displayName(),user.hasAccessKey());
    }

    @PostMapping("/{id}/access-key")
    @Operation(summary="Rotate or reactivate this Agent's login. The old key stops working immediately.")
    public UserDirectory.IssuedAccessKey issue(@Parameter(hidden=true) TaskCaller caller,
            @PathVariable String id,HttpServletRequest req,HttpServletResponse res) {
        agent(caller,id,req,res);
        return directory.issueAccessKey(caller,id);
    }

    @PostMapping("/{id}/disable")
    @Operation(summary="Revoke this Agent login while keeping assigned customers and their keys")
    public AgentStatus disable(@Parameter(hidden=true) TaskCaller caller,
            @PathVariable String id,HttpServletRequest req,HttpServletResponse res) {
        agent(caller,id,req,res);
        var user=directory.clearAccessKey(caller,id);
        return new AgentStatus(id,user.displayName(),false);
    }
}
