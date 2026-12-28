package com.xa.mass.shortsse;

import com.xa.mass.server.api.ApiTags;
import com.xa.mass.server.api.TaskCallerHttpConfiguration.Capability;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.worker.javase.Consumption;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Comparator;
import java.util.Map;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** Only Project-owned grants and customer summaries. Account changes go through the platform directory. */
@RestController
@Tag(name = ApiTags.TASKS)
@RequestMapping("/api/v1/llm/agents")
public final class AgentController {
    public record Agent(String userId, String displayName, boolean enabled, int customers, boolean canEnroll) {}
    private final UserDirectory directory;
    private final Consumption consumption;
    private final UsageStore usage;

    AgentController(UserDirectory directory, Consumption consumption, UsageStore usage) {
        this.directory = directory;
        this.consumption = consumption;
        this.usage = usage;
    }

    @ExceptionHandler(Failure.class)
    ResponseEntity<SupplyController.SupplyError> failure(Failure e) {
        return ResponseEntity.status(e.status).header("Cache-Control","no-store").body(new SupplyController.SupplyError(e.reason));
    }

    private void admin(TaskCaller caller, HttpServletRequest req, HttpServletResponse res) {
        res.setHeader("Cache-Control","no-store");
        caller.requirePermission("chat.use");
        caller.requireProject(ChatChannel.PROJECT);
        caller.require("projects.manage", ChatChannel.PROJECT);
        if (req.getQueryString() != null && !(req.getRequestURI().endsWith("/agents/statistics") && "period=month".equals(req.getQueryString())))
            throw new Failure(400,"invalid_request");
        if (consumption == null) throw new Failure(404,"consumption_disabled");
    }

    private void agent(TaskCaller caller, String id, HttpServletRequest req, HttpServletResponse res) {
        admin(caller,req,res);
        var user = directory.findUser(id);
        if (user == null || !directory.allowed(id,"chat.customers.view", ChatChannel.PROJECT)) throw new Failure(404, "agent_unavailable");
    }

    @GetMapping
    @Capability("projects.manage")
    @Operation(summary ="List agent accounts and assigned customer counts (project management only)")
    public List<Agent> list(@Parameter(hidden=true) TaskCaller caller, HttpServletRequest req,HttpServletResponse res) {
        admin(caller,req,res);
        var counts = consumption.customerCounts();
        var agents = directory.users().stream().filter(u -> directory.allowed(u.userId(),"chat.customers.view", ChatChannel.PROJECT)).toList();
        return agents.stream()
                .map(u -> new Agent(u.userId(), u.displayName(), u.hasAccessKey(), counts.getOrDefault(u.userId(), 0), directory.memberCreationEnabled() && directory.allowed(u.userId(),"customers.create", ChatChannel.PROJECT)))
                .sorted(Comparator.comparing(Agent::userId)).toList();
    }

    @GetMapping("/statistics")
    @Capability("projects.manage")
    @Operation(summary = "Monthly agent consumption and active customers by agent ID")
    public Map<String,CustomerUsage.AgentMonth> statistics(@Parameter(hidden=true) TaskCaller caller,
            @RequestParam String period, HttpServletRequest req, HttpServletResponse res) {
        admin(caller, req, res);
        if (!period.equals("month")) throw new Failure(400,"invalid_request");
        if (usage == null) throw new Failure(404,"usage_disabled");
        var months = CustomerUsage.monthly(usage);
        var results = new java.util.TreeMap<String,CustomerUsage.AgentMonth>();
        for (var user : directory.users()) {
            if (directory.allowed(user.userId(), "chat.customers.view", ChatChannel.PROJECT))
                results.put(user.userId(), months.forAgent(user.userId()));
        }
        return results;
    }

    public record OfferUpdate(String revision, List<String> groups) {}

    @GetMapping("/{id}/offers")
    @Capability("projects.manage")
    @Operation(summary ="Read the active groups that this Project can delegate to an agent")
    public Consumption.OfferPolicy offers(@Parameter(hidden = true) TaskCaller caller, @PathVariable String id,
            HttpServletRequest req, HttpServletResponse res) {
        agent(caller, id, req, res);
        return consumption.agentPolicy(id, null, null);
    }

    @PostMapping("/{id}/offers")
    @Capability("projects.manage")
    @Operation(summary ="Replace this agent's grantable groups after reviewing their current identities")
    public Consumption.OfferPolicy offers(@Parameter(hidden = true) TaskCaller caller, @PathVariable String id,
            @org.springframework.web.bind.annotation.RequestBody OfferUpdate input,
            HttpServletRequest req, HttpServletResponse res) {
        agent(caller,id,req,res);
        if (input.groups() == null || input.groups().size()>128 || input.groups().stream().anyMatch(java.util.Objects::isNull)) throw new Failure(400,"invalid_group");
        return consumption.agentPolicy(id, input.revision(), input.groups());
    }

}
